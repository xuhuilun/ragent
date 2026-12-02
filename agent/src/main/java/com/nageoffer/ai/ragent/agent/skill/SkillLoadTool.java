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

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.trace.AgentToolBodyTracer;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 【14天精读 · Day 3】渐进式技能手册加载工具（{@code load_skill}）：按需披露业务流程 SOP 并触发关联工具解锁
 * <p>
 * 技能加载工具：渐进式披露的入口，技能清单挂在本工具的 {@code description} 上，正文由模型判断命中后再取。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>上游挂载：{@code AgentToolCatalog#buildToolkit} 仅在系统存在启用技能（{@code hasSkills = true}）时注册本工具；</li>
 *   <li>数据源：{@link AgentSkillRegistry} 实时提供启用技能的元数据清单与完整手册正文，后台编辑手册无需重建 Agent；</li>
 *   <li>下游联动：{@link AgentSkillMaskingMiddleware} 在每轮推理前扫描上下文中 {@link ToolResultBlock} 的 {@code metadata}，
 *       凡包含 {@link #LOADED_SKILL_METADATA_KEY} 的技能均视为已加载，其关联 {@code tool_ids} 随之下轮放行。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍（渐进式披露 Progressive Disclosure）：
 * <ul>
 *   <li>两阶段披露避免 Prompt 膨胀：把全部业务 SOP 全量塞进系统人设会白烧每轮 Token 且稀释模型注意力；
 *       本工具把轻量级“技能索引清单”放到工具描述里常驻可见，只有当用户意图命中某业务域时，模型才按需拉取完整手册正文；</li>
 *   <li>为什么解锁凭证写在 {@link ToolResultBlock} 的 {@code metadata} 而非独立会话状态：
 *       AgentScope 原生 Skill 的已激活工具组独立于消息列表，一旦上下文压缩把手册正文压成摘要，工具仍处于激活态，
 *       模型会忘记流程规矩却直接调用写工具；本设计将凭证附着在手册消息本身，手册被压缩移出上下文时标记自然消失，
 *       {@link AgentSkillMaskingMiddleware} 自动收回工具，迫使模型重读手册后再动手；</li>
 *   <li>动态清单 + JSON Schema {@code enum} 约束：每次组装工具定义时现读 {@code skillRegistry.listEnabled()}，
 *       一方面限制模型只能从合法 {@code skill_code} 中选择减少幻觉，另一方面让改名改描述实时生效而不触发 {@code ReActAgent} 重建。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>安全边界：本工具是“流程合规引导”而非权限鉴权，真正的写操作防护由 HITL 人工确认与 MCP 服务端事务校验兜底；</li>
 *   <li>线程与阻塞边界：{@link #callAsync} 将可能涉及注册表/DB 访问的 {@link #execute} 调度到 {@code Schedulers.boundedElastic()}，
 *       避免阻塞反应式事件循环线程；</li>
 *   <li>容错边界：非法参数或技能停用时不抛异常中断整轮对话，而是返回 {@code ToolResultState.ERROR}（且不写解锁标记），引导模型纠错。</li>
 * </ul>
 */
@RequiredArgsConstructor
public class SkillLoadTool implements AgentTool {

    // 保留工具名（禁止意图树 MCP 工具占用，见 AgentToolCatalog.RESERVED_TOOL_NAMES）
    public static final String TOOL_NAME = "load_skill";
    public static final String DISPLAY_NAME = "加载技能手册";

    /**
     * 解锁凭证键：加载成功的标记写在结果 {@code metadata} 上，{@link AgentSkillMaskingMiddleware} 据此放行该技能解锁的工具。
     * 为什么不靠解析输出正文判断：正文中可能出现“已加载”字样或被摘要转述，结构化 metadata 才具备精确机器可判性，且仅本工具成功路径写入。
     */
    public static final String LOADED_SKILL_METADATA_KEY = "ragent_loaded_skill";

    private static final String SKILL_CODE_PARAM = "skill_code";

    // 工具说明头部：明确告知模型两项关键协作约定——
    // ① 部分工具在加载手册后才会解锁出现，不要看到当前缺工具就直接拒答“不支持”；
    // ② 只有完整手册仍在上下文里才免重复加载；若已被压缩成摘要，摘要里提过“已加载”不算数，必须重新调用本工具
    private static final String DESCRIPTION_HEADER = """
            加载指定技能的流程手册，获取该类任务的处理步骤与注意事项。
            当前任务符合下方某项技能的适用条件时，先加载对应手册，再按手册处理。
            部分业务工具在关联手册加载后才会出现在可用工具中，不要仅凭当前工具清单判断是否支持该任务。
            上下文里还能看到所需手册的完整正文就直接照做，不重复加载；看不到了再加载，摘要里提到已加载不算。

            可用技能：""";

    private final AgentSkillRegistry skillRegistry;

    @Override
    public String getName() {
        return TOOL_NAME;
    }

    /**
     * ① 渐进式披露第一阶段：动态拼接当前所有启用技能的「编码 + 名称 + 适用条件摘要」清单。
     * <p>
     * 为什么每次调用都现读注册表而不缓存在字段里：配合 {@code ToolCatalogFingerprint}（技能只记 {@code hasSkills} 布尔值），
     * 管理端修改技能描述或增删技能时下一轮推理即可立即生效，免去重建 {@code ReActAgent}。
     */
    @Override
    public String getDescription() {
        String manifest = skillRegistry.listEnabled().stream()
                .map(skill -> "- %s（%s）：%s".formatted(
                        skill.skillCode(), skill.name(), StrUtil.emptyIfNull(skill.description())))
                .collect(Collectors.joining("\n"));
        return DESCRIPTION_HEADER + "\n" + manifest;
    }

    /**
     * ② 构造参数 JSON Schema：动态附带 {@code enum} 白名单与 {@code additionalProperties=false}，
     * 从结构化输出层面防止大模型编造不存在的 {@code skill_code}。
     */
    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> skillCode = new LinkedHashMap<>();
        skillCode.put("type", "string");
        skillCode.put("description", "技能标识，取值见本工具说明里的可用技能清单");
        List<String> codes = skillRegistry.listEnabled().stream().map(AgentSkill::skillCode).toList();
        if (!codes.isEmpty()) {
            skillCode.put("enum", codes);
        }
        return Map.of(
                "type", "object",
                "properties", Map.of(SKILL_CODE_PARAM, skillCode),
                "required", List.of(SKILL_CODE_PARAM),
                "additionalProperties", false);
    }

    /**
     * ③ 声明为只读工具：加载流程手册无任何外部业务副作用，绝不触发 HITL 人工确认弹窗
     */
    @Override
    public boolean isReadOnly() {
        return true;
    }

    /**
     * ④ 异步执行入口：纳入 {@link AgentToolBodyTracer} 追踪，并将同步查注册表操作切到弹性阻塞线程池
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return AgentToolBodyTracer.trace(this, param, () -> Mono.fromCallable(() -> execute(param))
                .subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * ⑤ 渐进式披露第二阶段：校验 {@code skill_code} 并按需拉取完整手册正文；
     * 正文调用时才从注册表取，改手册无需重建 Agent。
     */
    private ToolResultBlock execute(ToolCallParam param) {
        if (param == null) {
            return failure(null, "工具调用参数不能为空");
        }
        String toolCallId = param.getToolUseBlock() == null ? null : param.getToolUseBlock().getId();
        Object raw = param.getInput() == null ? null : param.getInput().get(SKILL_CODE_PARAM);
        String skillCode = raw instanceof String value ? value.trim() : null;
        if (StrUtil.isBlank(skillCode)) {
            return failure(toolCallId, "工具参数 skill_code 不能为空");
        }
        AgentSkill skill = skillRegistry.findByCode(skillCode);
        if (skill == null) {
            return failure(toolCallId, "技能不存在或已停用：" + skillCode + "，可用技能见本工具说明里的清单");
        }
        return success(toolCallId, skill);
    }

    /**
     * 成功加载手册：正文直接回传给模型阅读，同时在 {@code metadata} 写入 {@code ragent_loaded_skill -> skillCode}
     * 作为下一轮推理 {@link AgentSkillMaskingMiddleware} 放行关联工具的唯一凭证
     */
    private ToolResultBlock success(String toolCallId, AgentSkill skill) {
        String text = "已加载技能「" + skill.name() + "」。以下是这类任务的处理手册，接下来按它执行：\n\n"
                + StrUtil.emptyIfNull(skill.content());
        return block(toolCallId, text,
                Map.of(LOADED_SKILL_METADATA_KEY, skill.skillCode()), ToolResultState.SUCCESS);
    }

    /**
     * 失败分支：{@code metadata} 传空 Map，绝不写入解锁标记，状态置为 {@code ERROR} 供模型自纠
     */
    private ToolResultBlock failure(String toolCallId, String text) {
        return block(toolCallId, text, Map.of(), ToolResultState.ERROR);
    }

    private ToolResultBlock block(String toolCallId, String text, Map<String, Object> metadata,
                                  ToolResultState state) {
        List<ContentBlock> output = List.of(TextBlock.builder().text(text).build());
        return new ToolResultBlock(toolCallId, TOOL_NAME, output, metadata, state);
    }
}
