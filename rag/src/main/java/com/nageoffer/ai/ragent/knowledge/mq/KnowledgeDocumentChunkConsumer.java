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

package com.nageoffer.ai.ragent.knowledge.mq;

import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.mq.MessageWrapper;
import com.nageoffer.ai.ragent.knowledge.mq.event.KnowledgeDocumentChunkEvent;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * 【14天精读 · Day 5】文档分块任务 MQ 消费者
 * <p>
 * <b>本文件职责：</b>
 * 订阅 RocketMQ 分块任务主题，负责异步执行耗时的文本提取、分块、向量嵌入及多落点写库操作，
 * 并在进入业务服务前恢复原操作人身份上下文、退出时确保清理线程本地变量。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游消息源：{@code KnowledgeDocumentServiceImpl#startChunk(String)} 通过 RocketMQ 事务消息投递
 *       {@link KnowledgeDocumentChunkEvent} 至 {@code knowledge-document-chunk_topic${unique-name:}}。</li>
 *   <li>下游执行者：{@link KnowledgeDocumentService#executeChunk(String)}，其内部驱动五步摄取内核并维护状态与日志。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>异步削峰与解耦：</b>把数十秒级的解析/嵌入长任务从 HTTP 线程剥离到 MQ 消费线程池，保障接口响应与系统吞吐。</li>
 *   <li><b>跨进程/跨线程身份透传：</b>HTTP 请求的 {@link UserContext} 绑定在请求线程的 {@code ThreadLocal} 上，
 *       经过 MQ 异步派发后会彻底丢失；因此生产端将 {@code operator} 显式写进事件载荷，消费端再手动回填，
 *       以保证下游 {@code RelationalChunkSink} 与文档状态回写能准确记录 {@code created_by / updated_by}。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>本类不开启事务，也不吞异常；但下游 {@code runChunkTask} 已把摄取失败收敛为文档 {@code FAILED} 状态与错误日志，
 *       避免因单个坏文档触发 RocketMQ 反复重试造成嵌入模型费用与队列阻塞。</li>
 *   <li>RocketMQ 消费线程池中的工作线程长期复用，{@link UserContext#clear()} 必须放在 {@code finally} 中，
 *       否则前一条消息的操作人身份会污染后续消息（线程串台）并引发 {@code ThreadLocal} 内存泄漏。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "knowledge-document-chunk_topic${unique-name:}",
        consumerGroup = "knowledge-document-chunk_cg${unique-name:}"
)
public class KnowledgeDocumentChunkConsumer implements RocketMQListener<MessageWrapper<KnowledgeDocumentChunkEvent>> {

    /**
     * 文档服务：真正承接分块执行、状态流转与日志落库
     */
    private final KnowledgeDocumentService documentService;

    /**
     * 消费单条文档分块事件：恢复操作人上下文 → 执行分块 → 强制清理线程上下文
     */
    @Override
    public void onMessage(MessageWrapper<KnowledgeDocumentChunkEvent> message) {
        // ① 解包统一消息信封，取出文档 ID 与发起人信息
        KnowledgeDocumentChunkEvent event = message.getBody();

        log.info("[消费者] 开始消费文档分块任务，docId={}, keys={}", event.getDocId(), message.getKeys());

        // ② 为什么必须先恢复操作人上下文再执行 executeChunk：
        //    MQ 消费线程与当初触发 startChunk 的 HTTP 线程完全隔离，原请求的 ThreadLocal 登录态无法自动透传；
        //    而下游 RelationalChunkSink 写入 t_knowledge_chunk.created_by/updated_by 以及文档置 SUCCESS/FAILED
        //    都会调用 UserContext.getUsername()，不先恢复将导致审计字段全部缺失为 null
        UserContext.set(LoginUser.builder().username(event.getOperator()).build());
        try {
            // ③ 委托文档服务执行实际分块（内部幂等处理已删文档，并捕获异常回写 FAILED 状态）
            documentService.executeChunk(event.getDocId());
        } finally {
            // ④ 为什么必须在 finally 中清理：
            //    RocketMQ 消费线程会被线程池反复复用，无论 executeChunk 成功还是意外抛出未捕获异常，
            //    若不及时清空 ThreadLocal，下一条被同一线程消费的任务将继承错误的 operator 身份
            UserContext.clear();
        }
    }
}
