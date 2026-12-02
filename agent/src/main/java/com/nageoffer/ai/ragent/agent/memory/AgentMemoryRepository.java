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

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.dao.entity.AgentMemoryCursorDO;
import com.nageoffer.ai.ragent.agent.dao.entity.AgentMemoryDO;
import com.nageoffer.ai.ragent.agent.dao.entity.AgentMessageDO;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentMemoryCursorMapper;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentMemoryMapper;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentMessageMapper;
import com.nageoffer.ai.ragent.agent.enums.AgentMemorySourceType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【14天精读 · Day 12】长期记忆持久化层：收口所有记忆读取、对话背景拉取、后台游标控制与短事务原子写入
 * <p>
 * 1. 本文件职责：
 *    作为长期记忆子系统的唯一数据访问收口（原注）：主动整理（{@code AgentMemoryFlusher}）与后台学习（{@link AgentMemoryLearner}）
 *    共用同一套有效记忆查询、对话原文取数与唯一一份记忆写入逻辑 {@link #applyEdit}；
 *    后台消费游标（{@code t_agent_memory_cursor}）的建行、读取与条件推进也收口在这里，但仅供后台学习流程调用。
 * <p>
 * 2. 上下游调用关系：
 *    - 上游只读消费：{@code AgentUserMemoryMiddleware#load} 调用 {@link #loadSnapshot}，在推理首轮把有效记忆注入系统上下文；
 *    - 上游主动整理：{@code AgentMemoryFlusher#flushLocked} 调用 {@link #loadUserMessage} / {@link #loadRecentBefore} /
 *      {@link #loadUserMessagesAfter} / {@link #listActiveItems} / {@link #commitFlush}；
 *    - 上游后台学习：{@link AgentMemoryLearner} 调用 {@link #ensureCursor} / {@link #loadCursor} /
 *      {@link #loadUserMessagesAfter} / {@link #listActiveItems} / {@link #loadBackground} / {@link #commitBackground}；
 *    - 下游 Mapper：{@link AgentMemoryMapper}（{@code t_agent_memory}）、{@link AgentMemoryCursorMapper}（{@code t_agent_memory_cursor}）
 *      与 {@link AgentMessageMapper}（{@code t_agent_message}）。
 * <p>
 * 3. 解决的痛点与设计取舍：
 *    - 痛点 1（事务边界控制）：绝不把耗时的 LLM Judge 决策塞进本类的 {@code @Transactional}；事务只包住提交那一瞬间，
 *      让单次提交保持毫秒级，彻底避免慢推理占死数据库连接池。
 *    - 痛点 2（并发写入防覆盖与防半写）：
 *      (a) {@link #commitBackground} 在同一短事务中先执行游标控制行的水位 CAS（PostgreSQL {@code IS NOT DISTINCT FROM}，
 *          天然兼容首次消费时 {@code expectedCursor == null}），隐式获取该用户游标行的行级写锁并校验处理水位；
 *          若影响行数不为 1，说明期间游标已被并发推进，直接返回 {@code false} 且绝不执行 {@link #applyEdit}；
 *      (b) {@link #applyEdit} 内的删（软失效 {@code invalid_at}）与改（原行覆盖正文与依据）全部走带
 *          {@code user_id = ? AND invalid_at IS NULL} 条件的 UPDATE，并由 {@link #requireHit} 强制校验影响行数 {@code == 1}；
 *          一旦某条记忆已被并发修改/失效或归属异常，立即抛异常触发整批回滚（连同游标推进一并回滚），不留半写脏数据。
 *    - 痛点 3（容量淘汰与注入顺序统一）：{@link #listActiveItems} 固定按 {@code create_time ASC, id ASC} 排序，
 *      原行改写不改 {@code create_time}，使注入顺序（利于 Prompt Cache 命中）、Judge 视图与 {@link AgentMemoryEdit#plan}
 *      容量满时「优先淘汰最早未动条目」的规则保持完全一致。
 * <p>
 * 4. 并发、事务与降级边界：
 *    - 读路径（{@link #loadSnapshot}）遇开关关闭或数据库异常一律降级返回空快照，绝不阻断对话；
 *    - 写路径（{@link #commitFlush} / {@link #commitBackground}）声明 {@code @Transactional(rollbackFor = Exception.class)}，
 *      保证任意异常（含受检异常与 {@code IllegalStateException}）都能整批原子回滚。
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentMemoryRepository {

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";

    /**
     * 记忆条目表（t_agent_memory）Mapper：软删除与原行改写均走条件 UPDATE 返回影响行数
     */
    private final AgentMemoryMapper memoryMapper;

    /**
     * 后台消费游标表（t_agent_memory_cursor）Mapper：每用户一行，支持 ON CONFLICT 建行与水位 CAS 推进
     */
    private final AgentMemoryCursorMapper cursorMapper;

    /**
     * 对话消息表（t_agent_message）Mapper：提供待整理用户发言与对话原文背景
     */
    private final AgentMessageMapper messageMapper;

    /**
     * 记忆开关配置：供只读注入路径快速判断是否跳过查库
     */
    private final AgentMemoryProperties memoryProperties;

    /**
     * 注入用的记忆视图；开关关闭与读库异常一律回空快照，注入侧据此透传，保证记忆库故障不拖垮正常聊天
     */
    public AgentMemorySnapshot loadSnapshot(String userId) {
        if (!memoryProperties.isLongTermEnabled()) {
            return AgentMemorySnapshot.empty();
        }
        try {
            return new AgentMemorySnapshot(listActiveItems(userId));
        } catch (Exception e) {
            log.warn("长期记忆读取失败, 本次不带记忆块, userId: {}", userId, e);
            return AgentMemorySnapshot.empty();
        }
    }

    /**
     * 当前有效条目（invalid_at IS NULL），按 create_time、id 升序：注入、仲裁、容量淘汰三处共用同一确定性顺序
     */
    public List<AgentMemoryItem> listActiveItems(String userId) {
        // 为什么叠加 id 升序作为次级排序键：同一毫秒内批量新增多条记忆时 create_time 可能相同，雪花 id 保证顺序完全确定
        return memoryMapper.selectList(Wrappers.lambdaQuery(AgentMemoryDO.class)
                        .eq(AgentMemoryDO::getUserId, userId)
                        .isNull(AgentMemoryDO::getInvalidAt)
                        .orderByAsc(AgentMemoryDO::getCreateTime)
                        .orderByAsc(AgentMemoryDO::getId))
                .stream()
                .map(row -> new AgentMemoryItem(row.getId(), row.getContent(), row.getSourceMessageId(), row.getExpressedAt()))
                .toList();
    }

    /**
     * 本轮请求那条用户发言，必须是该用户自己的用户消息（防越权引用他人或助手消息），对不上返回 null
     */
    public AgentMessageDO loadUserMessage(String userId, String messageId) {
        return messageMapper.selectOne(Wrappers.lambdaQuery(AgentMessageDO.class)
                .eq(AgentMessageDO::getId, messageId)
                .eq(AgentMessageDO::getUserId, userId)
                .eq(AgentMessageDO::getRole, ROLE_USER));
    }

    /**
     * 同一对话里这条消息之前最近的几条完整消息，按先后返回，给主动整理理解「记住这个」「刚才那个」等指代
     */
    public List<AgentMessageDO> loadRecentBefore(String userId, String conversationId, String beforeMessageId, int limit) {
        // ① 先按 id 倒序取最近 limit 条（过滤掉 tool 等非对话正文角色，只留 user/assistant）
        List<AgentMessageDO> recent = new ArrayList<>(messageMapper.selectList(Wrappers.lambdaQuery(AgentMessageDO.class)
                .eq(AgentMessageDO::getUserId, userId)
                .eq(AgentMessageDO::getConversationId, conversationId)
                .in(AgentMessageDO::getRole, ROLE_USER, ROLE_ASSISTANT)
                .lt(AgentMessageDO::getId, beforeMessageId)
                .orderByDesc(AgentMessageDO::getId)
                .last("LIMIT " + limit)));
        // ② 翻回正序（旧 -> 新），还原真实对话时序给 Judge 阅读
        Collections.reverse(recent);
        return recent;
    }

    /**
     * 后台游标：首次纳入时建，已有就不动；调用方须保证在本轮用户发言入库之前调用
     */
    public void ensureCursor(String userId) {
        // 先查后插避免高频写冲突；极端并发下由 SQL 层的 ON CONFLICT (user_id) DO NOTHING 幂等收敛
        if (cursorMapper.selectByUserId(userId) == null) {
            cursorMapper.insertIfAbsent(userId);
        }
    }

    /**
     * 后台游标：只读既定游标，没有就返回 null，不在这里补建（避免把未整理的新发言误划进历史）
     */
    public AgentMemoryCursorDO loadCursor(String userId) {
        return cursorMapper.selectByUserId(userId);
    }

    /**
     * 某条消息之后该用户的发言，跨会话按 id 升序，最多 limit 条；afterMessageId 为空即从第一条开始
     * 后台拿它取游标之后的待整理发言，主动整理拿它看请求之后用户又说了什么（防止把已被后续更正/清空的内容写回）
     * id 是同长度的雪花串，字符串序即时间序
     */
    public List<AgentMessageDO> loadUserMessagesAfter(String userId, String afterMessageId, int limit) {
        return messageMapper.selectList(Wrappers.lambdaQuery(AgentMessageDO.class)
                .eq(AgentMessageDO::getUserId, userId)
                .eq(AgentMessageDO::getRole, ROLE_USER)
                .gt(afterMessageId != null, AgentMessageDO::getId, afterMessageId)
                .orderByAsc(AgentMessageDO::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 理解本批发言所需的背景：各段对话分别取原文，去掉本批自己，再按消息先后合回一条
     * 背景不止于本批之前，本批发言之间的助手回复同样在内，但都不能当决策来源（sourceMessageId 只能指向本批用户发言）
     */
    public List<AgentMessageDO> loadBackground(String userId, List<AgentMessageDO> batch) {
        // ① 按会话分组（保留出现顺序），避免跨会话混拉无关消息
        Map<String, List<AgentMessageDO>> byConversation = new LinkedHashMap<>();
        for (AgentMessageDO message : batch) {
            byConversation.computeIfAbsent(message.getConversationId(), key -> new ArrayList<>()).add(message);
        }
        // ② 逐会话拉取上下文片段并汇总
        List<AgentMessageDO> background = new ArrayList<>();
        for (List<AgentMessageDO> messages : byConversation.values()) {
            background.addAll(loadConversation(userId, messages));
        }
        // ③ 剔除本批用户发言本身：它们会单独放进 Judge 的 messages 字段（唯一可引用区），避免重复喂给模型或混淆背景与依据
        Set<String> batchIds = new HashSet<>();
        batch.forEach(message -> batchIds.add(message.getId()));
        background.removeIf(message -> batchIds.contains(message.getId()));
        // ④ 跨会话背景按雪花 ID 统一排回全局时间序
        background.sort(Comparator.comparing(AgentMessageDO::getId));
        return background;
    }

    /**
     * 一段对话里的取数范围：从本批之前最近的那条用户发言（已整理过，连同它得到的助手回复作背景）取起，
     * 止于本批最后一条用户发言；那之后的助手回复是对新发言的回应，不拿来当新发言的依据
     */
    private List<AgentMessageDO> loadConversation(String userId, List<AgentMessageDO> batch) {
        String conversationId = batch.get(0).getConversationId();
        // ① 向前多锚定一条紧邻的历史用户发言，保证连同该轮的助手答复一起纳入背景，看懂本批首条发言的上下文承接
        AgentMessageDO previousUser = messageMapper.selectOne(Wrappers.lambdaQuery(AgentMessageDO.class)
                .eq(AgentMessageDO::getUserId, userId)
                .eq(AgentMessageDO::getConversationId, conversationId)
                .eq(AgentMessageDO::getRole, ROLE_USER)
                .lt(AgentMessageDO::getId, batch.get(0).getId())
                .orderByDesc(AgentMessageDO::getId)
                .last("LIMIT 1"));
        // ② 拉取 [previousUser(若有), 本批末条用户发言] 闭区间内的全部 user/assistant 原文；
        //    上界严格止步于本批末条用户发言 ID，天然排除对本批末条的助手回复，防止模型把助手的猜测当成用户事实
        return messageMapper.selectList(Wrappers.lambdaQuery(AgentMessageDO.class)
                .eq(AgentMessageDO::getUserId, userId)
                .eq(AgentMessageDO::getConversationId, conversationId)
                .in(AgentMessageDO::getRole, ROLE_USER, ROLE_ASSISTANT)
                .ge(previousUser != null, AgentMessageDO::getId, previousUser == null ? null : previousUser.getId())
                .le(AgentMessageDO::getId, batch.get(batch.size() - 1).getId())
                .orderByAsc(AgentMessageDO::getId));
    }

    /**
     * 主动整理的短事务提交：只写本次记忆变更（sourceType=FLUSH），不碰后台游标（避免吞掉后台尚未整理的早期发言）
     */
    @Transactional(rollbackFor = Exception.class)
    public void commitFlush(String userId, AgentMemoryEdit edit) {
        applyEdit(userId, AgentMemorySourceType.FLUSH, edit);
    }

    /**
     * 后台学习的短事务提交：游标还停在 expectedCursor 才推进到 nextCursor，再写本批变更，两件事在同一个短事务内原子完成
     * 游标没推动返回 false 且什么都没写，防止并发旧 Judge 结果覆盖新事实或重复消费
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean commitBackground(String userId, String expectedCursor, String nextCursor, AgentMemoryEdit edit) {
        // ① 先对用户游标控制行做水位 CAS（UPDATE ... WHERE user_id = ? AND last_message_id IS NOT DISTINCT FROM ?）：
        //    既校验读取期间游标未被他人推走，又借该行写锁串行化同用户的后台提交；未命中则立刻放弃本次落库
        if (cursorMapper.advance(userId, expectedCursor, nextCursor) != 1) {
            return false;
        }
        // ② 游标推进成功后再写记忆变更；若 applyEdit 任意一步因并发失效/越权抛出异常，本事务整体回滚，游标也会退回原位
        applyEdit(userId, AgentMemorySourceType.BACKGROUND, edit);
        return true;
    }

    /**
     * 记忆写入只有这一份，运行在调用方的短事务里；按「软删 → 原行改写 → 新增」顺序执行，任何一步落空都抛出，整批回滚
     */
    private void applyEdit(String userId, AgentMemorySourceType sourceType, AgentMemoryEdit edit) {
        // ① 先执行软失效（包含用户要求删除 + 容量满时按 create_time 淘汰的最早未动条目），仅置 invalid_at 保留审计行
        for (String id : edit.deleteIds()) {
            requireHit(memoryMapper.invalidate(userId, id), "删除 " + id);
        }
        // ② 再执行原行改写（更新正文、来源入口与表达依据，但保持 id 与 create_time 不变），同样强制要求命中 1 条有效行
        for (AgentMemoryEdit.Update update : edit.updates()) {
            requireHit(memoryMapper.updateContent(userId, update.id(), update.content(), sourceType.name(),
                    update.sourceMessageId(), update.expressedAt()), "修改 " + update.id());
        }
        // ③ 最后插入本批新增条目
        for (AgentMemoryEdit.Addition addition : edit.additions()) {
            insert(userId, addition, sourceType);
        }
    }

    /**
     * 插入单条新记忆，记录来源入口（FLUSH/BACKGROUND）、依据消息 ID 与用户真实表达时间（而非落库时间）
     */
    private void insert(String userId, AgentMemoryEdit.Addition addition, AgentMemorySourceType sourceType) {
        int insert = memoryMapper.insert(AgentMemoryDO.builder()
                .userId(userId)
                .content(addition.content())
                .sourceType(sourceType.name())
                .sourceMessageId(addition.sourceMessageId())
                .expressedAt(addition.expressedAt())
                .build());
        requireHit(insert, "新增");
    }

    /**
     * 条件更新没命中，说明目标不存在、不属于该用户或已被并发置为失效；抛出异常触发整批回滚，绝不允许只写一半
     */
    private static void requireHit(int actual, String what) {
        if (actual != 1) {
            throw new IllegalStateException("长期记忆" + what + "影响行数 " + actual + ", 预期 1");
        }
    }
}
