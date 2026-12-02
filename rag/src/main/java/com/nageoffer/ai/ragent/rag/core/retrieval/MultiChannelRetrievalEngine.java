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

package com.nageoffer.ai.ragent.rag.core.retrieval;

import cn.hutool.core.collection.CollUtil;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunk;
import com.nageoffer.ai.ragent.framework.convention.RetrievedChunkKey;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.RetrievalScope;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.RetrievalScopeResolver;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannel;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import com.nageoffer.ai.ragent.rag.core.retrieval.postprocessor.SearchResultPostProcessor;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 【14天精读 · Day 7】多通道检索引擎：单子问题级并行召回、通道超时隔离与后置处理器链编排
 * <p>
 * <b>本文件职责：</b>
 * 针对单个子问题，协调「作用域一次裁决 → 多检索通道并行召回（含通道级超时隔离） → 后置处理器链顺序加工 →
 * 按库推导确定性意图归属」完整流程，输出可直接用于上下文组装的 {@link KnowledgeRetrievalResult}。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@link RetrievalEngine#retrieveSubQuestion}（外层按子问题并行调用本引擎）。</li>
 *   <li>下游依赖：
 *       ① {@link RetrievalScopeResolver}（按子问题算一次全局/定向作用域挂入 {@link SearchContext}）；
 *       ② {@link SearchChannel} 集合（{@code VectorSearchChannel} / {@code KeywordSearchChannel} /
 *          {@code GraphSearchChannel} / {@code WebSearchChannel}，在 {@code ragRetrievalExecutor} 池上并行执行）；
 *       ③ {@link SearchResultPostProcessor} 责任链（按 {@code getOrder()} 升序依次执行：
 *          {@code Deduplication(1)} → {@code Fusion(5)} → {@code MetadataEnrichment(8)} →
 *          {@code Rerank(10)} → {@code EvidenceGate(15)}）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>作用域统一裁决、通道只读不判：</b>在 {@link #buildSearchContext} 中算好唯一 {@link RetrievalScope}，
 *       杜绝同一子问题内向量走定向、关键词走全局的分裂行为。</li>
 *   <li><b>多通道并行 + 通道级超时隔离：</b>借助 {@code CompletableFuture.supplyAsync + orTimeout}（默认 {@code 15000ms}），
 *       任一慢通道或异常通道降级为空结果，不阻塞其余正常通道进入 RRF 融合；同时保留真实等待耗时用于区分「超时」与「库里无料」。</li>
 *   <li><b>按库而非按通道推导意图归属：</b>{@link #deriveAttribution} 只看存活 chunk 的 {@code collectionName}
 *       是否落在定向命中意图的绑定库中，使多路并行归属完全确定，且补充路（未命中库）证据天然不冒领原意图答题规则。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯只读异步编排，无事务；</li>
 *   <li><b>通道超时只放弃结果、不中断底层线程：</b>超时任务仍会在 {@code ragRetrievalExecutor} 中跑到自然结束，
 *       因此 {@code rag.search.channels.timeout-ms} 不宜设得过激，以免变成整路白算并挤占线程池；</li>
 *   <li><b>分级容错降级：</b>单通道异常/超时 → 降级该通道为空结果；单个后置处理器异常 → 打印错误并跳过该处理器继续执行链；
 *       全部通道均被关闭 → 打印明确 {@code warn} 配置事故告警并返回空结果。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MultiChannelRetrievalEngine {

    // 所有已注册检索通道（按开关动态生效）与后置处理器链（按 getOrder() 排序执行）
    private final List<SearchChannel> searchChannels;
    private final List<SearchResultPostProcessor> postProcessors;
    // 子问题作用域解析器（决定定向+补充还是全局）
    private final RetrievalScopeResolver retrievalScopeResolver;
    // 多通道并发检索专用线程池
    private final Executor ragRetrievalExecutor;
    // 通道级超时等检索配置（默认 timeoutMs = 15000ms）
    private final SearchChannelProperties searchProperties;

    /**
     * 执行多通道检索（仅 KB 场景）
     * <p>
     * 按子问题逐个调用：检索问题与作用域都取自同一个子问题，二者同源
     *
     * @param subIntent 子问题及其意图
     * @param budget    检索预算（召回扇出 / Rerank 候选池上限 / 最终条数）
     * @return 后处理后的 Chunk 及其意图归属
     */
    @RagTraceNode(name = "multi-channel-retrieval", type = "RETRIEVE_CHANNEL")
    public KnowledgeRetrievalResult retrieveKnowledgeChannels(SubQuestionIntent subIntent,
                                                               RetrievalBudget budget) {
        // ① 构建检索上下文：在此处调用 RetrievalScopeResolver 统一算好作用域，各通道只读不判
        SearchContext context = buildSearchContext(subIntent, budget);

        // ② 并行执行全部启用通道（带通道级超时隔离），任一通道失败/超时仅降级为空结果
        List<SearchChannelResult> channelResults = executeSearchChannels(context);
        if (CollUtil.isEmpty(channelResults)) {
            return KnowledgeRetrievalResult.empty();
        }

        // ③ 串联执行后置处理器链：去重(1) → RRF 融合截断(5) → 元数据富化(8) → 精排(10) → 证据闸门(15)
        List<RetrievedChunk> chunks = executePostProcessors(channelResults, context);
        // ④ 推导最终存活分片的意图归属；异常或超时导致定向证据为空时，保留的定向范围会使其按未命中处理
        return new KnowledgeRetrievalResult(
                chunks,
                deriveAttribution(chunks, context.getRetrievalScope()),
                context.getRetrievalScope().directedIntentIds());
    }

    /**
     * 按库推导意图归属：定向作用域下，最终存活 chunk 的 collection 属于某命中意图的绑定库即归属该意图
     * <p>
     * 归属与证据经由哪条通道到达无关——所有检索共用同一个问题，「哪条查询捞到它」只携带库信息与排名运气；
     * 同一库被多个意图绑定时全部归属（确定性多归属）。补充路证据的库不在任何命中意图绑定里，天然无归属；
     * 全局作用域没有命中意图，整体无归属
     */
    private Map<String, Set<String>> deriveAttribution(List<RetrievedChunk> chunks, RetrievalScope scope) {
        if (scope == null || !scope.directed() || chunks.isEmpty()) {
            return Map.of();
        }
        // ① 建立「知识库 collection → 命中意图 ID 集合」倒排表（支持多意图绑定同一库）
        Map<String, Set<String>> intentIdsByCollection = new LinkedHashMap<>();
        for (NodeScore intent : scope.intents()) {
            String intentId = intent.getNode().getId();
            if (intentId == null || intentId.isBlank()) {
                continue;
            }
            for (String collection : intent.getNode().getEffectiveCollectionNames()) {
                intentIdsByCollection
                        .computeIfAbsent(collection, ignored -> new LinkedHashSet<>())
                        .add(intentId);
            }
        }
        // ② 按存活 chunk 所属库映射意图归属；来自补充路（未命中库）的 chunk 查不到映射，自然不挂靠原意图
        Map<String, Set<String>> intentIdsByChunkKey = new LinkedHashMap<>();
        for (RetrievedChunk chunk : chunks) {
            Set<String> intentIds = chunk.getCollectionName() == null
                    ? null
                    : intentIdsByCollection.get(chunk.getCollectionName());
            if (intentIds != null && !intentIds.isEmpty()) {
                intentIdsByChunkKey.putIfAbsent(RetrievedChunkKey.of(chunk), Set.copyOf(intentIds));
            }
        }
        return intentIdsByChunkKey;
    }

    /**
     * 并行执行所有启用的检索通道，汇总各通道独立结果并输出观测统计
     */
    private List<SearchChannelResult> executeSearchChannels(SearchContext context) {
        // ① 按通道类型枚举序做稳定排序：通道并行执行、下游融合（RRF）与归因均与顺序无关，
        //    这里排序仅为日志/派发顺序稳定可复现，不承载任何检索优先级语义
        List<SearchChannel> enabledChannels = searchChannels.stream()
                .filter(channel -> channel.isEnabled(context))
                .sorted(Comparator.comparingInt(channel -> channel.getType().ordinal()))
                .toList();

        if (enabledChannels.isEmpty()) {
            // 全站无任何知识召回、退化为裸 LLM，属配置事故而非正常降级，不能静默
            log.warn("没有任何启用的检索通道，本次不做知识召回；请检查 rag.search.channels.*.enabled 与对应后端开关");
            return List.of();
        }

        log.info("启用的检索通道：{}",
                enabledChannels.stream().map(SearchChannel::getName).toList());

        // ② 扇出到 ragRetrievalExecutor 并发执行，并为每条通道外包独立超时隔离（默认 15s）
        long channelTimeoutMs = searchProperties.getChannels().getTimeoutMs();
        List<CompletableFuture<SearchChannelResult>> futures = enabledChannels.stream()
                .map(channel -> withTimeout(CompletableFuture.supplyAsync(
                        () -> {
                            long startTime = System.currentTimeMillis();
                            try {
                                log.info("执行检索通道：{}", channel.getName());
                                return KnowledgeSearchSpans.trace(
                                        "channel " + channel.getType().name().toLowerCase(Locale.ROOT), () -> {
                                            SearchChannelResult result = channel.search(context);
                                            KnowledgeSearchSpans.count(KnowledgeSearchSpans.CHUNK_COUNT, result.getChunks().size());
                                            return result;
                                        });
                            } catch (Exception e) {
                                // 单通道同步异常就地吞掉并降级为空结果，确保其他并行通道照常参与融合
                                log.error("检索通道 {} 执行失败", channel.getName(), e);
                                return channel.emptyResult(System.currentTimeMillis() - startTime);
                            }
                        },
                        ragRetrievalExecutor
                ), channel, channelTimeoutMs))
                .toList();

        int successCount = 0;
        int failureCount = 0;
        int totalChunks = 0;

        // ③ 汇聚全部通道结果（由于内外层已做异常与超时兜底，join 不会因单通道失败而抛异常中断）
        List<SearchChannelResult> results = futures.stream()
                .map(CompletableFuture::join)
                .filter(Objects::nonNull)
                .toList();

        for (SearchChannelResult result : results) {
            int chunkCount = result.getChunks().size();
            totalChunks += chunkCount;

            if (chunkCount > 0) {
                successCount++;
                log.info("通道 {} 完成 ✓ - 检索到 {} 个 Chunk，耗时：{}ms",
                        result.getChannelName(),
                        chunkCount,
                        result.getLatencyMs()
                );
            } else {
                failureCount++;
                log.warn("通道 {} 完成但无结果 - 耗时：{}ms",
                        result.getChannelName(),
                        result.getLatencyMs()
                );
            }
        }

        log.info("多通道检索统计 - 总通道数: {}, 有结果: {}, 无结果: {}, Chunk 总数: {}",
                enabledChannels.size(), successCount, failureCount, totalChunks);

        return results;
    }

    /**
     * 按 {@link SearchResultPostProcessor#getOrder()} 升序串联执行所有启用的后置处理器
     * <p>
     * 为什么同时传入「演进中的 {@code chunks}」与「不可变的原始 {@code results}」：
     * 去重(1) 会合并多路重复实例，而紧随其后的 RRF 融合(5) 与精排归因日志(10) 必须回看各通道原始排序与来源。
     */
    private List<RetrievedChunk> executePostProcessors(List<SearchChannelResult> results,
                                                       SearchContext context) {
        // ① 过滤并按 order 升序编排责任链：Deduplication(1) → Fusion(5) → MetadataEnrichment(8) → Rerank(10) → EvidenceGate(15)
        List<SearchResultPostProcessor> enabledProcessors = postProcessors.stream()
                .filter(processor -> processor.isEnabled(context))
                .sorted(Comparator.comparingInt(SearchResultPostProcessor::getOrder))
                .toList();

        // ② 初始摊平全部通道召回结果作为第 1 步输入
        List<RetrievedChunk> chunks = results.stream()
                .flatMap(r -> r.getChunks().stream())
                .collect(Collectors.toList());

        int initialSize = chunks.size();

        // ③ 逐个处理器顺序加工，单步异常只记错并跳过该处理器（保留上一步结果），防止链路雪崩
        for (SearchResultPostProcessor processor : enabledProcessors) {
            try {
                int beforeSize = chunks.size();
                chunks = processor.process(chunks, results, context);
                int afterSize = chunks.size();

                log.info("后置处理器 {} 完成 - 输入: {} 个 Chunk, 输出: {} 个 Chunk, 变化: {}",
                        processor.getName(),
                        beforeSize,
                        afterSize,
                        (afterSize - beforeSize > 0 ? "+" : "") + (afterSize - beforeSize)
                );
            } catch (Exception e) {
                log.error("后置处理器 {} 执行失败，跳过该处理器", processor.getName(), e);
            }
        }

        log.info("后置处理器链执行完成 - 初始: {} 个 Chunk, 最终: {} 个 Chunk",
                initialSize, chunks.size());

        return chunks;
    }

    /**
     * 通道级超时隔离：超过预算的通道按空结果降级，不让最慢一条钳制同一子问题里其余通道的融合
     * <p>
     * 注意边界：只放弃结果、不中断执行，任务仍在池内跑完，超时值过小等于整路白算。
     * <p>
     * 降级结果记引擎等到放弃为止的真实耗时：记 0 会让下游统计把「等满预算才放弃」读成
     * 「秒回、库里没料」，而这两者的处置方向正相反——前者调超时、后者补语料
     */
    private CompletableFuture<SearchChannelResult> withTimeout(CompletableFuture<SearchChannelResult> future,
                                                               SearchChannel channel, long timeoutMs) {
        // timeoutMs <= 0 表示关闭通道级超时保护，退回等待最慢通道自然返回
        if (timeoutMs <= 0) {
            return future;
        }
        long startTime = System.currentTimeMillis();
        return future.orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .exceptionally(e -> {
                    long latencyMs = System.currentTimeMillis() - startTime;
                    Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
                    if (cause instanceof TimeoutException) {
                        log.warn("检索通道 {} 超过通道级超时 {}ms，放弃其结果，其余通道照常融合", channel.getName(), timeoutMs);
                    } else {
                        log.error("检索通道 {} 异步执行失败", channel.getName(), cause);
                    }
                    return channel.emptyResult(latencyMs);
                });
    }

    /**
     * 构建检索上下文
     * 作用域在此处算一次挂进上下文，各通道只读不判，保证同一子问题内三条通道的检索范围一致
     */
    private SearchContext buildSearchContext(SubQuestionIntent subIntent, RetrievalBudget budget) {
        return SearchContext.builder()
                .question(subIntent.subQuestion())
                .budget(budget)
                .retrievalScope(retrievalScopeResolver.resolve(subIntent))
                .build();
    }
}
