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

package com.nageoffer.ai.ragent.agent.controller;

import com.nageoffer.ai.ragent.agent.config.AgentProperties;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.controller.request.ConfirmRequest;
import com.nageoffer.ai.ragent.agent.service.AgentChatService;
import com.nageoffer.ai.ragent.framework.convention.Result;
import com.nageoffer.ai.ragent.framework.validation.ChatQuestion;
import com.nageoffer.ai.ragent.framework.web.Results;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 【14天精读 · Day 2】Agent 模式 HTTP/SSE 入口控制器：承接流式对话、人工确认续跑与主动停止三条核心链路
 * <p>
 * Agent 对话入口，仅 {@code ragent.engine.type=agent} 时注册；RAG v3 接口不受影响。
 * <p>
 * 职责与三条接口分工：
 * <ul>
 *   <li>{@code GET /agent/v1/chat}：发起首问或续问的流式 SSE 入口，透传提问文本与可选会话 ID；</li>
 *   <li>{@code POST /agent/v1/chat/confirm}：HITL（Human-in-the-Loop）人工确认续跑入口，仅接收
 *       {@code conversationId/messageId/approved} 并继续通过 SSE 推回后续工具结果与总结；</li>
 *   <li>{@code POST /agent/v1/stop}：带外控制面接口，凭 {@code meta} 事件下发的 {@code taskId}
 *       触发服务端中断当前生成与在途工具流。</li>
 * </ul>
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>上游：前端 {@code AgentChatPage}（经由 {@code EngineGate} 在 {@code engineType=agent} 时挂载）；</li>
 *   <li>下游：{@link AgentChatService}（实现类 {@code AgentChatServiceImpl}）承担并发闸门、入口审核、
 *       ReAct 流式编排、卡片结算与任务取消；{@link AgentProperties} 提供统一 SSE 超时时长。</li>
 * </ul>
 * <p>
 * 痛点与设计取舍：
 * <ul>
 *   <li>双引擎零冲突隔离：借助 {@link ConditionalOnAgentEngine} 条件装配，Workflow 模式下不注册本控制器，
 *       保证既有 RAG v3 接口完全不受干扰；</li>
 *   <li>薄 Controller 设计：本类只负责创建 {@link SseEmitter} 与基础入参校验，不直接处理锁、审核或异常收尾，
 *       确保异步流生命周期全部收口在 {@code AgentChatServiceImpl} 内统一管理。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>身份安全：三条接口均不接受前端传入 {@code userId}，登录身份统一从上游鉴权拦截器写入的 {@code UserContext} 读取；</li>
 *   <li>防篡改边界：{@code /confirm} 只收布尔值 {@code approved}，不收工具名与入参，真正执行参数由服务端从状态存储重读；</li>
 *   <li>并发与超时边界：每个请求独立创建 {@link SseEmitter}，超时与断连回收回调在服务层绑定；本类无数据库事务。</li>
 * </ul>
 */
@RestController
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentChatController {

    // 核心对话编排服务，承接提问、确认续跑与取消三条业务流
    private final AgentChatService agentChatService;
    // 统一配置项，这里仅读取 sseTimeoutMs 控制 SSE 长连接最大存活时长
    private final AgentProperties agentProperties;

    /**
     * ① 流式对话主入口（首问 / 多轮续问）
     * <p>
     * 为什么使用 GET + {@code text/event-stream}：原生兼容浏览器 {@code EventSource} 协议，
     * 同时对 {@code question} 挂载 {@link ChatQuestion} 注解在进入服务层前挡住空串与超长输入。
     */
    @GetMapping(value = "/agent/v1/chat", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chat(@RequestParam @ChatQuestion String question,
                           @RequestParam(required = false) String conversationId) {
        // 创建 SSE 发射器并立即交给服务层异步推流；若启动前校验/审核抛异常，由全局异常处理器接管
        SseEmitter emitter = new SseEmitter(agentProperties.getSseTimeoutMs());
        agentChatService.streamChat(question, conversationId, emitter);
        return emitter;
    }

    /**
     * ② HITL 人工确认续跑入口（批准或拒绝写操作后恢复 ReAct 循环）
     * <p>
     * 为什么确认接口也要返回 {@link SseEmitter}：用户点击“同意”后，后端会真正执行远程写工具并让模型基于执行结果
     * 继续推理总结，期间仍需持续推送工具进度块、文本增量乃至下一次新的确认卡片；
     * 点击“拒绝”后模型也会收到取消反馈并流式回复用户。
     */
    @PostMapping(value = "/agent/v1/chat/confirm", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter confirm(@RequestBody ConfirmRequest requestParam) {
        SseEmitter emitter = new SseEmitter(agentProperties.getSseTimeoutMs());
        // 注意：只透传会话 ID、待确认消息 ID 与布尔批准结果，杜绝前端夹带篡改后的工具参数
        agentChatService.confirmPendingTool(requestParam.conversationId(), requestParam.messageId(),
                requestParam.approved(), emitter);
        return emitter;
    }

    /**
     * ③ 主动停止生成入口
     * <p>
     * 为什么单独走 POST JSON 而非复用 SSE 连接：SSE 是服务端向客户端的单向推送通道，
     * 用户点击“停止”必须发起独立的带外控制请求，凭首帧 {@code meta} 事件下发的 {@code taskId} 精准中断对应任务。
     */
    @PostMapping("/agent/v1/stop")
    public Result<Void> stop(@RequestParam String taskId) {
        agentChatService.stopTask(taskId);
        return Results.success();
    }
}
