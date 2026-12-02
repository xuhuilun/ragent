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

import com.nageoffer.ai.ragent.agent.skill.AgentSkillMaskingMiddleware;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import com.nageoffer.ai.ragent.agent.trace.AgentToolBodyTracer;
import com.nageoffer.ai.ragent.framework.cancellation.TaskCancellation;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpContentConverter;
import io.agentscope.core.tool.mcp.McpMeta;
import io.agentscope.core.tool.mcp.McpTool;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 【14天精读 · Day 4】远程 MCP 工具代理：串联技能二次防线、HITL 确认门控与用户身份 {@code _meta} 透传
 * <p>
 * 代理远程 MCP 工具调用，复用 AgentScope {@link McpTool} 的连接、Schema 与结果转换，并补充本项目的四项核心执行治理规则：
 * <ul>
 *   <li>技能遮蔽二次校验（防止模型凭前文记忆或幻觉强行调用尚未解锁的受控工具）；</li>
 *   <li>HITL 人工确认门控（{@link #checkPermissions}）；</li>
 *   <li>用户身份通过 MCP 协议带外字段 {@code _meta} 透传，严禁把 {@code userId} 放进模型可操控的工具参数；</li>
 *   <li>用户取消（{@code INTERRUPTED}）与远程异常（{@code ERROR}）严格分流，并隐藏底层异常细节。</li>
 * </ul>
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>上游装配：{@link AgentToolCatalog#buildToolkit} 为每个 {@link McpToolBinding} 构造一个本代理并注册进 {@code Toolkit}；</li>
 *   <li>上下文协作：{@link AgentSkillMaskingMiddleware} 在推理前写入 {@code ragent_masked_tools}；
 *       {@code AgentChatServiceImpl#buildRuntimeContext} 写入 {@link McpMeta}（携带 {@code com.nageoffer.ragent/userId}）；</li>
 *   <li>下游执行：通过 {@link McpClientWrapper#callTool(String, Map, Map)} 跨进程调用 {@code mcp-server} 的 {@code /mcp} 端点，
 *       对端执行器（如 {@code BitOrderCreateMcpExecutor}）经 {@code McpToolResults.userId(request)} 取出登录身份。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍：
 * <ul>
 *   <li>为什么被遮蔽工具在 {@link #checkPermissions} 里反而不触发 {@code ask}：
 *       如果模型绕过遮蔽硬调了一个需要人工确认的写工具，绝不能直接向用户弹出确认卡片让用户审批一个“模型根本没读手册就乱填参数的调用”；
 *       因此 {@code checkPermissions} 对被遮蔽工具先放行到 {@link #callAsync}，由 {@code callAsync} 入口直接本地短路报错并指引模型先调 {@code load_skill}；</li>
 *   <li>为什么用户身份走 {@code _meta} 而不是工具参数：工具入参完全由 LLM 生成，放在入参里极易遭受 Prompt 注入伪造他人 {@code userId} 或模型幻觉填错；
 *       走服务端注入 {@link RuntimeContext} 再透传到 MCP {@code _meta}，彻底把身份凭据移出模型控制面。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>身份信任边界：{@code _meta} 身份透传仅适用于可信内部服务间调用链（{@code agent -> mcp-server}），不作为公网开放认证凭据；</li>
 *   <li>并发安全：本代理对象随 {@code ReActAgent} 单例被多会话并发复用，实例字段 {@code needsConfirm}、{@code client} 均不可变，
 *       所有会话态数据（遮蔽集、用户 {@code McpMeta}、事实源）均按次从 {@link RuntimeContext} 读取，线程安全。</li>
 * </ul>
 */
@Slf4j
public class McpToolProxy extends McpTool {

    // 远程调用失败时的中性兜底文案，防止把内网地址、SQL 或堆栈信息泄露进模型上下文
    private static final String CALL_FAILED_MESSAGE = "工具调用失败，请稍后重试";
    // 技能遮蔽二次拦截时的纠偏文案，明确指示模型先通过 load_skill 加载对应手册
    private static final String MASKED_TOOL_MESSAGE = "该工具尚未解锁。请根据当前任务，从 load_skill 的技能清单中选择并加载对应手册，再调用此工具。";
    // 是否需要 HITL 人工确认（由 AgentToolCatalog 综合意图树配置与服务端 readOnlyHint 判定）
    private final boolean needsConfirm;
    // 底层 MCP 客户端句柄，用于显式携带 _meta 发起 callTool
    private final McpClientWrapper client;

    public McpToolProxy(McpToolBinding binding) {
        super(binding.toolId(), binding.description(), binding.inputSchema(),
                binding.remote().definition().outputSchema(), binding.remote().client(), null,
                binding.remote().client().getName(), binding.readOnly());
        this.needsConfirm = binding.needsConfirm();
        this.client = binding.remote().client();
    }

    /**
     * ① HITL 权限确认门控：在 AgentScope 准备执行工具前回调，决定直接放行（{@code allow}）还是挂起等用户确认（{@code ask}）。
     * <p>
     * 为什么使用 {@code Mono.deferContextual} 并在被遮蔽时跳过 {@code ask}：
     * <ul>
     *   <li>{@code checkPermissions} 签名本身不直接传 {@link RuntimeContext}，需从 Reactor 订阅上下文中按 {@link AgentBase#RUNTIME_CONTEXT_KEY} 取回；</li>
     *   <li>当工具处于本轮技能遮蔽集合中（{@code isMasked(runtime) == true}）时，故意返回 {@code allow} 而不弹确认卡，
     *       让调用落入 {@link #callAsync} 入口立刻短路返回「尚未解锁」错误，不拿未经手册校验的脏调用去打扰用户。</li>
     * </ul>
     */
    @Override
    public Mono<PermissionDecision> checkPermissions(Map<String, Object> toolInput, PermissionContextState context) {
        return Mono.deferContextual(view -> {
            RuntimeContext runtime = view.getOrDefault(AgentBase.RUNTIME_CONTEXT_KEY, null);
            boolean ask = needsConfirm && !(runtime != null && isMasked(runtime));
            return Mono.just(ask
                    ? PermissionDecision.ask("该操作执行前需要你确认")
                    : PermissionDecision.allow("该工具无需执行前确认"));
        });
    }

    /**
     * ② 代理执行远程 MCP 工具：先执行技能遮蔽二次拦截，再透传用户 {@code _meta} 发起远程调用并统一收口状态与异常
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Optional<RuntimeContext> context = Optional.ofNullable(param.getRuntimeContext());
        // ① 技能遮蔽第二道防线（执行前复查）：
        // 即使模型在推理时“看不到”该工具 Schema，仍可能靠多轮记忆或幻觉强行输出 tool_use；
        // 在真正发起任何远程调用前直接短路拦截，记录 SHORT_CIRCUIT_MASKED 观测事实并返回纠偏 ERROR
        if (context.map(this::isMasked).orElse(false)) {
            String callId = Optional.ofNullable(param.getToolUseBlock())
                    .map(ToolUseBlock::getId)
                    .orElse(null);
            AgentToolExecutionFacts facts = AgentToolExecutionFacts.from(param.getRuntimeContext());
            if (facts != null) {
                facts.markShortCircuit(callId, AgentToolExecutionFacts.SHORT_CIRCUIT_MASKED, null);
            }
            return Mono.just(ToolResultBlock.builder()
                    .id(callId)
                    .name(getName())
                    .output(TextBlock.builder().text(MASKED_TOOL_MESSAGE).build())
                    .state(ToolResultState.ERROR)
                    .build());
        }
        // ② 包裹工具体观测追踪（记录工具真实起止耗时与出入参），并透传带外身份元数据发起远程 MCP 调用
        return AgentToolBodyTracer.trace(this, param, () -> {
            // 从 RuntimeContext 取出服务端预先注入的 McpMeta（含 com.nageoffer.ragent/userId），
            // 全程绕开模型生成的 param.getInput()，确保调用者身份不可伪造
            Map<String, Object> meta = context.map(ctx -> ctx.get(McpMeta.class))
                    .map(McpMeta::entries)
                    .orElseGet(Map::of);
            // ③ 延迟到订阅时再发起远程 HTTP Streamable 调用，并借 AgentScope 内置转换器把 MCP CallToolResult 转为 ToolResultBlock
            return Mono.defer(() -> client.callTool(getName(), param.getInput(), meta))
                    .map(McpContentConverter::convertCallToolResult)
                    // ④ 规范化成功态：部分转换结果未显式定终态时默认带 RUNNING，这里统一收敛为 SUCCESS
                    .map(result -> result.getState() == ToolResultState.RUNNING
                            ? result.withState(ToolResultState.SUCCESS) : result)
                    // ⑤ 异常分类兜底：用户主动点停止或断连取消 -> INTERRUPTED；真实网络/服务端异常 -> 记详尽错误日志并向模型返回脱敏 ERROR
                    .onErrorResume(e -> {
                        if (TaskCancellation.isCancellation(e)) {
                            return Mono.just(ToolResultBlock.text("用户已停止，本次工具调用未完成")
                                    .withState(ToolResultState.INTERRUPTED));
                        }
                        log.error("MCP 工具调用异常, toolId={}", getName(), e);
                        return Mono.just(ToolResultBlock.error(CALL_FAILED_MESSAGE));
                    });
        });
    }

    /**
     * 检查当前工具名是否存在于本轮推理中间件登记的遮蔽集合中
     */
    private boolean isMasked(RuntimeContext context) {
        Object masked = context.get(AgentSkillMaskingMiddleware.MASKED_TOOLS_ATTRIBUTE);
        return masked instanceof Set<?> tools && tools.contains(getName());
    }
}
