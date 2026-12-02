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

package com.nageoffer.ai.ragent.mcp.config;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * 【14天精读 · Day 4】MCP Server 传输层装配与启动期 {@code readOnlyHint} 强校验配置类
 * <p>
 * MCP Server 配置类：向外部 Agent 客户端暴露 {@code /mcp} Streamable HTTP 协议端点，
 * 并自动聚合容器内所有 {@link McpServerFeatures.SyncToolSpecification} 工具定义。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>工具提供方：各业务执行器（如 {@code BitOrderCreateMcpExecutor} 等）通过 {@code @Bean} 暴露 {@code SyncToolSpecification}，
 *       并统一使用 {@code McpToolAnnotations.READ_ONLY} 或 {@code McpToolAnnotations.WRITE} 声明读写语义；</li>
 *   <li>上游调用方：{@code agent} 模块的 {@code AgentMcpClients} 启动时访问 {@code /mcp} 发现工具清单，
 *       {@code AgentToolCatalog} 依据 {@code annotations.readOnlyHint()} 决定是否默认触发 HITL 人工确认；
 *       运行时 {@code McpToolProxy} 通过该端点发起 {@code callTool}。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍：
 * <ul>
 *   <li>为什么必须在启动期强校验 {@code readOnlyHint}（Fail-Fast 原则）：MCP 协议本身把 {@code annotations} 与 {@code readOnlyHint}
 *       设为可选字段；若开发者新增写工具（如下单、退款、取消订单）时漏写注解，虽然本项目客户端 {@code AgentToolCatalog}
 *       也做了“未声明 {@code true} 即需要确认”的保守兜底，但任何漏配本身都是危险信号，若未来被其他客户端接入更可能绕过审批静默执行。
 *       因此在构建 {@link McpSyncServer} 之前直接遍历全部工具并抛 {@link IllegalStateException} 阻断启动，把安全隐患消灭在上线前；</li>
 *   <li>为什么选择同步 {@code McpServer.sync} + Servlet Streamable HTTP：本服务承载的是 MyBatis-Plus / JDBC 强事务业务工具，
 *       同步模型与 Spring {@code TransactionTemplate} 天然契合，链路直观易排查。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>安全边界：本类只管协议暴露与工具读写元数据完整性门禁；用户身份由可信内网调用方通过 {@code _meta} 透传并在各执行器入口强校验；</li>
 *   <li>并发与事务边界：传输层与 {@link McpSyncServer} 均为线程安全单例，具体业务事务隔离由各工具执行器各自控制。</li>
 * </ul>
 */
@Configuration
public class McpServerConfig {

    /**
     * ① 创建基于 Servlet 的 MCP Streamable HTTP 传输提供者（承载 JSON-RPC 请求与流式响应）
     */
    @Bean
    public HttpServletStreamableServerTransportProvider transportProvider() {
        return HttpServletStreamableServerTransportProvider.builder()
                .build();
    }

    /**
     * ② 将 MCP 传输 Servlet 挂载到统一端点 {@code /mcp}，供 {@code agent} 模块的 {@code AgentMcpClients} 连接发现与调用
     */
    @Bean
    public ServletRegistrationBean<HttpServletStreamableServerTransportProvider> mcpServlet(
            HttpServletStreamableServerTransportProvider transportProvider) {
        return new ServletRegistrationBean<>(transportProvider, "/mcp");
    }

    /**
     * ③ 收集 Spring 容器中所有 MCP 工具规范并构建同步服务器；构建前先过 {@link #requireReadOnlyHint} 启动期强校验门禁
     */
    @Bean
    public McpSyncServer mcpServer(HttpServletStreamableServerTransportProvider transportProvider,
                                   List<McpServerFeatures.SyncToolSpecification> toolSpecs) {
        // 启动期 Fail-Fast 门禁：任一工具漏标 readOnlyHint 直接阻断应用启动
        requireReadOnlyHint(toolSpecs);
        return McpServer.sync(transportProvider)
                .serverInfo("ragent-mcp-server", "0.0.1")
                .tools(toolSpecs)
                .build();
    }

    /**
     * 工具必须自报是读还是写：调用方（{@code AgentToolCatalog}）按 {@code readOnlyHint} 决定要不要拦下来让用户确认。
     * <p>
     * 为什么一次收齐全部 {@code undeclared} 再抛异常而不是遇到第一个就抛：
     * 启动报错一次列清所有漏标工具名，开发者无需修一个重启一次；包级可见 {@code static} 也便于单元测试直接验证门禁逻辑。
     */
    static void requireReadOnlyHint(List<McpServerFeatures.SyncToolSpecification> toolSpecs) {
        List<String> undeclared = toolSpecs.stream()
                .filter(spec -> spec.tool().annotations() == null
                        || spec.tool().annotations().readOnlyHint() == null)
                .map(spec -> spec.tool().name())
                .toList();
        if (!undeclared.isEmpty()) {
            throw new IllegalStateException(
                    "以下 MCP 工具未声明 readOnlyHint，请在 annotations 里显式写明只读或写操作: " + undeclared);
        }
    }
}
