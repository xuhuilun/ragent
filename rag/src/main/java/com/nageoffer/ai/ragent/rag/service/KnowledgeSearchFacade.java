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

package com.nageoffer.ai.ragent.rag.service;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.intent.NodeScore;
import com.nageoffer.ai.ragent.rag.core.prompt.KnowledgeEvidenceRenderer;
import com.nageoffer.ai.ragent.rag.core.retrieval.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans.Stage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 【14天精读 · Day 6】知识检索门面：Agent 模式下 RAG 对外的唯一检索窄口
 * <p>
 * <b>本文件职责：</b>
 * 将复杂的 RAG 检索链路收敛为一个「输入独立问题字符串 → 输出结构化资料原文字符串」的同步入口，
 * 固定串联 5 个阶段：<b>改写/拆子问 → KB 意图解析 → 歧义引导短路 → 多通道检索（零命中短路） → 按文档归组渲染原文与答题规则</b>。
 * 引用/来源装配定死不走，与 {@code rag.citation.enabled} 无关。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code KnowledgeSearchTool}（Agent 模式下暴露给主 Agent 的只读工具 {@code search_knowledge}）。</li>
 *   <li>下游依赖：{@link QueryRewriteService}（术语归一化与复合问句拆分）、{@link IntentResolver}（树形意图识别）、
 *       {@link IntentGuidanceService}（歧义检测与澄清话术生成）、{@link RetrievalEngine}（按子问题并发驱动多通道检索）
 *       与 {@link KnowledgeEvidenceRenderer}（跨子问题去重、按文档聚合拼装 {@code <retrieval>} 原文与 {@code <rules>}）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>为何不传会话历史（固定传 {@code List.of()}）：</b>
 *       在 Agent 模式下，主 Agent 手握完整多轮对话，在决定调用 {@code search_knowledge} 时已经完成指代消解并有意收窄了查询词；
 *       若门面再引入原始会话历史喂给改写模型，反而容易把无关旧实体带回查询、破坏主 Agent 的精准检索意图，同时保持工具层无状态。</li>
 *   <li><b>为何交回资料原文与答题规则而非在门面内二次 LLM 合成：</b>
 *       若在检索工具内先用模型做一次答案合成再返回给主 Agent，会产生三类弊端：① 二次有损摘要丢失原文边界条件与细节；
 *       ② 多一次 LLM 往返延迟与 Token 开销；③ 工具内小模型幻觉传导给主 Agent 无法核对。
 *       因此门面直接返回按文档归组的原文和对应的意图答题规则，由拥有完整上下文与最强推理能力的主 Agent 一次读原文作答。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯只读查询编排，无数据库事务；各阶段均由 {@link KnowledgeSearchSpans} 挂载 Trace Span 与指标计数。</li>
 *   <li><b>双短路降级：</b>命中歧义直接返回引导澄清文本（跳过耗时检索）；全部子问题零命中（含证据闸门整批拦截）
 *       直接返回固定空提示 {@link #EMPTY_RESULT}，避免主 Agent 误判为工具报错而无意义重试。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeSearchFacade {

    /**
     * 知识库无相关证据（或被证据闸门整批过滤）时返回给主 Agent 的明确兜底提示
     */
    private static final String EMPTY_RESULT = "未在知识库中检索到与该问题相关的内容。";

    // 五阶段协作组件：改写拆问 → 意图解析 → 歧义引导 → 多通道检索引擎 → 原文与规则渲染器
    private final QueryRewriteService queryRewriteService;
    private final IntentResolver intentResolver;
    private final IntentGuidanceService guidanceService;
    private final RetrievalEngine retrievalEngine;
    private final KnowledgeEvidenceRenderer evidenceRenderer;

    /**
     * 检索并交回资料原文与答题规则，供主 Agent 的 {@code search_knowledge} 工具调用；歧义与零命中各自提前返回一句话
     *
     * @param query 主 Agent 已消解指代后的独立检索问题
     * @return 渲染后的 {@code <retrieval>} XML 原文与 {@code <rules>}，或歧义引导语 / 空结果提示
     */
    public String search(String query) {
        // ① 查询归一化与复合问句拆分（不传会话历史）：
        //    不喂历史：主 Agent 手握完整对话，传进来的已是消解过、且被它有意收窄的查询，
        //    这里传 List.of() 只借重 QueryRewriteService 的领域术语归一化和多子问拆分能力
        RewriteResult rewriteResult = KnowledgeSearchSpans.trace(Stage.QUERY_REWRITE, () -> {
            RewriteResult result = queryRewriteService.rewriteWithSplit(query, List.of());
            KnowledgeSearchSpans.count(KnowledgeSearchSpans.SUB_QUESTION_COUNT, CollUtil.size(result.subQuestions()));
            return result;
        });

        // ② 逐子问题解析 KB 意图树，供下游歧义检测与作用域收窄使用
        List<SubQuestionIntent> subIntents = KnowledgeSearchSpans.trace(Stage.INTENT_RESOLVE, () -> {
            List<SubQuestionIntent> resolved = intentResolver.resolve(rewriteResult);
            KnowledgeSearchSpans.count(KnowledgeSearchSpans.INTENT_COUNT, intentResolver.mergeKbIntents(resolved).size());
            return resolved;
        });

        // ③ 歧义引导短路：若问题存在多个同级互斥意图且无法确定指向，直接返回引导追问话术，跳过昂贵检索
        Optional<String> guidance = KnowledgeSearchSpans.trace(Stage.GUIDANCE,
                () -> guidanceService.detectAmbiguity(rewriteResult.rewrittenQuestion(), subIntents));
        if (guidance.isPresent()) {
            log.info("Agent 知识库检索命中歧义引导，跳过检索, question={}",
                    rewriteResult.rewrittenQuestion());
            return guidance.get();
        }

        // ④ 并发执行所有子问题的多通道检索、融合、精排与证据闸门过滤
        RetrievalContext retrievalCtx = retrievalEngine.retrieve(subIntents);
        // 零命中短路：包括真无召回、以及所有子问题均被 EvidenceGatePostProcessor 整批拒答的场景
        if (retrievalCtx.getContextChunks().isEmpty()) {
            return EMPTY_RESULT;
        }

        // ⑤ 直接交回「按文档归组的原文 + 对应意图答题规则」，不做二次 LLM 合成，把最终推理权完整留给主 Agent
        return evidenceRenderer.render(retrievalCtx.getContextChunks(), answerRules(subIntents, retrievalCtx));
    }

    /**
     * 提取「真正留下了检索证据」的子问题所命中意图的答题规则（{@code promptSnippet}）
     * <p>
     * 为什么只取 {@code evidencedIntentIds} 且必须拼上意图全路径（{@code [全路径] 规则}）：
     * ① 只对有实际资料进入上下文的意图附带规则，避免未捞到料的意图规则误导主 Agent；
     * ② 不同分支下的叶子意图可能同名，而渲染后的正文已跨子问题按文档合并，不带全路径主 Agent 分不清某条规则到底管哪类业务。
     */
    private List<String> answerRules(List<SubQuestionIntent> subIntents, RetrievalContext retrievalCtx) {
        Set<String> evidenced = retrievalCtx.getEvidencedIntentIds();
        return intentResolver.mergeKbIntents(subIntents).stream()
                .map(NodeScore::getNode)
                .filter(node -> node != null && evidenced.contains(node.getId()))
                .filter(node -> StrUtil.isNotBlank(node.getPromptSnippet()))
                .map(node -> "[" + StrUtil.blankToDefault(node.getFullPath(), node.getName()) + "] "
                        + node.getPromptSnippet().trim())
                .distinct()
                .toList();
    }
}
