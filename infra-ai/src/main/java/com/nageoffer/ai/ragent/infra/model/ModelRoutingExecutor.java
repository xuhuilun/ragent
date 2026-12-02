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

import com.nageoffer.ai.ragent.framework.errorcode.BaseErrorCode;
import com.nageoffer.ai.ragent.framework.cancellation.TaskCancellation;
import com.nageoffer.ai.ragent.framework.exception.RemoteException;
import com.nageoffer.ai.ragent.infra.enums.ModelCapability;
import com.nageoffer.ai.ragent.infra.http.ModelClientException;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Function;

/**
 * 【14天精读 · Day 13】infra-ai 同步模型路由执行器：统一封装多候选依次重试（Fallback）、熔断准入与异常分流
 * <p>
 * 1. 本文件职责：
 *    作为 {@code infra-ai} 同步阻塞调用的通用故障转移模板，按 {@link ModelSelector} 给出的候选顺序逐一尝试调用，
 *    并在每次调用前后与 {@link ModelHealthStore} 联动完成准入审批、成功恢复、故障计数、半开令牌归还与链路追踪打标。
 * <p>
 * 2. 上下游调用关系与适用边界：
 *    - 上游调用方：{@code RoutingLLMService#chat}（三个同步重载）、{@code RoutingEmbeddingService}、{@code RoutingRerankService}；
 *    - 不覆盖的两条链路：
 *      (1) 流式 {@code RoutingLLMService#streamChat} 需要「首包前缓冲切换 + 首包提交后锁死通道」，无法套用本同步模板，
 *          而是直接与 {@code ProbeStreamBridge} / {@link ModelHealthStore} 配合；
 *      (2) 主 Agent 单模型（{@code agent.chat}）刻意不做多模型容错，不经过本执行器（原因见 {@link ModelSelector} 类注释）。
 *    - 下游协作：{@link ModelHealthStore}（三态熔断器）、{@link ModelCaller}（实际发起 HTTP 调用的回调）、
 *      {@link TaskCancellation}（主动取消识别）、{@link ModelClientException}（内容安全拒收识别）与 OpenTelemetry {@code Span.current()}。
 * <p>
 * 3. 解决的痛点与设计取舍（异常三分类边界）：
 *    - 主动取消（{@link TaskCancellation#isCancellation}）：用户点停止/断连导致线程中断，绝非模型故障。
 *      既不记失败（防止误触发熔断），也不降级切换下一个模型（防止白烧下一个供应商的 token），若占用了半开探测名额则立刻归还并立即外抛取消异常。
 *    - 内容安全拒收（{@link ModelClientException#isContentRejected}）：上游明确返回审核拦截，说明该供应商服务完全在线。
 *      不能记入熔断失败（否则几条敏感输入就能把正常供应商打熔断、波及所有无辜用户），只需归还半开探测名额；
 *      但仍继续尝试下一个候选（不同供应商风控尺度不同，备选候选可能通过）。
 *    - 真实服务故障（超时/5xx/429/网络异常等）：调用 {@code markFailure} 累加失败或重开熔断，再切换到下一个候选。
 * <p>
 * 4. 并发、熔断与追踪边界：
 *    - 自身无状态，可被多线程并发安全调用；每个候选的准入与状态翻转均由 {@link ModelHealthStore} 原子保证；
 *    - 节点 Span 建在各客户端真正发 HTTP 的方法里，不建在本执行器，本类只向调用方当前 Span 补写实际命中的模型与降级标签。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelRoutingExecutor {

    /**
     * OTel 标签：本次最终成功提供服务的模型 ID
     */
    private static final AttributeKey<String> MODEL_ID = AttributeKey.stringKey("ragent.model.id");

    /**
     * OTel 标签：是否在本次候选列表中发生了运行时降级（命中非首位候选）
     */
    private static final AttributeKey<Boolean> MODEL_FALLBACK = AttributeKey.booleanKey("ragent.model.fallback");

    /**
     * OTel 标签：记录最近一次尝试失败的候选模型与错误摘要
     */
    private static final AttributeKey<String> MODEL_FAILED = AttributeKey.stringKey("ragent.model.failed");

    /**
     * 降级成功不算失败，标 WARNING 让它在 LangFuse 里显眼，又不和 ERROR 混在一起
     */
    private static final AttributeKey<String> LANGFUSE_LEVEL = AttributeKey.stringKey("langfuse.observation.level");

    /**
     * 进程内三态熔断器存储，负责原子发放 CallPermit、回写成功/失败与归还半开探测名额
     */
    private final ModelHealthStore healthStore;

    /**
     * 按候选顺序执行同步模型调用，遇可降级异常自动切换下一个健康候选，全部耗尽则抛 {@link RemoteException}
     */
    public <C, T> T executeWithFallback(
            ModelCapability capability,
            List<ModelTarget> targets,
            Function<ModelTarget, C> clientResolver,
            ModelCaller<C, T> caller) {
        String label = capability.getDisplayName();
        if (targets == null || targets.isEmpty()) {
            throw new RemoteException("No " + label + " model candidates available");
        }

        Throwable last = null;
        for (ModelTarget target : targets) {
            // ① 按候选的 provider 查找对应客户端 Bean；缺失时记告警并跳过，不误伤模型健康状态
            C client = clientResolver.apply(target);
            if (client == null) {
                log.warn("{} provider client missing: provider={}, modelId={}", label, target.candidate().getProvider(), target.id());
                continue;
            }
            // ② 原子申请熔断放行许可：
            //    - CLOSED 返回 halfOpenToken=0 的普通许可；
            //    - OPEN 且冷却已满时原子转入 HALF_OPEN，仅第一位竞争者拿到唯一非零探测令牌，其余并发线程返回 null 直接跳过
            ModelHealthStore.CallPermit permit = healthStore.allowCall(target.id());
            if (permit == null) {
                continue;
            }

            try {
                // ③ 执行实际远程调用；一旦成功立即重置熔断器为 CLOSED、记录最终服务模型并返回
                T response = caller.call(client, target);
                healthStore.markSuccess(target.id());
                recordServedModel(target, targets);
                return response;
            } catch (Exception e) {
                // ④ 异常分流 1 — 主动取消：
                //    任务取消不是模型故障：不降级、不累计失败，半开探测只归还占用的名额，并还原中断标记后立即终止循环
                if (TaskCancellation.isCancellation(e)) {
                    healthStore.releaseHalfOpenPermit(permit);
                    throw TaskCancellation.asCancellation(e);
                }
                last = e;
                Span.current().setAttribute(MODEL_FAILED, target.id() + ": " + e.getMessage());
                // ⑤ 异常分流 2 — 内容安全拒收：
                //    审查拒收说明供应商在线，计入熔断会让一类输入拖垮整个候选；归还半开探测名额后继续试下一个候选（不同供应商审查策略不同）
                if (ModelClientException.isContentRejected(e)) {
                    healthStore.releaseHalfOpenPermit(permit);
                    log.warn("{} 内容被拒绝，请尝试下一步。modelId={}, provider={}, cause={}", label, target.id(), target.candidate().getProvider(), e.getMessage());
                    continue;
                }
                // ⑥ 异常分流 3 — 真实模型/网络故障：累计连续失败次数（或半开探测失败直接重开熔断），切入下一个候选
                healthStore.markFailure(target.id());
                log.warn("{} model failed, fallback to next. modelId={}, provider={}", label, target.id(), target.candidate().getProvider(), e);
            }
        }

        // ⑦ 所有候选均不可用或调用失败，携带最后一个异常向上抛出统一远程异常
        throw new RemoteException(
                "All " + label + " model candidates failed: " + (last == null ? "unknown" : last.getMessage()),
                last,
                BaseErrorCode.REMOTE_ERROR
        );
    }

    /**
     * 写到调用方当前的阶段 span 上，没装 OTel SDK 或不在追踪链路里时是空操作
     * 只认本次候选列表的首位：已熔断的模型在 ModelSelector 里就被剔除，换到备选也不标降级，只能从 model.id 看出
     */
    private static void recordServedModel(ModelTarget served, List<ModelTarget> targets) {
        Span span = Span.current();
        span.setAttribute(MODEL_ID, served.id());
        // 仅当本次运行期从 targets[0] 故障转移到后续候选时，打上 fallback 与 WARNING 观测等级
        if (served != targets.get(0)) {
            span.setAttribute(MODEL_FALLBACK, true);
            span.setAttribute(LANGFUSE_LEVEL, "WARNING");
        }
    }
}
