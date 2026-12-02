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

import com.nageoffer.ai.ragent.infra.config.AIModelProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【14天精读 · Day 13】infra-ai 模型健康状态存储器：按 modelId 维护进程内三态熔断器（CLOSED / OPEN / HALF_OPEN）
 * <p>
 * 1. 本文件职责：
 *    为 {@code infra-ai} 所有多候选路由模型提供轻量、零外部依赖的熔断与半开单探测控制：
 *    记录每个候选的连续失败次数、熔断冷却截止时间以及半开探测占位令牌，避免请求持续打向故障供应商导致雪崩与高尾延迟。
 * <p>
 * 2. 上下游调用关系：
 *    - 上游选型预过滤：{@link ModelSelector#buildModelTarget} 调用 {@link #isUnavailable}，提前剔除明显熔断中的候选；
 *    - 上游同步路由：{@link ModelRoutingExecutor#executeWithFallback} 调用 {@link #allowCall} / {@link #markSuccess} /
 *      {@link #markFailure} / {@link #releaseHalfOpenPermit}；
 *    - 上游流式路由：{@code RoutingLLMService#streamChat} 与 {@code awaitFirstPacket} 同样使用上述四个方法，保证同步与流式熔断口径完全一致；
 *    - 下游配置来源：{@link AIModelProperties.Selection}，提供 {@code failureThreshold}（默认连续失败 2 次熔断）
 *      与 {@code openDurationMs}（默认熔断打开 30000ms）。
 * <p>
 * 3. 三态熔断器状态流转与核心设计取舍：
 *    - {@code CLOSED}（正常放行）：连续失败计数累加，一旦 {@link #markSuccess} 即清零；连续失败达到 {@code failureThreshold} 则转入 {@code OPEN}。
 *    - {@code OPEN}（熔断拒绝）：在 {@code openUntil > now} 冷却期内直接拒绝全部流量；冷却到期后，首个进入 {@link #allowCall} 的线程
 *      原子转为 {@code HALF_OPEN}、置 {@code halfOpenInFlight = true} 并签发全局递增的唯一探测令牌 {@code halfOpenToken}。
 *    - {@code HALF_OPEN}（单探测恢复）：同一时刻只允许 1 条在途探测请求放行，其余并发请求直接被拒绝，防止刚恢复的供应商被瞬间打垮：
 *      (a) 探测成功（{@link #markSuccess}）→ 回到 {@code CLOSED}，全面恢复流量；
 *      (b) 探测失败（{@link #markFailure}）→ 立即重新打回 {@code OPEN} 并刷新冷却期（不重新等连续失败阈值）；
 *      (c) 探测中途被非故障原因中止（用户主动取消、内容安全拒收、流式首包等待 {@code InterruptedException}）→
 *          调用 {@link #releaseHalfOpenPermit} 凭令牌归还名额（保持 {@code HALF_OPEN}、置 {@code halfOpenInFlight = false}），
 *          既不误判模型故障，也避免 {@code halfOpenInFlight} 永久滞留 {@code true} 导致该模型彻底死锁在半开不可用态！
 * <p>
 * 4. 并发与熔断边界：
 *    - 作用域为单 JVM 进程内存态（不跨实例共享），状态读写均按 {@code modelId} 分片；
 *    - 所有状态变更都在 {@link ConcurrentHashMap#compute} / {@code computeIfPresent} 的桶级锁内原子完成，不同模型之间零锁竞争；
 *    - {@link #isUnavailable} 是面向 {@link ModelSelector} 的快速无锁提示读，真正具有线程安全强一致保障的准入闸门是 {@link #allowCall}。
 */
@Component
@RequiredArgsConstructor
public class ModelHealthStore {

    /**
     * 模型选择与熔断参数配置（ai.selection.failure-threshold / ai.selection.open-duration-ms）
     */
    private final AIModelProperties properties;

    /**
     * 按 modelId 隔离的熔断器状态表，依赖 ConcurrentHashMap#compute 提供按 key 粒度的原子状态机流转
     */
    private final Map<String, ModelHealth> healthById = new ConcurrentHashMap<>();

    /**
     * 全局单调递增的半开探测令牌发号器（正整数）；用于防 ABA 误释放：每次探测只认自己领到的那张令牌
     */
    private final AtomicLong probeTokenSeq = new AtomicLong();

    /**
     * 模型调用许可：CLOSED 态放行时 halfOpenToken 为 0（不持有探测名额）；HALF_OPEN 态唯一探测放行时为正整数令牌
     */
    public record CallPermit(String modelId, long halfOpenToken) {
    }

    /**
     * 快速预检模型当前是否明显不可用（供 ModelSelector 提前剔除明显熔断项）
     * 注意：此方法不加锁，仅作初筛提示；冷却刚到期的 OPEN 模型会返回 false，放进候选列表后再由 allowCall 原子抢占唯一探测名额
     */
    public boolean isUnavailable(String id) {
        ModelHealth health = healthById.get(id);
        if (health == null) {
            return false;
        }
        // ① 处于 OPEN 且冷却尚未结束 -> 不可用
        if (health.state == State.OPEN && health.openUntil > System.currentTimeMillis()) {
            return true;
        }
        // ② 处于 HALF_OPEN 且唯一的探测名额已被别的请求占走 -> 不可用
        return health.state == State.HALF_OPEN && health.halfOpenInFlight;
    }

    /**
     * 原子申请本次模型调用许可：返回非空 CallPermit 表示放行，返回 null 表示当前熔断或半开名额已满而拒绝调用
     */
    public CallPermit allowCall(String id) {
        if (id == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        AtomicReference<CallPermit> granted = new AtomicReference<>();
        // 在 ConcurrentHashMap.compute 内原子完成「读状态 -> 判断冷却/在途 -> 翻转状态 -> 签发令牌」
        healthById.compute(id, (k, v) -> {
            if (v == null) {
                v = new ModelHealth();
            }
            // ① OPEN 态处理：冷却未到期直接拒放；冷却已到期则由当前线程率先切入 HALF_OPEN 并独占唯一探测名额
            if (v.state == State.OPEN) {
                if (v.openUntil > now) {
                    return v;
                }
                v.state = State.HALF_OPEN;
                v.halfOpenInFlight = true;
                v.halfOpenToken = probeTokenSeq.incrementAndGet();
                granted.set(new CallPermit(id, v.halfOpenToken));
                return v;
            }
            // ② HALF_OPEN 态处理：若已有探测在途则拒放；若上次探测通过 releaseHalfOpenPermit 归还了名额（halfOpenInFlight=false），
            //    则由本线程签发一张全新的递增令牌接手探测
            if (v.state == State.HALF_OPEN) {
                if (v.halfOpenInFlight) {
                    return v;
                }
                v.halfOpenInFlight = true;
                v.halfOpenToken = probeTokenSeq.incrementAndGet();
                granted.set(new CallPermit(id, v.halfOpenToken));
                return v;
            }
            // ③ CLOSED 态正常放行：签发 halfOpenToken = 0L 的普通许可，后续即使调用 releaseHalfOpenPermit 也是零开销空操作
            granted.set(new CallPermit(id, 0L));
            return v;
        });
        return granted.get();
    }

    /**
     * 记录调用成功：无论此前是 CLOSED（清除偶发失败计数）还是 HALF_OPEN（半开探测成功），一律恢复为健康的 CLOSED 态
     */
    public void markSuccess(String id) {
        if (id == null) {
            return;
        }
        healthById.compute(id, (k, v) -> {
            if (v == null) {
                return new ModelHealth();
            }
            v.state = State.CLOSED;
            v.consecutiveFailures = 0;
            v.openUntil = 0L;
            v.halfOpenInFlight = false;
            return v;
        });
    }

    /**
     * 记录真实模型故障（不含主动取消与内容安全拒收）：驱动 CLOSED → OPEN 或 HALF_OPEN → OPEN 状态流转
     */
    public void markFailure(String id) {
        if (id == null) {
            return;
        }
        long now = System.currentTimeMillis();
        healthById.compute(id, (k, v) -> {
            if (v == null) {
                v = new ModelHealth();
            }
            // ① 半开探测一旦失败，说明模型仍未恢复：不等连续失败阈值，立刻重新熔断并开启新一轮完整冷却期
            if (v.state == State.HALF_OPEN) {
                v.state = State.OPEN;
                v.openUntil = now + properties.getSelection().getOpenDurationMs();
                v.consecutiveFailures = 0;
                v.halfOpenInFlight = false;
                return v;
            }
            // ② CLOSED 态累加连续失败次数；达到 failureThreshold（默认 2 次）触发熔断，并清零计数留待恢复后重新计起
            v.consecutiveFailures++;
            if (v.consecutiveFailures >= properties.getSelection().getFailureThreshold()) {
                v.state = State.OPEN;
                v.openUntil = now + properties.getSelection().getOpenDurationMs();
                v.consecutiveFailures = 0;
            }
            return v;
        });
    }

    /**
     * 仅释放当前凭证持有的半开探测名额（用于主动取消、内容审查拒收或流式首包等待被中断时）
     */
    public void releaseHalfOpenPermit(CallPermit permit) {
        // ① 普通 CLOSED 态许可的 halfOpenToken 为 0，直接短路返回，调用方无需自行区分是否在半开态
        if (permit == null || permit.halfOpenToken() <= 0L) {
            return;
        }
        // ② 为什么必须校验 v.halfOpenToken == permit.halfOpenToken() 而不能直接把 halfOpenInFlight 置 false：
        //    防并发 ABA 误释放——若先前那次探测因超时/其他路径已结束且熔断器经历新一轮流转后由线程 B 拿到了新令牌，
        //    迟到的线程 A 带着旧令牌调用本方法时会被令牌比对拦下，绝不会误把线程 B 正在使用的探测名额放空
        healthById.computeIfPresent(permit.modelId(), (k, v) -> {
            if (v.state == State.HALF_OPEN && v.halfOpenInFlight && v.halfOpenToken == permit.halfOpenToken()) {
                // 保持 HALF_OPEN 状态只归还占位，让下一条正常请求能立刻接手完成恢复探测，彻底避免半开状态永久卡死
                v.halfOpenInFlight = false;
            }
            return v;
        });
    }

    /**
     * 单个候选模型的熔断状态机数据载体（仅在 ConcurrentHashMap.compute 锁内修改）
     */
    private static class ModelHealth {
        /**
         * CLOSED 态下的连续失败次数；任意一次成功即清零
         */
        private int consecutiveFailures;
        /**
         * OPEN 态熔断冷却截止时间戳（毫秒），超过后允许进入 HALF_OPEN 探测
         */
        private long openUntil;
        /**
         * HALF_OPEN 态下是否已有唯一探测请求正在执行
         */
        private boolean halfOpenInFlight;
        /**
         * 当前在途半开探测的唯一单调令牌，用于 releaseHalfOpenPermit 精确核验归还权
         */
        private long halfOpenToken;
        /**
         * 当前三态熔断器状态
         */
        private State state;

        private ModelHealth() {
            this.consecutiveFailures = 0;
            this.openUntil = 0L;
            this.halfOpenInFlight = false;
            this.halfOpenToken = 0L;
            this.state = State.CLOSED;
        }
    }

    /**
     * 断路器三态定义：闭合正常（CLOSED） → 熔断拒绝（OPEN） → 单请求半开探测（HALF_OPEN）
     */
    private enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }
}
