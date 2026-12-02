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

package com.nageoffer.ai.ragent.infra.model;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import com.nageoffer.ai.ragent.infra.enums.ModelProvider;
import com.nageoffer.ai.ragent.infra.enums.Tier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 【14天精读 · Day 13】infra-ai 模型选择器：按三档位路由（chat）或优先级排序（embedding/rerank/vlm）构造有序健康候选列表
 * <p>
 * 1. 本文件职责：
 *    将静态 YAML 配置（{@link AIModelProperties}）与动态健康状态（{@link ModelHealthStore}）结合，
 *    为本次调用产出按优先级排好序、已剔除不可用候选的 {@code List<ModelTarget>}：
 *    - {@code chat} 组走三档位机制（{@code fast / standard / deep}）：任务 → 档位（{@link Tier}）→ 档位内有序候选 + 档位超时预算；
 *    - {@code embedding / rerank / vlm} 组走 {@code defaultModel + priority} 的传统排序（无档位超时预算，走 HTTP 客户端默认）。
 * <p>
 * 2. 上下游调用关系与架构边界：
 *    - 上游调用方（全部位于 {@code infra-ai} 模块）：{@code RoutingLLMService}（同步/流式对话）、
 *      {@code RoutingEmbeddingService}、{@code RoutingRerankService}、{@code RoutingVlmService}；
 *      配置一致性由启动期 {@link ChatTierConfigValidator} 提前 fail-fast 校验。
 *    - 为何仅服务于 {@code infra-ai}，而不覆盖主 Agent 单模型：
 *      主 Agent（{@code ReActAgent}、摘要器、记忆 Judge）由 {@code AgentEngineConfiguration} 直接绑定 {@code agent.chat} 单一模型
 *      （仅复用 {@code ai.providers} 的 URL 与 API Key），刻意不走多候选切换。因为多轮 ReAct 工具调用深度耦合特定供应商的
 *      Formatter、工具流完整性校验及推理签名回传（如 DeepSeek/Kimi/ZenMux Gemini 思考签名），在会话中途静默切模型会破坏工具协议与行为一致性；
 *      而 {@code infra-ai} 承接的是无状态/单次调用（RAG 改写、标题、入库富化、向量、重排、图生文），天然适合分档选型与透明容错。
 *    - 下游依赖：{@link AIModelProperties}（物理候选注册表、档位定义、供应商配置）、{@link ModelHealthStore}（熔断预过滤）。
 * <p>
 * 3. 解决的痛点与设计取舍：
 *    - 痛点：不同业务对延迟、质量、成本诉求差异极大，若只靠全局 {@code priority} 排序，低风险高频任务（标题/改写）与重思考回答无法分流。
 *    - 取舍：在 {@code chat} 组下把 {@code candidates} 降级为纯物理模型注册表，由三档 {@code tiers} 各自声明局部候选顺序与 {@code timeoutMs}
 *      （流式作 TTFT 首包预算，同步作整段调用超时）；同时支持调用方通过 {@code override} 升/降档，或用 {@code preferredModelId} 临时置顶。
 * <p>
 * 4. 并发与熔断预过滤边界：
 *    - 本类只读配置快照与 {@link ModelHealthStore#isUnavailable}，无内部可变状态，完全线程安全；
 *    - {@link #buildModelTarget} 里的 {@code isUnavailable} 是轻量无锁预过滤，真正具备原子竞争保护的熔断放行与半开单探测准入
 *      发生在下游 {@link ModelRoutingExecutor} / {@code RoutingLLMService} 调用 {@link ModelHealthStore#allowCall} 之时。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelSelector {

    /**
     * AI 模型与三档位静态配置（ai.providers / ai.chat.tiers / ai.embedding / ai.rerank / ai.vlm）
     */
    private final AIModelProperties properties;

    /**
     * 进程内模型健康状态存储：此处用于预过滤已熔断或半开探测已占满的不可用候选
     */
    private final ModelHealthStore healthStore;

    /**
     * 选择 chat 候选（默认档位）
     * <p>
     * 档位解析：深度思考走 deepThinkingTier，否则兜底 defaultTier
     */
    public List<ModelTarget> selectChatCandidates(boolean thinking) {
        return selectChatCandidates(thinking, null, null);
    }

    /**
     * 选择 chat 候选，并按显式档位覆盖
     * <p>
     * override 语义：非空时使用该档位（想要更快/更强模型时由调用点传入），为空走默认解析
     */
    public List<ModelTarget> selectChatCandidates(boolean thinking, Tier override) {
        return selectChatCandidates(thinking, override, null);
    }

    /**
     * 选择 chat 候选，按显式档位覆盖，并将 preferred 模型置于队首
     * <p>
     * preferred 语义：优先该模型，失败后回退到解析出的档位的其余候选
     *
     * @param override         档位覆盖，为空走默认解析（深度思考→deepThinkingTier，否则 defaultTier）
     * @param preferredModelId 优先模型 id，为空时等同于无 preferred
     */
    public List<ModelTarget> selectChatCandidates(boolean thinking, Tier override, String preferredModelId) {
        AIModelProperties.ModelGroup group = properties.getChat();
        if (group == null) {
            return List.of();
        }
        // ① 先按「thinking 最高优 > override > defaultTier」确定目标档位
        String tierName = resolveTierName(group, thinking, override);
        // ② 用户请求思考时，路由与 preferred 都必须过滤掉不支持思考的模型
        return buildTierTargets(group, tierName, preferredModelId, thinking);
    }

    /**
     * 选择向量嵌入候选列表（走 defaultModel + priority 排序）
     */
    public List<ModelTarget> selectEmbeddingCandidates() {
        return selectCandidates(properties.getEmbedding());
    }

    /**
     * 选择重排序候选列表（走 defaultModel + priority 排序，允许 NOOP 供应商占位）
     */
    public List<ModelTarget> selectRerankCandidates() {
        return selectCandidates(properties.getRerank());
    }

    /**
     * 选择视觉多模态（图生文）候选列表（走 defaultModel + priority 排序）
     */
    public List<ModelTarget> selectVlmCandidates() {
        return selectCandidates(properties.getVlm());
    }

    // ==================== chat：档位机制 ====================

    /**
     * 解析最终命中的 chat 档位名：深度思考优先级高于调用方传入的 override，保证思考请求不会误落入快速档
     */
    private String resolveTierName(AIModelProperties.ModelGroup group, boolean thinking, Tier override) {
        // ① 开启深度思考且配置了 deepThinkingTier（通常为 deep）时强制走深度档
        if (thinking && StrUtil.isNotBlank(group.getDeepThinkingTier())) {
            return group.getDeepThinkingTier();
        }
        // ② 未要求深度思考时，尊重调用方显式指定的档位（如 Tier.FAST 用于标题/改写）
        if (override != null) {
            return override.getKey();
        }
        // ③ 兜底走默认档（通常为 standard）
        return group.getDefaultTier();
    }

    /**
     * 按档位构造有序候选：preferred 置队首，随后拼接档位候选（去重），逐个过滤未启用/不健康/未登记
     * <p>
     * requireThinking 为 true 时额外剔除 {@code supportsThinking != true} 的候选（含 preferred），
     * 避免把思考请求路由到无法思考的模型；命中的档位超时预算随每个 target 下沉
     *
     * @param requireThinking 是否要求候选支持思考链
     */
    private List<ModelTarget> buildTierTargets(AIModelProperties.ModelGroup group, String tierName,
                                                  String preferredModelId, boolean requireThinking) {
        // ① 把 ai.chat.candidates 转成 id -> ModelCandidate 物理注册表，便于按档位声明的 id 列表精确查表
        Map<String, AIModelProperties.ModelCandidate> registry = buildRegistry(group.getCandidates());

        List<String> orderedIds = new ArrayList<>();
        // ② 若调用方指定了优先模型，先做登记与思考能力校验，通过则抢占队首（失败后自然回退到下方拼接的档位候选）
        if (StrUtil.isNotBlank(preferredModelId)) {
            AIModelProperties.ModelCandidate preferred = registry.get(preferredModelId);
            if (preferred == null) {
                log.warn("Chat preferred 模型未在注册表登记，忽略并回退档位候选: preferredModelId={}", preferredModelId);
            } else if (requireThinking && !supportsThinking(preferred)) {
                log.warn("Chat preferred 模型不支持思考，思考请求下忽略: preferredModelId={}", preferredModelId);
            } else {
                orderedIds.add(preferredModelId);
            }
        }

        // ③ 取出命中档位的超时预算与局部有序候选 id 列表，去重拼接在队首之后
        AIModelProperties.TierConfig tier = group.getTiers() == null ? null : group.getTiers().get(tierName);
        Long timeoutMs = tier == null ? null : tier.getTimeoutMs();
        if (tier == null) {
            log.warn("Chat 档位配置缺失: tier={}", tierName);
        } else {
            for (String id : tier.getCandidates()) {
                if (!orderedIds.contains(id)) {
                    orderedIds.add(id);
                }
            }
        }

        // ④ 逐个做可用性过滤并组装 ModelTarget（把档位 timeoutMs 下沉进每个 target，供同步超时或流式 TTFT 探测使用）
        Map<String, AIModelProperties.ProviderConfig> providers = properties.getProviders();
        List<ModelTarget> targets = new ArrayList<>();
        for (String id : orderedIds) {
            AIModelProperties.ModelCandidate candidate = registry.get(id);
            if (candidate == null) {
                log.warn("Chat 档位候选 id 未在注册表登记: id={}, tier={}", id, tierName);
                continue;
            }
            if (Boolean.FALSE.equals(candidate.getEnabled())) {
                continue;
            }
            if (requireThinking && !supportsThinking(candidate)) {
                continue;
            }
            ModelTarget target = buildModelTarget(candidate, providers, timeoutMs);
            if (target != null) {
                targets.add(target);
            }
        }
        return targets;
    }

    private boolean supportsThinking(AIModelProperties.ModelCandidate candidate) {
        return Boolean.TRUE.equals(candidate.getSupportsThinking());
    }

    /**
     * 构建物理模型注册表（LinkedHashMap 保留配置声明顺序）
     */
    private Map<String, AIModelProperties.ModelCandidate> buildRegistry(List<AIModelProperties.ModelCandidate> candidates) {
        Map<String, AIModelProperties.ModelCandidate> registry = new LinkedHashMap<>();
        if (candidates == null) {
            return registry;
        }
        for (AIModelProperties.ModelCandidate candidate : candidates) {
            if (candidate != null) {
                registry.put(resolveId(candidate), candidate);
            }
        }
        return registry;
    }

    // ==================== embedding/rerank/vlm：defaultModel + priority ====================

    /**
     * 非 chat 能力组的通用选型入口：先按 defaultModel 与 priority 排序，再做健康与供应商过滤
     */
    private List<ModelTarget> selectCandidates(AIModelProperties.ModelGroup group) {
        if (group == null || group.getCandidates() == null) {
            return List.of();
        }
        List<AIModelProperties.ModelCandidate> orderedCandidates =
                filterAndSortCandidates(group.getCandidates(), group.getDefaultModel());
        return buildAvailableTargets(orderedCandidates);
    }

    /**
     * 过滤并排序候选模型列表：先剔除禁用项，再按「首选模型置顶 → priority 升序 → id 字典序」确定性排序
     */
    private List<AIModelProperties.ModelCandidate> filterAndSortCandidates(List<AIModelProperties.ModelCandidate> candidates,
                                                                           String firstChoiceModelId) {
        return candidates.stream()
                .filter(c -> c != null && !Boolean.FALSE.equals(c.getEnabled()))
                .sorted(Comparator
                        // false 排在 true 前面，因此命中 firstChoiceModelId 的候选固定排第一位
                        .comparing((AIModelProperties.ModelCandidate c) ->
                                !Objects.equals(resolveId(c), firstChoiceModelId))
                        .thenComparing(AIModelProperties.ModelCandidate::getPriority,
                                Comparator.nullsLast(Integer::compareTo))
                        .thenComparing(AIModelProperties.ModelCandidate::getId,
                                Comparator.nullsLast(String::compareTo)))
                .collect(Collectors.toList());
    }

    private List<ModelTarget> buildAvailableTargets(List<AIModelProperties.ModelCandidate> candidates) {
        Map<String, AIModelProperties.ProviderConfig> providers = properties.getProviders();

        // embedding/rerank/vlm 无档位预算，timeoutMs 传 null，超时走 HTTP 客户端默认
        return candidates.stream()
                .map(candidate -> buildModelTarget(candidate, providers, null))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    // ==================== 通用 ====================

    /**
     * 校验单个候选的熔断状态与供应商配置，组装可执行的 ModelTarget；不可用返回 null
     */
    private ModelTarget buildModelTarget(AIModelProperties.ModelCandidate candidate,
                                         Map<String, AIModelProperties.ProviderConfig> providers,
                                         Long timeoutMs) {
        String modelId = resolveId(candidate);

        // ① 熔断快速预过滤：跳过尚在 OPEN 冷却期内、或 HALF_OPEN 探测名额已被占用的模型
        //    注意：当 OPEN 冷却刚好到期时 isUnavailable 返回 false，允许该候选进入列表，由下游 allowCall 原子竞争唯一探测名额
        if (healthStore.isUnavailable(modelId)) {
            return null;
        }

        // ② 绑定供应商连接信息（URL/API Key）；NOOP 供应商（如空重排实现 NoopRerankClient）无需真实外部配置，予以豁免
        AIModelProperties.ProviderConfig provider = providers.get(candidate.getProvider());
        if (provider == null && !ModelProvider.NOOP.matches(candidate.getProvider())) {
            log.warn("Provider配置缺失: provider={}, modelId={}", candidate.getProvider(), modelId);
            return null;
        }

        return new ModelTarget(modelId, candidate, provider, timeoutMs);
    }

    /**
     * 解析候选唯一标识（与 ChatTierConfigValidator 保持一致）：显式配置 id 优先，缺省回退 provider::model
     */
    private String resolveId(AIModelProperties.ModelCandidate candidate) {
        if (StrUtil.isNotBlank(candidate.getId())) {
            return candidate.getId();
        }
        return String.format("%s::%s",
                Objects.toString(candidate.getProvider(), "unknown"),
                Objects.toString(candidate.getModel(), "unknown"));
    }
}
