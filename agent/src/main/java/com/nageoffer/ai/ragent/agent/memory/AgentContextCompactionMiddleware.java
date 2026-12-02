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

package com.nageoffer.ai.ragent.agent.memory;

import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.memory.AgentContextTrimmer.TrimResult;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 【14天精读 · Day 11】记忆接线点：推理前按双阈值防线裁剪/压缩上下文，并同步发往模型的上行列表
 * <p>
 * 1. 本文件职责：
 *    作为 AgentScope 推理链上的上下文瘦身总入口，在每次模型推理前根据当前会话字符体量决定走哪一层防线：
 *    - 第一道防线（50% 水位）：调用 {@link AgentContextTrimmer} 做白名单工具结果裁剪，纯内存零 IO、不改消息条数；
 *    - 第二道防线（80% 水位）：调用 {@link AgentContextCompactor} 在安全切点之前做前缀摘要压缩，缩减消息条数；
 *    并将对 {@code state.contextMutable()} 的就地修改，精确同步到本轮即将上行给大模型的 {@link ReasoningInput}。
 * <p>
 * 2. 上下游调用关系：
 *    - 上游装配：由 {@code ReActAgentProvider#buildAgent} 挂在 {@code AgentUserMemoryMiddleware} 之后、
 *      {@code AgentConfirmDenialMiddleware} 与 {@code AgentSkillMaskingMiddleware} 之前。
 *      这个顺序很关键：长期记忆块先插在人设与会话之间（自然落入 {@code prefix}），压缩之后确认拒绝改写和技能手册遮蔽能感知被压走的历史。
 *    - 下游协作：依赖 {@link AgentContextTrimmer}（50% 白名单工具裁剪）、{@link AgentContextCompactor}（80% 摘要压缩）
 *      与 {@link AgentMemoryProperties}（所有水位均从 {@code contextWindowChars} 按固定比例派生）。
 * <p>
 * 3. 解决的痛点与设计取舍：
 *    - 痛点：RAG 检索（如 {@code search_knowledge}）返回大量正文，几轮工具调用就能撑爆上下文窗口，拉高首字延迟与成本；
 *      但如果每次超限都直接调 LLM 做摘要，既慢又有损。
 *    - 取舍：分层治水——过半先低成本裁剪过老的白名单工具结果（保留 {@code ToolUse / ToolResult} 配对与原入参，模型需要时可重查）；
 *      裁剪仍顶不住、越过 80% 才在「新用户轮起点」触发同步摘要（留 20% 余量给摘要调用本身）；且任何压缩失败都能无损退回裁剪态。
 * <p>
 * 4. 并发、线程与失败退化边界：
 *    - 实例被单例 {@code ReActAgent} 共享，自身无可变会话字段，会话状态按次从 {@link RuntimeContext} 解析；
 *    - 50% 裁剪纯内存执行，不切线程；80% 压缩包含最长 120s 的同步摘要模型调用与审计落库，必须用
 *      {@code Schedulers.boundedElastic()} 切离 Reactor 推理线程，防止堵死事件循环；
 *    - 失败兜底逐级退化：压缩失配/返回 false/抛异常 → 退回 50% 工具裁剪 → 裁剪再异常 → 透传原列表，绝不阻断主对话。
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentContextCompactionMiddleware implements MiddlewareBase {

    /**
     * 第一道防线（50% 水位）：零 IO 白名单工具结果裁剪器，保留工具配对只替换旧正文
     */
    private final AgentContextTrimmer trimmer;

    /**
     * 第二道防线（80% 水位）：安全切点会话摘要压缩器，调用模型把早期原文压成单条摘要
     */
    private final AgentContextCompactor compactor;

    /**
     * 会话记忆工程预算与开关配置（50% 裁剪门、80% 压缩门、20% 原文保留段、摘要运维总开关）
     */
    private final AgentMemoryProperties memoryProperties;

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        // 为什么用 Flux.defer：把读取 AgentState 与触发裁剪/压缩延迟到真正订阅执行时，避免组装管线阶段读到旧状态
        return Flux.defer(() -> dispatch(agent, context, input, next));
    }

    /**
     * 单次推理前的分发入口：决定走「80% 异步切线程压缩」还是「50% 就地同步裁剪」
     */
    private Flux<AgentEvent> dispatch(Agent agent, RuntimeContext context, ReasoningInput input,
                                      Function<ReasoningInput, Flux<AgentEvent>> next) {
        // ① 取出当前会话的可变历史消息列表（区别于 input.messages()，这里不含人设 SYSTEM 与长期记忆块前缀）
        AgentState state = RuntimeContext.resolveAgentState(context, agent);
        List<Msg> messages = state.contextMutable();
        // ② 达到 80% 压缩条件时走压缩链路（内部已切到 boundedElastic），完成后再把新 ReasoningInput 交给下游推理
        if (shouldCompact(messages)) {
            return compact(messages, input, context).flatMapMany(next);
        }
        // ③ 未达压缩条件（或正在 ReAct 工具循环中途）时，走 50% 纯内存白名单工具结果裁剪，零额外线程切换
        return next.apply(trimToolResults(messages, input, context));
    }

    /**
     * 摘要启用且末条为用户消息、超过压缩水位（默认 80%）时才尝试压缩
     */
    private boolean shouldCompact(List<Msg> messages) {
        // 为什么要求末条必须是 MsgRole.USER：
        // ReAct 一轮内可能经历多次 ASSISTANT(ToolUse) -> TOOL(ToolResult) 循环，末条为 TOOL 时正处于工具推演中途；
        // 把压缩严格限制在「新一轮用户提问刚进来」的边界，既避免在工具调用间隙额外卡顿首字，也天然避开未闭合的工具对
        if (!memoryProperties.isSummaryEnabled()
                || messages.isEmpty() || messages.get(messages.size() - 1).getRole() != MsgRole.USER) {
            return false;
        }
        // 使用全局统一字符口径（AgentContextChars，与链路追踪同口径）对照 80% 压缩触发门
        return AgentContextChars.total(messages) > memoryProperties.resolveCompactTriggerChars();
    }

    /**
     * 校验消息引用后压缩，同步模型调用切到 boundedElastic，失败一律安全退回 50% 工具结果裁剪态
     */
    private Mono<ReasoningInput> compact(List<Msg> messages, ReasoningInput input, RuntimeContext context) {
        // ① 先做前缀对齐校验：分离出人设 SYSTEM + 长期记忆块等框架前缀，确认 state 历史确实是上行列表的精确后缀
        List<Msg> prefix = resolvePrefix(input.messages(), messages);
        if (prefix == null) {
            // 为什么失配就放弃压缩：若外层中间件往尾部插了消息或替换了引用，强行 rebuild 会丢消息或破坏顺序，退回裁剪更安全
            log.warn("上行列表与上下文对不上, 本轮不压缩, 上行: {}, 上下文: {}", input.messages().size(), messages.size());
            return Mono.just(trimToolResults(messages, input, context));
        }
        // ② 切到 boundedElastic 执行阻塞摘要调用与审计落库，避免占死 Reactor 推理线程
        // ③ 压缩成功（返回 true）则按「prefix + 压缩后 messages」重建上行列表；
        //    压缩跳过或摘要失败（返回 false，此时原 messages 未被改动）则当场退回 50% 工具裁剪态
        return Mono.fromCallable(() -> compactor.compactInPlace(messages, context)
                        ? rebuild(input, messages, prefix)
                        : trimToolResults(messages, input, context))
                .subscribeOn(Schedulers.boundedElastic())
                // ④ 即便压缩过程抛出未预期异常，也不让主对话报错，同样安全退回 50% 工具结果裁剪态
                .onErrorResume(e -> {
                    log.warn("上下文压缩异常, 本轮退回工具结果裁剪, sessionId: {}", context.getSessionId(), e);
                    return Mono.fromCallable(() -> trimToolResults(messages, input, context));
                });
    }

    /**
     * 按 50% 裁剪水位清理白名单内的旧工具结果并同步推理输入，异常时返回原输入
     */
    private ReasoningInput trimToolResults(List<Msg> messages, ReasoningInput input, RuntimeContext context) {
        try {
            // ① 就地裁剪 state.contextMutable()：仅把超出保护区（本轮/未闭合/最近 2 个已完成循环）且命中白名单的工具正文换成短占位
            //    ToolUseBlock 与 ToolResultBlock 的 id/name/metadata/state 完整保留，绝不破坏工具配对，也不增减消息条数
            TrimResult result = trimmer.trimInPlace(messages);
            if (!result.changed()) {
                return input;
            }
            // ② 同步上行列表：result.replacements() 是 IdentityHashMap（按对象引用匹配），
            //    只把命中的旧 Msg 换成新 Msg，前缀人设、记忆块及未改动的历史消息全部原样保留
            List<Msg> trimmedMessages = input.messages().stream()
                    .map(msg -> result.replacements().getOrDefault(msg, msg))
                    .toList();
            return new ReasoningInput(trimmedMessages, input.tools(), input.options());
        } catch (Exception e) {
            // 兜底：裁剪属于优化手段，任何异常都只记告警并透传原列表，绝不阻断正常推理
            log.warn("上下文裁剪异常, 本轮按原列表推理, sessionId: {}", context.getSessionId(), e);
            return input;
        }
    }

    /**
     * 按引用逐条比对，取出上行列表头部的框架前缀；失配返回 null
     */
    private List<Msg> resolvePrefix(List<Msg> inputMessages, List<Msg> messages) {
        // ① 计算头部前缀长度（通常为系统人设 SYSTEM + AgentUserMemoryMiddleware 注入的长期记忆块）
        int offset = inputMessages.size() - messages.size();
        if (offset < 0) {
            return null;
        }
        // ② 为什么用 != 按对象引用比对而非 equals：
        //    确认上行列表尾部与 state.contextMutable() 指向同一批未篡改的 Msg 实例；
        //    一旦有外层中间件尾插或改写了其中某条消息，引用立刻失配，避免后续 rebuild 静默覆盖外层中间件的改动
        for (int i = 0; i < messages.size(); i++) {
            if (inputMessages.get(offset + i) != messages.get(i)) {
                return null;
            }
        }
        // ③ 复制一份不可变前缀快照，供异步压缩完成后拼接重建
        return List.copyOf(inputMessages.subList(0, offset));
    }

    /**
     * 压缩改了消息条数（早期多条被折叠成 1 条摘要消息），无法做一对一替换，需按「前缀 + 压缩后历史」整段重建上行列表
     */
    private ReasoningInput rebuild(ReasoningInput input, List<Msg> messages, List<Msg> prefix) {
        List<Msg> rebuilt = new ArrayList<>(prefix.size() + messages.size());
        rebuilt.addAll(prefix);
        rebuilt.addAll(messages);
        return new ReasoningInput(rebuilt, input.tools(), input.options());
    }
}
