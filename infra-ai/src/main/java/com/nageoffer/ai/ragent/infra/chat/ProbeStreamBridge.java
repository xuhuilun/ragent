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

package com.nageoffer.ai.ragent.infra.chat;

import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 【14天精读 · Day 13】流式首包探测桥接器：在流式 SSE 上游与下游之间设立「首包缓冲闸门」，界定可切换与不可切换的边界
 * <p>
 * 1. 本文件职责：
 *    作为 {@code infra-ai} 流式对话（{@link RoutingLLMService#streamChat}）中单个候选尝试的 {@link StreamCallback} 代理：
 *    - 首包到达前（未提交态）：拦截并缓冲上游发来的所有事件，不向真实 {@code downstream} 吐出任何字节；
 *      同时把首个非空正文/思考块、空完成或异常折叠成一个 {@link ProbeResult} 通知阻塞等待的调用线程；
 *    - 首包到达后（已提交态）：按原到达顺序回放缓冲事件，并切换为直通透传模式，彻底锁死当前模型通道。
 * <p>
 * 2. 上下游调用关系：
 *    - 上游创建：{@link RoutingLLMService#streamChat} 每尝试一个候选模型，都新建一个独立的 {@code ProbeStreamBridge}
 *      传给 {@code ChatClient#streamChat}，随后通过独立 Bean {@link LlmFirstPacketProbe#awaitFirstPacket}
 *      （拆分 Bean 是为了让 {@code @RagTraceNode(type = "LLM_TTFT")} AOP 切面生效）以该档位的 {@code target.timeoutMs()}
 *      作为首包 TTFT 预算阻塞等待；
 *    - 下游目标：真实的 {@link StreamCallback}（通常是 SSE 输出桥或工作流流式消费者）。
 * <p>
 * 3. 解决的痛点与设计取舍（首包前缓冲切换 vs 首包后锁死通道的边界）：
 *    - 痛点：同步调用失败随时可以重来，但流式输出一旦把哪怕一个字推给前端，就不能静默换模型（否则前后两段不同模型的回答会拼成乱码）；
 *      然而生产中绝大多数模型故障（建连失败、429/500、内容拒收、空流返回、首包卡死）都发生在首包吐出之前。
 *    - 边界一（首包前可安全切换）：只要 {@link #committed} 仍为 {@code false}，{@code downstream} 零感知；
 *      无论遇到 {@code ERROR / TIMEOUT / NO_CONTENT}，{@link #commit()} 都不会被调用，{@link RoutingLLMService} 直接取消旧流、
 *      丢弃本桥接器及缓冲队列，换下一个候选模型无缝重试。
 *    - 边界二（首包提交后永久锁死通道）：一旦收到第一个非空白 {@code onContent} 或 {@code onThinking} 且 {@link #awaitFirstPacket}
 *      执行 {@link #commit()}，通道即不可逆地绑定当前模型；后续流中途若发生断流或错误，直接透传给 {@code downstream.onError}，不再故障转移。
 * <p>
 * 4. 并发、顺序与中断边界：
 *    - 上游网络回调线程（OkHttp SSE 线程）与调用方等待线程（执行 {@link #awaitFirstPacket}）并发访问本桥接器；
 *    - 靠同一把对象锁 {@link #lock} 严格串行化「写入 {@link #buffer}」与「翻转为 {@code committed=true} 并回放 {@link #buffer}」，
 *      保证缓冲包与后续直通包绝对按 FIFO 到达顺序送达下游，既不丢包也不乱序；
 *    - {@link #awaitFirstPacket} 遇到线程中断时原样抛出 {@link InterruptedException}，交由 {@link RoutingLLMService#awaitFirstPacket}
 *      取消上游句柄并归还半开探测名额（{@code healthStore.releaseHalfOpenPermit(permit)}），避免把主动中断误计为模型故障。
 */
public final class ProbeStreamBridge implements StreamCallback {

    /**
     * 真实下游回调（仅在首包探测成功并 commit 后才会收到任何事件）
     */
    private final StreamCallback downstream;

    /**
     * 首包探测信号灯：利用 CompletableFuture#complete 的首次写入胜出（CAS 幂等）语义，只记录最先抵达的判定结果
     */
    private final CompletableFuture<ProbeResult> probe = new CompletableFuture<>();

    /**
     * 保护 committed 状态切换与 buffer 读写/回放的互斥锁，确保「缓冲态 → 直通态」无序差、无漏包
     */
    private final Object lock = new Object();

    /**
     * 首包提交前的事件暂存队列：每条上游回调包装为 Runnable 保持精确调用顺序；若探测失败随本对象一起丢弃
     */
    private final List<Runnable> buffer = new ArrayList<>();

    /**
     * 通道是否已锁死并提交到下游：false=缓冲探测态（可无缝切换候选）；true=直通态（已向用户吐字，不可再切换）
     */
    private volatile boolean committed;

    ProbeStreamBridge(StreamCallback downstream) {
        this.downstream = downstream;
    }

    @Override
    public void onContent(String content) {
        // 为什么要求 !content.isBlank() 才触发 SUCCESS：
        // 避免某些供应商先吐纯空白/换行/保活空片段就过早锁定通道；空白块依然会进 buffer，待真正首字到达 commit 后原样保留格式
        if (content != null && !content.isBlank()) {
            probe.complete(ProbeResult.success());
        }
        bufferOrDispatch(() -> downstream.onContent(content));
    }

    @Override
    public void onThinking(String content) {
        // 深度思考模式下，非空思考块同样证明上游通道已正常出流，立即视为首包探测成功
        if (content != null && !content.isBlank()) {
            probe.complete(ProbeResult.success());
        }
        bufferOrDispatch(() -> downstream.onThinking(content));
    }

    @Override
    public void onComplete() {
        // 若此前未曾收到非空正文/思考块，complete 胜出并标记 NO_CONTENT（空流视为异常，触发候选切换）；
        // 若此前已 SUCCESS，则此处的 complete 为空操作，仅通过 bufferOrDispatch 把结束信号按序送达下游（防止极快短流丢失 onComplete）
        probe.complete(ProbeResult.noContent());
        bufferOrDispatch(downstream::onComplete);
    }

    @Override
    public void onError(Throwable t) {
        // 若在首包前出错，complete 胜出返回 ERROR 供上层切换候选，且不触发 commit（下游完全无感知）；
        // 若在首包提交后中途出错，complete 为空操作，bufferOrDispatch 因 committed=true 直接透传给 downstream.onError
        probe.complete(ProbeResult.error(t));
        bufferOrDispatch(() -> downstream.onError(t));
    }

    /**
     * 阻塞等待首包探测结果（超时由命中档位的 timeoutMs 决定），仅当 SUCCESS 时才原子提交缓冲并锁死通道
     * 注意：不吞 InterruptedException，让上层 RoutingLLMService 取消上游流并归还半开探测名额
     */
    ProbeResult awaitFirstPacket(long timeout, TimeUnit unit) throws InterruptedException {
        ProbeResult result;
        try {
            // ① 在 TTFT 首包预算内等待探测结果
            result = probe.get(timeout, unit);
        } catch (TimeoutException e) {
            // ② 首包超时：不调用 commit()，下游零事件；上层将取消上游流、记失败并切换下一候选
            return ProbeResult.timeout();
        } catch (ExecutionException e) {
            return ProbeResult.error(e.getCause());
        }

        // ③ 仅在收到有效首包时越过不可逆分界线：回放缓冲并切换为直通态；
        //    ERROR / NO_CONTENT 不会进入 commit()，确保坏流的任何残留事件都不会污染下游
        if (result.isSuccess()) {
            commit();
        }
        return result;
    }

    /**
     * 提交并锁死通道：在锁内将状态翻转为 committed=true 并按原序回放全部缓冲事件
     */
    private void commit() {
        // 为什么把 buffer.forEach(Runnable::run) 放在 synchronized(lock) 内执行：
        // 在回放缓冲期间阻塞新到达的回调线程，等缓冲全部按 FIFO 刷给 downstream 后再放锁，
        // 这样后续回调看到 committed=true 后再直通执行，绝对不会出现「后到的包抢在缓冲包前面发给前端」的乱序问题
        synchronized (lock) {
            if (committed) {
                return;
            }
            committed = true;
            buffer.forEach(Runnable::run);
        }
    }

    /**
     * 根据通道状态分流事件：未提交时压入缓冲队列，已提交时在锁外直通调用下游
     */
    private void bufferOrDispatch(Runnable action) {
        boolean dispatchNow;
        synchronized (lock) {
            dispatchNow = committed;
            if (!dispatchNow) {
                buffer.add(action);
            }
        }
        // 为什么提交后的正常流式阶段把 action.run() 放到锁外执行：
        // 此时 commit() 早已回放完 buffer，后续事件都来自单条 SSE 流，放在锁外可尽量缩短锁持有时间、避免持锁回调外部代码引发死锁
        if (dispatchNow) {
            action.run();
        }
    }

    /**
     * 首包探测结果封装：SUCCESS 锁死通道直通；其余三种（ERROR/TIMEOUT/NO_CONTENT）均在首包前触发候选切换
     */
    @Getter
    public static class ProbeResult {

        enum Type {SUCCESS, ERROR, TIMEOUT, NO_CONTENT}

        private final Type type;
        private final Throwable error;

        private ProbeResult(Type type, Throwable error) {
            this.type = type;
            this.error = error;
        }

        static ProbeResult success() {
            return new ProbeResult(Type.SUCCESS, null);
        }

        static ProbeResult error(Throwable t) {
            return new ProbeResult(Type.ERROR, t);
        }

        static ProbeResult timeout() {
            return new ProbeResult(Type.TIMEOUT, null);
        }

        static ProbeResult noContent() {
            return new ProbeResult(Type.NO_CONTENT, null);
        }

        boolean isSuccess() {
            return type == Type.SUCCESS;
        }
    }
}
