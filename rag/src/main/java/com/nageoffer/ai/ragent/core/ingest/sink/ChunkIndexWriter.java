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

package com.nageoffer.ai.ragent.core.ingest.sink;

import com.nageoffer.ai.ragent.core.chunk.model.EmbeddedChunk;
import com.nageoffer.ai.ragent.core.ingest.DocumentRef;
import com.nageoffer.ai.ragent.core.ingest.VectorTarget;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

/**
 * 【14天精读 · Day 5】索引扇出写入器：把文档分块整体写进全部落点，本地事务边界收口于此
 * <p>
 * <b>本文件职责：</b>
 * 统一封装文档级的「全量替换（{@link #replaceDocument}）」与「全量删除（{@link #deleteDocument}）」动作，
 * 将所有已注册的 {@link ChunkSink} 落点收口在同一扇出入口与 Spring 本地事务模板内执行。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code DefaultIngestionKernel#run}（五步摄取第 ⑤ 步）以及
 *       {@code KnowledgeDocumentServiceImpl#delete}（删除文档时同步清理全部索引落点）。</li>
 *   <li>下游落点链（按 Spring {@code @Order} 顺序注入）：
 *       {@code RelationalChunkSink}（最高优先级，写 PostgreSQL 关系表 {@code t_knowledge_chunk}）→
 *       {@code VectorChunkSink}（最低优先级，委托 {@code VectorStoreService} 装饰器链：
 *       图谱同步 → ES 关键词同步 → PG pgvector / Milvus 向量库）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>开闭原则扩展索引后端：</b>加一个一等索引后端 = 加一个 {@link ChunkSink} Bean，本类与摄取内核都一行不改。</li>
 *   <li><b>短事务收口：</b>仅在真正落库的最后一步通过 {@link TransactionOperations} 开启事务，
 *       避免将上游耗时的文档解析和远程 Embedding 拉进数据库连接事务。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界（关键认知）：</b>
 * <ul>
 *   <li><b>仅保 PG 本地 ACID，不等同跨外部存储分布式 ACID：</b>
 *       {@link TransactionOperations} 驱动的是单数据源 JDBC 本地事务。
 *       当向量存储采用默认 PostgreSQL {@code pgvector}（{@code PgVectorStoreService}）时，
 *       关系表 {@code t_knowledge_chunk} 与向量表 {@code t_knowledge_vector} 共享同一 PG 数据源，可保证真正的本地原子提交/回滚；
 *       但当接入外部异构存储（如 Milvus 向量库、Elasticsearch 关键词索引、LightRAG 知识图谱）时，
 *       其网络写操作不受本地 JDBC 事务回滚控制，若后续步骤抛异常触发 PG 回滚，外部存储不会自动回退，
 *       此时需依赖重新分块时的幂等「先删后建」或查询侧过滤来兜底最终一致。</li>
 *   <li><b>异常透传：</b>任一 {@link ChunkSink} 抛异常都会回滚本地 PG 事务并向上抛出，由 {@code runChunkTask} 置文档为 {@code FAILED}。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChunkIndexWriter {

    /**
     * 全部已注册的分块存储落点（Spring 按 {@code @Order} 自动排序：关系库在前，向量及其装饰器链在后）
     */
    private final List<ChunkSink> sinks;

    /**
     * 编程式本地事务模板：仅覆盖同一 PostgreSQL JDBC 数据源内的落点操作，不提供跨外部存储的 XA/分布式事务
     */
    private final TransactionOperations transactionOperations;

    /**
     * 整体替换该文档的块：全部落点按顺序在同一个本地事务回调里执行（先删旧块再写新块由各 {@link ChunkSink} 内部保证）
     *
     * @param target 向量落点（分区、模型、维度）
     * @param doc    文档引用（docId / kbId / filename）
     * @param chunks 已完成向量化与维度校验的分块列表
     */
    public void replaceDocument(VectorTarget target, DocumentRef doc, List<EmbeddedChunk> chunks) {
        // ① 在编程式短事务内顺序扇出所有 ChunkSink：
        //    PG 关系表（t_knowledge_chunk）与 pgvector 表（t_knowledge_vector）共享本地事务可同成功/同回滚；
        //    注意：若 VectorChunkSink 装饰器链挂载了 ES / LightRAG / Milvus 等外部存储，它们不参与 JDBC 回滚
        transactionOperations.executeWithoutResult(status ->
                sinks.forEach(sink -> sink.replaceDocument(target, doc, chunks)));
        log.info("块索引写入完成 docId={} 分区={} 块数={} 落点数={}",
                doc.docId(), target.partition(), chunks.size(), sinks.size());
    }

    /**
     * 删除指定文档在全部落点中的分块与索引数据（供删文档流程统一调用）
     */
    public void deleteDocument(VectorTarget target, DocumentRef doc) {
        // 与 replaceDocument 对称：同一扇出列表保证未来新增的索引后端在删除文档时自动跟随清理
        transactionOperations.executeWithoutResult(status ->
                sinks.forEach(sink -> sink.deleteDocument(target, doc)));
    }
}
