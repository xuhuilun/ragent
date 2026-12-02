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

import com.nageoffer.ai.ragent.agent.tool.AgentToolExecutionFacts;
import com.nageoffer.ai.ragent.agent.trace.AgentRunTracer;
import com.nageoffer.ai.ragent.framework.web.SseEmitterSender;
import com.nageoffer.ai.ragent.framework.web.StreamTaskManager;
import io.agentscope.core.agent.RuntimeContext;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 【14天精读 · Day 10】Agent 单次运行生命周期句柄（单锁串行化启动与收尾 + 三态竞争幂等终结 + 优雅打断兜底）
 *
 * <h3>1. 本文件职责</h3>
 * 封装一次 Agent 运行（对应唯一 {@code taskId}）在当前 JVM 内的全生命周期状态机：
 * <ul>
 *   <li>把「启动订阅 + 绑定上游句柄」与「终态收尾 + 资源释放」纳入同一把可重入监视器锁 {@code lifecycleLock} 串行化；</li>
 *   <li>裁决 {@link #complete(Runnable)} / {@link #cancel(Runnable)} / {@link #fail(Runnable)} 三条出口的并发竞争，
 *       保证只有首个进入临界区的终态能执行收尾体、决定补存状态、注销任务、执行释放钩子并关闭 SSE；</li>
 *   <li>协调取消时的两段式上游打断（先优雅通知框架并等待 2000ms，超时或异常再 {@code dispose()} 强制掐链）。</li>
 * </ul>
 *
 * <h3>2. 上下游调用链</h3>
 * <ul>
 *   <li>创建与释放钩子装配：{@code AgentChatServiceImpl#launchStream} 每次提问/确认续跑新建一个 {@code AgentRunHandle}，
 *       并在 {@code bindReleaseHooks} 按严格顺序登记 3 个释放钩子：
 *       (1) 若 {@link #isStateSaveRequired()} 为 true 则 {@code agent.saveAgentState} 补存盘，随后 {@code agent.clearStateCache} 清缓存；
 *       (2) 执行 {@code scope.releaseGate()} 归还 {@code AgentRunGate} 的用户并发槽位锁与会话互斥锁（必须排在清缓存之后）；
 *       (3) 异步调度 {@code scheduleMemoryExtraction} 后台记忆学习。</li>
 *   <li>启动装配：{@code AgentChatServiceImpl#launchStream} 先调 {@code taskManager.register(taskId, userId, bridge::finishCancelledStream)}，
 *       再在 {@link #start(Runnable)} 互斥区内完成结算确认卡、{@code events.subscribe(...)}、{@link #bindStream}
 *       和 {@code taskManager.bindHandle(taskId, runHandle::interruptUpstream)}；上游 {@code Flux} 挂载
 *       {@code .doFinally(signal -> runHandle.markUpstreamTerminated())} 反馈终止信号。</li>
 *   <li>三态出口调用方：{@code AgentStreamEventBridge#onComplete} -&gt; {@link #complete}、
 *       {@code AgentStreamEventBridge#onError} -&gt; {@link #fail}、
 *       {@code AgentStreamEventBridge#finishCancelledStream}（由 {@code StreamTaskManager} 广播或 SSE 断连回调触发）-&gt; {@link #cancel}。</li>
 *   <li>可观测性协作：{@code AgentToolExecutionFacts} 定格中断/取消时间戳；{@code AgentRunTracer} 从 {@code RuntimeContext}
 *       取出根 OpenTelemetry Span 并在框架关闭 Span 前写入 {@code RUN_OUTCOME}。</li>
 * </ul>
 *
 * <h3>3. 高并发痛点与设计取舍（面试核心）</h3>
 * <ul>
 *   <li><b>为何用单把 {@code lifecycleLock} 同时串行化启动与收尾（且必须可重入）？</b>
 *       <ol>
 *         <li><b>消除「先取消收尾、后照常启动」竞态</b>：若 {@link #start} 不进锁，可能在 {@code taskManager.register} 后、
 *             {@code events.subscribe} 前，取消线程已抢先跑完 {@link #cancel} 并释放了分布式会话锁，HTTP 线程却随后继续订阅，
 *             让已取消的 ReAct 任务继续调模型和写工具；同锁串行后，要么取消先赢、{@link #start} 看到 {@code settled/cancelled} 直接放弃，
 *             要么启动先完整挂好订阅与打断句柄，取消再进锁收尾。</li>
 *         <li><b>必须可重入</b>：响应式流可能同步立即终止，在 {@code startup.run()} 执行 {@code subscribe()} 的同一线程内直接回调
 *             {@code onComplete/onError} 重入 {@link #settle}，或在收尾体内部重入 {@link #onRelease}；
 *             Java {@code synchronized} 天然可重入，不会自我死锁。</li>
 *       </ol>
 *   </li>
 *   <li><b>{@code complete / cancel / fail} 三态竞争如何保证仅首个终态执行状态保存与运行位释放？</b>
 *       三条路径统一进入 {@link #settle(Runnable)} 的 {@code synchronized (lifecycleLock)}，靠 {@code if (settled) return false; settled = true;}
 *       裁决出唯一胜者。只有胜者会：执行自己的收尾体（落库 + 推终态 SSE）、置位 {@code stateSaveRequired}（输家绝不能改写，
 *       避免正常完成后被迟到的 cancel/fail 误标补存）、调用 {@code taskManager.unregister(taskId)}、按序执行 {@code releaseHooks}
 *       （补存盘 → 清缓存 → 释放 {@code AgentRunGate} 运行位），最后在<b>锁外</b>调用 {@code sender.complete()} 关闭 SSE。
 *       同时嵌套 {@code try/finally} 与单钩子异常隔离，确保就算落库失败、Redis 注销失败或前一个钩子抛异常，
 *       后面的运行位锁释放与 SSE 关闭依然 100% 落地。</li>
 *   <li><b>为何 {@link #interruptUpstream()} 必须在锁外等待 2000ms？</b>
 *       该方法仅在锁内用 {@code interruptTriggered} 做幂等去重并拷贝局部引用 {@code interrupt}/{@code current}，
 *       随后立即释放 {@code lifecycleLock} 再调 {@code interrupt.run()} 与 {@code upstreamTerminated.await(2000ms)}。
 *       如果持锁等待，上游响应打断时回调 {@code onComplete/onError} 或收尾线程需要获取同一把锁，会导致死锁或白白耗尽 2s 超时。</li>
 *   <li><b>为何 {@link #fail(Runnable)} 最终仍走 {@code sender.complete()} 而非 {@code sender.fail(ex)}？</b>
 *       因为 SSE 响应头早已提交为 {@code text/event-stream}，且错误提示块与 {@code FINISH(INTERRUPTED)/[DONE]} 已通过流内帧发给前端；
 *       若再调 Servlet {@code completeWithError}，容器试图切错误页会因响应已提交失败，客户端反而拿不到清晰的流结束信号。</li>
 * </ul>
 *
 * <h3>4. 局限边界（与跨节点 exactly-once 的本质区别 —— 面试必考）</h3>
 * <ul>
 *   <li><b>仅提供「单次运行、单 JVM 进程内」的本地状态机幂等，绝不等价于跨节点或外部副作用的 exactly-once</b>：
 *       {@code lifecycleLock}、{@code settled}、{@code released} 均为当前 JVM 堆内存变量，只协调同一 {@code AgentRunHandle}
 *       上不同线程（HTTP / Reactor / PubSub / boundedElastic）的竞争。</li>
 *   <li><b>无法回滚已发出的外部写工具副作用</b>：打断只能阻止后续 ReAct 迭代，已经发送给外部系统的写操作无法撤回，
 *       因此中断提示文案会明确告知用户先去业务系统核对结果再决定是否重试。</li>
 *   <li><b>进程骤停（OOM / {@code kill -9}）边界</b>：JVM 异常退出时 {@link #settle} 与 {@code releaseHooks} 不会执行，
 *       内存中未落库的回答会丢失，分布式会话锁与并发槽位改由 Redisson Watchdog 停止续期后在约 30s 自动过期回收。</li>
 *   <li><b>跨节点协调分工</b>：若客户端在另一台节点发起新请求，跨节点会话互斥与配额由 {@code AgentRunGate}（Redis 锁）保障，
 *       跨节点停止通知由 {@code StreamTaskManager}（Redis 标记 + Pub/Sub）保障，端到端幂等需结合业务侧幂等键与数据库事务。</li>
 * </ul>
 */
@Slf4j
public class AgentRunHandle {

    /**
     * 打断后留给框架存盘的时间（毫秒）：超过此窗口上游仍未触发 doFinally 终止信号，则降级为 dispose() 强制断流
     */
    private static final long GRACEFUL_INTERRUPT_WAIT_MS = 2000L;

    @Getter
    private final String taskId;

    /**
     * SSE 发送器，增量事件由调用方直接写；终态关闭统一由本句柄在 settle 胜出后于锁外调用 sender.complete()
     */
    @Getter
    private final SseEmitterSender sender;

    private final StreamTaskManager taskManager;

    /**
     * 启动、收尾、释放三段共用的锁，必须可重入：同步结束的流会在订阅那一刻就回调收尾
     */
    private final Object lifecycleLock = new Object();

    /**
     * -- GETTER --
     * 是否已收尾，锁内写、锁外有人读（例如 launchStream 启动前剪枝、bindEmitterLifecycle 避免重复提交本地取消）
     */
    @Getter
    private volatile boolean settled;

    /**
     * 取消广播和兜底路径都会调打断，只放行第一次（仅在 lifecycleLock 内读写，无需 volatile）
     */
    private boolean interruptTriggered;

    /**
     * 释放钩子，每个只跑一次（按注册先后顺序执行，仅在 lifecycleLock 内读写）
     */
    private final List<Runnable> releaseHooks = new ArrayList<>();
    /**
     * 标记释放钩子列表是否已派发完毕；置 true 后新注册的钩子不再入列，而是直接在锁外当场补跑
     */
    private boolean released;

    /**
     * 上游流的终止信号，打断后等它来判断是否需要强制断流；终止不代表存盘成功
     * 由上游 Flux.doFinally(...) 调用 {@link #markUpstreamTerminated()} 计数归零唤醒等待线程
     */
    private final CountDownLatch upstreamTerminated = new CountDownLatch(1);

    /**
     * 上游 Reactor 订阅句柄与框架优雅打断动作，仅在 lifecycleLock 内读写，天然具备监视器锁的可见性保证
     */
    private Disposable disposable;
    private Runnable interruptAction;

    /**
     * -- GETTER --
     * 出错、取消或强制断流时，释放钩子是否需要补一次存盘
     * 单调标志（只置 true、不清回 false），避免优雅打断把失败路径已标记的补存盘需求冲掉
     */
    @Getter
    private volatile boolean stateSaveRequired;

    /**
     * 中断时刻记在这里，没结束的 span 拿它当终点
     */
    private final AgentToolExecutionFacts facts;

    /**
     * 打断跑在 HTTP 线程上够不着响应式链，根 span 从这里取
     */
    private final RuntimeContext runtimeContext;

    public AgentRunHandle(String taskId, SseEmitterSender sender, StreamTaskManager taskManager,
                          AgentToolExecutionFacts facts, RuntimeContext runtimeContext) {
        this.taskId = taskId;
        this.sender = sender;
        this.taskManager = taskManager;
        this.facts = facts;
        this.runtimeContext = runtimeContext;
    }

    /**
     * 绑定上游订阅与打断动作，两个字段只在这把锁内读写，所以不用 volatile
     */
    public void bindStream(Disposable disposable, Runnable interruptAction) {
        synchronized (lifecycleLock) {
            this.disposable = disposable;
            this.interruptAction = interruptAction;
        }
    }

    /**
     * 整段启动放进锁里，否则取消可能先跑完收尾、这边随后才订阅，工具照样被执行一遍
     *
     * <p>若启动后半段抛异常（例如 {@code events.subscribe} 与 {@link #bindStream} 已完成，
     * 但随后的 {@code taskManager.bindHandle} 抛异常），必须立即 {@code disposable.dispose()} 掐断已启动的上游流，
     * 否则无人接管取消句柄，ReAct 循环会失控空跑到最大迭代次数。
     */
    public void start(Runnable startup) {
        synchronized (lifecycleLock) {
            if (isSettled() || isCancelled()) {
                return;
            }
            try {
                startup.run();
            } catch (RuntimeException | Error e) {
                // subscribe 之后才抛的话流已经跑起来且没人管得了，不掐掉会空转到迭代上限
                if (disposable != null) {
                    disposable.dispose();
                }
                throw e;
            }
        }
    }

    /**
     * 登记释放钩子，三条出口都会执行；收尾后再登记的当场补跑
     *
     * <p>三种调用时机语义完全一致且无并发遗漏：
     * 1. 收尾前登记（常规路径）：加入 {@code releaseHooks}，待唯一胜出终态执行完 {@code body} 与 {@code unregister} 后按注册序执行；
     * 2. 在 {@code settle} 的 {@code body} 内部重入登记：此时 {@code released} 仍为 false，乖乖排队等到 {@code body} 结束后执行（不提前放锁）；
     * 3. 收尾且 {@code released == true} 之后登记：出锁后立即现场补跑，防止后置资源静默泄漏。
     */
    public void onRelease(Runnable hook) {
        if (hook == null) {
            return;
        }
        synchronized (lifecycleLock) {
            if (!released) {
                releaseHooks.add(hook);
                return;
            }
        }
        runReleaseHook(hook);
    }

    /**
     * 上游流走到终点时调用，只表示流已终止，不保证框架已保存状态
     */
    public void markUpstreamTerminated() {
        upstreamTerminated.countDown();
    }

    /**
     * 先打断框架、留出处理和存盘的时间，超时再 dispose 断流；取消收尾仍需补存
     *
     * <p>关键并发设计：仅在 {@code lifecycleLock} 内做幂等标记 {@code interruptTriggered} 并抓取局部快照，
     * 随后<b>立即出锁</b>再执行打断和长达 2000ms 的 {@code CountDownLatch.await}，严防持锁阻塞导致与收尾线程死锁。
     */
    public void interruptUpstream() {
        Runnable interrupt;
        Disposable current;
        synchronized (lifecycleLock) {
            if (interruptTriggered) {
                return;
            }
            interruptTriggered = true;
            interrupt = interruptAction;
            current = disposable;
        }
        if (interrupt != null) {
            boolean graceful = false;
            try {
                // 得赶在 interrupt 之前写，框架收尾会 end 掉根 span，之后再写属性没用
                facts.markInterrupted();
                AgentRunTracer.markInterrupted(runtimeContext);
                interrupt.run();
                graceful = awaitUpstreamTermination();
            } catch (Exception e) {
                // 打断动作出错不能挡住断流，否则 ReAct 循环会空跑到迭代上限
                // 同时绝不向上抛异常，避免阻断 StreamTaskManager#cancelLocal 后续执行 finalizer
                log.error("打断动作执行异常，转为强制断流, taskId: {}", taskId, e);
            }
            // 只置位不清零，优雅中断不能冲掉失败出口已标记的补存盘需求
            if (!graceful) {
                stateSaveRequired = true;
                // dispose 之后没人能再读 span，只能在这之前写
                facts.markCancelled();
                AgentRunTracer.markAborted(runtimeContext);
            }
        }
        // 框架已自行收尾时这里是空操作，强制断流才真的掐链
        if (current != null) {
            current.dispose();
        }
    }

    /**
     * 阻塞等待上游流响应优雅打断（上限 {@value #GRACEFUL_INTERRUPT_WAIT_MS} ms），超时或线程被中断返回 false 转强制断流
     */
    private boolean awaitUpstreamTermination() {
        try {
            boolean terminated = upstreamTerminated.await(GRACEFUL_INTERRUPT_WAIT_MS, TimeUnit.MILLISECONDS);
            if (!terminated) {
                log.warn("等待上游流响应打断超时，转为强制断流, taskId: {}", taskId);
            }
            return terminated;
        } catch (InterruptedException e) {
            // 恢复线程中断标志，遵循 Java 并发中断契约
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 查询当前任务在本地 StreamTaskManager 中是否已被标记取消
     */
    public boolean isCancelled() {
        return taskManager.isCancelled(taskId);
    }

    /**
     * 正常完成出口：不置 {@code stateSaveRequired}（正常结束由 ReAct 框架自行保存状态，避免重复补存）
     */
    public void complete(Runnable body) {
        settleAndClose(body);
    }

    /**
     * 取消后的收尾，打断本身由 {@link #interruptUpstream()} 做
     * 框架中断分支可能吞掉存盘异常，取得收尾权后统一标记补存
     */
    public void cancel(Runnable body) {
        settleAndClose(() -> {
            stateSaveRequired = true;
            body.run();
        });
    }

    /**
     * 异常失败出口：标志在收尾体里置，没抢到收尾权的那次不能改它（例如 complete 先赢后 fail 晚到，绝不误标补存）
     */
    public void fail(Runnable body) {
        settleAndClose(() -> {
            stateSaveRequired = true;
            body.run();
        });
    }

    /**
     * 先在锁内争夺唯一收尾权并完成落库/注销/释放，出锁后再关闭 SSE 连接（避免持锁执行网络 I/O）
     */
    private void settleAndClose(Runnable body) {
        if (settle(body)) {
            sender.complete();
        }
    }

    /**
     * 收尾体只跑一次，不管成没成都注销任务并释放资源
     *
     * <p>三层异常隔离铁律：
     * 1. {@code body.run()} 抛异常只记日志不外抛，确保必定进入 {@code finally}；
     * 2. {@code taskManager.unregister(taskId)} 抛异常（如 Redis 抖动）只记日志，确保必定进入内层 {@code finally}；
     * 3. {@link #runReleaseHooks()} 逐个隔离执行释放钩子，确保即便清缓存失败，后面的分布式会话锁与用户并发槽位依然会按时归还，
     *    且方法仍返回 {@code true} 驱动外层调用 {@code sender.complete()} 关闭 SSE 连接。
     */
    private boolean settle(Runnable body) {
        synchronized (lifecycleLock) {
            if (settled) {
                return false;
            }
            settled = true;
            try {
                body.run();
            } catch (Exception e) {
                log.error("Agent 运行收尾处理失败, taskId: {}", taskId, e);
            } finally {
                try {
                    taskManager.unregister(taskId);
                } catch (Exception e) {
                    // 注销失败不能挡住释放钩子，否则这个用户的并发锁要守到 TTL 过期
                    log.error("Agent 任务注销失败, taskId: {}", taskId, e);
                } finally {
                    runReleaseHooks();
                }
            }
            return true;
        }
    }

    /**
     * 先置标志再遍历，之后登记的钩子走补跑分支，不会再改这个列表
     */
    private void runReleaseHooks() {
        released = true;
        releaseHooks.forEach(this::runReleaseHook);
        // 清掉 lambda 捕获的引用，帮助回收
        releaseHooks.clear();
    }

    private void runReleaseHook(Runnable hook) {
        try {
            hook.run();
        } catch (Exception e) {
            // 单个钩子失败不能拖累其余释放动作
            log.error("Agent 运行释放钩子执行失败, taskId: {}", taskId, e);
        }
    }
}
