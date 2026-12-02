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

package com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor;

import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunkKey;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelType;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【14天精读 · Day 7】加权 RRF 融合与粗排截断后置处理器（后置链 {@code order = 5}）
 * <p>
 * <b>本文件职责：</b>
 * 使用加权 Reciprocal Rank Fusion（倒数名次融合）合并多个检索通道的候选结果并重新排序，
 * 随后按 {@code rerankCandidateLimit}（默认 {@code 40}）截断候选池送入下游元数据富化与 Rerank 精排。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游处理器：{@code DeduplicationPostProcessor(order=1)}（已完成跨通道分片去重，但原始
 *       {@link SearchChannelResult} 列表原样透传给本处理器以保留每条通道的真实名次）。</li>
 *   <li>下游处理器：{@code MetadataEnrichmentPostProcessor(order=8)}（仅对截断后的高分候选回表补文档标题）→
 *       {@code RerankPostProcessor(order=10)}（交叉编码器精排）→ {@code EvidenceGatePostProcessor(order=15)}。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>跨量纲名次融合：</b>向量分（余弦，{@code 0~1}）、关键词分（BM25，无上界）与图谱分完全不是同一量纲、
 *       不可直接比较；RRF 只依据各通道内名次计算 {@code score(chunk) = Σ weight_channel / (k + rank_channel)}，
 *       天然跨模态可比，且多路共同命中的证据会自动累加得分跃居前排。</li>
 *   <li><b>为什么引入通道权重（{@code fusion.channel-weights}）：</b>RRF 丢弃分数量纲后各通道本默认等权，
 *       加权（默认向量 {@code 1.0}、关键词 {@code 1.0}、图谱 {@code 0.5}、联网 {@code 0.5}）让可信度不同的通道话语权有别，
 *       避免新接入、跑在全局图上的图谱等弱势/噪声通道单靠名次抢占前排。</li>
 *   <li><b>为什么平滑常数取 {@code k = 20} 而非经典 {@code k = 60}：</b>
 *       经典 RRF 文献中的 {@code k=60} 面向每路数百上千候选的检索池；而本链路每通道候选通常仅 {@code 20~40} 条
 *       （默认 {@code recallBudget=20}），若仍取 {@code k=60}，第 1 名（{@code 1/61 ≈ 0.0164}）与第 20 名（{@code 1/80 = 0.0125}）
 *       差距被过度抹平；按当前候选池量级取 {@code k=20}（第 1 名 {@code 1/21 ≈ 0.0476} vs 第 20 名 {@code 1/40 = 0.025}），
 *       在保持平滑防极端单名次垄断的同时，让头部高名次更具区分度。</li>
 *   <li><b>名次取自不可变原始通道结果：</b>名次取自 {@link SearchChannelResult} 列表而非已去重的 {@code chunks}，
 *       因此即便上游去重处理器已合并重复实例，也不会丢失「多路命中」的累加红利。</li>
 *   <li><b>粗排截断落地两阶段漏斗：</b>融合排序后按 {@code rerankCandidateLimit} 截断候选池，
 *       一方面控制 Rerank 成本与延迟（也减少下游元数据回表量），另一方面让多路命中的候选凭 RRF 分数优先入选，
 *       使「粗排（本处）+ 精排（Rerank）」的两阶段分工真正落地；单通道时跳过融合，仅做截断。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯内存聚合与排序，无外部 IO、无事务；</li>
 *   <li>配置 {@code rag.search.fusion.strategy != rrf}（如 {@code off}）时 {@link #isEnabled} 返回 {@code false} 直接跳过透传；
 *       {@code candidateLimit <= 0} 时关闭截断全量送入下游。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FusionPostProcessor implements SearchResultPostProcessor {

    /**
     * 唯一启用的融合策略标识（配置为 {@code off} 时跳过本处理器）
     */
    private static final String STRATEGY_RRF = "rrf";

    /**
     * 读取 RRF 平滑常数 {@code rrfK}（默认 20）、融合策略及各通道权重配置
     */
    private final SearchChannelProperties properties;

    @Override
    public String getName() {
        return "Fusion";
    }

    @Override
    public int getOrder() {
        return 5;
    }

    @Override
    public boolean isEnabled(SearchContext context) {
        return STRATEGY_RRF.equalsIgnoreCase(properties.getFusion().getStrategy());
    }

    /**
     * 执行多通道加权 RRF 融合（单通道跳过融合）并按候选池上限截断
     */
    @Override
    public List<RetrievedChunk> process(List<RetrievedChunk> chunks,
                                        List<SearchChannelResult> results,
                                        SearchContext context) {
        if (chunks.isEmpty()) {
            return chunks;
        }

        // ① 多通道才做 RRF 融合重排；单通道无需破坏原有单一模态得分与召回顺序
        List<RetrievedChunk> ranked = results != null && results.size() > 1
                ? fuseByRrf(chunks, results)
                : chunks;

        // ② 截断候选池：仅保留高分前 N 个（默认 40）送入元数据富化与 Rerank，控制其成本与延迟
        return truncateForRerank(ranked, results, context.getBudget().candidateLimit());
    }

    /**
     * 依据各通道原始召回名次累计加权 RRF 分，回写到去重后的 chunks 并按分数倒序
     */
    private List<RetrievedChunk> fuseByRrf(List<RetrievedChunk> chunks, List<SearchChannelResult> results) {
        // 默认 k=20（面向 20~40 条/通道的小候选池，比经典 k=60 更能拉开头部与尾部区分度）
        int k = properties.getFusion().getRrfK();

        // ① 遍历每个通道的原始有序召回结果：累加 weight / (k + 1-based名次)
        //    同一 chunk 若同时命中向量与关键词两条通道，其两路得分会在此处合并叠加，跃升至前排
        Map<String, Double> rrfScores = new LinkedHashMap<>();
        for (SearchChannelResult result : results) {
            double weight = weightOf(result.getChannelType());
            List<RetrievedChunk> channelChunks = result.getChunks();
            for (int rank = 0; rank < channelChunks.size(); rank++) {
                String key = RetrievedChunkKey.of(channelChunks.get(rank));
                // rank 为 0-based 下标，rank + 1 即 1-based 排名
                double delta = weight / (k + rank + 1);
                rrfScores.merge(key, delta, Double::sum);
            }
        }

        // ② 将融合总分回写到上游已去重的 chunk 列表，并按 RRF 分数降序排定粗排最终座次
        List<RetrievedChunk> fused = new ArrayList<>(chunks);
        for (RetrievedChunk chunk : fused) {
            Double score = rrfScores.get(RetrievedChunkKey.of(chunk));
            chunk.setScore(score != null ? score.floatValue() : 0f);
        }
        fused.sort((a, b) -> Float.compare(b.getScore(), a.getScore()));
        return fused;
    }

    /**
     * 按候选池上限截断，仅保留前 N 个送入下游 Rerank
     * {@code limit <= 0} 表示不截断（全量透传）
     */
    private List<RetrievedChunk> truncateForRerank(List<RetrievedChunk> ranked, List<SearchChannelResult> results, int limit) {
        boolean truncate = limit > 0 && ranked.size() > limit;
        List<RetrievedChunk> candidates = truncate
                ? new ArrayList<>(ranked.subList(0, limit))
                : ranked;

        int channelCount = results == null ? 0 : results.size();
        log.info("RRF 融合完成 - 通道数: {}, k: {}, 融合后: {} 个, 截断上限: {}, 送入 Rerank: {} 个",
                channelCount, properties.getFusion().getRrfK(), ranked.size(),
                limit > 0 ? String.valueOf(limit) : "不限", candidates.size());

        // 截断是弱势通道证据消失的第一现场：池内与出池分布并排打，某通道被整体截没时在此可见，
        // 下游 Rerank 的存活率日志看到的输入已经是 0
        if (channelCount > 1) {
            Map<String, Set<SearchChannelType>> index = ChannelAttribution.index(results);
            log.info("检索归因 - 融合池按通道: {}, 送入 Rerank 按通道: {}",
                    ChannelAttribution.format(ChannelAttribution.countByChannel(ranked, index)),
                    ChannelAttribution.format(ChannelAttribution.countByChannel(candidates, index)));
        }
        return candidates;
    }

    /**
     * 通道 RRF 贡献权重：让不同可信度的通道在融合时话语权不同
     * config 层不依赖 core 的通道枚举，故枚举到权重的映射放在此处
     */
    private double weightOf(SearchChannelType type) {
        SearchChannelProperties.ChannelWeights w = properties.getFusion().getChannelWeights();
        return switch (type) {
            case VECTOR -> w.getVector();
            case KEYWORD -> w.getKeyword();
            case GRAPH -> w.getGraph();
            case WEB_SEARCH -> w.getWebSearch();
            case HYBRID -> w.getDefaultWeight();
        };
    }
}
