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

package com.nageoffer.ai.ragent.agent.service.impl;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.config.ReActAgentProvider;
import com.nageoffer.ai.ragent.agent.config.ReActAgentProvider.ActiveAgent;
import com.nageoffer.ai.ragent.agent.dto.AgentConfirmSettlement;
import com.nageoffer.ai.ragent.agent.dto.AgentMetaPayload;
import com.nageoffer.ai.ragent.agent.enums.AgentSSEEventType;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryLearner;
import com.nageoffer.ai.ragent.agent.service.AgentChatService;
import com.nageoffer.ai.ragent.agent.service.AgentConversationService;
import com.nageoffer.ai.ragent.agent.service.handler.AgentInputGuard;
import com.nageoffer.ai.ragent.agent.service.handler.AgentRunGate;
import com.nageoffer.ai.ragent.agent.service.handler.AgentRunHandle;
import com.nageoffer.ai.ragent.agent.service.handler.AgentStreamEventBridge;
import com.nageoffer.ai.ragent.agent.tool.AgentToolExecutionFacts;
import com.nageoffer.ai.ragent.agent.trace.AgentTraceContextKeys;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.framework.web.SseEmitterSender;
import com.nageoffer.ai.ragent.framework.web.StreamTaskManager;
import com.nageoffer.ai.ragent.agent.tool.AgentMcpMeta;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.mcp.McpMeta;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【14天精读 · Day 4】Agent 流式对话核心编排服务：统管并发闸门、入口审核、SSE 桥接、HITL 确认防篡改续跑与收尾钩子
 * <p>
 * Agent 流式对话实现，负责发起提问（{@link #streamChat}）、用户确认续跑（{@link #confirmPendingTool}）
 * 与主动停止任务（{@link #stopTask}）三条入口的统一编排。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>上游：{@code AgentChatController} 转发 {@code /agent/v1/chat}、{@code /agent/v1/chat/confirm} 与 {@code /agent/v1/stop}；</li>
 *   <li>核心协作者：{@link AgentRunGate}（Redisson 会话互斥锁 + 单用户并发名额）、{@link AgentInputGuard}（写库前风险阻断）、
 *       {@link ReActAgentProvider}（获取一致的 {@code ActiveAgent}）、{@link AgentConversationService}（会话/消息与确认卡片落库）、
 *       {@link AgentStreamEventBridge}（事件流转 SSE 帧，遇写操作确认时以 {@code AWAITING_CONFIRM} 挂起并推送 {@code confirm} 卡片）、
 *       {@link AgentRunHandle} / {@link StreamTaskManager}（任务登记、启动互斥与优雅中断）、{@link AgentMemoryLearner}（轮次后异步抽取长期记忆）。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍（重点：HITL 挂起与防篡改恢复闭环）：
 * <ul>
 *   <li>无阻塞 HITL 挂起（{@code AWAITING_CONFIRM}）：写工具触发 {@code PermissionDecision.ask} 时，AgentScope 把待批调用
 *       以 {@code ToolCallState.ASKING} 落盘在会话状态最后一条 {@code ASSISTANT} 消息里；{@link AgentStreamEventBridge}
 *       把助手消息以 {@code AWAITING_CONFIRM} 状态写库并发 {@code confirm} 事件后即刻结束 SSE 连接与释放会话锁，
 *       不占住 HTTP 线程死等用户点击；同时在用户未结算前，{@link #streamChat} 借助 {@code hasPendingConfirm} 阻止新提问插队；</li>
 *   <li>防篡改确认恢复（{@link #confirmPendingTool}）：前端只传 {@code conversationId}、{@code messageId} 与布尔值 {@code approved}，
 *       {@link #resolveConfirmResultsOrExpire} 从服务端持久化 {@code ReActAgent} 状态重读原始 {@code ASKING} 工具调用对象（含真实工具名与入参），
 *       拼装 {@code ConfirmResult(approved, toolCall)} 唤醒框架续跑——前端根本没有机会篡改订单金额、商品或收货信息；</li>
 *   <li>延迟结算确认卡与过期自愈：确认前先走只读校验，直到进入 {@code runHandle.start} 启动互斥区才把卡片改写为 {@code approved/denied}
 *       （并把消息恢复 {@code NORMAL}）；若状态库里已无 {@code ASKING} 工具，自动调用 {@code expirePendingConfirm} 解锁卡死会话；</li>
 *   <li>三段收尾钩子严格有序（{@link #bindReleaseHooks}）：先异常补存盘并清内存缓存 → 再释放会话锁与并发名额 → 最后调度后台记忆抽取；</li>
 *   <li>SSE 断连兜底取消（{@link #bindEmitterLifecycle}）：监听超时/错误/完成（特别覆盖关页仅触发 {@code onCompletion} 的场景），
 *       及时取消上游 ReAct 流避免后台空跑到最大迭代次数。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>并发闸门：任何对话或确认续跑必先经 {@link AgentRunGate#acquire} 抢占会话互斥锁与单用户并发名额；
 *       启动阶段任一异常走 {@link #cleanupFailedStart} 兜底释放，启动成功后移交 {@link AgentRunHandle} 收尾；</li>
 *   <li>身份安全：{@link #buildRuntimeContext} 将服务端 {@link UserContext#getUserId()} 装入 {@link McpMeta} 透传给 MCP 代理，
 *       与模型生成的工具参数物理隔离；</li>
 *   <li>事务边界：本类严禁开启包裹整个 SSE 生命周期的长事务，所有数据库操作均下沉至 {@link AgentConversationService} 短事务完成。</li>
 * </ul>
 */
@Slf4j
@Service
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentChatServiceImpl implements AgentChatService {

    private final ReActAgentProvider agentProvider;
    private final AgentConversationService conversationService;
    private final StreamTaskManager taskManager;
    private final AgentRunGate runGate;
    private final AgentMemoryLearner memoryLearner;
    private final AgentInputGuard inputGuard;

    /**
     * ① 发起首问或续问的流式对话主入口
     */
    @Override
    public void streamChat(String question, String conversationId, SseEmitter emitter) {
        String userId = UserContext.getUserId();
        // 客户端未传 conversationId 表示新建首轮会话，生成雪花 ID；但下游审核仍传原始 conversationId 以免首轮空查历史
        String actualConversationId = StrUtil.isBlank(conversationId)
                ? IdUtil.getSnowflakeNextIdStr()
                : conversationId;
        String taskId = IdUtil.getSnowflakeNextIdStr();

        // ① 抢占分布式会话互斥锁 + 单用户并发槽位（防同会话并发写乱状态、防单用户刷爆并发）
        Runnable releaseGate = runGate.acquire(userId, taskId, actualConversationId);
        try {
            // ② 拦截 HITL 挂起期间的插队提问：若本会话尚有 AWAITING_CONFIRM 卡片未结算，强制要求先确认或取消
            if (StrUtil.isNotBlank(conversationId)
                    && conversationService.hasPendingConfirm(actualConversationId, userId)) {
                throw new ClientException("上一步操作还在等你确认，请先确认或取消");
            }
            // ③ 入口安全审核：必须在所有写库动作之前执行——被拒的违规原文不能进消息表，
            // 否则会污染会话标题/历史，且后台记忆抽取（AgentMemoryLearner）扫描消息时不看审核状态
            inputGuard.check(taskId, userId, conversationId, question);
            // ④ 通过闸门与审核，正式建会话、写用户消息并启动 ReAct 流式推理
            startRun(question, userId, actualConversationId, taskId, emitter, releaseGate);
        } catch (RuntimeException | Error e) {
            // 启动阶段任何异常（含审核拦截、人设为空、DB 故障）立刻归还闸门并注销任务，防锁泄漏
            cleanupFailedStart(taskId, releaseGate);
            throw e;
        }
    }

    /**
     * ② HITL 人工确认/拒绝续跑入口：仅接收 {@code conversationId/messageId/approved}，不接收任何客户端工具参数
     */
    @Override
    public void confirmPendingTool(String conversationId, String messageId, boolean approved, SseEmitter emitter) {
        String userId = UserContext.getUserId();
        if (StrUtil.isBlank(conversationId) || StrUtil.isBlank(messageId)) {
            throw new ClientException("确认参数不完整");
        }
        String taskId = IdUtil.getSnowflakeNextIdStr();

        // 同样必须抢占会话锁与并发槽位，确保确认续跑与用户可能发起的新提问/重复点击严格互斥
        Runnable releaseGate = runGate.acquire(userId, taskId, conversationId);
        try {
            startConfirmRun(userId, conversationId, messageId, approved, taskId, emitter, releaseGate);
        } catch (RuntimeException | Error e) {
            cleanupFailedStart(taskId, releaseGate);
            throw e;
        }
    }

    /**
     * 启动失败兜底清理：只在启动失败时走（未归还的 Redisson 会话锁和名额会被看门狗持续续期，直到释放或进程退出）。
     * 启动成功后闸门归运行句柄（{@link AgentRunHandle}）的释放钩子管，这里不碰；
     * 两步各自兜异常，前一步失败不能连累后一步。
     */
    private void cleanupFailedStart(String taskId, Runnable releaseGate) {
        try {
            releaseGate.run();
        } catch (Exception e) {
            log.error("Agent 启动失败后释放闸门失败, taskId: {}", taskId, e);
        }
        try {
            taskManager.unregister(taskId);
        } catch (Exception e) {
            log.error("Agent 启动失败后注销任务失败, taskId: {}", taskId, e);
        }
    }

    /**
     * 常规提问的启动准备：拉取最新 Agent 快照 → 触碰/创建会话 → 校准记忆游标 → 落库用户消息 → 启动流
     */
    private void startRun(String question, String userId, String conversationId, String taskId,
                          SseEmitter emitter, Runnable releaseGate) {
        ActiveAgent activeAgent = agentProvider.getAgent();

        String title = conversationService.touchConversation(conversationId, userId, question);
        // 为什么 ensureCursor 必须先于 addUserMessage 执行：
        // 首次纳入长期记忆的用户需要把后台游标初始化到“已有最新消息”，本轮新发言在其之后入库才不会被划进历史漏抽
        memoryLearner.ensureCursor(userId);
        String questionMessageId = conversationService.addUserMessage(conversationId, userId, question);

        launchStream(new UserMessage(question), activeAgent, RunScope.builder()
                .emitter(emitter)
                .userId(userId)
                .conversationId(conversationId)
                .taskId(taskId)
                .title(title)
                .replyToMessageId(questionMessageId)
                .releaseGate(releaseGate)
                .build());
    }

    /**
     * 用户确认/拒绝后继续执行：先只读校验卡片与 Agent 状态，全部就绪进入启动互斥区后才真正结算卡片
     */
    private void startConfirmRun(String userId, String conversationId, String messageId, boolean approved,
                                 String taskId, SseEmitter emitter, Runnable releaseGate) {
        ActiveAgent activeAgent = agentProvider.getAgent();
        // ① 只读校验：确认该会话归属当前用户，且指定 messageId 确实处于 AWAITING_CONFIRM + pending 卡片态
        AgentConfirmSettlement settlement = conversationService.getPendingConfirm(conversationId, userId, messageId);
        // ② 核心防篡改步骤：从服务端 Agent 持久化状态重读 ASKING 工具调用并绑定用户 approved 决定
        List<ConfirmResult> confirmResults = resolveConfirmResultsOrExpire(activeAgent, userId, conversationId, messageId, approved);

        // ③ 构造空正文恢复消息：仅在 metadata 携带 ConfirmResult 列表，AgentScope 框架据此恢复挂起的工具执行，不会把它作为新用户发言污染对话历史
        Msg resumeMsg = UserMessage.builder()
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, confirmResults))
                .build();
        launchStream(resumeMsg, activeAgent, RunScope.builder()
                .emitter(emitter)
                .userId(userId)
                .conversationId(conversationId)
                .taskId(taskId)
                .title(settlement.title())
                .replyToMessageId(settlement.replyToMessageId())
                .confirmMessageId(messageId)
                .confirmApproved(approved)
                .releaseGate(releaseGate)
                .build());
    }

    /**
     * 防篡改恢复核心：工具名称与入参一律从服务端 {@link ReActAgent} 状态重读，前端只传同意/拒绝布尔值，彻底防止参数篡改。
     * <p>
     * 为什么查不到 {@code ASKING} 工具时要先 {@code expirePendingConfirm} 再抛错：
     * 如果消息表里卡片仍挂着 {@code AWAITING_CONFIRM}，但状态库里已无对应待批工具（如异常清理或状态漂移），
     * 不主动把卡片置为 {@code expired}（并将消息改回 {@code NORMAL}）就会导致 {@code hasPendingConfirm} 永久拦截新提问，会话彻底卡死。
     */
    private List<ConfirmResult> resolveConfirmResultsOrExpire(ActiveAgent activeAgent, String userId,
                                                              String conversationId, String messageId, boolean approved) {
        @SuppressWarnings("resource")
        ReActAgent agent = activeAgent.agent();
        // 从 PgAgentStateStore 加载本会话真实上下文，提取最后一条助手消息上处于 ASKING 状态的原始 ToolUseBlock
        List<ToolUseBlock> asking = askingToolCalls(agent.getAgentState(userId, conversationId).getContext());
        if (asking.isEmpty()) {
            agent.clearStateCache(userId, conversationId);
            // 状态里没有待确认工具了，先结算卡片为失效解锁会话，再向前端报错
            conversationService.expirePendingConfirm(conversationId, userId, messageId);
            throw new ClientException("待确认的操作已失效，请重新提问");
        }
        // 将用户批准/拒绝决定与服务端原始 ToolUseBlock 一一配对，工具入参 100% 忠于挂起前快照
        return asking.stream().map(toolCall -> new ConfirmResult(approved, toolCall)).toList();
    }

    /**
     * 从上下文倒序查找最后一条 {@code ASSISTANT} 消息中处于 {@code ToolCallState.ASKING} 的工具调用；
     * 待批工具只在最后一条助手消息上，与 AgentScope 框架内部判据保持一致。
     */
    private static List<ToolUseBlock> askingToolCalls(List<Msg> context) {
        for (int i = context.size() - 1; i >= 0; i--) {
            Msg msg = context.get(i);
            if (msg.getRole() != MsgRole.ASSISTANT) {
                continue;
            }
            return msg.getContent().stream()
                    .filter(ToolUseBlock.class::isInstance)
                    .map(ToolUseBlock.class::cast)
                    .filter(toolCall -> toolCall.getState() == ToolCallState.ASKING)
                    .toList();
        }
        return List.of();
    }

    /**
     * 首问与确认续跑共用的流式启动编排：装配事实源、运行时上下文、收尾钩子、SSE 桥与上游取消联动
     */
    private void launchStream(Msg input, ActiveAgent activeAgent, RunScope scope) {
        String userId = scope.userId();
        String conversationId = scope.conversationId();
        String taskId = scope.taskId();
        ReActAgent agent = activeAgent.agent();

        // ① 构造单轮事实源与运行时上下文（含用户 _meta 身份）：事件桥、中间件与句柄共享同一事实源，确保批号/序号/起止时刻口径一致
        Clock clock = Clock.systemDefaultZone();
        AgentToolExecutionFacts facts = new AgentToolExecutionFacts(taskId, clock);
        // 上下文传到底，中断时句柄也从这里取根 span 补记取消信息
        RuntimeContext runtimeContext = buildRuntimeContext(scope, facts);
        SseEmitterSender sender = new SseEmitterSender(scope.emitter());
        AgentRunHandle runHandle = new AgentRunHandle(taskId, sender, taskManager, facts, runtimeContext);
        // ② 预先挂好流结束后的三段收尾钩子（补存盘清缓存 -> 放闸门 -> 调度记忆抽取）
        bindReleaseHooks(runHandle, agent, scope);
        try {
            // ③ 绑定 SSE 超时/错误/关页回收回调，并立刻推送首帧 meta（含 conversationId 与 taskId，前端据此支持点击停止）
            bindEmitterLifecycle(scope.emitter(), runHandle, taskId);
            sender.sendEvent(AgentSSEEventType.META.value(), new AgentMetaPayload(conversationId, taskId));
            AgentStreamEventBridge bridge = buildBridge(activeAgent, scope, runHandle, facts, clock);
            taskManager.register(taskId, userId, bridge::finishCancelledStream);
            // 为什么注册后要立即检查 isSettled()：若用户极快点击停止或连接已提前断开，预埋取消标记会让 register 当场跑完收尾，此时不能再启动 Agent
            if (runHandle.isSettled()) {
                return;
            }

            // ④ 构建 AgentScope 事件流，并在启动互斥区（runHandle.start）内原子完成“结算确认卡片 -> 订阅流 -> 绑定中断手柄”
            Flux<AgentEvent> events = agent.streamEvents(input, runtimeContext)
                    // 让 runHandle 知道框架流已结束，取消时不必再强行断流
                    .doFinally(signal -> runHandle.markUpstreamTerminated());
            runHandle.start(() -> {
                // 延迟到进入互斥区后、真正订阅前才结算卡片：既保证前期校验异常不误结卡片，又保证一旦开始执行工具卡片已定型
                settleConfirmCard(scope);
                Disposable disposable = events.subscribe(bridge::onEvent, bridge::onError, bridge::onComplete);
                runHandle.bindStream(disposable, () -> agent.interrupt(userId, conversationId));
                taskManager.bindHandle(taskId, runHandle::interruptUpstream);
            });
        } catch (RuntimeException | Error e) {
            // 启动失败时 runHandle 尚未接管，释放钩子不会执行，需手动清掉缓存里可能加载出的脏状态
            agent.clearStateCache(userId, conversationId);
            throw e;
        }
    }

    /**
     * 登记流结束后的三件事；注册顺序即执行顺序，严禁随意调换：
     * ① 异常/取消补存盘并清内存缓存 → ② 释放会话锁与并发名额 → ③ 异步调度后台记忆抽取。
     */
    private void bindReleaseHooks(AgentRunHandle runHandle, ReActAgent agent, RunScope scope) {
        String userId = scope.userId();
        String conversationId = scope.conversationId();
        runHandle.onRelease(() -> {
            // ① 出错或取消时，在清缓存前尝试补存当前状态；优雅中断的流结束也不代表框架存盘成功；
            // 正常完成仍由框架内部保存，不重复补存
            if (runHandle.isStateSaveRequired()) {
                try {
                    agent.saveAgentState(userId, conversationId);
                } catch (Exception e) {
                    log.error("Agent 收尾补存盘失败, conversationId: {}", conversationId, e);
                }
            }
            // 清掉 ReActAgent 内存态缓存，确保下次请求从 PgAgentStateStore 读到最新持久态，也避免长期驻留内存
            agent.clearStateCache(userId, conversationId);
        });
        // ② 必须等补存盘与 clearStateCache 全部完成后才释放会话锁：
        // 为什么：若先放锁再清缓存，下一轮请求抢进锁加载完状态后会被本轮延迟的 clearStateCache 误清，造成并发竞态
        runHandle.onRelease(scope.releaseGate());
        // ③ 会话锁与名额全部归还后，再异步触发后台长期记忆学习，不阻塞下一轮对话
        runHandle.onRelease(() -> scheduleMemoryExtraction(userId, conversationId));
    }

    /**
     * 组装事件桥：{@code agent} 和 {@code catalog} 从同一个 {@link ActiveAgent} 取出，保证工具展示名与确认卡字段标签完全一致
     */
    private AgentStreamEventBridge buildBridge(ActiveAgent activeAgent, RunScope scope, AgentRunHandle runHandle,
                                               AgentToolExecutionFacts facts, Clock clock) {
        return AgentStreamEventBridge.builder()
                .runHandle(runHandle)
                .conversationService(conversationService)
                .catalog(activeAgent.catalog())
                .conversationId(scope.conversationId())
                .userId(scope.userId())
                .title(scope.title())
                .replyToMessageId(scope.replyToMessageId())
                .clock(clock)
                .facts(facts)
                .build();
    }

    /**
     * 把挂起的确认卡片改写成终态（{@code approved} / {@code denied}）并将消息恢复 {@code NORMAL}；
     * 首问路径没有卡片可结算，直接跳过。
     * 只能在 {@code runHandle.start} 启动互斥区里做：先结算后订阅，取消时才不会与工具执行产生竞态。
     */
    private void settleConfirmCard(RunScope scope) {
        if (scope.confirmMessageId() == null) {
            return;
        }
        conversationService.settlePendingConfirm(scope.conversationId(), scope.userId(),
                scope.confirmMessageId(), scope.confirmApproved());
    }

    /**
     * 构建单轮 {@link RuntimeContext}：注入用户 ID、会话 ID、MCP 带外身份元数据 {@link McpMeta} 与事实源。
     * <p>
     * 为什么 {@code McpMeta} 放这里注入：{@code McpToolProxy} 会从上下文取出 {@code com.nageoffer.ragent/userId} 透传给 MCP 服务端，
     * 全程不经过模型参数表；其余追踪键之所以在 {@code build()} 之后再 {@code put}，是因为底层 {@code ConcurrentHashMap}
     * 不接受 {@code null} 值（例如首问路径 {@code confirmMessageId} 为 {@code null}），{@code runtimeContext.put} 内部会做空值处理。
     */
    private static RuntimeContext buildRuntimeContext(RunScope scope, AgentToolExecutionFacts facts) {
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .userId(scope.userId())
                .sessionId(scope.conversationId())
                .put(McpMeta.class, new McpMeta(AgentMcpMeta.ofUser(scope.userId())))
                .put(AgentToolExecutionFacts.RUNTIME_CONTEXT_KEY, facts)
                .build();
        runtimeContext.put(AgentTraceContextKeys.TASK_ID, scope.taskId());
        runtimeContext.put(AgentTraceContextKeys.REPLY_TO_MESSAGE_ID, scope.replyToMessageId());
        runtimeContext.put(AgentTraceContextKeys.CONFIRM_MESSAGE_ID, scope.confirmMessageId());
        return runtimeContext;
    }

    /**
     * 单次运行的不可变上下文参数包，在 {@code startRun}/{@code startConfirmRun} 与 {@code launchStream} 之间传递
     */
    @Builder
    private record RunScope(SseEmitter emitter, String userId, String conversationId,
                            String taskId, String title, String replyToMessageId, String confirmMessageId,
                            boolean confirmApproved, Runnable releaseGate) {
    }

    /**
     * 轮次结束后异步尝试一次后台长期记忆学习：按用户累计够门槛才真正调模型，不阻塞主链路
     */
    private void scheduleMemoryExtraction(String userId, String conversationId) {
        // 结果日志在 AgentMemoryLearner 里打；用户已拿到答复，这里只兜底记录意外异常
        Mono.fromCallable(() -> memoryLearner.learn(userId))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(outcome -> {
                }, e -> log.error("轮次结束后台记忆抽取异常, userId: {}, conversationId: {}", userId, conversationId, e));
    }

    /**
     * 绑定 SSE 连接生命周期监听：连接断开（关页/断网/超时）时主动触发上游取消，否则 ReAct 循环会在后台空跑到迭代上限
     */
    private void bindEmitterLifecycle(SseEmitter emitter, AgentRunHandle runHandle, String taskId) {
        // 三个回调可能相继触发，用 AtomicBoolean CAS 确保同一连接至多提交一次取消任务
        AtomicBoolean recycled = new AtomicBoolean(false);
        Runnable recycleUpstream = () -> {
            // 已结算（正常完成/已确认挂起/已取消）的任务不再重复提交本地取消
            if (!runHandle.isSettled() && recycled.compareAndSet(false, true)) {
                // 为什么切到 boundedElastic 执行 cancel：优雅中断最多等待 2 秒且随后还需补存状态，严禁阻塞 Servlet 容器回调线程
                try {
                    Schedulers.boundedElastic().schedule(() -> taskManager.cancel(taskId));
                } catch (RuntimeException e) {
                    recycled.set(false);
                    log.error("提交 Agent 本地取消失败，允许后续生命周期回调重试，taskId={}", taskId, e);
                }
            }
        };
        emitter.onTimeout(recycleUpstream);
        emitter.onError(e -> recycleUpstream.run());
        // 为什么必须同时挂 onCompletion：用户直接关闭浏览器页面往往走 completeWithError，
        // 容器不一定会回调 onTimeout/onError，只有 onCompletion 能稳定兜住
        emitter.onCompletion(recycleUpstream);
    }

    /**
     * ③ 响应前端主动点击“停止”按钮，按 {@code taskId} 触发用户级取消
     */
    @Override
    public void stopTask(String taskId) {
        taskManager.cancelByUser(taskId);
    }
}
