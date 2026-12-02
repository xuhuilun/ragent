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

package com.nageoffer.ai.ragent.framework.web;

import cn.hutool.core.util.StrUtil;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【14天精读 · Day 10】流式任务跨节点取消管理器（本地注册表 + Redis 属主/取消标记 + Pub/Sub 跨节点广播）
 *
 * <h3>1. 本文件职责</h3>
 * 机制层与引擎无关：系统侧取消直接处理本地注册表，用户主动停止通过 Redis 标记与广播跨节点投递，
 * 各引擎的个性化收尾动作（补发事件、中断上游流等）以回调形式注入。
 * 核心解决多节点集群下「SSE 长连接驻留在节点 A，用户点击“停止生成”的请求经负载均衡落到节点 B」的跨节点中断、
 * 提前取消兜底与越权停止防护问题。
 *
 * <h3>2. 上下游调用链</h3>
 * <ul>
 *   <li>RAG 引擎接入：{@code StreamChatEventHandler#initialize} 推送 {@code META(taskId)} 后调用 {@link #register}
 *       注册取消收尾回调；{@code StreamChatPipeline#handleSystemOnly} / {@code #streamRagResponse}
 *       启动模型流后调用 {@link #bindHandle} 绑定底层断流句柄；{@code StreamChatEventHandler#onComplete} / {@code #onError}
 *       收尾时调用 {@link #unregister}；用户点停止走 {@code RAGChatController#stopTask} -&gt; {@code RAGChatServiceImpl#stopTask}
 *       -&gt; {@link #cancelByUser(String)}。</li>
 *   <li>Agent 引擎接入：{@code AgentChatServiceImpl#launchStream} 先 {@link #register} 绑定 {@code bridge::finishCancelledStream}，
 *       再在 {@code AgentRunHandle#start} 互斥区内 {@link #bindHandle} 绑定 {@code runHandle::interruptUpstream}；
 *       SSE 断连/超时由 {@code AgentChatServiceImpl#bindEmitterLifecycle} 异步调用 {@link #cancel(String)}；
 *       终态由 {@code AgentRunHandle#settle} 统一 {@link #unregister}；用户停止走 {@code AgentChatController#stopTask}
 *       -&gt; {@code AgentChatServiceImpl#stopTask} -&gt; {@link #cancelByUser(String)}。</li>
 *   <li>配置约束联动：{@code AgentProperties#isSseTimeoutWithinTaskRetention} 通过 {@link #taskRetention()}（30 分钟）
 *       校验 {@code agent.sse-timeout-ms} 必须严格小于本地缓存与 Redis 标记保留时长，防止流未超时而任务条目先过期蒸发。</li>
 *   <li>下游依赖：本地 Guava {@code Cache<String, StreamTaskInfo>} 与 Redisson {@code RBucket} / {@code RTopic}。</li>
 * </ul>
 *
 * <h3>3. 高并发痛点与设计取舍（面试核心）</h3>
 * <ul>
 *   <li><b>本地注册表 + Redis owner/cancel 标记 + Pub/Sub 跨节点取消的协同模型</b>：
 *       <ul>
 *         <li>本地 {@code tasks} 缓存保存无法跨进程序列化的 {@code cancelAction}（断上游流）与 {@code finalizer}（落库+补发 SSE）。</li>
 *         <li>Redis {@code ragent:stream:owner:{taskId}} 记录任务属主，让未承载该流的节点也能在入口处完成越权拦截。</li>
 *         <li>Redis {@code ragent:stream:cancel:{taskId}} 与 {@code RTopic(ragent:stream:cancel)} 配合：
 *             用户停止时「先写 cancel 标记（值=发起方），再广播 {@code taskId|requester}」；系统侧回收（SSE 超时/断连）
 *             天然在本机 JVM 内发生，直调 {@link #cancelLocal} 零 Redis 往返。</li>
 *       </ul>
 *   </li>
 *   <li><b>提前取消（stop 早于 register 到达）如何被检测与兜底？</b>
 *       前端拿到 {@code META} 事件后极快点击停止，或跨节点广播抢在宿主节点 {@link #register} 完成前抵达时，
 *       宿主本地 {@code tasks} 还没有该任务，实时 Pub/Sub 广播会被直接忽略。但由于 {@link #publishCancel}
 *       先向 Redis 写入了带 30 分钟 TTL 的 {@code cancelKey = requester}，宿主节点在 {@link #register} 末尾
 *       调用 {@link #isTaskCancelledInRedis} 立即回查 Redis，核对发起方合法后立刻执行 {@link #runFinalizerOnce} 收尾；
 *       配合 {@code AgentChatServiceImpl} 的 {@code if (runHandle.isSettled()) return;} 直接拦截后续模型启动。</li>
 *   <li><b>雪花 {@code taskId} 可预测下的双重越权防线</b>：
 *       发布端（{@link #cancelByUser}）先比对 Redis {@code ownerKey}，不匹配则直接报错且不暴露任务是否存在；
 *       执行端（{@link #cancelLocal} 与 {@link #isTaskCancelledInRedis}）针对“攻击者抢在 {@code ownerKey} 落地前喷射取消”的竞态，
 *       借助广播载荷与 {@code cancelKey} 中携带的 {@code requester} 与本地 {@code taskInfo.ownerUserId} 二次复核，
 *       拒绝时绝不置位 {@code cancelled}（防短路后续复核）。</li>
 *   <li><b>多路并发竞态防护</b>：
 *       {@code cancelled.compareAndSet(false, true)} 防止重复打断；{@code finalizerClaimed.compareAndSet(false, true)}
 *       解决 {@code register} 阻塞读 Redis 时与并发广播同时触发导致收尾跑两次的问题；
 *       {@link #bindHandle} 用 {@code getIfPresent} 避免流同步结束注销后凭空复活幽灵任务，并在发现已取消时立即补调 {@code cancelAction}。</li>
 * </ul>
 *
 * <h3>4. 局限边界（面试必问）</h3>
 * <ul>
 *   <li><b>Redis Pub/Sub 非持久化队列的本质局限</b>：
 *       Redis Pub/Sub 是即发即忘（Fire-and-Forget）的内存广播，没有消息持久化、消费者组 ACK 与断线重投。
 *       如果宿主节点在网络闪断、Redisson 重连间隙或订阅未就绪时错过广播：对于「尚未 {@code register}」的任务有
 *       {@code cancelKey} 回查兜底；但对于「已完成 {@code register} 且正在吐字」的运行中任务，本类没有后台轮询回查
 *       {@code cancelKey}，会漏掉该次停止指令，只能依赖用户再次点击停止重发广播，或等待 SSE/上游流自然超时回收。</li>
 *   <li><b>异步最终生效而非强一致取消</b>：{@link #cancelByUser} 广播发出即返回，不等待宿主节点确认已断流和落库。</li>
 *   <li><b>本地缓存容量与 TTL 边界</b>：{@code tasks} 上限 10,000 条、写入 30 分钟过期；单机超载触发淘汰或长流超 30 分钟会丢失取消能力。</li>
 *   <li><b>全集群广播放大效应</b>：所有节点共用单一频道 {@code ragent:stream:cancel}，每次取消全集群可见（非宿主 O(1) 丢弃）；
 *       超大规模集群可演进为记录 {@code taskId -> nodeId} 的定向频道投递。</li>
 *   <li><b>抢跑覆盖边界</b>：在 {@code register} 写 {@code ownerKey} 前的极短空窗期，单值 {@code cancelKey} 可能被非法喷射覆盖，
 *       合法用户的提前取消标记会被冲掉（需用户重发一次停止）。</li>
 * </ul>
 */
@Slf4j
@Component
public class StreamTaskManager {

    /**
     * 跨节点取消广播频道（Redis Pub/Sub，非持久化）
     */
    private static final String CANCEL_TOPIC = "ragent:stream:cancel";
    /**
     * Redis 预埋取消标记 Key 前缀，Value 为发起方（用户 ID 或 "__system__"），用于兜住 stop 早于 register 的竞态
     */
    private static final String CANCEL_KEY_PREFIX = "ragent:stream:cancel:";
    /**
     * Redis 任务属主 Key 前缀，Value 为创建任务的 ownerUserId，支撑跨节点入口越权校验
     */
    private static final String OWNER_KEY_PREFIX = "ragent:stream:owner:";
    /**
     * 本地缓存与 Redis 标记统一保留时长（30 分钟），需严格大于单条 SSE 的最大超时时长
     */
    private static final Duration CANCEL_TTL = Duration.ofMinutes(30);

    /**
     * 系统侧回收的发起方占位，与任何用户 ID 都不会撞（用户 ID 是雪花数字串）
     */
    private static final String SYSTEM_REQUESTER = "__system__";

    /**
     * 广播载荷 taskId|requester 的分隔符：taskId 与用户 ID 都是雪花数字串，不含竖线
     */
    private static final String PAYLOAD_SEPARATOR = "|";

    /**
     * 本节点活跃流式任务注册表（Guava Cache 提供 TTL 兜底过期 + 容量上限防 OOM）
     * 注意：仅保存当前 JVM 承载的 SSE 任务，流结束后通过 unregister 主动剔除
     */
    private final Cache<String, StreamTaskInfo> tasks = CacheBuilder.newBuilder()
            .expireAfterWrite(CANCEL_TTL)
            .maximumSize(10000)  // 限制最大数量，基本上不可能超出这个数量。如果觉得不稳妥，可以把值调大并在配置文件声明
            .build();

    private final RedissonClient redissonClient;
    /**
     * Redisson Pub/Sub 监听器 ID，停机时用于反注册释放订阅资源
     */
    private int listenerId = -1;

    /**
     * 暴露任务保留时长供配置校验使用（如 {@code AgentProperties#isSseTimeoutWithinTaskRetention}）
     */
    public static Duration taskRetention() {
        return CANCEL_TTL;
    }

    public StreamTaskManager(RedissonClient redissonClient) {
        this.redissonClient = redissonClient;
    }

    /**
     * 容器启动后订阅全局取消频道，接收全集群（含本机）的用户取消广播
     */
    @PostConstruct
    public void subscribe() {
        RTopic topic = redissonClient.getTopic(CANCEL_TOPIC);
        listenerId = topic.addListener(String.class, (channel, payload) -> {
            if (StrUtil.isBlank(payload)) {
                return;
            }
            int separator = payload.indexOf(PAYLOAD_SEPARATOR);
            // 滚动升级期老节点仍广播裸 taskId，它在发布前已做过同样的属主校验，按系统侧收
            String taskId = separator < 0 ? payload : payload.substring(0, separator);
            String requester = separator < 0 ? SYSTEM_REQUESTER : payload.substring(separator + 1);
            cancelLocal(taskId, requester);
        });
    }

    @PreDestroy
    public void unsubscribe() {
        if (listenerId == -1) {
            return;
        }
        redissonClient.getTopic(CANCEL_TOPIC).removeListener(listenerId);
    }

    /**
     * 注册取消收尾回调并记下属主，回调负责补发终止事件并结束响应流
     * 若任务已被属主或系统标记取消，回调立即执行
     *
     * <p>【关键时序与早到取消检测】
     * 1. 先落地本地 {@code ownerUserId}，再落地 {@code finalizer}（两者均为 volatile，防无主杀流）；
     * 2. 再把属主写入 Redis {@code ownerKey}，让其他节点能拦住越权请求；
     * 3. 最后回查 Redis {@code cancelKey}：如果用户或系统的取消指令比本次 register 更早到达（广播当时本机查不到任务），
     *    这里会捕获预埋标记并当场触发 {@link #runFinalizerOnce}，实现“提前取消”零遗漏。
     */
    public void register(String taskId, String ownerUserId, Runnable onCancelFinalizer) {
        StreamTaskInfo taskInfo = getOrCreate(taskId);
        // 属主必须先于收尾回调落地：反过来的话，两条赋值之间到达的广播能拿本地回调杀掉一条无主的流
        taskInfo.ownerUserId = ownerUserId;
        taskInfo.finalizer = onCancelFinalizer;
        // 属主进 Redis 而非只留本地：停止请求可能落在没跑这条流的节点上
        if (StrUtil.isNotBlank(ownerUserId)) {
            RBucket<String> owner = redissonClient.getBucket(ownerKey(taskId));
            owner.set(ownerUserId, CANCEL_TTL);
        }
        // 回查 Redis 预埋取消标记：兜住“stop 早于 register 到达”或“Pub/Sub 广播先到被忽略”的竞态窗口
        if (isTaskCancelledInRedis(taskId, taskInfo)) {
            runFinalizerOnce(taskId, taskInfo);
        }
    }

    /**
     * 绑定上游流的中断动作，取消时先于收尾回调执行
     * 任务已结算注销时不再创建记录，否则会留下一条无人触发的幽灵任务
     */
    public void bindHandle(String taskId, Runnable cancelAction) {
        // 严禁使用 getOrCreate：若同步流已结束并 unregister，这里必须返回 null 直接退出，避免复活幽灵条目
        StreamTaskInfo taskInfo = tasks.getIfPresent(taskId);
        if (taskInfo == null) {
            return;
        }
        taskInfo.cancelAction = cancelAction;
        // 竞态兜底（先取消、后 bindHandle）：若在绑定上游句柄之前任务已经被取消（cancelled == true），
        // 取消线程当时还没看到 cancelAction，此处必须立即补调一次打断上游，防止孤儿流空跑
        if (taskInfo.cancelled.get() && cancelAction != null) {
            cancelAction.run();
        }
    }

    /**
     * 本地 O(1) 查询任务是否已进入取消状态（热路径在每个 token 回调都会调用，故不查 Redis）
     */
    public boolean isCancelled(String taskId) {
        StreamTaskInfo info = tasks.getIfPresent(taskId);
        return info != null && info.cancelled.get();
    }

    /**
     * 系统侧回收（SSE 超时、客户端断连），容器回调线程上没有登录用户可比对
     */
    public void cancel(String taskId) {
        // SSE 生命周期回调与任务在同一个 JVM，无需依赖 Redis/MQ 往返
        cancelLocal(taskId, SYSTEM_REQUESTER);
    }

    /**
     * 用户主动停止：taskId 是雪花 ID，时间有序可预测，不是访问凭证，必须比对属主
     */
    public void cancelByUser(String taskId) {
        String requester = UserContext.requireUser().getUserId();
        RBucket<String> owner = redissonClient.getBucket(ownerKey(taskId));
        String ownerUserId = owner.get();
        if (StrUtil.isNotBlank(ownerUserId) && !ownerUserId.equals(requester)) {
            log.warn("拒绝越权停止流式任务，taskId：{}，属主：{}，发起方：{}", taskId, ownerUserId, requester);
            // 不区分「不存在」与「非属主」，免得停止接口变成他人任务的探测器
            throw new ClientException("任务不存在或已结束");
        }
        // 属主查不到多半是任务已结束，也可能是注册还没落地，故标记带上发起方交给注册那一刻复核
        publishCancel(taskId, requester);
    }

    /**
     * 跨节点取消发布两步曲：必须「先写 Redis 取消标记，再发 Pub/Sub 广播」
     *
     * <p>顺序不可颠倒：若先广播再写标记，极端时序下宿主节点尚未 register 错过广播，
     * 紧接着宿主执行 register 回查 Redis 时标记又还没写完，就会导致这次取消彻底丢失。
     */
    private void publishCancel(String taskId, String requester) {
        // 先设置 Redis 标记，再发布消息
        RBucket<String> bucket = redissonClient.getBucket(cancelKey(taskId));
        bucket.set(requester, CANCEL_TTL);

        // 发布消息通知所有节点（包括本地）
        // 本地节点也通过监听器统一处理，避免重复调用 cancelLocal
        // 载荷带上发起方：执行端要靠它复核，只有发布端校验挡不住属主落地前的抢跑
        redissonClient.getTopic(CANCEL_TOPIC).publish(taskId + PAYLOAD_SEPARATOR + requester);
    }

    /**
     * 检查任务是否在 Redis 中被标记为已取消，是则同步状态到本地缓存
     * 标记可能先于注册到达，那一刻还没有属主可比对，只能推到这里复核
     */
    private boolean isTaskCancelledInRedis(String taskId, StreamTaskInfo taskInfo) {
        if (taskInfo.cancelled.get()) {
            return true;
        }

        RBucket<String> bucket = redissonClient.getBucket(cancelKey(taskId));
        String requester = bucket.get();
        if (requester == null) {
            return false;
        }
        // 二次属主复核：拦截“攻击者预测雪花 taskId 提前埋下取消标记”的场景
        if (isRequesterDenied(taskInfo, requester)) {
            log.warn("忽略非属主埋下的取消标记，taskId：{}，属主：{}，发起方：{}", taskId, taskInfo.ownerUserId, requester);
            return false;
        }
        taskInfo.cancelled.set(true);
        return true;
    }

    /**
     * 判断是否拒绝发起方：系统侧回收不拒绝；用户侧非属主或属主还没落地（注册未发生）时拒绝
     * 这正是预埋标记要在 register 那一刻复核的窗口，本地放过去反而绕开了复核
     */
    private boolean isRequesterDenied(StreamTaskInfo taskInfo, String requester) {
        if (SYSTEM_REQUESTER.equals(requester)) {
            return false;
        }
        return StrUtil.isBlank(taskInfo.ownerUserId) || !taskInfo.ownerUserId.equals(requester);
    }

    /**
     * 本地执行取消动作：二次属主校验 → CAS 防重 → 先打断上游流、再执行引擎收尾回调（异常双隔离）
     */
    private void cancelLocal(String taskId, String requester) {
        // 非宿主节点（或任务早已完成注销）在此直接 O(1) 过滤返回
        StreamTaskInfo taskInfo = tasks.getIfPresent(taskId);
        if (taskInfo == null) {
            return;
        }

        // 执行端复核发起方：taskId 时间有序可预测，越权取消喷得中就成
        // 不匹配时连 cancelled 都不置——置了会让 register 的复核短路，等于把标记复核那道门绕开
        if (isRequesterDenied(taskInfo, requester)) {
            log.warn("拒绝越权取消流式任务，taskId：{}，属主：{}，发起方：{}", taskId, taskInfo.ownerUserId, requester);
            return;
        }

        // 使用 CAS 确保只执行一次
        if (!taskInfo.cancelled.compareAndSet(false, true)) {
            return;
        }

        // 避免cancelAction执行抛出的异常被finally逻辑中抛出的异常覆盖掉
        // 将finalizer收尾操作抛出的异常挂到 suppressed 上 (目前异常不会被处理）
        // 顺序铁律：先 cancelAction（掐断模型/ReAct 上游流），再 finalizer（落库、补发 SSE cancel/done、关连接、释锁）
        Throwable failure = null;
        try {
            if (taskInfo.cancelAction != null) {
                taskInfo.cancelAction.run();
            }
        } catch (Throwable t) {
            failure = t;
        }
        try {
            if (taskInfo.finalizer != null) {
                runFinalizerOnce(taskId, taskInfo);
            }
        } catch (Throwable t) {
            if (failure == null) {
                failure = t;
            } else if (failure != t) {
                failure.addSuppressed(t);
            }
        }
        if (failure != null) {
            log.error("取消流式任务失败，taskId：{}，发起方：{}", taskId, requester, failure);
        }
    }

    /**
     * 注销已终结的流式任务：立即清除本地注册表，并异步删除 Redis 取消标记与属主 Key 回收内存
     */
    public void unregister(String taskId) {
        // 清理本地缓存
        tasks.invalidate(taskId);

        // 清理Redis（异步删除减少收尾热路径延迟；即便失败也有 30 分钟 TTL 兜底过期）
        redissonClient.getBucket(cancelKey(taskId)).deleteAsync();
        redissonClient.getBucket(ownerKey(taskId)).deleteAsync();
    }

    /**
     * 收尾回调最多尝试一次
     * register 侧 和 cancel 侧 因时序问题会重复执行收尾操作 -> 两次重复的 SSE 事件推送与落库
     *
     * <p>典型并发复现：线程 A 在 {@link #register} 中刚写完 {@code finalizer} 并阻塞于 Redis {@code cancelBucket.get()}；
     * 线程 B 此时收到合法取消广播，抢先进入 {@link #cancelLocal} 执行完收尾；随后线程 A 读回取消标记又试图调收尾。
     * 靠 {@code finalizerClaimed} 单次 CAS 保证收尾回调全局最多执行一次。
     */
    private void runFinalizerOnce(String taskId, StreamTaskInfo taskInfo) {
        if (!taskInfo.finalizerClaimed.compareAndSet(false, true)) {
            log.info("流式任务收尾已执行过，忽略重复触发，taskId：{}", taskId);
            return;
        }
        taskInfo.finalizer.run();
    }

    private String cancelKey(String taskId) {
        return CANCEL_KEY_PREFIX + taskId;
    }

    private String ownerKey(String taskId) {
        return OWNER_KEY_PREFIX + taskId;
    }

    @SneakyThrows
    private StreamTaskInfo getOrCreate(String taskId) {
        return tasks.get(taskId, StreamTaskInfo::new);
    }

    /**
     * 单条流式任务的本地状态载体
     *
     * <p>并发可见性与原子性分工：
     * - {@code cancelled} / {@code finalizerClaimed}：用 {@code AtomicBoolean} 做 CAS 竞态裁决；
     * - {@code ownerUserId} / {@code cancelAction} / {@code finalizer}：用 {@code volatile} 保证写后立即可见，
     *   且 {@code register} 写入 {@code ownerUserId} 先于 {@code finalizer}，利用 volatile 写内存屏障防止重排。
     */
    private static final class StreamTaskInfo {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean finalizerClaimed = new AtomicBoolean(false);
        private volatile String ownerUserId;
        private volatile Runnable cancelAction;
        private volatile Runnable finalizer;
    }
}
