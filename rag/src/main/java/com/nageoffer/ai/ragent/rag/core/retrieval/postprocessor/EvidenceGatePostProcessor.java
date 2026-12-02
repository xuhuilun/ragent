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
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.rag.config.SearchChannelProperties;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchChannelResult;
import com.nageoffer.ai.ragent.rag.core.retrieval.channel.SearchContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【14天精读 · Day 7】批级证据相关性闸门（后置链最终防幻觉守门员，{@code order = 15}）
 * <p>
 * <b>本文件职责：</b>
 * 紧随 {@code RerankPostProcessor(order=10)} 之后执行，读取本批候选的最高精排相关性分数（{@code rerankScore}），
 * 若最高分仍低于下限（默认 {@code rag.search.evidence.min-rerank-score = 0.2}），直接<b>整批丢弃</b>返回空列表，
 * 阻止低质量噪声进入提示词，从而触发上游拒答/无资料兜底、防范大模型强行编造幻觉。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游处理器：{@code RerankPostProcessor(order=10)}（输出已打好 {@code rerankScore} ∈ {@code [0, 1]} 的 Top-K 证据）。</li>
 *   <li>下游消费方：{@code MultiChannelRetrievalEngine} → {@code RetrievalEngine} → {@code KnowledgeSearchFacade}
 *       （若所有子问题均被闸门拦截为空，门面直接返回「未在知识库中检索到与该问题相关的内容」）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>为什么必须设低于 {@code 0.2} 整批拒答的防幻觉闸门：</b>
 *       检索 Top-K 只保证「矮子里面拔将军」返回最像的 N 条，库里根本没有答案时照样满额吐出 N 条毫不相干的片段；
 *       而下游只看证据列表非空就把资料塞进提示词，大模型面对无关文本极易牵强附会编造结论。
 *       批级精排最高分若连 {@code 0.2} 都达不到，说明知识库整体无有效答案，直接整批拦停比「带噪硬答」可靠得多。</li>
 *   <li><b>为什么只做「批级去留」而不是逐条按阈值过滤：</b>
 *       误丢成本远高于误放成本——主结论常落在高分首条里，但前提条件、定义铺垫或跨段衔接可能落在同批低分条中；
 *       只要整批最高分过线即证明「库里有真材实料」，过线后弱证据一并保留交由大模型综合理解。</li>
 *   <li><b>独立于意图置信阈值：</b>本闸门读取的是精排相关性分，与 {@code RetrievalScopeResolver} 的意图分量纲不同、职责独立。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯内存极速校验，无 IO、无事务；</li>
 *   <li><b>启动期配置互斥校验（{@link #afterPropertiesSet()}）：</b>开启闸门（{@code minRerankScore > 0}）
 *       但关闭精排（{@code rag.rerank.enabled=false}）会直接阻止应用启动，避免上线后闸门无分可读永远空转；</li>
 *   <li><b>运行期精排降级时安全放行（Fail-Open）：</b>若运行期精排服务抖动降级为 noop（只截断不打分）导致整批无分可读，
 *       闸门记录 {@code warn} 告警并放行本批证据，绝不在精排不稳时顺手把整条知识库通道直接关死。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvidenceGatePostProcessor implements SearchResultPostProcessor, InitializingBean {

    /**
     * 读取证据相关性闸门下限 {@code rag.search.evidence.min-rerank-score}（默认 {@code 0.2}）
     */
    private final SearchChannelProperties searchChannelProperties;

    /**
     * 读取全局精排总开关 {@code rag.rerank.enabled}，用于启动期防矛盾配置校验
     */
    private final RAGConfigProperties ragConfigProperties;

    /**
     * 启动期强校验：闸门的唯一判据来自精排，开启闸门却关闭精排属配置矛盾，必须启动即失败
     */
    @Override
    public void afterPropertiesSet() {
        double minRerankScore = searchChannelProperties.getEvidence().getMinRerankScore();
        if (minRerankScore > 0 && Boolean.FALSE.equals(ragConfigProperties.getRerankEnabled())) {
            throw new IllegalStateException(String.format(
                    "rag.search.evidence.min-rerank-score(%s) 需要精排出分，但 rag.rerank.enabled=false："
                            + "闸门将无分可读、恒放行；请开启精排或把下限填 0",
                    minRerankScore));
        }
    }

    @Override
    public String getName() {
        return "EvidenceGate";
    }

    @Override
    public int getOrder() {
        return 15;  // Rerank(10) 出分之后
    }

    @Override
    public boolean isEnabled(SearchContext context) {
        return searchChannelProperties.getEvidence().getMinRerankScore() > 0;
    }

    /**
     * 批级证据相关性判定：全批无精排分时告警放行；最高分达标（默认 {@code >= 0.2}）放行整批；低于下限整批清空拒答
     */
    @Override
    public List<RetrievedChunk> process(List<RetrievedChunk> chunks,
                                        List<SearchChannelResult> results,
                                        SearchContext context) {
        if (chunks.isEmpty()) {
            return chunks;
        }

        // ① 扫描全批取得最大有效精排分；无分可读一律放行（Fail-Open）：
        //    精排服务异常走 noop 降级时只截断不打分，此时照拦等于在精排最不稳时关掉整条 KB 侧，
        //    且外在表现与「库里没资料」一致；走到这里说明闸门在空转，按 warn 打——精排正常时不该出现
        Float topScore = maxRerankScore(chunks);
        if (topScore == null) {
            log.warn("检索归因 - 证据闸门: 本批 {} 条无精排分可读，闸门空转放行", chunks.size());
            return chunks;
        }

        // ② 最高分过线（默认 >= 0.2）：证明库里确有相关证据，整批（含辅助弱证据）一并放行
        double minRerankScore = searchChannelProperties.getEvidence().getMinRerankScore();
        if (topScore >= minRerankScore) {
            return chunks;
        }

        // ③ 最高分低于下限（如 < 0.2）：整批均为低相关噪声，全部丢弃以触发上游空结果拒答、杜绝强行编造幻觉
        log.info("检索归因 - 证据闸门: 最高精排分 {} 低于下限 {}，丢弃全部 {} 条证据",
                topScore, minRerankScore, chunks.size());
        return List.of();
    }

    /**
     * 提取全批最高有限精排分；全批缺分返回 {@code null}
     * <p>
     * 为什么遍历全批而不直接取首条 {@code chunks.get(0)}：
     * {@code RerankClient} 并未强承诺返回序严格按 {@code rerankScore} 降序，且部分降级回填条目可能不含分数；
     * 按最高分而非逐条判：误丢比误放贵，仅裁决整批去留。
     */
    private Float maxRerankScore(List<RetrievedChunk> chunks) {
        Float max = null;
        for (RetrievedChunk chunk : chunks) {
            Float score = chunk.getRerankScore();
            if (score == null || !Float.isFinite(score)) {
                continue;
            }
            if (max == null || score > max) {
                max = score;
            }
        }
        return max;
    }
}
