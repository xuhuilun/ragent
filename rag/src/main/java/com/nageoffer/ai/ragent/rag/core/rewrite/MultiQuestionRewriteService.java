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

package com.nageoffer.ai.ragent.rag.core.rewrite;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nageoffer.ai.ragent.infra.util.LLMResponseCleaner;
import com.nageoffer.ai.ragent.rag.config.RAGConfigProperties;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.framework.trace.RagTraceNode;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.enums.Tier;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.trace.KnowledgeSearchSpans;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.stream.Collectors;

import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.QUERY_REWRITE_AND_SPLIT_PROMPT_PATH;

/**
 * 【14天精读 · Day 6】查询预处理服务：领域术语归一化 + 多轮指代改写 + 复合问句拆分
 * <p>
 * <b>本文件职责：</b>
 * 对用户输入（或主 Agent 传入的查询词）先做确定性领域术语归一化，再依据配置选择
 * 「快速档 LLM 改写并拆分为多个独立子问题」或「基于标点的规则拆分」，产出标准 {@link RewriteResult}。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code KnowledgeSearchFacade#search}（Agent 模式，传入空历史 {@code List.of()}，侧重术语归一化与拆子问）
 *       以及 Workflow 编排入口（传入多轮会话历史，兼做跨轮指代消解与拆子问）。</li>
 *   <li>下游依赖：{@link QueryTermMappingService}（同义词/简称归一化）、{@link PromptTemplateLoader}（改写拆分系统提示词）、
 *       {@link LLMService}（{@link Tier#FAST} 快速档调用）及 {@link LLMResponseCleaner}（剥离 Markdown 代码围栏）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>一问多意图导致的召回稀释：</b>用户一句话同时问两三个主题时，整句做单次向量检索会导致语义中心偏移；
 *       拆成独立子问题后，下游 {@code RetrievalEngine} 可为每个子问题独立判定意图与作用域并并行召回。</li>
 *   <li><b>历史选择性裁剪（全留提问、助手仅留最近 2 条有效回答）：</b>
 *       跨轮回指的主体绝大多数来自用户历史提问，故用户提问全部保留；助手回复只在紧邻轮次被借代，
 *       限制最近 {@link #MAX_ASSISTANT_MESSAGES} 条且剔除中断/限流异常回复，既省 Token 又防旧话题串台。</li>
 *   <li><b>低温度、禁思考、快速档：</b>改写拆分属前置结构化预处理，用 {@link Tier#FAST} + {@code temperature=0.1}
 *       + {@code thinking=false} 换取确定 JSON 输出与极低首字延迟。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯只读预处理，无事务；超时与重试交由底层 {@link LLMService} 的 {@code Tier.FAST} 档位内多候选容错处理，不跨档升级。</li>
 *   <li><b>三层平滑降级（永不因改写层阻断主检索）：</b>
 *       ① 开关 {@code queryRewriteEnabled=false} → 降级到 {@link #ruleBasedSplit} 标点规则拆分；
 *       ② LLM 调用抛异常 / 返回非法 JSON / {@code rewrite} 为空 → 回落 {@code fallback}（归一化后的单一原问句）并打失败/降级 Trace；
 *       ③ {@code rewrite} 有效但 {@code sub_questions} 为空 → 自动以 {@code List.of(rewrite)} 补齐，保证下游子问题列表恒非空。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MultiQuestionRewriteService implements QueryRewriteService {

    /**
     * 喂给改写模型的助手回复条数上限：仅保留最近 2 条有效回答，避免陈旧长回复占 Token 与引发实体串台
     */
    private static final int MAX_ASSISTANT_MESSAGES = 2;

    // 底层快速档模型调用、全局检索开关、业务术语归一化器与提示词加载器
    private final LLMService llmService;
    private final RAGConfigProperties ragConfigProperties;
    private final QueryTermMappingService queryTermMappingService;
    private final PromptTemplateLoader promptTemplateLoader;

    /**
     * 执行查询归一化、指代改写与多子问拆分
     *
     * @param userQuestion 原始用户问题或主 Agent 传入的独立查询
     * @param history      会话历史（Agent 模式下由门面传 {@code List.of()}）
     * @return 含改写后主问题与非空子问题列表的 {@link RewriteResult}
     */
    @Override
    @RagTraceNode(name = "query-rewrite-and-split", type = "REWRITE")
    public RewriteResult rewriteWithSplit(String userQuestion, List<ChatMessage> history) {
        // ① 先做确定性术语归一化（如简称/别名映射为知识库标准词），无论是否启用 LLM 改写都必走此步
        String normalizedQuestion = queryTermMappingService.normalize(userQuestion);
        // ② 降级开关：关闭 LLM 改写时，直接走纯标点规则拆分，零模型延迟与成本
        if (!ragConfigProperties.getQueryRewriteEnabled()) {
            return new RewriteResult(normalizedQuestion, ruleBasedSplit(normalizedQuestion));
        }
        // ③ 开启 LLM 改写：调用快速档模型同步完成指代消解与子问题拆分
        return callLLMRewriteAndSplit(normalizedQuestion, userQuestion, history);
    }

    /**
     * 组装改写请求并调用 {@link Tier#FAST} 模型，失败或解析异常时无感降级回归一化问题
     */
    private RewriteResult callLLMRewriteAndSplit(String normalizedQuestion,
                                                 String originalQuestion,
                                                 List<ChatMessage> history) {
        // ① 加载改写+拆分专用系统提示词，并按策略裁剪会话历史
        String systemPrompt = promptTemplateLoader.load(QUERY_REWRITE_AND_SPLIT_PROMPT_PATH);
        List<ChatMessage> rewriteHistory = selectRewriteHistory(history);
        ChatRequest req = buildRewriteRequest(systemPrompt, normalizedQuestion, rewriteHistory);

        // ② 预构造兜底结果：快速档调用；解析失败或调用失败均用归一化问题兜底（档位内多候选已提供传输容错，不再跨档升级）
        //    为什么不跨档升级到高阶慢模型：改写只是检索前置环节，拖长延迟得不偿失，保住归一化原问句即可正常召回
        RewriteResult fallback = new RewriteResult(normalizedQuestion, List.of(normalizedQuestion));
        RewriteResult result;
        try {
            RewriteResult parsed = parseRewriteAndSplit(llmService.chat(req, Tier.FAST));
            result = parsed != null ? parsed : fallback;
        } catch (Exception e) {
            log.warn("查询改写 LLM 调用失败，使用归一化问题兜底", e);
            KnowledgeSearchSpans.markFailed(e);
            result = fallback;
        }

        // ③ 记录改写前后对照日志与 Trace（用引用相等 result == fallback 精准标记是否走了降级路径）
        log.info("""
                RAG用户问题查询改写+拆分：
                原始问题：{}
                归一化后：{}
                改写结果：{}
                子问题：{}
                """, originalQuestion, normalizedQuestion, result.rewrittenQuestion(), result.subQuestions());
        KnowledgeSearchSpans.rewrite(result, result == fallback);
        return result;
    }

    /**
     * 挑出喂给改写的历史：摘要与全部历史提问原样带上，助手回答只留最近 {@link #MAX_ASSISTANT_MESSAGES} 条
     * <p>
     * 指代的落点绝大多数是用户自己提过的主体，历史提问全留才接得住跨多轮的回指；
     * 助手回答只在紧邻轮次里被借实体，留满两条之外的都是纯开销，还会把无关话题摊给改写模型招来实体串台
     * <p>
     * 只丢不排，上游「以 USER 打头、按时间升序」的保证继续成立
     */
    private List<ChatMessage> selectRewriteHistory(List<ChatMessage> history) {
        if (CollUtil.isEmpty(history)) {
            return List.of();
        }
        // 倒序扫描 + 头插（addFirst）：既能自然筛出「最近的 2 条有效助手回复」，又能 O(N) 保持原有时间升序不变
        Deque<ChatMessage> selected = new ArrayDeque<>(history.size());
        int remainingAssistantMessages = MAX_ASSISTANT_MESSAGES;
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessage message = history.get(i);
            if (message.getRole() == ChatMessage.Role.ASSISTANT) {
                if (remainingAssistantMessages == 0 || !isUsableAssistant(message)) {
                    continue;
                }
                remainingAssistantMessages--;
            }
            selected.addFirst(message);
        }
        return new ArrayList<>(selected);
    }

    /**
     * 中断与限流落库的助手消息不占名额：前者是半截答案，后者是「排队人数过多」这类模板话
     * 拿它们消解指代只会把残缺或无关的实体带进 rewrite，让名额留给再往前那条真回答更划算
     * 状态缺失按正常对待，宁可多带一条也别把真答案误判掉
     */
    private boolean isUsableAssistant(ChatMessage message) {
        ChatMessage.MessageStatus status = message.getMessageStatus();
        return status == null || status == ChatMessage.MessageStatus.NORMAL;
    }

    /**
     * 构造改写请求：固定低温度（0.1）、窄采样（topP=0.3）并关闭思考链，保证结构化 JSON 稳定且低延迟
     */
    private ChatRequest buildRewriteRequest(String systemPrompt,
                                            String question,
                                            List<ChatMessage> rewriteHistory) {
        List<ChatMessage> messages = new ArrayList<>();
        if (StrUtil.isNotBlank(systemPrompt)) {
            messages.add(ChatMessage.system(systemPrompt));
        }
        messages.addAll(rewriteHistory);
        // 末条恒为当前问题，提示词「消息结构」一节据此定位，别在这后面再追加任何消息
        messages.add(ChatMessage.user(question));

        return ChatRequest.builder()
                .messages(messages)
                .temperature(0.1D)
                .topP(0.3D)
                .thinking(false)
                .build();
    }

    /**
     * 解析模型返回的 JSON（期望格式 {@code {"rewrite":"...", "sub_questions":[...]}}），任一格式异常均返回 {@code null} 触发上层降级
     */
    private RewriteResult parseRewriteAndSplit(String raw) {
        try {
            // ① 移除可能存在的 Markdown 代码块标记（如 ```json ... ```），容错模型不遵守纯 JSON 约定
            String cleaned = LLMResponseCleaner.stripMarkdownCodeFence(raw);

            JsonElement root = JsonParser.parseString(cleaned);
            if (!root.isJsonObject()) {
                return null;
            }
            // ② 提取主改写句与非空字符串子问题数组
            JsonObject obj = root.getAsJsonObject();
            String rewrite = obj.has("rewrite") ? obj.get("rewrite").getAsString().trim() : "";
            List<String> subs = new ArrayList<>();
            if (obj.has("sub_questions") && obj.get("sub_questions").isJsonArray()) {
                JsonArray arr = obj.getAsJsonArray("sub_questions");
                for (JsonElement el : arr) {
                    if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                        String s = el.getAsString().trim();
                        if (StrUtil.isNotBlank(s)) {
                            subs.add(s);
                        }
                    }
                }
            }
            // ③ 主改写为空视为解析无效，返回 null 交由上层回退 normalizedQuestion
            if (StrUtil.isBlank(rewrite)) {
                return null;
            }
            // ④ 子问题数组缺失或全空时，自动补齐为单元素 [rewrite]，保障下游不出现空子问列表
            if (CollUtil.isEmpty(subs)) {
                subs = List.of(rewrite);
            }
            return new RewriteResult(rewrite, subs);
        } catch (Exception e) {
            log.warn("解析改写+拆分结果失败，raw={}", raw, e);
            return null;
        }
    }

    /**
     * 关闭 LLM 改写时的确定性降级切分：按中英文问号、句号、分号与换行符拆分子问，并统一补齐问号结尾
     */
    private List<String> ruleBasedSplit(String question) {
        // 兜底：按常见分隔符拆分
        List<String> parts = Arrays.stream(question.split("[?？。；;\\n]+"))
                .map(String::trim)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toList());

        if (CollUtil.isEmpty(parts)) {
            return List.of(question);
        }
        return parts.stream()
                .map(s -> s.endsWith("？") || s.endsWith("?") ? s : s + "？")
                .toList();
    }
}
