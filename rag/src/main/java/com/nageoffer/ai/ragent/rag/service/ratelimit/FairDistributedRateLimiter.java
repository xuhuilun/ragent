/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.service.ratelimit;

import cn.hutool.core.util.IdUtil;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RPermitExpirableSemaphore;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RScript;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * 【14天精读 · Day 8】分布式公平限流器（基于 Redis ZSET + Lua 原子抢占 + 可过期信号量 + Pub/Sub 唤醒）
 *
 * <h3>1. 本文件职责</h3>
 * 为全集群共享的稀缺并发配额（例如 RAG 全局流式对话并发上限）提供异步非阻塞排队、近似 FIFO 公平准入、
 * 排队超时拒绝、外部主动取消（如 SSE 前端断连）即时退队，以及节点崩溃后的僵尸清理与防死锁兜底。
 *
 * <h3>2. 上下游调用链</h3>
 * <ul>
 *   <li>装配与启停：{@code ChatRateLimiterConfig#chatRateLimiter} 创建实例（名称 {@code "rag:global:chat"}），
 *       由 Spring 通过 {@code initMethod="start"} / {@code destroyMethod="stop"} 托管生命周期，
 *       动态参数来自 {@code RAGRateLimitProperties}（默认最大并发 50、租约 600s、轮询间隔 200ms）。</li>
 *   <li>上游调用：{@code RAGChatController#streamChat} -&gt; {@code RAGChatServiceImpl#streamChat}
 *       -&gt; {@code ChatQueueLimiter#enqueue} -&gt; 本类 {@link #acquire(AcquireRequest)}；
 *       上游通过 {@code TtlRunnable} 透传用户上下文，并把 {@code SseEmitter} 的完结/超时/异常回调接入 {@code cancelBinder}。</li>
 *   <li>下游依赖：Redisson 提供的五类分布式原语——可过期信号量 {@code {name}:semaphore}、排队 ZSET {@code {name}:queue}、
 *       全局单调发号器 {@code {name}:queue:seq}、存活标记 {@code {name}:entry:{requestId}}、
 *       跨节点通知频道 {@code {name}:queue:notify}，以及类路径脚本 {@code lua/queue_claim_atomic.lua}。</li>
 *   <li>业务交付：抢到 permit 后提交到调用方提供的 {@code onAcquiredExecutor}（即 {@code chatEntryExecutor}）运行，
 *       并在包装 {@code try/finally} 中自动归还 permit。</li>
 * </ul>
 *
 * <h3>3. 高并发痛点与设计取舍（面试核心）</h3>
 * <ul>
 *   <li><b>为何不用单纯的 {@code RPermitExpirableSemaphore} + 阻塞等待？</b>
 *       Redisson 信号量本身不保跨节点 FIFO（高并发下后到请求易插队饿死队头），且同步 {@code tryAcquire(waitTime)}
 *       会长时间占死 Tomcat/Servlet 线程。本类改为「HTTP 线程入队即返 + 后台异步唤醒」，彻底释放 Web 容器线程。</li>
 *   <li><b>为何用 Redis ZSET + 全局 {@code INCR} 序列号而非本地时间戳排序？</b>
 *       多节点存在时钟漂移且高并发毫秒内必然撞时间戳；用 {@code RAtomicLong} 生成全局严格递增 score，保证跨节点公平排位。</li>
 *   <li><b>为何采用「Pub/Sub 实时唤醒 + 定时轮询兜底」双驱动？</b>
 *       纯轮询会导致大量无效 Redis 空转；纯 Pub/Sub 非持久化，断连抖动丢包会让等待者永久假死。
 *       两者结合后再通过内部 {@link PollNotifier} 做 CAS + 计数合并，既降低唤醒延迟又避免惊群风暴。</li>
 *   <li><b>为何需要 {@code entry} 存活标记与 Lua {@code slack = 16} 僵尸清理？</b>
 *       若排队节点 OOM 或被 {@code kill -9}，ZSET 中残留的 {@code requestId} 无人 {@code ZREM}，会永久堵死队头窗口。
 *       先写带 TTL 的 {@code entry} 标记，崩溃后自动过期；Lua 扫描队头 {@code maxRank + 16} 条记录，边清理僵尸边推进后续存活请求。</li>
 *   <li><b>为何采用「Lua 出队 claim + 信号量 {@code tryAcquire}」两阶段，失败按原 {@code score} 重入队？</b>
 *       Redisson 信号量内部维护独立的过期数据结构，不便直接并入外部业务 Lua。因此先由 Lua 原子校验存活队头窗口并出队拿到原 score，
 *       再去抢信号量；若并发竞态下 permit 被其他节点抢空，用原 score 重新 {@code ZADD} 归位，守住 FIFO 公平性。</li>
 * </ul>
 *
 * <h3>4. 租约续期与局限边界</h3>
 * <ul>
 *   <li><b>固定租约、无 Watchdog 自动续期（防死锁 vs 提前过期取舍）</b>：
 *       {@link #tryAcquirePermit()} 传入固定 {@code leaseSeconds}（默认 600s）作为防死锁兜底，不启后台续期线程以省开销；
 *       边界是若单次对话执行超过 {@code leaseSeconds}，permit 会被 Redis 提前回收，短时真实并发可能略超 {@code maxPermits}，
 *       业务结束释放时将静默忽略已过期异常。因此 {@code leaseSeconds} 必须大于单次会话最大允许耗时。</li>
 *   <li><b>窗口级近似 FIFO</b>：当 {@code availablePermits > 1} 时，窗口内多个队头可并发出队抢占，窗口内可能微幅乱序；
 *       重入队瞬间也可能有极小概率被后续请求抢先。</li>
 *   <li><b>{@code maxPermits} 运行期变更边界</b>：{@code trySetPermits} 仅在 {@link #start()} 执行一次且幂等，
 *       Redis Key 已存在时修改配置不会自动生效，需外部重置信号量 Key。</li>
 *   <li><b>Redis Cluster 跨槽限制</b>：Lua 仅将 {@code queueKey} 传入 {@code KEYS[1]}，内部动态拼接 {@code entryKeyPrefix .. member}
 *       执行 {@code EXISTS/DEL}；单机/主从/哨兵正常，若部署 Redis Cluster 需配合统一 hash tag 改造。</li>
 * </ul>
 */
@Slf4j
public final class FairDistributedRateLimiter {

    /**
     * 队头窗口原子校验、出队与僵尸清理的 Lua 脚本路径
     */
    private static final String LUA_PATH = "lua/queue_claim_atomic.lua";
    /**
     * entry TTL 在 maxWaitMillis 之上的额外缓冲，避免毫秒级时钟漂移导致存活条目被误判为僵尸
     */
    private static final long ENTRY_TTL_BUFFER_MILLIS = 5_000L;

    /**
     * 限流器逻辑名称（同时作为所有 Redis Key 的统一命名空间前缀，如 "rag:global:chat"）
     */
    private final String name;
    private final RedissonClient redissonClient;
    /**
     * 动态配置提供器：使用 IntSupplier 允许配置中心热刷新租约时长与轮询间隔（maxPermits 仅在 start 时生效一次）
     */
    private final IntSupplier maxPermitsSupplier;
    private final IntSupplier leaseSecondsSupplier;
    private final IntSupplier pollIntervalMsSupplier;

    /**
     * Redis 底层五类 Key：
     * - semaphoreKey:   RPermitExpirableSemaphore，控制实际并发许可与租约过期
     * - queueKey:       RScoredSortedSet (ZSET)，按递增 seq 维护全局排队顺序
     * - queueSeqKey:    RAtomicLong，提供跨节点严格单调递增的排队序号
     * - notifyTopicKey: RTopic (Pub/Sub)，permit 释放或队列变化时跨节点实时广播唤醒
     * - entryKeyPrefix: 存活标记 Key 前缀，配合 TTL 识别宕机节点的僵尸排队记录
     */
    private final String semaphoreKey;
    private final String queueKey;
    private final String queueSeqKey;
    private final String notifyTopicKey;
    private final String entryKeyPrefix;
    /**
     * 预加载到内存的 Lua 脚本源码，避免每次抢占重复读盘
     */
    private final String claimLua;

    /**
     * 进程内共享定时调度器：同时承担每个排队 Ticket 的周期兜底轮询，以及 PollNotifier 收到广播后的批量扫描
     */
    private final ScheduledExecutorService scheduler;
    /**
     * 跨节点 Pub/Sub 唤醒合并器：把短时间涌入的多次广播折叠成有限次批量扫描
     */
    private final PollNotifier pollNotifier;
    /**
     * 生命周期状态 CAS 标记，防止 start() / stop() 被重复调用导致重复注册监听器
     */
    private final AtomicBoolean started = new AtomicBoolean(false);
    /**
     * Redisson RTopic 监听器注册 ID，-1 表示尚未订阅或已取消订阅
     */
    private volatile int notifyListenerId = -1;

    public FairDistributedRateLimiter(String name,
                                      RedissonClient redissonClient,
                                      IntSupplier maxPermitsSupplier,
                                      IntSupplier leaseSecondsSupplier,
                                      IntSupplier pollIntervalMsSupplier) {
        this.name = Objects.requireNonNull(name);
        this.redissonClient = Objects.requireNonNull(redissonClient);
        this.maxPermitsSupplier = Objects.requireNonNull(maxPermitsSupplier);
        this.leaseSecondsSupplier = Objects.requireNonNull(leaseSecondsSupplier);
        this.pollIntervalMsSupplier = Objects.requireNonNull(pollIntervalMsSupplier);

        this.semaphoreKey = name + ":semaphore";
        this.queueKey = name + ":queue";
        this.queueSeqKey = name + ":queue:seq";
        this.notifyTopicKey = name + ":queue:notify";
        this.entryKeyPrefix = name + ":entry:";
        this.claimLua = loadLuaScript();

        // 调度线程池规模限制在 [2, 4]：既避免单线程因一次 Redis 抖动阻塞所有轮询，也防止线程过多放大 Redis 并发压力
        // 设为守护线程（Daemon），避免应用退出时因未显式 stop 拖住 JVM 进程
        String threadPrefix = name.replace(':', '_');
        int schedulerSize = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
        AtomicInteger threadCounter = new AtomicInteger();
        this.scheduler = new ScheduledThreadPoolExecutor(schedulerSize, r -> {
            Thread t = new Thread(r);
            t.setName(threadPrefix + "_scheduler_" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.pollNotifier = new PollNotifier(this::availablePermits, scheduler);
    }

    /**
     * 启动限流器（幂等）：初始化全局信号量许可数并订阅跨节点唤醒频道
     */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        // 一次性初始化 semaphore permits 数；trySetPermits 自身幂等，仅首次生效
        // 后续 acquire/availablePermits 不再重复调用，避免每个 poller 多一次 Redis 往返
        redissonClient.getPermitExpirableSemaphore(semaphoreKey).trySetPermits(maxPermitsSupplier.getAsInt());
        // 订阅 Pub/Sub 唤醒频道：任一节点释放 permit 或队头变更都会触发本机 pollNotifier 合并唤醒
        RTopic topic = redissonClient.getTopic(notifyTopicKey);
        notifyListenerId = topic.addListener(String.class, (channel, msg) -> pollNotifier.fire());
    }

    /**
     * 优雅停止限流器（幂等）：退订通知、停止定时轮询并清空本地等待表
     */
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        if (notifyListenerId != -1) {
            redissonClient.getTopic(notifyTopicKey).removeListener(notifyListenerId);
            notifyListenerId = -1;
        }
        scheduler.shutdown();
        awaitShutdown(scheduler);
        pollNotifier.clear();
    }

    /**
     * 非阻塞地排队抢占一个 permit（核心入口，HTTP 线程调用后立即返回，绝不阻塞等待）
     *
     * <p>入队四步曲严格有序：
     * 1. 先绑定外部取消回调（防止入队途中客户端已断开却漏接取消信号）；
     * 2. 再写 {@code entry} 存活标记（必须先于 ZADD，否则并发 Lua claim 会把刚入队条目误当僵尸清掉）；
     * 3. 写入全局 ZSET 排队；
     * 4. 走一次快速路径尝试立即抢占，未抢到才注册定时兜底轮询 + Pub/Sub 唤醒监听。
     */
    public void acquire(AcquireRequest req) {
        Ticket ticket = new Ticket(req);
        if (req.cancelBinder() != null) {
            req.cancelBinder().accept(ticket::cancel);
        }
        // entry 存活标记必须先于入队写入，否则 race 窗口内的并发 claim 会把刚入队的条目当僵尸 ZREM
        setEntryMarker(ticket.requestId, req.maxWaitMillis());
        RScoredSortedSet<String> queue = redissonClient.getScoredSortedSet(queueKey, StringCodec.INSTANCE);
        queue.add(nextQueueSeq(), ticket.requestId);
        // 快速路径：当系统空闲有余量且自己就在队头窗口时，省去一次轮询注册与调度开销直接放行
        if (tryAcquireIfReady(ticket)) {
            return;
        }
        // 慢速路径：挂起等待，由 Pub/Sub 实时唤醒 + ScheduledExecutor 定时轮询双驱动
        scheduleQueuePoll(ticket);
    }

    // ==================== Ticket 状态机 ====================

    /**
     * 单 CAS 协调点。终态互斥：状态一旦从 PENDING 转走就不再变更，业务回调最多触发一次
     * 资源清理 ({@link Ticket#cleanup()}) 与状态机解耦，幂等执行
     *
     * <p>状态转换图（不可逆，仅允许一次成功 CAS）：
     * <ul>
     *   <li>{@code PENDING -> GRANTED}：拿到 permit 并移交给业务线程池（由包装 try/finally 归还 permit）</li>
     *   <li>{@code PENDING -> TIMED_OUT}：超过 {@code deadline} 未抢到，清理队列并执行 {@code onTimeout}</li>
     *   <li>{@code PENDING -> CANCELLED}：前端断连/超时等外部取消，清理队列并尽力阻止业务回调</li>
     * </ul>
     */
    private enum State {PENDING, GRANTED, TIMED_OUT, CANCELLED}

    /**
     * 一次排队的并发句柄，统筹状态流转、permit 归属与定时任务句柄
     */
    private final class Ticket {
        /**
         * 本次排队的全局唯一标识（雪花 ID），作为 ZSET member、entry key 后缀与本地 PollNotifier 键
         */
        final String requestId = IdUtil.getSnowflakeNextIdStr();
        /**
         * 排队截止绝对时间戳（毫秒），超过此时间由 poller 触发 {@link #timeout()}
         */
        final long deadline;
        final AcquireRequest req;
        /**
         * 终态互斥的唯一裁判，所有并发路径（grant/timeout/cancel）均通过 CAS 争夺离场权
         */
        final AtomicReference<State> state = new AtomicReference<>(State.PENDING);
        /**
         * 当前 Ticket 持有的 Redisson permitId；使用原子引用配合 {@code getAndSet(null)} 确保 permit 绝不双重释放
         */
        final AtomicReference<String> permitRef = new AtomicReference<>();
        /**
         * 定时兜底轮询句柄，volatile 保证不同线程调用 cancelFutureQuietly() 时可见
         */
        volatile ScheduledFuture<?> future;

        Ticket(AcquireRequest req) {
            this.req = req;
            this.deadline = System.currentTimeMillis() + req.maxWaitMillis();
        }

        @SuppressWarnings("BooleanMethodIsAlwaysInverted")
        boolean isPending() {
            return state.get() == State.PENDING;
        }

        /**
         * 外部取消（emitter 完结/超时/出错）：幂等释放队列资源 + 注销，best-effort 抑制业务回调
         *
         * <p>GRANTED 状态下不释放 permit —— permit 已经被 {@link #grant} 包装的 try/finally 接管，
         * 业务执行完毕（含异常）会在 finally 释放。这里跨界释放会导致并发请求拿到尚在使用的 permit
         */
        void cancel() {
            // 不检查 CAS 返回值：即使已被抢先置为 TIMED_OUT/CANCELLED/GRANTED，后续 cleanup() 依然幂等安全，
            // 且若此前在极早阶段（尚未进入 scheduleQueuePoll）触发取消，也能及时清掉 ZSET 与 entry 标记
            state.compareAndSet(State.PENDING, State.CANCELLED);
            cleanup();
        }

        /**
         * 排队超时：CAS 抢占终态后 cleanup + 在 caller executor 上跑 onTimeout
         */
        void timeout() {
            if (!state.compareAndSet(State.PENDING, State.TIMED_OUT)) {
                return;
            }
            cleanup();
            submitSafely(req.onTimeout(), "onTimeout");
        }

        /**
         * 拿到 permit。CAS 抢占 GRANTED 终态后将 permit 生命周期交给业务（try/finally 释放）
         *
         * <p>permitRef 设值与 CAS 顺序：先 set，再 CAS。这样并发 cancel/timeout 路径在 CAS 失败
         * 时能看到 permit 并正确释放，避免 grant 与 cancel 时序竞争导致 permit 泄漏
         *
         * <p>【面试高频竞态推演】为什么必须「先 permitRef.set，再 state.CAS」？
         * 假设反过来先 CAS 再 set：若线程 A 在两者间隙被挂起，其实此处更关键的是「grant 输给 cancel」的分支——
         * 线程 B（cancel）先将 state 改为 CANCELLED 并执行 cleanup()；若线程 A 先把 permitId 写入 permitRef 再做 CAS：
         * 情况 1：B 在 cleanup 读 permitRef 时看到 permitId 并 getAndSet(null) 释放，随后 A 的 CAS 失败后执行
         * {@code permitRef.compareAndSet(permitId, null)} 返回 false，不会重复释放；
         * 情况 2：B 的 cleanup 跑早了没看到 permitId，随后 A 的 CAS 失败并由 {@code permitRef.compareAndSet(permitId, null)}
         * 兜底回收。两种交错顺序都保证「有且仅有一次释放」。
         */
        boolean grant(String permitId) {
            permitRef.set(permitId);
            if (!state.compareAndSet(State.PENDING, State.GRANTED)) {
                // 已被 cancel/timeout 抢占。permitRef 可能已被对方 cleanup 清空，CAS 防双重释放
                if (permitRef.compareAndSet(permitId, null)) {
                    releasePermitQuietly(permitId);
                    publishQueueNotify();
                }
                return false;
            }
            // 已赢得 GRANTED 终态：立即注销轮询与广播监听，把 permit 所有权移交业务线程池
            unregisterFromNotifier();
            cancelFutureQuietly();
            Runnable wrapped = () -> {
                try {
                    req.onAcquired().run();
                } finally {
                    // 业务无论正常结束还是抛异常，都在 finally 归还 permit 并广播唤醒下一批排队者
                    releaseHeldPermit();
                }
            };
            try {
                req.onAcquiredExecutor().execute(wrapped);
                return true;
            } catch (RejectedExecutionException ex) {
                // 下游业务线程池满载拒收：此时 state 已是 GRANTED，cleanup() 不会释放 permit，
                // 必须显式调 releaseHeldPermit() 归还许可，再走 onTimeout 降级拒绝（让前端收到明确反馈）
                log.warn("[{}] onAcquired 提交失败，降级为 timeout 拒绝路径", name, ex);
                releaseHeldPermit();   // 业务未运行，必须显式释放（cleanup 在 GRANTED 状态不会释放 permit）
                cleanup();
                submitSafely(req.onTimeout(), "onTimeout(fallback)");
                return false;
            }
        }

        /**
         * 释放当前 Ticket 持有的 permit（若有）。线程安全 + 幂等
         */
        void releaseHeldPermit() {
            // getAndSet(null) 保证即使并发多次调用，也仅有一个调用方能拿到非空 permitId 执行释放
            String pid = permitRef.getAndSet(null);
            if (pid != null) {
                releasePermitQuietly(pid);
                publishQueueNotify();
            }
        }

        /**
         * 幂等清理：移队、删除 entry 标记、释放 permit（仅在非 GRANTED 状态下）、注销 poller、取消 future
         *
         * <p>GRANTED 状态下 permit 已由 grant 的包装 Runnable 接管，cleanup 不再释放，
         * 否则会在业务运行期间把 permit 还给 semaphore，等价于把同一 slot 让给另一个请求
         */
        void cleanup() {
            boolean removed = false;
            try {
                removed = redissonClient.getScoredSortedSet(queueKey, StringCodec.INSTANCE).remove(requestId);
            } catch (Exception ex) {
                log.debug("[{}] 移除队列失败 (requestId={})", name, requestId, ex);
            }
            deleteEntryMarker(requestId);

            boolean releasedPermit = false;
            if (state.get() != State.GRANTED) {
                String permitId = permitRef.getAndSet(null);
                if (permitId != null) {
                    releasePermitQuietly(permitId);
                    releasedPermit = true;
                }
            }
            // 只要 ZSET 成员减少（后面排队者位次前移）或归还了 permit，就广播唤醒其他节点立刻重算队头窗口
            if (removed || releasedPermit) {
                publishQueueNotify();
            }
            unregisterFromNotifier();
            cancelFutureQuietly();
        }

        void unregisterFromNotifier() {
            pollNotifier.unregister(requestId);
        }

        void cancelFutureQuietly() {
            ScheduledFuture<?> f = future;
            if (f != null && !f.isCancelled()) {
                // mayInterruptIfRunning=false：允许正在跑的当前轮次安全结束，不中断正在进行的 Redis I/O
                f.cancel(false);
            }
        }

        private void submitSafely(Runnable r, String label) {
            try {
                req.onAcquiredExecutor().execute(r);
            } catch (Exception ex) {
                log.warn("[{}] {} 提交失败，回调被丢弃", name, label, ex);
            }
        }
    }

    // ==================== 抢占核心 ====================

    /**
     * 两阶段公平抢占核心：先通过 Lua 原子校验队头窗口并出队，再抢可过期信号量；
     * 若信号量被并发节点抢光，按原 score 重入队以保 FIFO 公平性。
     */
    private boolean tryAcquireIfReady(Ticket ticket) {
        if (!ticket.isPending()) {
            return false;
        }
        // 第一步：快速剪枝，若 Redis 中当前可用许可 <= 0，直接跳过 Lua 调用，减少无意义的写脚本开销
        int avail = availablePermits();
        if (avail <= 0) {
            return false;
        }
        // 第二步：执行 queue_claim_atomic.lua —— 清理队头僵尸并判断本请求是否处于存活前 avail 名，
        // 命中则原子 ZREM + DEL entry，并返回原始排队 score；未命中返回 -1
        long claimedScore = claimIfReady(ticket.requestId, avail);
        if (claimedScore < 0L) {
            return false;
        }
        // 第三步：向 Redisson 信号量申请带固定租约的 permit（waitTime=0 非阻塞尝试）
        String permitId = tryAcquirePermit();
        if (permitId == null) {
            // 队头但无 permit：按原 score 重入队，保留排队位次（公平性）
            // 与 cancel/timeout 的 race：claimIfReady 已 ZREM，cleanup 的 remove 在此刻是 no-op；
            // 必须 add 后回查 state，若已终态则自行回滚，避免僵尸条目永久占据队头窗口
            setEntryMarker(ticket.requestId, Math.max(1, ticket.deadline - System.currentTimeMillis()));
            RScoredSortedSet<String> queue = redissonClient.getScoredSortedSet(queueKey, StringCodec.INSTANCE);
            queue.add(claimedScore, ticket.requestId);
            publishQueueNotify();
            // 关键二次复查：若在本线程 ZADD 之前/同时另一线程已完成 cancel/timeout，
            // 对方的 cleanup 已跑完且当时没删到本条目，此处必须主动擦除刚塞回去的记录
            if (!ticket.isPending()) {
                queue.remove(ticket.requestId);
                deleteEntryMarker(ticket.requestId);
            }
            return false;
        }
        if (!ticket.isPending()) {
            // claim 与 acquire 之间被取消/超时：必须释放 permit 并通知，否则其他等待者要等下一次 poll
            releasePermitQuietly(permitId);
            publishQueueNotify();
            return false;
        }
        // 自己已成功出队并拿到许可，广播一次通知让队列后继成员（若仍有剩余 permit）尽快前移抢占
        publishQueueNotify();
        return ticket.grant(permitId);
    }

    /**
     * 为未在快速路径拿到 permit 的请求挂载「定时兜底轮询 + Pub/Sub 实时唤醒」双通道
     */
    private void scheduleQueuePoll(Ticket ticket) {
        // 下限 50ms 保护：避免误配极小轮询周期导致定时器高频打爆 Redis
        int interval = Math.max(50, pollIntervalMsSupplier.getAsInt());
        Runnable poller = () -> {
            if (!ticket.isPending()) {
                ticket.unregisterFromNotifier();
                ticket.cancelFutureQuietly();
                return;
            }
            if (System.currentTimeMillis() > ticket.deadline) {
                ticket.timeout();
                return;
            }
            tryAcquireIfReady(ticket);
        };
        // 周期调度作为 Pub/Sub 丢消息或 permit 自然过期的兜底防线
        ticket.future = scheduler.scheduleAtFixedRate(poller, interval, interval, TimeUnit.MILLISECONDS);
        // 注册到 PollNotifier：收到任意节点的 permit_changed 广播后低延迟触发同一 poller
        pollNotifier.register(ticket.requestId, poller);
    }

    // ==================== Redis 操作 ====================

    /**
     * 非阻塞向可过期信号量申请一个 permit（waitTime=0），并附加固定租约 leaseSeconds 作为防死锁兜底
     *
     * <p>注意：此接口采用固定 TTL 租约，没有 Watchdog 后台续期。一旦业务耗时超过 leaseSeconds，
     * permit 会被 Redis 自动回收，故调用侧需确保 leaseSeconds 大于单次业务最大耗时
     */
    private String tryAcquirePermit() {
        RPermitExpirableSemaphore sem = redissonClient.getPermitExpirableSemaphore(semaphoreKey);
        try {
            return sem.tryAcquire(0, leaseSecondsSupplier.getAsInt(), TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * 查询当前全局信号量剩余可用 permit 数量
     */
    private int availablePermits() {
        return redissonClient.getPermitExpirableSemaphore(semaphoreKey).availablePermits();
    }

    /**
     * 静默释放 permit：若业务超长运行导致 permit 早已到期被 Redis 自动回收，捕获异常降级为 debug 日志
     */
    private void releasePermitQuietly(String permitId) {
        try {
            redissonClient.getPermitExpirableSemaphore(semaphoreKey).release(permitId);
        } catch (Exception ex) {
            log.debug("[{}] 释放 permit 失败（可能已过期）：{}", name, ex.getMessage());
        }
    }

    /**
     * 写入 entry 存活标记，TTL = 等待预算 + 缓冲。JVM 崩溃后 Key 自然过期，
     * 后续 {@link #claimIfReady} 在 Lua 内会把对应 ZSet 条目当僵尸清理掉，避免永久占据队头窗口
     */
    private void setEntryMarker(String requestId, long remainingMillis) {
        long ttlMillis = Math.max(remainingMillis, 1L) + ENTRY_TTL_BUFFER_MILLIS;
        try {
            RBucket<String> bucket = redissonClient.getBucket(entryKeyPrefix + requestId, StringCodec.INSTANCE);
            bucket.set("1", Duration.ofMillis(ttlMillis));
        } catch (Exception ex) {
            log.debug("[{}] 写入 entry 标记失败 (requestId={})", name, requestId, ex);
        }
    }

    private void deleteEntryMarker(String requestId) {
        try {
            redissonClient.getBucket(entryKeyPrefix + requestId, StringCodec.INSTANCE).delete();
        } catch (Exception ex) {
            log.debug("[{}] 删除 entry 标记失败 (requestId={})", name, requestId, ex);
        }
    }

    /**
     * 执行 {@code lua/queue_claim_atomic.lua} 原子校验队头窗口并出队
     *
     * <p>必须显式使用 {@code StringCodec.INSTANCE}：否则 Redisson 默认编解码器会把 ARGV 序列化成带引号或二进制格式，
     * 导致 Lua 侧 {@code tonumber(ARGV[2])} 或 Key 拼接 {@code entryPrefix .. member} 失配。
     *
     * @return 成功返回 ticket 的原始 score（用于失败时按原位次重入队），未 claim 返回 -1
     */
    private long claimIfReady(String requestId, int availablePermits) {
        RScript script = redissonClient.getScript(StringCodec.INSTANCE);
        List<Object> result = script.eval(
                RScript.Mode.READ_WRITE,
                claimLua,
                RScript.ReturnType.LIST,
                List.of(queueKey),
                requestId,
                String.valueOf(availablePermits),
                entryKeyPrefix
        );
        if (result == null || result.isEmpty() || parseLong(result.get(0)) != 1L) {
            return -1L;
        }
        return result.size() >= 2 ? parseLong(result.get(1)) : nextQueueSeq();
    }

    /**
     * 生成跨节点全局严格递增的排队序号作为 ZSET score，避免多节点物理时钟漂移与同毫秒碰撞
     */
    private long nextQueueSeq() {
        RAtomicLong seq = redissonClient.getAtomicLong(queueSeqKey);
        return seq.incrementAndGet();
    }

    /**
     * 向全集群广播 permit 或队列变更事件，加速各节点等待者被唤醒（Pub/Sub 允许丢失，由定时轮询兜底）
     */
    private void publishQueueNotify() {
        redissonClient.getTopic(notifyTopicKey).publish("permit_changed");
    }

    // ==================== 辅助 ====================

    private static long parseLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static String loadLuaScript() {
        try {
            ClassPathResource resource = new ClassPathResource(LUA_PATH);
            return StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("加载 Lua 脚本失败：" + LUA_PATH, ex);
        }
    }

    private static void awaitShutdown(ScheduledExecutorService exec) {
        try {
            if (!exec.awaitTermination(3, TimeUnit.SECONDS)) {
                exec.shutdownNow();
            }
        } catch (InterruptedException ex) {
            exec.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ==================== 公开类型 ====================

    /**
     * 抢占请求参数
     *
     * @param maxWaitMillis      最大排队等待时长（毫秒，必须大于 0）
     * @param onAcquired         抢占成功后的业务执行体（会被包装在 try/finally 中自动释放 permit）
     * @param onTimeout          排队超时或业务线程池拒绝时的降级回调
     * @param onAcquiredExecutor 执行 onAcquired / onTimeout 的业务线程池（与内部调度线程池隔离）
     * @param cancelBinder       外部取消注册器（如把 SSE 的 onCompletion/onTimeout/onError 绑定到 ticket::cancel）
     */
    @Builder
    public record AcquireRequest(long maxWaitMillis,
                                 Runnable onAcquired,
                                 Runnable onTimeout,
                                 Executor onAcquiredExecutor,
                                 Consumer<Runnable> cancelBinder) {
        public AcquireRequest {
            Objects.requireNonNull(onAcquired);
            Objects.requireNonNull(onTimeout);
            Objects.requireNonNull(onAcquiredExecutor);
            if (maxWaitMillis <= 0) {
                throw new IllegalArgumentException("maxWaitMillis must be > 0");
            }
        }
    }

    // ==================== PollNotifier ====================

    /**
     * 跨实例 RTopic 通知到达后，批量唤醒本进程所有 poller
     *
     * <p>通过 {@code firing} CAS + {@code pendingNotifications} 计数做合并：连续到达的多次通知
     * 只触发一次扫描，避免风暴。复用外部 scheduler 执行扫描，无需独立线程
     *
     * <p>【面试高频并发模式：无锁事件合并 + 漏唤醒防线】
     * {@link #fire()} 采用「先累加 pending，再 CAS 抢占 firing；循环内先清零 pending 再扫一遍；
     * finally 释放 firing 后在 while 条件里再次回查 pending 并重新 CAS」的经典结构。
     * 这样既把高并发下连续涌来的 100 条广播合并成 1~2 轮扫描，又彻底杜绝“工作线程刚扫完准备置 firing=false、
     * 另一线程刚好发布新通知却因看见 firing=true 而直接返回”的漏唤醒竞态。
     */
    private static final class PollNotifier {

        private final IntSupplier permitSupplier;
        private final Executor executor;
        /**
         * 当前进程内处于排队等待中的 poller 注册表（key = requestId）
         */
        private final ConcurrentHashMap<String, Runnable> pollers = new ConcurrentHashMap<>();
        /**
         * 扫描执行互斥标志：同一时刻最多允许一个扫描循环在运行，防止通知风暴把调度线程池打满
         */
        private final AtomicBoolean firing = new AtomicBoolean(false);
        /**
         * 尚未被消费的累积通知计数，用于通知合并与漏唤醒二次回查
         */
        private final AtomicInteger pendingNotifications = new AtomicInteger(0);

        PollNotifier(IntSupplier permitSupplier, Executor executor) {
            this.permitSupplier = permitSupplier;
            this.executor = executor;
        }

        void register(String requestId, Runnable poller) {
            pollers.put(requestId, poller);
        }

        void unregister(String requestId) {
            pollers.remove(requestId);
        }

        void fire() {
            // 顺序铁律：必须先 increment，再尝试 CAS(false -> true)
            // 这样若当前已有线程正在扫描并即将退出，它释放 firing 后必然能看到 > 0 的计数并再跑一轮
            pendingNotifications.incrementAndGet();
            if (!firing.compareAndSet(false, true)) {
                return;
            }
            executor.execute(() -> {
                do {
                    // 进入本轮扫描前先清零：本轮扫描期间新到的通知会把计数再次拉高，驱动 while 条件复扫
                    pendingNotifications.set(0);
                    try {
                        if (permitSupplier.getAsInt() <= 0) {
                            // permit 已耗尽，本轮不必扫描所有 poller。下一次真正的 release 会发新通知重新驱动
                            break;
                        }
                        for (Runnable poller : pollers.values()) {
                            try {
                                poller.run();
                            } catch (Exception ex) {
                                log.debug("poller 执行异常", ex);
                            }
                        }
                    } finally {
                        // 无论正常结束、break 还是异常，必须释放 firing，否则后续通知将永久卡死
                        firing.set(false);
                    }
                    // 关键防漏唤醒回查：若刚才释放 firing 前后又有新通知到达，重新 CAS 抢占执行权继续扫
                } while (pendingNotifications.get() > 0 && firing.compareAndSet(false, true));
            });
        }

        void clear() {
            pollers.clear();
        }
    }
}
