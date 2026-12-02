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

package com.nageoffer.ai.ragent.agent.memory;

import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.dao.entity.AgentMemoryCursorDO;
import com.nageoffer.ai.ragent.agent.dao.entity.AgentMessageDO;
import com.nageoffer.ai.ragent.agent.memory.AgentMemoryOutcome.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【14天精读 · Day 12】长期记忆后台学习器：每轮对话结束后异步触发，从用户跨会话发言中自动沉淀长期事实
 * <p>
 * 1. 本文件职责：
 *    编排后台长期记忆学习的完整状态机（原注主链路）：
 *    拿用户锁 → 读后台游标之后的未整理发言（按用户累计，够 3 条才继续，一批最多 {@link #MAX_MESSAGES} 条）
 *    → 补所在对话的原文背景 → 事务外执行一次 LLM Judge 裁决与内存预演 → 短事务内原子推进游标并落库 → 放锁；
 *    这批之后的发言留给下次触发。主动整理（{@code AgentMemoryFlusher}）处理过的发言照样会在这里被重读，
 *    靠 Judge 对照已有记忆与表达时间 {@code expressedAt} 算出差异，再由 {@link AgentMemoryEdit#plan} 去重，不重复、不倒退。
 * <p>
 * 2. 上下游调用关系：
 *    - 上游入口 1：{@code AgentChatServiceImpl#startRun} 在本轮用户消息入库前调用 {@link #ensureCursor}，为首次纳入的用户立起消费界线；
 *    - 上游入口 2：{@code AgentChatServiceImpl#scheduleMemoryExtraction} 在流结束且释放会话闸门后，
 *      投递到 {@code Schedulers.boundedElastic()} 异步调用 {@link #learn}；
 *    - 同级写入口：{@code AgentMemoryFlusher}（响应 {@code flush_memory} 工具的主动整理）与本类共用同一把用户锁与持久化层；
 *    - 下游协作：{@link AgentMemoryLock}（Redisson 用户级分布式锁）、{@link AgentMemoryRepository}（读数与短事务提交）、
 *      {@link AgentMemoryJudge}（调用主模型裁决 {@code ADD/UPDATE/DELETE}）、{@link AgentMemoryEdit}（校验、去重与容量淘汰预演）。
 * <p>
 * 3. 解决的痛点与设计取舍：
 *    - 痛点 1（长事务拖垮连接池）：LLM Judge 是远程 HTTP 阻塞调用（超时 120s），如果把它放进 {@code @Transactional}，
 *      数据库连接池会被慢推理瞬间打满并引发全局雪崩。
 *      取舍：彻底拆分「事务外慢裁决 + 事务内毫秒级提交」，慢调用阶段只持有 Redisson 用户锁（看门狗续期），不占任何 DB 连接。
 *    - 痛点 2（并发旧结果覆盖新事实）：后台学习与主动整理可能并发触发，分布式锁在极端 GC/网络分区下也并非绝对万无一失。
 *      取舍：双层防护——外层用 {@link AgentMemoryLock} 非阻塞互斥（抢不到立即返回 {@code BUSY} 留给下次，不堆积线程）；
 *      内层在 {@link AgentMemoryRepository#commitBackground} 短事务里先对用户游标控制行做水位 CAS
 *      （{@code last_message_id IS NOT DISTINCT FROM expectedCursor}），再对记忆行做条件更新（{@code invalid_at IS NULL} 且影响行数必须为 1），
 *      任何并发推进或行失效都会阻断旧结果落库并整批回滚。
 *    - 痛点 3（全量注入下的容量上限）：长期记忆每次全量注入上下文，必须受限于 {@code resolveMemoryMaxChars()}（[1500, 6000] 字符）。
 *      取舍：先由 Judge 在提示词预算约束下通过 {@code UPDATE} 合并改写旧事实，再由 {@link AgentMemoryEdit#plan}
 *      去重并按 {@code create_time ASC} 淘汰最早且本批未改动的旧条目；若全淘汰完后本批新写内容本身仍超限，则抛出
 *      {@link AgentMemoryCapacityException} 整批拒收且不推游标。
 * <p>
 * 4. 并发、事务与异常边界：
 *    - 读库/Judge/容量校验在事务外，失败时什么都不写、游标不推进，下次触发自然重试；
 *    - 仅 {@code memoryRepository.commitBackground} 处于短事务内；若提交调用抛异常，因无法确认 DB 是否已落盘，如实返回 {@code Status.UNKNOWN}。
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentMemoryLearner {

    /**
     * 一批最多取这么多条未整理发言，是单次查询与消费范围上限，不是模型输入长度保护；超出的发言留在游标之后等下次触发
     */
    private static final int MAX_MESSAGES = 50;

    /**
     * 用户级 Redisson 分布式锁（与 AgentMemoryFlusher 共用同一把锁，不设固定租期、由看门狗自动续期）
     */
    private final AgentMemoryLock memoryLock;

    /**
     * 长期记忆持久化层：负责读写游标、待整理消息、对话背景与短事务原子提交
     */
    private final AgentMemoryRepository memoryRepository;

    /**
     * LLM 记忆裁决器：非流式调用模型，对照已有记忆输出 ADD/UPDATE/DELETE 决策与理由
     */
    private final AgentMemoryJudge memoryJudge;

    /**
     * 记忆配置：控制长期记忆总开关、后台抽取最小发言门槛（默认 3 条）与记忆总字符硬上界
     */
    private final AgentMemoryProperties memoryProperties;

    /**
     * 聊天入口在本轮用户发言入库之前调用：首次纳入时建游标，界线由这一刻决定，与后面哪一轮先整理无关
     * 失败只留痕不拦对话，代价是该用户要等下一轮入口建好游标才开始后台学习
     */
    public void ensureCursor(String userId) {
        if (!memoryProperties.isLongTermEnabled()) {
            return;
        }
        try {
            // 为什么必须在本轮发言入库之前建游标：
            // insertIfAbsent 会把 last_message_id 锚定为「此刻已有用户发言的最大 id」，
            // 这样上线/开启功能前的陈年历史不会倒灌进来，而随后入库的本轮发言 id 严格大于游标，正好进入待整理队列
            memoryRepository.ensureCursor(userId);
        } catch (Exception e) {
            // 游标初始化属于后台增强能力，异常绝不能阻断用户正常提问
            log.warn("长期记忆游标初始化失败, 本轮发言暂不进后台学习, userId: {}", userId, e);
        }
    }

    /**
     * 后台学习总入口：先非阻塞抢用户级锁，拿不到说明同用户已有主动整理或另一轮后台学习在跑，直接返回 BUSY 留给下次触发
     */
    public AgentMemoryOutcome learn(String userId) {
        if (!memoryProperties.isLongTermEnabled()) {
            return AgentMemoryOutcome.of(Status.DISABLED);
        }
        // 为什么用 tryLock 不阻塞等待：后台学习每轮对话结束都会触发一次，排队等待只会积压 boundedElastic 线程，放弃留给下轮更轻量
        RLock lock = memoryLock.tryAcquire(userId);
        if (lock == null) {
            return AgentMemoryOutcome.of(Status.BUSY);
        }
        try {
            return learnLocked(userId);
        } finally {
            // 必须在持锁的同一线程释放 Redisson 锁；释放失败在 AgentMemoryLock 内部吞掉并记告警，不篡改学习结果
            memoryLock.release(lock, userId);
        }
    }

    /**
     * 持锁后的两阶段执行体：阶段一（事务外慢读与 LLM 裁决）+ 阶段二（短事务原子提交）；失败不推游标，等下次正常触发再试
     */
    private AgentMemoryOutcome learnLocked(String userId) {
        String cursor;
        List<AgentMessageDO> messages;
        AgentMemoryJudgement judgement;
        AgentMemoryEdit edit;
        // ==================== 阶段一：事务外读取、LLM Judge 裁决与内存容量预演（绝不占 DB 连接池） ====================
        try {
            // ① 读取用户后台游标控制行（t_agent_memory_cursor）
            AgentMemoryCursorDO cursorRow = memoryRepository.loadCursor(userId);
            // 为什么游标缺失不在这里用 max(id) 补建：
            // 游标只在聊天入口发言入库前建；缺了说明入口那一下失败了，若此处用当前最新一条补界线，会把刚发完的几轮发言误划进历史永久跳过
            if (cursorRow == null) {
                log.warn("长期记忆游标缺失, 本次不学习, userId: {}", userId);
                return AgentMemoryOutcome.of(Status.FAILED);
            }
            cursor = cursorRow.getLastMessageId();
            // ② 跨会话拉取游标之后最多 MAX_MESSAGES 条用户发言（雪花 ID 字符串序即时间序）
            messages = memoryRepository.loadUserMessagesAfter(userId, cursor, MAX_MESSAGES);
            if (messages.isEmpty()) {
                return AgentMemoryOutcome.of(Status.NOTHING_PENDING);
            }
            // ③ 累计发言不足门槛（默认 3 条）则暂不调模型，降低高频小轮次下的 LLM 成本
            if (messages.size() < memoryProperties.resolveExtractMinTurns()) {
                return AgentMemoryOutcome.of(Status.BELOW_THRESHOLD);
            }
            // ④ 读取当前有效记忆（按 create_time ASC, id ASC 排好序，兼顾提示词稳定与后续容量淘汰顺序）
            List<AgentMemoryItem> active = memoryRepository.listActiveItems(userId);
            // ⑤ 补齐本批发言所在各会话的上下文背景（含前一条用户发言与夹在中间的助手回复），供 Judge 理解指代但禁止当作决策来源
            List<AgentMessageDO> background = memoryRepository.loadBackground(userId, messages);
            // ⑥ 慢路径：在事务外调用 LLM Judge，一次推理给出全部 ADD/UPDATE/DELETE 决策（含合并改写）
            judgement = memoryJudge.judgeBackground(active, messages, background);
            // ⑦ 纯内存预演（AgentMemoryEdit.plan）：
            //    严格校验目标 ID 合法且无同批重复指向 -> 去除无数据差异的完全重复操作 -> 按全量渲染口径测算字符数；
            //    若超容量上限，先按 create_time 从早到晚淘汰本批未改动的旧条目（写入 deleteIds）；仍超限则抛 AgentMemoryCapacityException
            edit = AgentMemoryEdit.plan(active, judgement.decisions(), memoryProperties.resolveMemoryMaxChars());
        } catch (AgentMemoryCapacityException e) {
            // 本批新写内容单独就超过总预算：不提交、不推游标，避免静默截断或丢弃用户本批明确表达的新事实
            log.warn("长期记忆本批新内容超出容量, 未提交, userId: {}, 渲染字符: {}, 上限: {}",
                    userId, e.getProjectedChars(), e.getMaxChars());
            return AgentMemoryOutcome.of(Status.CAPACITY_EXCEEDED);
        } catch (Exception e) {
            // 读库、Judge 响应格式/来源校验或目标校验失败：原样保留游标，等待下一次正常触发重试
            log.warn("长期记忆后台学习读取、仲裁或决策校验失败, 未提交, userId: {}", userId, e);
            return AgentMemoryOutcome.of(Status.FAILED);
        }

        // ==================== 阶段二：毫秒级短事务原子提交（游标水位 CAS + 条件写记忆） ====================
        // 新游标推到本批最后一条用户发言 ID（因按 ID 升序查询，末尾即最大水位）
        String nextCursor = messages.get(messages.size() - 1).getId();
        try {
            // 为什么在事务里还要用 cursor 做预期值 CAS 校验：
            // 这是分布式锁之外的数据库级最后防线——若期间发生锁异常续期失效或别的节点抢先推进了游标，
            // commitBackground 返回 false 且不落任何记忆行，彻底杜绝并发旧 Judge 结果覆盖新事实或重复消费
            if (!memoryRepository.commitBackground(userId, cursor, nextCursor, edit)) {
                log.warn("长期记忆后台游标已被推过, 本批未提交, userId: {}, 读取时游标: {}", userId, cursor);
                return AgentMemoryOutcome.of(Status.FAILED);
            }
        } catch (Exception e) {
            // 为什么返回 UNKNOWN 而不是 FAILED：若异常发生在事务 COMMIT 响应回传阶段，DB 可能已经提交成功，不能武断宣称未写入
            log.error("长期记忆后台提交抛出异常, 是否已写入无法确认, userId: {}", userId, e);
            return AgentMemoryOutcome.of(Status.UNKNOWN);
        }
        log.info("长期记忆后台学习已提交, userId: {}, 本批: {}, 游标: {} -> {}, 内容变更: {}",
                userId, messages.size(), cursor, nextCursor, edit.changes().size());
        return AgentMemoryOutcome.committed(edit, judgement);
    }
}
