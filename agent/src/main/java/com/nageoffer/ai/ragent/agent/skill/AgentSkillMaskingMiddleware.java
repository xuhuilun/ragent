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

package com.nageoffer.ai.ragent.agent.skill;

import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 【14天精读 · Day 3】技能工具动态遮蔽中间件：基于上下文差集 {@code G - L} 隐藏未解锁工具并与压缩联动收回
 * <p>
 * 技能工具遮蔽：手册加载前不让模型看到那些不看手册就会办错的工具，避免绕过前置步骤直接动手。
 * <p>
 * 技能的 {@code tool_ids} 是「加载后才解锁的工具」，不是「正文会用到的工具」，正文按名字引用任何工具都不受影响。
 * 记 {@code G} 为所有启用技能 {@code tool_ids} 的并集、{@code L} 为上下文里已加载技能 {@code tool_ids} 的并集，
 * 本轮遮蔽 = {@code G - L}：不在任何 {@code tool_ids} 里的工具始终可见，一个工具可挂多份手册，任一加载即放行。
 * <p>
 * 解锁只认上下文里的 {@code load_skill} 结果，手册被压缩带走时工具一并收回；
 * 遮蔽只管工具可见性，不替代操作确认与业务校验。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>装配位置：{@code ReActAgentProvider#buildAgent} 将本中间件排在 {@code AgentUserMemoryMiddleware}、
 *       {@code AgentContextCompactionMiddleware}、{@code AgentConfirmDenialMiddleware} 之后，且 {@link #order()} 返回 {@code 0}；</li>
 *   <li>上游凭证来源：{@link SkillLoadTool} 加载成功后在 {@link ToolResultBlock#getMetadata()} 中写入
 *       {@link SkillLoadTool#LOADED_SKILL_METADATA_KEY}；</li>
 *   <li>下游执行复查：{@code McpToolProxy#checkPermissions} 与 {@code McpToolProxy#callAsync} 从 {@link RuntimeContext}
 *       读取 {@link #MASKED_TOOLS_ATTRIBUTE}，拦截模型凭历史记忆或幻觉强行调用被遮蔽工具的行为。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍：
 * <ul>
 *   <li>为什么 {@code order() = 0} 排在最内层就能在上下文压缩后自动收回工具：
 *       外层 {@code AgentContextCompactionMiddleware} 先对超长上下文执行摘要压缩并替换 {@code input.messages()}；
 *       本中间件在最内层拿到的正是“即将送往大模型的最终消息列表”。一旦旧的 {@code load_skill} 结果消息被压缩成摘要移出列表，
 *       摘要文本里不再带有 {@code ToolResultBlock} 及其 {@code ragent_loaded_skill} 元数据，{@link #loadedSkillCodes}
 *       便不再识别该技能，{@code L} 缩小导致 {@code G - L} 立刻把关联工具重新纳入遮蔽集——天然实现“手册在则工具开、手册走则工具收”；</li>
 *   <li>为什么异常时选择 fail-open（按全量工具推理）而非阻断对话：技能遮蔽是“引导模型遵守业务 SOP”的工程护栏，
 *       高危写操作仍有 HITL 人工确认与 MCP 服务端事务兜底，注册表偶发异常不应拖垮整轮主对话。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>并发安全：本中间件为无状态 Spring 单例，单轮计算结果寄存在会话隔离的 {@link RuntimeContext} 中而非成员变量，
 *       高并发多会话完全隔离；</li>
 *   <li>迭代一致性：每次 {@link #onReasoning} 都会覆写 {@link #MASKED_TOOLS_ATTRIBUTE}（即便为空集），
 *       保证同一轮 ReAct 循环里第 1 步加载手册后、第 2 步推理与执行立即同步解锁。</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentSkillMaskingMiddleware implements MiddlewareBase {

    /**
     * 本次推理算出的遮蔽工具集合寄存在调用上下文里，供 {@code McpToolProxy} 在权限判定与工具执行前复查同一份结论
     */
    public static final String MASKED_TOOLS_ATTRIBUTE = "ragent_masked_tools";

    private final AgentSkillRegistry skillRegistry;

    /**
     * 排在最内层（{@code order = 0}），确保 {@link #onReasoning} 看到的是经过记忆注入、上下文压缩与拒绝文案改写后的最终消息列表。
     * <p>
     * 为什么必须晚于 {@code AgentContextCompactionMiddleware} 执行：
     * 只有先压缩再算遮蔽，当 {@code load_skill} 手册消息被压缩移出上下文时，本层才能立刻感知并收回对应工具。
     */
    @Override
    public int order() {
        return 0;
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext runtimeContext, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        Set<String> masked;
        try {
            // ① 基于“最终送往模型的消息列表”实时计算本轮应遮蔽的工具差集 G - L
            masked = maskedTools(input.messages());
        } catch (Exception e) {
            // ② 异常 fail-open：技能遮蔽异常不阻断主流程，退回全量工具推理并记告警（写操作仍受 HITL 与业务校验保护）
            log.warn("技能遮蔽计算异常, 本轮按全量工具推理", e);
            return next.apply(input);
        }
        // ③ 把本轮最新遮蔽集覆写进 RuntimeContext（即便为空集也要写入，清掉上一次迭代遗留的旧遮蔽集），
        // 供下游 McpToolProxy 拦截“模型凭幻觉或旧记忆硬调未解锁工具”的绕过企图
        if (runtimeContext != null) {
            runtimeContext.put(MASKED_TOOLS_ATTRIBUTE, masked);
        }
        if (masked.isEmpty()) {
            return next.apply(input);
        }
        // ④ 从发往大模型的 ToolSchema 列表中剔除被遮蔽工具，仅修改本轮推理视图，不改动全局单例 Toolkit
        List<ToolSchema> tools = input.tools().stream()
                .filter(tool -> !masked.contains(tool.getName()))
                .toList();
        return next.apply(new ReasoningInput(input.messages(), tools, input.options()));
    }

    /**
     * 计算差集 {@code G - L}。
     *
     * @return 需遮蔽的工具 ID 集合
     */
    private Set<String> maskedTools(List<Msg> messages) {
        List<AgentSkill> skills = skillRegistry.listEnabled();
        if (skills.isEmpty()) {
            return Set.of();
        }
        // ① 提取当前模型可见上下文中仍存留的已加载技能编码集合
        Set<String> loaded = loadedSkillCodes(messages);
        // ② 构造全集 G：收集所有启用技能声明的“加载后解锁”工具 ID 并集（未挂载到任何技能的工具不入 G，始终可见）
        // 全部解锁工具减去已加载手册解锁的：一个工具挂在多份手册下时，任一手册已加载即放行
        Set<String> masked = skills.stream()
                .flatMap(skill -> skill.toolIds().stream())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        // ③ 执行差集 G - L：遍历上下文中已加载的技能，将其关联工具从遮蔽集合中逐一移除（解锁放行）
        skills.stream()
                .filter(skill -> loaded.contains(skill.skillCode()))
                .forEach(skill -> skill.toolIds().forEach(masked::remove));
        return masked;
    }

    /**
     * 从最终上行上下文里捡出已加载的技能编码集合；
     * 标记仅由 {@link SkillLoadTool} 加载成功时写在结果 {@code metadata} 上。
     * <p>
     * 为什么不认文本内容而只认 {@link ToolResultBlock#getMetadata()}：
     * 上下文被压缩成摘要后，原来的 {@link ToolResultBlock} 已被替换成普通文本摘要，不再携带该 metadata 键，
     * 从而精准实现“手册一离场，解锁立刻失效”。
     */
    private static Set<String> loadedSkillCodes(List<Msg> messages) {
        Set<String> loaded = new HashSet<>();
        for (Msg msg : messages) {
            for (ToolResultBlock result : msg.getContentBlocks(ToolResultBlock.class)) {
                if (result.getMetadata().get(SkillLoadTool.LOADED_SKILL_METADATA_KEY) instanceof String code) {
                    loaded.add(code);
                }
            }
        }
        return loaded;
    }
}
