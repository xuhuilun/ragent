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

package com.nageoffer.ai.ragent.agent.tool;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryFlusher;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryProperties;
import com.nageoffer.ai.ragent.agent.skill.SkillLoadTool;
import com.nageoffer.ai.ragent.agent.tool.AgentMcpClients.RemoteTool;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNode;
import com.nageoffer.ai.ragent.rag.core.intent.IntentNodeRegistry;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptSlot;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkill;
import com.nageoffer.ai.ragent.rag.core.skill.AgentSkillRegistry;
import com.nageoffer.ai.ragent.rag.service.KnowledgeSearchFacade;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpTool;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【14天精读 · Day 4】Agent 工具目录与快照解析器：聚合内置工具与「意图树 ∩ MCP 执行器」交集并生成稳定指纹
 * <p>
 * 主 Agent 工具目录：固定注册 {@code search_knowledge}，按开关挂载 {@code memory_flush} 与 {@code load_skill}，
 * 并按意图树配置与远程 MCP 发现结果的交集挂载当前可用的 MCP 工具。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>上游：{@code ReActAgentProvider#getAgent} 先调 {@link #resolve(Map)} 拿到快照 {@link ResolvedCatalog}
 *       并用其 {@link ToolCatalogFingerprint} 判断缓存是否过期，过期时再把同一快照传给 {@link #buildToolkit(ResolvedCatalog)}；</li>
 *   <li>配置与发现源：{@link IntentNodeRegistry}（管理端意图树配置：工具白名单、展示名、业务描述、是否强制确认）、
 *       {@link AgentMcpClients}（已连上的远程 MCP 工具定义与客户端句柄）、{@link AgentSkillRegistry}（判断技能开关）；</li>
 *   <li>下游消费方：{@link McpToolProxy}（承载每个 {@link McpToolBinding} 执行远程调用）、
 *       {@code AgentStreamEventBridge}（读取快照里的展示名与入参中文标签渲染工具进度块和 HITL 确认卡）。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍：
 * <ul>
 *   <li>为什么取「意图树配置 ∩ MCP 服务端发现」的交集：远程 MCP 服务可能暴露大量底层能力，不能全量裸露给模型，
 *       需要意图树充当业务上架白名单与中文描述覆写层；反过来意图树配了但远程服务未上线或已下线的工具也不能盲挂，
 *       取交集后把缺失项放进 {@code unavailableToolIds} 并纳入指纹，待远程 MCP 恢复上线时指纹改变自动触发重建自愈；</li>
 *   <li>为什么维护 {@link #RESERVED_TOOL_NAMES}：AgentScope 的 {@link Toolkit} 按工具名注册会覆盖已有工具，
 *       禁用保留名可防止恶意或误配的远程 MCP 工具劫持 {@code search_knowledge} / {@code memory_flush} / {@code load_skill}；</li>
 *   <li>保守确认策略（{@code needsConfirm = confirmConfigured || !Boolean.TRUE.equals(readOnlyHint)}）：
 *       意图树勾选强制确认，或远程 MCP 未显式声明 {@code readOnlyHint=true}（包括 {@code false} 或缺省 {@code null}），
 *       一律默认走 HITL 人工确认，与 {@code McpServerConfig} 启动期强校验形成双保险；</li>
 *   <li>指纹稳定性优化：对 {@code bindings} 与 {@code unavailableToolIds} 均做字典序排序，防止集合遍历顺序抖动造成误判重建；
 *       技能只记 {@code hasSkills} 布尔值（清单逐轮由 {@link SkillLoadTool} 现读），改技能文案不触发重建。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>不可变快照：{@link ResolvedCatalog} 构造后内部集合全部通过 {@code copyOf/unmodifiableMap} 冻结，
 *       确保同一请求中指纹、Toolkit、展示名、字段标签 100% 同源且多线程只读安全；</li>
 *   <li>无状态单例：本类自身无可变成员，无数据库写事务。</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentToolCatalog {

    /**
     * 内置保留工具名集合：Toolkit 按名注册会静默覆盖，这几个名字严禁远程 MCP 工具占用，避免核心内置能力被劫持
     */
    private static final Set<String> RESERVED_TOOL_NAMES = Set.of(
            KnowledgeSearchTool.TOOL_NAME, MemoryFlushTool.TOOL_NAME, SkillLoadTool.TOOL_NAME);

    private final KnowledgeSearchFacade knowledgeSearchFacade;
    private final IntentNodeRegistry intentNodeRegistry;
    private final AgentMcpClients mcpClients;
    private final AgentMemoryProperties memoryProperties;
    private final AgentMemoryFlusher memoryFlusher;
    private final AgentSkillRegistry skillRegistry;

    /**
     * ① 解析当前可用工具并生成不可变快照；同一请求内指纹比对与 {@link Toolkit} 构建都必须从此同一快照派生，
     * 防止两次读取间配置变更导致指纹与实际挂载的工具集合错位。
     *
     * @param prompts 本轮提示词快照，由调用方一次读出
     */
    public ResolvedCatalog resolve(Map<String, String> prompts) {
        McpResolution mcp = resolveMcpTools();
        return new ResolvedCatalog(resolveKnowledgeToolDescription(prompts), resolveMemoryToolDescription(prompts),
                mcp.bindings, mcp.unavailableToolIds, skillRegistry.listEnabled());
    }

    /**
     * ② 根据目录快照构建 AgentScope {@link Toolkit}。
     * <p>
     * 为什么由技能解锁的工具也照常注册进全局 Toolkit：Toolkit 是整个 Agent 单例共享的工具全集，
     * 不同用户/会话的技能加载进度各不相同，因此不在这里摘除工具，而是全量注册后交由
     * {@code AgentSkillMaskingMiddleware} 按会话上下文逐轮动态遮蔽。
     */
    public Toolkit buildToolkit(ResolvedCatalog catalog) {
        Toolkit toolkit = new Toolkit();
        // 固定必装：知识库检索工具
        toolkit.registerAgentTool(new KnowledgeSearchTool(
                catalog.knowledgeToolDescription, knowledgeSearchFacade));
        // 按开关与提示词就绪度可选挂载：用户长期记忆整理工具
        if (catalog.memoryToolDescription != null) {
            toolkit.registerAgentTool(new MemoryFlushTool(catalog.memoryToolDescription, memoryFlusher));
        } else if (memoryProperties.isLongTermEnabled()) {
            log.warn("AGENT_MEMORY_TOOL_DESCRIPTION 提示词为空, 本次不挂载 {}", MemoryFlushTool.TOOL_NAME);
        }
        // 仅当系统存在至少一个启用技能时才挂载 load_skill，免得未用技能的场景平白多出一个无用工具
        if (catalog.hasSkills) {
            toolkit.registerAgentTool(new SkillLoadTool(skillRegistry));
        }
        // 为每个通过交集校验的远程 MCP 工具包一层 McpToolProxy（补充遮蔽复查、HITL 门控与 _meta 身份透传）
        catalog.bindings.forEach(binding -> toolkit.registerAgentTool(new McpToolProxy(binding)));
        // 为什么在这里打印告警而不是在 resolve() 里打：resolve() 每次对话都会执行，只在真正重建实例时记一次，避免刷屏日志
        catalog.unavailableToolIds.forEach(toolId ->
                log.warn("意图树配置的 MCP 工具未挂载: 服务端未发现或与内置工具重名, toolId: {}", toolId));
        return toolkit;
    }

    /**
     * 当前可用的 MCP 工具数量，用于 meta 探活接口
     */
    public int mcpToolCount() {
        return resolveMcpTools().bindings.size();
    }

    private String resolveKnowledgeToolDescription(Map<String, String> prompts) {
        String description = prompts.get(AgentPromptSlot.KNOWLEDGE_TOOL_DESCRIPTION.name());
        if (StrUtil.isBlank(description)) {
            throw new IllegalStateException("KNOWLEDGE_TOOL_DESCRIPTION 提示词不允许为空");
        }
        return description;
    }

    /**
     * 长期记忆关闭或提示词为空时返回 null，表示本次不挂载 {@code memory_flush}
     */
    private String resolveMemoryToolDescription(Map<String, String> prompts) {
        if (!memoryProperties.isLongTermEnabled()) {
            return null;
        }
        String description = prompts.get(AgentPromptSlot.AGENT_MEMORY_TOOL_DESCRIPTION.name());
        return StrUtil.isBlank(description) ? null : description;
    }

    /**
     * ③ 核心交集计算：意图树配置（业务白名单） ∩ AgentScope MCP 客户端发现的远程工具。
     * <p>
     * 远端未发现或与内置工具重名的工具记入 {@code unavailableToolIds}；
     * 一个工具只有一个节点（管理端与唯一索引共同保证），两处排序都是为了保证 {@link ToolCatalogFingerprint} 稳定，
     * 避免底层列表返回顺序变化引起无意义重建。
     */
    private McpResolution resolveMcpTools() {
        List<McpToolBinding> bindings = new ArrayList<>();
        List<String> unavailableToolIds = new ArrayList<>();
        for (IntentNode node : intentNodeRegistry.listMcpToolNodes()) {
            String toolId = node.getMcpToolId().trim();
            RemoteTool remote = mcpClients.get(toolId);
            // 远端尚未连接/已下线，或工具名撞了内置保留名 -> 拒挂并记录到不可用列表
            if (remote == null || RESERVED_TOOL_NAMES.contains(toolId)) {
                unavailableToolIds.add(toolId);
                continue;
            }
            String displayName = StrUtil.isNotBlank(node.getName()) ? node.getName() : toolId;
            bindings.add(McpToolBinding.of(toolId, displayName, node.getDescription(), node.isRequireConfirm(), remote));
        }
        // 按 toolId 排序：保证 List.equals 判指纹只看内容集合，不受数据库或 Map 遍历顺序影响
        bindings.sort(Comparator.comparing(McpToolBinding::toolId));
        unavailableToolIds.sort(Comparator.naturalOrder());
        return new McpResolution(bindings, unavailableToolIds);
    }

    private record McpResolution(List<McpToolBinding> bindings, List<String> unavailableToolIds) {
    }

    /**
     * 单个 MCP 工具的最终生效绑定，AgentScope 工具构建（{@link McpToolProxy}）与目录指纹都从这里读取同一口径。
     *
     * @param description  意图树业务描述优先；意图树描述为空时回落到 MCP 服务端原始描述
     * @param needsConfirm 意图树显式勾选需要确认，或服务端未明确声明 {@code readOnlyHint=true}（两者取或，保守拦截）
     */
    public record McpToolBinding(
            String toolId,
            String displayName,
            String description,
            Map<String, Object> inputSchema,
            boolean readOnly,
            boolean needsConfirm,
            RemoteTool remote) {

        public static McpToolBinding of(String toolId, String displayName, String description,
                                        boolean confirmConfigured, RemoteTool remote) {
            Tool definition = remote.definition();
            ToolAnnotations annotations = definition.annotations();
            Boolean readOnlyHint = annotations == null ? null : annotations.readOnlyHint();
            // 描述优先级：运营在意图树维护的中文业务口径 > MCP 服务端原生描述
            String effectiveDescription = StrUtil.isNotBlank(description)
                    ? description
                    : StrUtil.emptyIfNull(definition.description());
            return new McpToolBinding(toolId, displayName, effectiveDescription,
                    McpTool.convertMcpSchemaToParameters(definition.inputSchema(), Set.of()),
                    Boolean.TRUE.equals(readOnlyHint),
                    // 为什么写 !Boolean.TRUE.equals(readOnlyHint)：只有明确标注 readOnlyHint=true 才视作安全只读，
                    // 写工具（false）或第三方 MCP 漏标（null）一律兜底进入 HITL 人工确认；意图树亦可对只读工具额外勾选强制确认
                    confirmConfigured || !Boolean.TRUE.equals(readOnlyHint),
                    remote);
        }

        /**
         * 剔除运行时客户端句柄 {@code remote}，只保留影响模型行为与确认策略的纯值字段作为指纹元素
         */
        public McpToolFingerprint fingerprint() {
            return new McpToolFingerprint(toolId, displayName, description, inputSchema, readOnly, needsConfirm);
        }

    }

    /**
     * 不可变工具目录快照：展示名、确认卡入参标签与指纹在构造时一次算好，供同一轮请求的 Agent 构建与 SSE 桥接共享
     */
    public static final class ResolvedCatalog {

        private final String knowledgeToolDescription;

        /**
         * null 表示本次不挂载记忆整理工具
         */
        private final String memoryToolDescription;

        private final List<McpToolBinding> bindings;
        private final List<String> unavailableToolIds;

        /**
         * 有启用技能时才挂 {@code load_skill}，没配技能的接入方看不到这个工具
         */
        private final boolean hasSkills;

        // 工具编码 -> 前端展示名（如 create_order -> "提交订单"）
        private final Map<String, String> displayNames;
        // 工具编码 -> (入参字段名 -> JSON Schema title 中文标签)，用于渲染 HITL 确认卡的可读表单
        private final Map<String, Map<String, String>> fieldLabels;
        private final ToolCatalogFingerprint fingerprint;

        public ResolvedCatalog(
                String knowledgeToolDescription,
                String memoryToolDescription,
                List<McpToolBinding> bindings,
                List<String> unavailableToolIds,
                List<AgentSkill> skills) {
            this.knowledgeToolDescription = knowledgeToolDescription;
            this.memoryToolDescription = memoryToolDescription;
            this.bindings = List.copyOf(bindings);
            this.unavailableToolIds = List.copyOf(unavailableToolIds);
            this.hasSkills = !skills.isEmpty();

            Map<String, String> names = new LinkedHashMap<>();
            names.put(KnowledgeSearchTool.TOOL_NAME, KnowledgeSearchTool.DISPLAY_NAME);
            if (memoryToolDescription != null) {
                names.put(MemoryFlushTool.TOOL_NAME, MemoryFlushTool.DISPLAY_NAME);
            }
            if (hasSkills) {
                names.put(SkillLoadTool.TOOL_NAME, SkillLoadTool.DISPLAY_NAME);
            }
            Map<String, Map<String, String>> labels = new LinkedHashMap<>();
            this.bindings.forEach(binding -> {
                names.put(binding.toolId(), binding.displayName());
                labels.put(binding.toolId(), fieldLabels(binding.remote().definition().inputSchema()));
            });
            this.displayNames = Map.copyOf(names);
            this.fieldLabels = Collections.unmodifiableMap(labels);
            this.fingerprint = new ToolCatalogFingerprint(knowledgeToolDescription, memoryToolDescription,
                    this.bindings.stream().map(McpToolBinding::fingerprint).toList(),
                    this.unavailableToolIds, hasSkills);
        }

        public ToolCatalogFingerprint fingerprint() {
            return fingerprint;
        }

        /**
         * 工具展示名，未收录的返回原始名
         */
        public String displayNameOf(String toolName) {
            return displayNames.getOrDefault(toolName, toolName);
        }

        /**
         * 确认卡的入参标签（保持 schema 声明序），未收录的返回空 Map
         */
        public Map<String, String> fieldLabelsOf(String toolName) {
            return fieldLabels.getOrDefault(toolName, Map.of());
        }

        /**
         * 从 MCP 服务端 JSON Schema 提取属性 {@code title} 作为前端确认卡中文标签，用 {@link LinkedHashMap} 保持声明序
         */
        private static Map<String, String> fieldLabels(JsonSchema inputSchema) {
            if (inputSchema == null || inputSchema.properties() == null) {
                return Map.of();
            }
            Map<String, String> labels = new LinkedHashMap<>();
            inputSchema.properties().forEach((field, spec) ->
                    labels.put(field, titleOf(spec, field)));
            return Collections.unmodifiableMap(labels);
        }

        private static String titleOf(Object spec, String field) {
            return spec instanceof Map<?, ?> node && node.get("title") instanceof String title
                    && StrUtil.isNotBlank(title) ? title : field;
        }
    }

    /**
     * 工具目录指纹（基于 Java Record 值语义 {@code equals/hashCode}）：只收真正影响 {@link Toolkit} 装配的生效值。
     * <p>
     * 为什么技能只记布尔值 {@code hasSkills} 而不收技能明细：
     * {@link SkillLoadTool} 每次推理都会实时读取 {@link AgentSkillRegistry} 生成清单与枚举，改名改描述不必触发 Agent 重建；
     * 只有技能从“无”变“有”或从“有”变“无”时，才需要增删 {@code load_skill} 工具。
     */
    public record ToolCatalogFingerprint(
            String knowledgeToolDescription,
            String memoryToolDescription,
            List<McpToolFingerprint> mcpTools,
            List<String> unavailableToolIds,
            boolean hasSkills) {

        public ToolCatalogFingerprint {
            mcpTools = List.copyOf(mcpTools);
            unavailableToolIds = List.copyOf(unavailableToolIds);
        }
    }

    public record McpToolFingerprint(
            String toolId,
            String displayName,
            String description,
            Map<String, Object> inputSchema,
            boolean readOnly,
            boolean needsConfirm) {
    }
}
