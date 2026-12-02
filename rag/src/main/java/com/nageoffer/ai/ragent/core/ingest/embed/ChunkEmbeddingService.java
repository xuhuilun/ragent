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

package com.nageoffer.ai.ragent.core.ingest.embed;

import com.nageoffer.ai.ragent.core.chunk.model.Chunk;
import com.nageoffer.ai.ragent.core.chunk.model.EmbeddedChunk;
import com.nageoffer.ai.ragent.core.ingest.VectorTarget;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import com.nageoffer.ai.ragent.infra.embedding.EmbeddingService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 【14天精读 · Day 5】分块向量化与维度强校验服务
 * <p>
 * <b>本文件职责：</b>
 * 提取成品 {@link Chunk} 的检索向量文本（{@code embeddingText}），调用底层 {@link EmbeddingService} 批量生成向量，
 * 并逐条强校验返回数量、非空性与向量维度（与部署级向量空间维度如默认 {@code 1536} 维严格一致），最终组装 {@link EmbeddedChunk}。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code DefaultIngestionKernel#run}（五步摄取第 ④ 步）以及 {@code KnowledgeChunkService}
 *       （单块人工编辑、文档重新启用时基于已落库 {@code embedding_text} 重建向量）。</li>
 *   <li>下游依赖：{@link EmbeddingService}（基础设施层多模型嵌入网关）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>杜绝隐式回退默认模型：</b>模型与维度都取自 {@link VectorTarget}，没有可空入参可以回落到系统默认模型，
 *       防止不同调用入口给同一知识库分区写入不同语义空间的向量。</li>
 *   <li><b>防维度漂移前置拦截：</b>部署级物理向量空间列宽写死在建表语句里（本项目默认 {@code rag.default.dimension=1536}），
 *       若切换模型或网关配置错误导致输出维度不符（如 1024/2048 维），不在此处 Fail-Fast 拦截就会漂到向量库写入类型转换时才报错，
 *       此处直接给出模型名、实际维度、期望维度与分区的精准诊断信息。</li>
 *   <li><b>层级归属考量：</b>住在编排层（{@code core.ingest.embed}）而不是分块层（{@code core.chunk}），
 *       因为落点 {@link VectorTarget} 是编排层的概念，放在分块层会形成模态层反向依赖编排层的回边。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯远程模型调用与内存校验，必须在数据库事务外执行，避免长耗时 HTTP 调用拖死数据库连接池。</li>
 *   <li>不做局部跳过或零向量兜底降级：条数不齐、单条缺失或任一条维度漂移立即抛 {@link ServiceException}，
 *       保证写入下游索引的要么是整篇合法向量，要么整篇中止不污染线上检索。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ChunkEmbeddingService {

    /**
     * 底层模型路由与批量嵌入服务
     */
    private final EmbeddingService embeddingService;

    /**
     * 为块列表计算向量，逐条校验维度：物理空间的列宽（如默认 1536 维）写死在建表语句里，不校验则错误漂到向量库类型转换才暴露
     *
     * @param chunks 待向量化的块，向量文本已由装配阶段保证非空
     * @param target 向量落点：提供模型与必须匹配的维度
     * @return 已向量化的块，与入参一一对应且顺序一致
     */
    public List<EmbeddedChunk> embed(List<Chunk> chunks, VectorTarget target) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        // ① 提取各块的 embeddingText（而非展示用 content）：
        //    embeddingText 包含章节路径前缀、表格 KV 渲染与去 URL 的图片描述，能显著提升语义召回率
        List<String> texts = chunks.stream().map(Chunk::embeddingText).toList();
        // ② 强制按 VectorTarget 指定的嵌入模型批量请求向量，拒绝隐式回落全局默认模型
        List<List<Float>> vectors = embeddingService.embedBatch(texts, target.embeddingModel());
        // ③ 强校验返回条数：防止下游模型网关丢弃/截断输入导致 chunk 与向量错位配对
        if (vectors == null || vectors.size() != chunks.size()) {
            throw new ServiceException(String.format("向量结果条数与分块不符：期望 %d，实际 %s",
                    chunks.size(), vectors == null ? "null" : String.valueOf(vectors.size())));
        }

        // ④ 逐条校验非空与精确维度（如 1536 维），再转为紧凑原生 float[] 降低内存占用并适配向量库写入
        List<EmbeddedChunk> result = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            List<Float> row = vectors.get(i);
            if (row == null || row.isEmpty()) {
                throw new ServiceException("向量结果缺失，序号：" + i);
            }
            // 维度防漂移强闸门：模型输出维度必须与物理向量空间列宽（target.dimension()）严格相等
            if (row.size() != target.dimension()) {
                throw new ServiceException(String.format(
                        "嵌入维度与部署级向量空间不符：模型 %s 输出 %d 维，物理空间要求 %d 维（分区 %s）"
                                + "——请改用同维度的嵌入模型，或调整部署级维度并重建向量空间",
                        target.embeddingModel(), row.size(), target.dimension(), target.partition()));
            }
            float[] vector = new float[row.size()];
            for (int j = 0; j < row.size(); j++) {
                vector[j] = row.get(j);
            }
            result.add(new EmbeddedChunk(chunks.get(i), vector));
        }
        return result;
    }
}
