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

package com.nageoffer.ai.ragent.rag.core.retrieval.channel;

import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScoreFilters;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 【14天精读 · Day 6】检索作用域解析器：基于 KB 意图置信度在「定向收窄 + 25% 补充兜底」与「全局兜底」间做统一裁决
 * <p>
 * <b>本文件职责：</b>
 * 针对单个子问题的意图识别结果，计算其最终检索范围 {@link RetrievalScope}（定向命中库 {@code targetCollections}
 * 与未命中补充库 {@code supplementCollections}），并向观测系统打点记录决策原因。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code MultiChannelRetrievalEngine#buildSearchContext}——每个子问题在派发检索前只算一次，
 *       挂载进 {@link SearchContext} 后由各通道只读消费，避免同一子问题里向量走全局、关键词走定向这类作用域打架。</li>
 *   <li>下游依赖：{@link SearchChannelProperties#getScope()}（配置 {@code minIntentScore} 默认 {@code 0.4}、
 *       {@code confidenceThreshold} 默认 {@code 0.6}、{@code supplementRatio} 默认 {@code 0.25}）与
 *       {@link KbCollectionProvider#listActiveCollections()}（实时有效知识库清单）。</li>
 *   <li>下游消费者：{@code VectorSearchChannel} / {@code KeywordSearchChannel} / {@code GraphSearchChannel}
 *       共读同一份 {@link RetrievalScope}，并在定向模式下共同调用 {@code ScopeQuota.split(..., 0.25)}
 *       为 {@code supplementCollections} 划出 25% 固定保底候选名额。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>置信度收窄只看最高分、不看意图个数：</b>先按 {@code minIntentScore} 滤掉低分与未绑库的空意图，
 *       再仅以最高意图分 {@code topScore} 对标 {@code confidenceThreshold}（默认 {@code 0.6}）；
 *       多出几个低分意图不应让系统自以为更准，故意图数量不参与判定。</li>
 *   <li><b>为什么定向模式还要算出 {@code supplementCollections} 并由通道保留 25% 保底名额：</b>
 *       意图分类模型存在误判可能，一旦判错，真正答案只在「未命中库」里。
 *       若纯定向查询会直接 0 召回；若让未命中库与命中库按粗排分自由竞争，表面字面相似的错库片段又常把真证据挤出局。
 *       因此此处提前算出「全部有效库 - 命中库」作为补充作用域，由下游各通道按默认 {@code supplementRatio=0.25}（25%）
 *       切出固定名额并行补召回（且至少保留 1 个主路名额），再交由 RRF 融合与 Rerank 精排公平裁决。</li>
 *   <li><b>绑定集与有效库求交防已删库残留：</b>删库不回写意图树节点，先与 {@code activeCollections} 求交，
 *       可拦截图谱通道按旧库名召回已删除知识库的脏数据。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯只读内存判定与有效库列表读取，无事务；</li>
 *   <li><b>安全向全局退化：</b>无合格意图（{@code no_qualified_intent}）、最高分低于置信阈值（{@code below_threshold}）、
 *       或命中意图绑定库全部失效（{@code collections_inactive}）时，一律自动退化为 {@link RetrievalScope#global} 全库检索，
 *       宁可放宽召回由精排收敛，也不因意图层瑕疵漏掉真实答案。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalScopeResolver {

    /**
     * 检索作用域配置（默认 minIntentScore=0.4，confidenceThreshold=0.6，supplementRatio=0.25）
     */
    private final SearchChannelProperties properties;

    /**
     * 当前全站有效知识库 collection 清单提供者（用于全局范围及校验意图绑定是否已失效）
     */
    private final KbCollectionProvider kbCollectionProvider;

    /**
     * 解析单个子问题的检索作用域
     * <p>
     * 只看 KB 意图最高分：达到置信阈值才收窄，意图个数不参与判定——多一个低分意图不应让系统更准确
     *
     * @param subIntent 子问题及其上游意图识别得分
     * @return 定向（含命中库 + 未命中补充库）或全局作用域
     */
    public RetrievalScope resolve(SubQuestionIntent subIntent) {
        // ① 取得当前全部有效知识库，并提取达到最低分且确实绑定了 collection 的有效 KB 意图
        List<String> activeCollections = kbCollectionProvider.listActiveCollections();
        List<NodeScore> kbIntents = extractKbIntents(subIntent);
        double topScore = kbIntents.stream().mapToDouble(NodeScore::getScore).max().orElse(0.0);

        // ② 降级分支 1：未识别出任何合格且绑库的 KB 意图 → 退化为全库全局检索（无补充路）
        if (kbIntents.isEmpty()) {
            log.info("未识别出有效 KB 意图，检索走全局作用域");
            return traced(subIntent, "no_qualified_intent", kbIntents, RetrievalScope.global(topScore, activeCollections));
        }

        // ③ 降级分支 2：最高意图分未达置信阈值（默认 0.6）→ 说明意图不确定，退化为全库全局检索
        //    （SearchChannelProperties 启动期已校验 confidenceThreshold 严格落在 (minIntentScore, 1] 内）
        double threshold = properties.getScope().getConfidenceThreshold();
        if (topScore < threshold) {
            log.info("KB 意图置信度过低（{} < {}），检索走全局作用域", topScore, threshold);
            return traced(subIntent, "below_threshold", kbIntents, RetrievalScope.global(topScore, activeCollections));
        }

        // ④ 高置信收窄：汇总命中意图绑定的 collection，并与全站有效库求交剔除悬空库名
        Set<String> bound = new LinkedHashSet<>(NodeScoreFilters.kbCollections(kbIntents));
        // 意图绑定与知识库表是两套数据，删库不回写意图节点：悬空库名对向量 / ES 只是查空库，
        // 图谱却会按库名匹配到已删库的图谱残留，故绑定集先与有效库求交
        Set<String> targets = new LinkedHashSet<>(bound);
        targets.retainAll(activeCollections);
        // 降级分支 3：命中意图绑定的库已全部失效/被删 → 安全退化为全局检索，避免空范围导致零召回
        if (targets.isEmpty()) {
            log.warn("KB 意图绑定的知识库均已失效（{}），检索退化为全局作用域", bound);
            return traced(subIntent, "collections_inactive", kbIntents, RetrievalScope.global(topScore, activeCollections));
        }
        if (targets.size() < bound.size()) {
            bound.removeAll(targets);
            log.warn("KB 意图绑定中已失效的知识库（{}）不参与检索", bound);
        }

        // ⑤ 计算补充范围（未命中库 = 全部有效库 - 命中库）：
        //    下游向量 / 关键词 / 图谱通道会用 ScopeQuota.split(..., supplementRatio=0.25) 给这些未命中库划出 25% 固定保底名额，
        //    专门兜住「高置信意图其实判错了库」的极端场景，再交下游精排决定谁胜出
        List<String> supplement = activeCollections.stream()
                .filter(collection -> !targets.contains(collection))
                .toList();
        log.info("KB 意图置信度充足（{}），检索收窄到 {} 个命中库，补充范围 {} 个库", topScore, targets.size(), supplement.size());
        return traced(subIntent, "confident", kbIntents,
                new RetrievalScope(true, topScore, kbIntents, List.copyOf(targets), supplement));
    }

    /**
     * 向检索观测 Trace 记录本子问题的作用域决策原因、阈值、命中库与补充库，原样返回作用域
     */
    private RetrievalScope traced(SubQuestionIntent subIntent, String reason, List<NodeScore> kbIntents,
                                  RetrievalScope scope) {
        KnowledgeSearchSpans.scope(subIntent.subQuestion(), reason, kbIntents,
                properties.getScope().getConfidenceThreshold(), scope);
        return scope;
    }

    /**
     * 提取达到最低分（{@code minIntentScore}，默认 {@code 0.4}）、真正绑定了 collection 的 KB 意图
     * <p>
     * 为什么过滤掉未绑定 collection 的意图：绑定为空的意图既检索不到东西，也不该拉高置信度判定（否则会把查询误导进空目标库）
     */
    private List<NodeScore> extractKbIntents(SubQuestionIntent subIntent) {
        double minScore = properties.getScope().getMinIntentScore();
        return NodeScoreFilters.kb(subIntent.nodeScores(), minScore).stream()
                .filter(nodeScore -> !nodeScore.getNode().getEffectiveCollectionNames().isEmpty())
                .toList();
    }
}
