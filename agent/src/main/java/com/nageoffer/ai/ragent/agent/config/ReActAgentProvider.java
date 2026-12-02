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

package com.nageoffer.ai.ragent.agent.config;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.confirm.AgentConfirmDenialMiddleware;
import com.nageoffer.ai.ragent.agent.memory.AgentContextCompactionMiddleware;
import com.nageoffer.ai.ragent.agent.memory.AgentUserMemoryMiddleware;
import com.nageoffer.ai.ragent.agent.skill.AgentSkillMaskingMiddleware;
import com.nageoffer.ai.ragent.agent.state.PgAgentStateStore;
import com.nageoffer.ai.ragent.agent.tool.AgentToolBatchMiddleware;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.ResolvedCatalog;
import com.nageoffer.ai.ragent.agent.trace.AgentTraceEnrichmentMiddleware;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptResolver;
import com.nageoffer.ai.ragent.rag.core.prompt.AgentPromptSlot;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.tracing.OtelTracingMiddleware;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 【14天精读 · Day 2】主 ReActAgent 单例供给器：基于人设与工具指纹的双检锁懒重建及洋葱中间件装配中心
 * <p>
 * 主 Agent 供给器：单例复用，{@code AGENT_MAIN} 人设或工具目录变化时懒重建；
 * 会话状态在 {@link PgAgentStateStore} 中按次加载，重建不丢历史。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>上游：{@code AgentChatServiceImpl#startRun} 与 {@code startConfirmRun} 在每轮对话或确认续跑前调用 {@link #getAgent()}；</li>
 *   <li>配置与工具来源：{@link AgentPromptResolver}（读取提示词快照）、{@link AgentToolCatalog}（解析工具目录与构建 {@code Toolkit}）；</li>
 *   <li>核心运行时依赖：{@link Model}（对话模型）、{@link PgAgentStateStore}（PostgreSQL 会话状态库）、
 *       5 个核心业务中间件与 2 个可选可观测追踪中间件。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍：
 * <ul>
 *   <li>配置热生效免重启：运营在控制台改人设提示词、增删意图树 MCP 工具或启停技能后，下一次会话通过指纹比对自动重建，
 *       且单次请求内只调用一次 {@code resolveAll()} 与 {@code toolCatalog.resolve()}，避免拼出“半新半旧”撕裂实例；</li>
 *   <li>为什么重建时绝不主动 {@code close()} 旧 {@link ReActAgent} 实例：旧实例可能仍被其他并发请求用于流式 SSE 输出与工具回调，
 *       强制关闭会直接打断在途会话；而底层模型、状态库与 MCP 客户端连接池均由外层 Spring 单例管理，旧 Agent 本身不独享昂贵外部句柄，
 *       因此只需原子替换 {@code volatile cached} 引用，让旧实例在所有在途流自然结束后由 GC 回收即可；</li>
 *   <li>洋葱式中间件顺序：追踪（最外） → 长期记忆注入 → 上下文裁剪/压缩 → 拒绝文案改写 → 技能工具遮蔽 → 工具批次归组（最内），
 *       上下层严格存在数据依赖，调整顺序会导致 span 缺失耗时、遮蔽无法随压缩复位或批边界偏移。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>并发控制：使用 {@code volatile CachedAgent} + {@code synchronized (this)} 双重检查锁（DCL），
 *       配置稳定期热路径完全无锁，配置变更时仅单线程执行构建；</li>
 *   <li>状态隔离边界：{@link ReActAgent} 实例可被多会话并发复用，单个会话的历史上下文持久化在 {@link PgAgentStateStore}，
 *       单轮运行数据隔离在 {@code RuntimeContext}，因此切换实例不会串会话也不会丢历史；</li>
 *   <li>重试与恢复边界：开启 {@code enablePendingToolRecovery(true)} 修补强制停止留下的孤立 {@code tool_use}；
 *       {@code maxRetries} 默认保持 1（不重试），防止半程流失败重订阅导致前端正文重复吐出。</li>
 * </ul>
 */
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class ReActAgentProvider {

    private static final String AGENT_NAME = "RagentAI";
    // volatile 保证双检锁（DCL）下新构建的 CachedAgent 对所有读线程安全发布，防止指令重排读到半初始化对象
    private volatile CachedAgent cached;

    private final AgentPromptResolver agentPromptResolver;
    private final AgentToolCatalog toolCatalog;
    private final Model agentChatModel;
    private final PgAgentStateStore agentStateStore;
    private final AgentProperties agentProperties;
    // 以下 5 个为常驻业务中间件，按外到内依次装配进 ReActAgent
    private final AgentUserMemoryMiddleware userMemoryMiddleware;
    private final AgentContextCompactionMiddleware contextCompactionMiddleware;
    private final AgentConfirmDenialMiddleware confirmDenialMiddleware;
    private final AgentSkillMaskingMiddleware skillMaskingMiddleware;
    private final AgentToolBatchMiddleware toolBatchMiddleware;
    // 可选 OTel 追踪中间件：追踪开关关闭时容器中不存在这两个 Bean，用 ObjectProvider 安全判空挂载
    private final ObjectProvider<OtelTracingMiddleware> otelTracingMiddleware;
    private final ObjectProvider<AgentTraceEnrichmentMiddleware> traceEnrichmentMiddleware;

    /**
     * 获取当前生效的 {@link ActiveAgent}（Agent 实例 + 构建期目录快照）。
     * <p>
     * 以人设内容和工具目录签名判断重建时机：控制台修改后无需重启，下一次会话生效。
     */
    public ActiveAgent getAgent() {
        // ① 一次读全所有提示词并解析一次目录快照：
        // 为什么不分成多次调用：保证人设、知识库/记忆工具描述、工具指纹与后续 buildToolkit 使用完全同一份时间片快照，
        // 避免并发修改配置时出现“指纹是新的、Toolkit 却是旧的”导致长期不再自愈
        Map<String, String> prompts = agentPromptResolver.resolveAll();
        String persona = resolvePersona(prompts);
        ResolvedCatalog catalog = toolCatalog.resolve(prompts);

        // ② 第一次无锁检查（快路径）：绝大多数请求人设与工具指纹均未变化，零锁竞争直接复用单例
        CachedAgent current = cached;
        if (matches(current, persona, catalog)) {
            return current.activeAgent();
        }
        // ③ 慢路径加锁并二次检查（DCL）：防止配置变更瞬间多个并发请求重复构建多份 ReActAgent
        synchronized (this) {
            current = cached;
            if (matches(current, persona, catalog)) {
                return current.activeAgent();
            }

            // ④ 为什么旧实例不主动 close：在途会话仍在其上流式输出，底层 Model / StateStore / MCP 客户端均为共享单例，
            // 直接覆盖 volatile 引用后旧实例会在所有在途流结束时自动成为不可达对象，交由 GC 安全回收
            ReActAgent agent = buildAgent(persona, catalog);
            ActiveAgent activeAgent = new ActiveAgent(agent, catalog);

            cached = new CachedAgent(persona, activeAgent);
            return activeAgent;
        }
    }

    /**
     * 缓存命中判据：同时要求主系统人设文本完全一致，且工具目录指纹完全一致
     */
    private boolean matches(CachedAgent current, String persona, ResolvedCatalog catalog) {
        return current != null
                && current.persona().equals(persona)
                && current.activeAgent().catalog().fingerprint().equals(catalog.fingerprint());
    }

    /**
     * 组装全新的 {@link ReActAgent} 实例，重点固定模型参数、异常恢复开关以及由外到内的中间件洋葱链
     */
    private ReActAgent buildAgent(String persona, ResolvedCatalog catalog) {
        ReActAgent.Builder builder = ReActAgent.builder()
                .name(AGENT_NAME)
                .sysPrompt(persona)
                .model(agentChatModel)
                .toolkit(toolCatalog.buildToolkit(catalog))
                .maxIters(agentProperties.getMaxIters())
                .maxRetries(agentProperties.getMaxRetries())
                // ① 开启悬空工具调用自愈：强制停止可能留下无结果的工具调用；
                // 框架只补最后一条助手消息里的孤立调用，更早历史里的则在 PgAgentStateStore 加载时补齐
                .enablePendingToolRecovery(true)
                .stateStore(agentStateStore);
        String reasoningEffort = agentProperties.getChat().getReasoningEffort();
        if (StrUtil.isNotBlank(reasoningEffort)) {
            // ② 推理强度必须挂在 Agent 级而非 Model 默认值上：
            // 为什么：同一 Model Bean 可能还被上下文摘要与长期记忆抽取复用，挂在模型级会按字段合并进后台任务，白耗思考 Token 与耗时
            builder.generateOptions(GenerateOptions.builder().reasoningEffort(reasoningEffort.trim()).build());
        }
        // ③ 洋葱最外层（第 1–2 层）：可选可观测追踪，Otel 建根 span，Enrichment 紧贴内层往 span 补业务内容；
        // 必须包在记忆与压缩之外，整轮 span 耗时才覆盖记忆读取与上下文压缩
        otelTracingMiddleware.ifAvailable(builder::middleware);
        traceEnrichmentMiddleware.ifAvailable(builder::middleware);
        return builder
                // ④ 第 3 层：长期记忆注入——把跨会话用户画像插在系统人设与对话历史之间，
                // 让后续压缩器的前缀比对（resolvePrefix）自然把它视为前缀吸收，不参与正文压缩
                .middleware(userMemoryMiddleware)
                // ⑤ 第 4 层：上下文裁剪与摘要压缩——超阈值时就地改写上下文列表
                .middleware(contextCompactionMiddleware)
                // ⑥ 第 5 层：用户拒绝文案改写——排在压缩之后，已被压进摘要的历史拒绝结果自然跳过，只改写模型仍看得见的拒绝块
                .middleware(confirmDenialMiddleware)
                // ⑦ 第 6 层：技能工具动态遮蔽（order=0 最内层推理视图）——看到压缩后的最终消息列表，
                // 手册一旦被压缩带走，遮蔽立即复位，确保“工具与手册同进同出”
                .middleware(skillMaskingMiddleware)
                // ⑧ 第 7 层（最内层 acting）：工具批边界归组（order=0）——紧贴真实工具执行，且独立于追踪开关之外
                .middleware(toolBatchMiddleware)
                .build();
    }

    /**
     * 强校验主 Agent 系统人设：人设为空属于致命配置错误，fail-fast 拒绝构建以免模型“失忆”裸跑
     */
    private String resolvePersona(Map<String, String> prompts) {
        String persona = prompts.get(AgentPromptSlot.AGENT_MAIN.name());
        if (StrUtil.isBlank(persona)) {
            throw new IllegalStateException("Agent人设内容不允许为空");
        }
        return persona;
    }

    /**
     * 本轮取到的实例与它构建时用的目录快照，成对交出免得调用方各自再取一遍导致工具集合与前端展示名不一致
     */
    public record ActiveAgent(ReActAgent agent, ResolvedCatalog catalog) {
    }

    /**
     * Provider 内部的缓存条目：{@code persona} 与 {@code activeAgent.catalog().fingerprint()} 共同用于判断缓存是否过期
     */
    private record CachedAgent(String persona, ActiveAgent activeAgent) {
    }
}
