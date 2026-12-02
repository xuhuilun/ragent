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

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.service.AgentConversationService;
import com.nageoffer.ai.ragent.agent.trace.AgentInputReviewContext;
import com.nageoffer.ai.ragent.framework.errorcode.BaseErrorCode;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import com.nageoffer.ai.ragent.rag.config.InputGuardProperties;
import com.nageoffer.ai.ragent.rag.core.guard.InputRisk;
import com.nageoffer.ai.ragent.rag.core.guard.InputRiskDetector;
import com.nageoffer.ai.ragent.rag.core.guard.PreviousTurn;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 【14天精读 · Day 2】Agent 提问入口安全审核器：在建会话与写消息前执行风险检测并阻断高危输入
 * <p>
 * Agent 提问入口审核：拒绝与故障都在建会话、写消息之前抛出，由调用方走启动失败的放闸路径。
 * <p>
 * 职责与上下游调用关系：
 * <ul>
 *   <li>上游：{@code AgentChatServiceImpl#streamChat} 在获取 {@code AgentRunGate} 会话锁、确认无待批卡片之后，
 *       且在调用 {@code startRun()} 建会话、写消息表之前同步调用 {@link #check}；</li>
 *   <li>下游依赖：{@link InputRiskDetector}（复用 RAG 核心模块的输入风险检测策略）、
 *       {@link AgentConversationService#findPreviousTurn}（按需读取上一轮问答用于多轮语义审查）、
 *       {@link AgentInputReviewContext}（把放行时的审核耗时传递给追踪中间件补录 {@code input_guard} span）。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍：
 * <ul>
 *   <li>为什么必须在所有写库动作之前阻断：如果先把提问落库再审核，被拒的违规原文会永久污染两处——
 *       一是会话列表会残余违规首问标题与消息记录，二是后台长期记忆抽取任务（{@code AgentMemoryLearner}）
 *       扫描消息时不区分审核状态，可能把违规内容提炼进用户长期记忆；</li>
 *   <li>为什么采用 fail-closed（故障即拒绝）：检测器抛异常时宁可返回 {@link #UNAVAILABLE_MESSAGE} 中断本次提问，
 *       也绝不放任未经审核的内容直达大模型或入库；</li>
 *   <li>为什么懒加载上一轮对话：通过 {@code Supplier<Optional<PreviousTurn>>} 延迟查库，首轮提问（{@code conversationId} 为空）
 *       或不需要上下文的检测器（如 {@code NONE} / 规则模式）可彻底省掉一次 DB 查询。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>隐私与脱敏边界：日志严禁输出用户提问原文，对外异常文案也刻意保持中性（不泄露命中规则或底层堆栈）；</li>
 *   <li>并发与线程边界：本类无可变字段，线程安全；{@link AgentInputReviewContext#set} 写入 {@code TransmittableThreadLocal}，
 *       依赖与后续流订阅在同一请求线程内同步执行的约定；</li>
 *   <li>资源释放边界：审核抛出 {@link ClientException} 或 {@link ServiceException} 后，由上游 {@code cleanupFailedStart}
 *       统一归还分布式会话锁与并发名额，不会泄漏锁资源。</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentInputGuard {

    // 命中风险时对外返回的固定中性拒答文案，不向客户端暴露具体命中的风险类别与检测规则
    public static final String BLOCKED_MESSAGE = "抱歉，这个请求我无法处理。";
    // 安全检测服务本身故障时的兜底提示，与“内容违规”区分开，引导用户稍后重试
    public static final String UNAVAILABLE_MESSAGE = "本次未能完成安全检查，请稍后重试。";

    // 可插拔的风险检测器（支持关闭、规则或模型审核）
    private final InputRiskDetector detector;
    // 用于多轮会话下按需查询上一轮问答上下文，识别跨轮诱导/越狱风险
    private final AgentConversationService conversationService;
    // 审核配置项（用于日志输出当前启用的审核类型）
    private final InputGuardProperties properties;

    /**
     * 执行提问入口审核；审核日志不记录用户提问原文。
     * <p>
     * 放行则静默返回并登记审核耗时；命中风险抛 {@link ClientException}（4xx 语义）；
     * 检测器异常抛 {@link ServiceException}（5xx 语义，fail-closed）。
     *
     * @param conversationId 客户端原样传来的会话 ID，空表示首轮，首轮不查历史
     */
    public void check(String taskId, String userId, String conversationId, String question) {
        // ① 构造上一轮问答的懒加载供给器：
        // 为什么判断客户端原样传来的 conversationId 而非新建后的 actualConversationId：
        // 首轮新会话在库里一定没有历史记录，提前短路为 Optional::empty 可避免一次无意义的数据库查询
        Supplier<Optional<PreviousTurn>> previousTurn = StrUtil.isBlank(conversationId)
                ? Optional::empty
                : () -> conversationService.findPreviousTurn(conversationId, userId);
        Instant startedAt = Instant.now();
        Set<InputRisk> risks;
        try {
            // ② 调用风险检测器；是否真正触发 previousTurn.get() 由具体检测策略按需决定
            risks = detector.detect(question, previousTurn);
        } catch (RuntimeException e) {
            // ③ 故障即拒绝（fail-closed）：安全组件不可用时严禁静默放行，转译为 5xx ServiceException 阻断流程
            record("审核失败", "未判定", startedAt, Instant.now(), taskId, userId, conversationId);
            throw new ServiceException(UNAVAILABLE_MESSAGE, e, BaseErrorCode.SERVICE_ERROR);
        }
        Instant endedAt = Instant.now();
        if (risks.isEmpty()) {
            // ④ 审核放行：记录审计日志，并把审核起止时刻暂存到线程上下文中，
            // 供后续 AgentTraceEnrichmentMiddleware 在本轮 trace 根节点下补挂 input_guard 子 span
            String riskSummary = properties.getType() == InputGuardProperties.Type.NONE ? "未检测" : "无";
            record("已放行", riskSummary, startedAt, endedAt, taskId, userId, conversationId);
            AgentInputReviewContext.set(startedAt, endedAt);
            return;
        }
        // ⑤ 命中至少一项风险：按枚举序汇总风险名称仅写入服务端审计日志，对外仅抛统一中性拒答文案
        String riskSummary = risks.stream()
                .sorted()
                .map(InputRisk::getDisplayName)
                .collect(Collectors.joining("、"));
        record("已被拦截", riskSummary, startedAt, endedAt, taskId, userId, conversationId);
        throw new ClientException(BLOCKED_MESSAGE);
    }

    /**
     * 输出统一口径的审计日志：只记判定结果、风险摘要、耗时与链路 ID，严格不落盘用户提问原文
     */
    private void record(String verdict, String riskSummary, Instant startedAt, Instant endedAt,
                        String taskId, String userId, String conversationId) {
        log.info("用户请求{}，风险：{}，审核方式：{}，耗时：{}ms，任务ID：{}，用户ID：{}，会话ID：{}",
                verdict, riskSummary, properties.getType().getDisplayName(), Duration.between(startedAt, endedAt).toMillis(),
                taskId, userId, StrUtil.blankToDefault(conversationId, "无"));
    }
}
