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

package com.nageoffer.ai.ragent.agent.service.handler;

import cn.hutool.core.util.IdUtil;
import com.nageoffer.ai.ragent.agent.config.AgentProperties;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletionException;

/**
 * 【14天精读 · Day 9】Agent 运行并发闸门（会话级互斥锁 + 单用户并发槽位两级分布式控制）
 *
 * <h3>1. 本文件职责</h3>
 * 控制 Agent 运行并发：同一会话互斥，并限制单用户并发会话数（默认 {@code agent.max-concurrent-runs-per-user = 5}）。
 * 同时为会话删除等管理操作提供「仅占会话互斥锁、不占运行配额」的轻量入口 {@link #acquireConversation(String, String)}。
 *
 * <h3>2. 上下游调用链</h3>
 * <ul>
 *   <li>完整两级闸门上游：{@code AgentChatController#streamChat} / {@code #confirmPendingTool}
 *       -&gt; {@code AgentChatServiceImpl#streamChat} / {@code #confirmPendingTool}
 *       -&gt; {@link #acquire(String, String, String)}。
 *       若启动前校验失败，由 {@code AgentChatServiceImpl#cleanupFailedStart} 立即调用返回的释放钩子；
 *       若启动成功，该释放钩子通过 {@code AgentRunHandle#onRelease} 注册在「补存盘 + 清状态缓存」之后执行，
 *       确保旧轮次彻底清理干净后才放行下一轮请求。</li>
 *   <li>单级会话锁上游：{@code AgentConversationServiceImpl#delete} / {@code #deleteBatch}
 *       -&gt; {@link #acquireConversation(String, String)}，并通过 Spring {@code TransactionSynchronization#afterCompletion}
 *       持锁到数据库事务提交或回滚后才释放，防止删除会话与新运行并发写库冲突。</li>
 *   <li>下游依赖：{@code RedissonClient}（分布式 {@code RLock} 与 Watchdog 自动续期）和 {@code AgentProperties}。</li>
 * </ul>
 *
 * <h3>3. 高并发痛点与设计取舍（面试核心）</h3>
 * <ul>
 *   <li><b>两级加锁 + 失败精准回滚 + LIFO 逆序释放</b>：
 *       先抢第一级会话互斥锁（{@code ragent:agent:run-lock:{userId}:{conversationId}}），失败直接快速拒绝、不碰用户槽位；
 *       再顺序探测第二级单用户并发槽位（{@code ragent:agent:run-permit:{userId}:0 .. limit-1}）。
 *       若槽位已满或访问 Redis 抛出任何 {@code RuntimeException | Error}，{@code catch} 块立即回滚释放第一级会话锁，
 *       杜绝“拿了会话锁、没拿槽位锁却把会话永久锁死”的半成品泄漏。释放时先还 {@code permit} 再还 {@code conversation}，
 *       且两步各自兜底异常，确保 {@code permit} 解锁失败也不阻断 {@code conversation} 解锁。</li>
 *   <li><b>为何用多把 {@code RLock} 槽位（{@code 0..limit-1}）替代 {@code RSemaphore} / {@code RPermitExpirableSemaphore}？</b>
 *       ReAct Agent 多轮推理加工具调用的耗时高度不可预测（最长可达 {@code sseTimeoutMs = 900s}），
 *       而 {@code RLock#tryLockAsync(owner)} 不传 {@code leaseTime} 时会自动激活 Redisson Watchdog 看门狗续期
 *       （默认 30s TTL、每 10s 自动续期），兼顾「长任务不提前丢锁」与「JVM 宕机 30s 自动回收防死锁」；
 *       同时单用户并发上限极小（默认 5），最多 5 次非阻塞探测延迟极低，无需复杂的分布式公平信号量。</li>
 *   <li><b>为何用 {@code owner = Long.parseLong(taskId)}（逻辑属主）替代物理线程 ID？</b>
 *       <ol>
 *         <li><b>支持跨线程合法解锁</b>：流式对话在 HTTP 线程加锁，却可能在 Reactor 异步线程、Redis Pub/Sub 监听线程
 *             或 {@code Schedulers.boundedElastic()}（SSE 断连回调）线程解锁。Redisson 默认用当前线程 ID 当属主，
 *             跨线程解锁必抛 {@code IllegalMonitorStateException}；绑定全局唯一雪花 {@code taskId} 后，任意线程凭同一 owner 均可合法释放。</li>
 *         <li><b>防止旧流误释放新任务锁</b>：若旧任务因网络分区或异常导致锁过期被回收，新任务带着全新的雪花 {@code newTaskId}
 *             拿到同一会话锁或同一槽位；随后旧任务迟到的收尾回调执行 {@code unlockAsync(oldOwner)} 时，Redisson Lua 校验
 *             Hash field（{@code UUID:owner}）不匹配，直接拒绝删锁并抛出 {@code IllegalMonitorStateException}（本类静默忽略），
 *             彻底杜绝旧流把新任务的锁误删。</li>
 *         <li><b>屏蔽同线程误重入</b>：Servlet/工作线程池会复用线程，使用每次请求独立的雪花 {@code owner} 可避免同一物理线程
 *             处理同用户的第二次并发请求时触发 Redisson 可重入锁误放行。</li>
 *       </ol>
 *   </li>
 *   <li><b>为何释放时用 {@code .toCompletableFuture().join()} 同步等待结果？</b>
 *       确保释放钩子返回时锁已在 Redis 侧真正删除完毕，避免调用方刚推送完 SSE 终止事件、前端紧接着发下一轮请求时撞上尚未落地的异步解锁。</li>
 * </ul>
 *
 * <h3>4. 局限边界</h3>
 * <ul>
 *   <li><b>{@code taskId} 格式强约束</b>：{@link #acquire} 使用 {@code Long.parseLong(taskId)}，要求调用方必须传入纯数字雪花 ID。</li>
 *   <li><b>快速失败无排队 + 小上限适用性</b>：全部采用非阻塞 {@code tryLockAsync}，满额即拒；顺序扫描 {@code 0..limit-1}
 *       适合单用户小配额（如 5），若把 {@code limit} 配得很大（如上百），满载时探测 RTT 会线性增长。</li>
 *   <li><b>Watchdog 永续风险与集群主从切换边界</b>：若上层代码出现泄漏既不收尾也不调用释放钩子，只要 JVM 不退出看门狗就会持续续期，
 *       因此必须配合 {@code AgentChatServiceImpl#cleanupFailedStart} 与 {@code AgentRunHandle#settle} 的 {@code finally} 严密兜底；
 *       另外底层是普通 Redisson 单主锁，在 Redis 异步主从切换极端场景下仍存在经典锁丢失边界。</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentRunGate {

    /**
     * 第一级锁前缀：会话级互斥锁，完整 Key 为 {@code ragent:agent:run-lock:{userId}:{conversationId}}
     */
    private static final String CONVERSATION_KEY_PREFIX = "ragent:agent:run-lock:";
    /**
     * 第二级锁前缀：单用户并发配额槽位锁，完整 Key 为 {@code ragent:agent:run-permit:{userId}:{slot}}（slot ∈ [0, limit-1]）
     */
    private static final String PERMIT_KEY_PREFIX = "ragent:agent:run-permit:";

    private final RedissonClient redissonClient;
    private final AgentProperties agentProperties;

    /**
     * 申请完整的两级运行闸门（会话互斥锁 + 单用户并发槽位锁），返回幂等、跨线程安全的组合释放钩子
     */
    public Runnable acquire(String userId, String taskId, String conversationId) {
        // 用本次运行的雪花 taskId 作为 Redisson 逻辑锁属主（而非物理线程 ID）：
        // 1) 支持 HTTP 线程加锁、Reactor/PubSub/boundedElastic 线程跨线程合法释放；
        // 2) 若旧任务锁已过期被新任务重获，旧流迟到释放时因 oldOwner != newOwner 被 Redis Lua 拒掉，绝不误删新锁
        long owner = Long.parseLong(taskId);
        // 第一级：先抢当前会话互斥锁；若本会话正在跑，立即抛 ClientException，不消耗额外 Redis 请求去探测用户槽位
        RLock conversation = lockConversation(userId, conversationId, owner);
        try {
            // 第二级：顺序探测该用户的 [0 .. limit-1] 并发槽位，抢到任意一个空闲槽位即放行
            int limit = agentProperties.getMaxConcurrentRunsPerUser();
            for (int slot = 0; slot < limit; slot++) {
                RLock permit = redissonClient.getLock(PERMIT_KEY_PREFIX + userId + ":" + slot);
                if (tryAcquire(permit, owner)) {
                    // 返回组合释放钩子：按 LIFO 逆序先释放并发槽位，再释放会话互斥锁；
                    // 每次 unlock 内部独立兜底异常，保证即便释放 permit 失败也一定会继续尝试释放 conversation
                    return () -> {
                        unlock(permit, owner);
                        unlock(conversation, owner);
                    };
                }
            }
            // 所有槽位均被占用：抛出业务限流异常，进入下方 catch 回滚已拿到的第一级会话锁
            throw new ClientException("并发会话已达上限，请稍后重试");
        } catch (RuntimeException | Error e) {
            // 关键失败回滚：无论是槽位满抛 ClientException，还是 Redis 网络故障/OOM，
            // 必须立即归还第一级会话锁，避免会话在没有运行任务的情况下被 Watchdog 持续锁死
            unlock(conversation, owner);
            throw e;
        }
    }

    /**
     * 仅申请第一级会话互斥锁（不占用单用户运行并发槽位）
     *
     * <p>用于 {@code AgentConversationServiceImpl#delete} / {@code deleteBatch}：
     * 阻止删除会话期间有新对话并发写库，同时保证即使该用户的其他会话已占满全部运行槽位，依然可以删除空闲会话。
     */
    public Runnable acquireConversation(String userId, String conversationId) {
        // 删除操作没有外部 taskId，自生成唯一雪花 ID 作为本次锁的逻辑属主
        long owner = IdUtil.getSnowflakeNextId();
        RLock conversation = lockConversation(userId, conversationId, owner);
        return () -> unlock(conversation, owner);
    }

    /**
     * 非阻塞获取指定用户指定会话的互斥锁，已被占用时立即快速失败
     */
    private RLock lockConversation(String userId, String conversationId, long owner) {
        RLock conversation = redissonClient.getLock(CONVERSATION_KEY_PREFIX + userId + ":" + conversationId);
        if (!tryAcquire(conversation, owner)) {
            throw new ClientException("当前会话正在处理中，请稍后重试");
        }
        return conversation;
    }

    /**
     * 以指定逻辑属主 {@code owner} 发起非阻塞加锁，并同步等待 Redis 结果返回
     *
     * <p>调用单参 {@code tryLockAsync(owner)}（不指定 leaseTime）会启用 Redisson Watchdog 自动续期，
     * 适配长耗时 ReAct 推理，同时避免使用当前物理线程 ID 绑定锁导致无法跨线程释放。
     */
    private boolean tryAcquire(RLock lock, long owner) {
        return lock.tryLockAsync(owner).toCompletableFuture().join();
    }

    /**
     * 以指定逻辑属主 {@code owner} 同步释放锁，并实现幂等容错
     *
     * <p>异常处理边界：
     * <ul>
     *   <li>{@code IllegalMonitorStateException}：常见于重复调用释放钩子、锁已因网络超时自然过期、或已被新任务接管；
     *       属于幂等/防误删预期保护，静默忽略不刷错误日志。</li>
     *   <li>其他 {@code RuntimeException}（如 Redis 宕机/超时）：只记录 {@code log.error} 不向外抛，
     *       确保组合释放钩子中前一把锁释放失败时，后续锁与释放钩子仍能继续执行。</li>
     * </ul>
     */
    private void unlock(RLock lock, long owner) {
        try {
            lock.unlockAsync(owner).toCompletableFuture().join();
        } catch (RuntimeException e) {
            // join() 会把异步阶段抛出的异常包装在 CompletionException 中，需先解包再识别真实原因
            Throwable cause = e instanceof CompletionException ? e.getCause() : e;
            if (!(cause instanceof IllegalMonitorStateException)) {
                log.error("Agent锁释放失败，key: {}, owner: {}", lock.getName(), owner, e);
            }
        }
    }
}
