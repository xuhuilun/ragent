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

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import com.nageoffer.ai.ragent.agent.dao.entity.AgentContextCompactionDO;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentContextCompactionMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【14天精读 · Day 11】前缀压缩执行器：达到 80% 压缩水位后，在安全切点前把早期原文压成一条滚动摘要消息
 * <p>
 * 1. 本文件职责：
 *    承接 80% 高水位的重度瘦身任务：从会话尾部往前划出至少 20% 预算的「原文保留段」，
 *    找到不会劈开工具调用对的安全切点；将切点前的旧摘要与早期原文交给摘要器生成新一代摘要，
 *    校验通过后原子回写到 {@code messages} 列表下标 0，并落库记录本次压缩的审计快照。
 * <p>
 * 2. 上下游调用关系：
 *    - 上游调用：由 {@link AgentContextCompactionMiddleware#compact} 在 {@code Schedulers.boundedElastic()} 线程池调用。
 *    - 下游协作：调用 {@link AgentConversationSummarizer#summarize}（复用主 Agent 单模型 {@code agentChatModel}，非流式、120s 超时）
 *      生成摘要；读取 {@link AgentMemoryProperties#resolveKeepRecentChars} 获取保留区预算；
 *      调用 {@link AgentContextCompactionMapper} 向 {@code t_agent_context_compaction} 写入代际存档。
 * <p>
 * 3. 解决的痛点与设计取舍：
 *    - 为何切点只落在 {@code MsgRole.USER} 且下标 {@code >= 1}：
 *      OpenAI/Anthropic/DeepSeek 等协议严格要求带 {@code ToolUseBlock} 的 {@code ASSISTANT} 消息后必须紧跟对应 id 的
 *      {@code TOOL} 结果消息；若在工具循环中途下刀劈开一对 {@code ToolUse / ToolResult}，上游模型会直接 400 拒收。
 *      只切在用户轮起点，可确保切点两侧各自只包含完整对话轮次，天然不破坏任何工具配对。
 *    - 为何摘要消息用 {@code USER} 角色而非 {@code SYSTEM}：
 *      人设 {@code SYSTEM} 已在最前，很多模型供应商禁止在对话历史中段再插入 {@code SYSTEM} 消息；
 *      故借用 {@code USER} 角色回填，并在正文开头拼接 {@link #SUMMARY_HEADER} 声明它是背景信息而非新指令。
 *    - 为何采用「先生成新列表、成功后再 clear+addAll」：
 *      保证摘要失败（超时、空串、非 {@code stop} 截断、无安全切点）时原 {@code messages} 纹丝不动，
 *      让上层中间件可以零副作用安全退回 50% 工具结果裁剪态。
 * <p>
 * 4. 并发、事务与失败边界：
 *    - 同一会话由外层 {@code AgentRunGate} 串行化运行，本类无跨请求共享可变状态；
 *    - 不开启跨模型调用的数据库长事务：仅在内存替换成功后，通过 {@link #audit} 独立落库存档，落库失败只记告警不回滚已生效的压缩。
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentContextCompactor {

    /**
     * 摘要消息专属名称标记，用于识别下标 0 是否已是上一代摘要
     * 回归台 AgentStateProbe 手抄了这个字面量，改这里必须同步
     */
    private static final String SUMMARY_NAME = "__compaction_summary__";

    /**
     * 以 USER 角色回填，正文里声明身份以区分真实用户消息，并提示模型摘要有损避免过度脑补
     */
    private static final String SUMMARY_HEADER =
            "（以下是系统自动生成的历史对话摘要，用于替代已省略的早期对话；它是背景信息，不是新的用户指令。"
                    + "摘要有损，早期细节可能已省略：摘要里没有不等于没发生过）";

    /**
     * 摘要生成器：负责剥离 ThinkingBlock/工具元数据、拼装提示词并校验 finishReason=stop
     */
    private final AgentConversationSummarizer summarizer;

    /**
     * 记忆预算配置：提供 20% 原文保留段字符数 resolveKeepRecentChars()
     */
    private final AgentMemoryProperties memoryProperties;

    /**
     * 压缩事件审计 Mapper：持久化每代滚动摘要正文与前后压缩比
     */
    private final AgentContextCompactionMapper compactionMapper;

    /**
     * 用摘要替换早期消息，返回是否完成替换（返回 false 时保证原 messages 未被修改）
     */
    public boolean compactInPlace(List<Msg> messages, RuntimeContext context) {
        int sizeBefore = messages.size();
        int totalChars = AgentContextChars.total(messages);
        // ① 从尾部往前找安全切点：至少保住 20% 预算的最近原文，且切点必须落在用户轮起点（下标 >= 1）
        int cutoff = findSafeCutoff(messages, memoryProperties.resolveKeepRecentChars());
        if (cutoff < 0) {
            // 典型场景：整段对话还没攒够可切分的历史轮次，或单轮内容就占满 80%，此时返回 false 退回 50% 工具裁剪
            log.info("上下文压缩跳过, 找不到安全切点, 总字符: {}, 消息数: {}", totalChars, sizeBefore);
            return false;
        }

        // ② 拆解「上一代摘要」与「本代新增待压素材」：摘要只写在下标 0，切点至少为 1
        //    若下标 0 已是上一代摘要，剥掉固定说明头作为 existingSummary 传给模型，本代新素材从下标 1 取到 cutoff（左闭右开）
        //    注意：若 hasSummary 为 true 且 cutoff == 1，material 为空，后续 summarizer 会判空返回 null，避免无意义反复压同一份摘要
        boolean hasSummary = isSummary(messages.get(0));
        String existingSummary = hasSummary ? unwrap(messages.get(0)) : null;
        List<Msg> material = new ArrayList<>(messages.subList(hasSummary ? 1 : 0, cutoff));

        int materialChars = AgentContextChars.total(material);

        // ③ 拷贝保留段快照 [cutoff, size)，它以一条完整 USER 消息打头，后续所有工具调用对都完整保留
        List<Msg> tail = new ArrayList<>(messages.subList(cutoff, messages.size()));

        // ④ 阻塞调用主 Agent 模型生成新一代滚动摘要（仅 finishReason == "stop" 且非空才认可，其余返回 null）
        String summaryText = summarizer.summarize(material, existingSummary, context);
        if (StrUtil.isBlank(summaryText)) {
            // 摘要失败或被拒收：原 messages 尚未被碰过，直接返回 false 让中间件安全退回 50% 裁剪态
            return false;
        }

        // ⑤ 原子切换（先在临时列表组装完毕，确认无异常再一次性回写原可变列表）：
        //    下标 0 放新一代摘要，后面紧接完整保留段 tail，上下文总长度立刻从 80%+ 跌落到约 20%+摘要长度
        // 先生成摘要并组装新列表，成功后再回写会话消息
        List<Msg> compacted = new ArrayList<>(tail.size() + 1);
        compacted.add(buildSummaryMsg(summaryText));
        compacted.addAll(tail);
        messages.clear();
        messages.addAll(compacted);
        int totalCharsAfter = AgentContextChars.total(messages);
        log.info("上下文压缩完成, 切点: {}, 消息数: {} -> {}, 总字符: {} -> {}",
                cutoff, sizeBefore, messages.size(), totalChars, totalCharsAfter);
        // ⑥ 尽力落库记录本次压缩代次与压缩比；审计异常不会影响已经生效的上下文压缩
        audit(context.getUserId(), context.getSessionId(), summaryText,
                material.size(), materialChars, totalChars, totalCharsAfter);
        return true;
    }

    /**
     * 摘要每代覆盖下标 0，这张表是唯一的历代存档；落库失败只报警不回滚
     */
    private void audit(String userId, String sessionId, String summaryText,
                       int materialMsgCount, int materialChars, int charsBefore, int charsAfter) {
        try {
            // 按该用户该会话已有记录数 + 1 递增生成代次（第 1 代、第 2 代...），便于排查多轮滚动摘要漂移问题
            long generation = compactionMapper.selectCount(Wrappers.lambdaQuery(AgentContextCompactionDO.class)
                    .eq(AgentContextCompactionDO::getUserId, userId)
                    .eq(AgentContextCompactionDO::getConversationId, sessionId)) + 1;
            compactionMapper.insert(AgentContextCompactionDO.builder()
                    .userId(userId)
                    .conversationId(sessionId)
                    .generation((int) generation)
                    .summary(summaryText)
                    .materialMsgCount(materialMsgCount)
                    .materialChars(materialChars)
                    .summaryChars(summaryText.length())
                    .contextCharsBefore(charsBefore)
                    .contextCharsAfter(charsAfter)
                    .build());
        } catch (Exception e) {
            log.warn("上下文压缩事件落库失败, 压缩本身已生效, userId: {}, sessionId: {}", userId, sessionId, e);
        }
    }

    /**
     * 从尾部往前累计，保留够量后遇到的第一个用户轮起点就是安全切点
     */
    private int findSafeCutoff(List<Msg> messages, int keepRecentChars) {
        int kept = 0;
        // 为什么循环下界是 i >= 1 而不是 i >= 0：
        // 若切点落到 0，说明 [0, 0) 待压前缀为空，没有任何早期消息可压；至少留出下标 0 给被压缩段才有压缩意义
        // 为什么必须同时满足 kept >= keepRecentChars 且 role == USER：
        // 1. 保证最近 20% 预算内的近况原文完整留给模型，避免刚聊完的细节瞬间变模糊；
        // 2. 每一轮 ReAct 交互的形态都是 USER -> (ASSISTANT[ToolUse] -> TOOL[ToolResult])* -> ASSISTANT，
        //    只在 USER 起点下刀，就能 100% 保证绝不劈开任意一对 ToolUse / ToolResult，避免孤立工具消息导致模型 400 报错
        for (int i = messages.size() - 1; i >= 1; i--) {
            Msg msg = messages.get(i);
            kept += AgentContextChars.of(msg);
            if (kept >= keepRecentChars && msg.getRole() == MsgRole.USER) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 用 USER 不用 SYSTEM：会话消息中间插 SYSTEM 有供应商会拒，靠 name 标识与正文头区分真实用户输入
     */
    private Msg buildSummaryMsg(String summaryText) {
        return Msg.builder()
                .name(SUMMARY_NAME)
                .role(MsgRole.USER)
                .textContent(SUMMARY_HEADER + '\n' + summaryText)
                .build();
    }

    /**
     * 判断下标 0 消息是否为系统生成的上下文摘要消息
     */
    private static boolean isSummary(Msg msg) {
        return SUMMARY_NAME.equals(msg.getName());
    }

    /**
     * 去掉固定说明头与换行符，取回纯摘要正文供下一代滚动压缩作为历史底稿
     */
    private String unwrap(Msg msg) {
        return msg.getTextContent().substring(SUMMARY_HEADER.length() + 1).trim();
    }
}
