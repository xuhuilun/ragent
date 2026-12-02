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

package com.nageoffer.ai.ragent.core.chunk.blockaware;

import com.nageoffer.ai.ragent.core.chunk.model.Chunk;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkAssembler;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkBudget;
import com.nageoffer.ai.ragent.core.chunk.model.ChunkDraft;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import com.nageoffer.ai.ragent.core.parser.model.HeadingBlock;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 【14天精读 · Day 5】结构感知分块调度器（Block 类型查表分发 + 章节路径维护 + 按节打包装配）
 * <p>
 * <b>本文件职责：</b>
 * 接收解析器产出的结构化 {@link Block} 序列（标题、段落、列表、代码块、Markdown/HTML 表格、图片等），
 * 按固定三段流程完成高质量切分：<b>① 按 Block 类型分发产草稿 → ② 按节打包合并 → ③ 统一装配成品块</b>。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code ChunkingService#chunk}（当分块预算不是「整文档单块」模式时进入本调度器）。</li>
 *   <li>下游依赖：{@link HeadingHandler}（无状态标题层级栈更新器）、所有 {@link BlockChunker} Bean 实现
 *       （{@code Heading/Paragraph/List/Code/Table/HtmlTable/ImageChunker}）、
 *       {@link ChunkPacker}（节边界打包、前导语吸附与碎片尾块归并）及
 *       {@link ChunkAssembler}（分配块 ID 与序号，并将正文未覆盖的章节路径拼入 {@code embeddingText}）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>按语义块差异化切分：</b>告别传统纯文本定长滑窗粗暴截断代码块、表格行或图片链接，
 *       每种 {@link Block} 由专属 {@link BlockChunker} 处理，并通过启动期唯一注册表避免路由歧义。</li>
 *   <li><b>标题先更新路径再照常分发：</b>遇到 {@link HeadingBlock} 时先刷新 {@link HeadingHandler.Outline}，
 *       再把含自身在内的新路径注入 {@link ChunkContext} 分发给 {@code HeadingChunker}，
 *       于是标题块与其后的正文共享同一章节路径，在 {@link ChunkPacker} 中自然归入同一节且保留祖先标题上下文。</li>
 *   <li><b>装配留在末端：</b>流程固定为「分发产草稿 → 按节打包 → 统一装配」，装配必须在打包之后，
 *       因为 {@link ChunkAssembler} 要给向量文本补章节路径前缀，而打包合并（含跨节公共前缀裁剪）只能发生在拼前缀之前。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>纯内存计算、无外部 IO、无事务；{@code registry} 在构造期冻结为不可变 {@code Map.copyOf}，
 *       {@code outline} 为每次 {@link #dispatch} 的方法局部变量，天然线程安全。</li>
 *   <li><b>Fail-Fast 无静默跳过：</b>启动期若同一 {@link Block} 类型被两个 chunker 认领则直接启动失败；
 *       运行期若出现未注册的 {@link Block} 类型也立即抛 {@link ServiceException}，防止静默丢弃文档内容。</li>
 * </ul>
 */
@Component
public class BlockAwareChunkerDispatcher {

    /**
     * 无状态章节路径更新器：按标题原始层级弹栈维护祖先标题链
     */
    private final HeadingHandler headingHandler;

    /**
     * 节边界打包器：负责按预算合并同节草稿、吸附表格/代码前导语以及归并过小尾块
     */
    private final ChunkPacker chunkPacker;

    /**
     * Block 具体类 → 专属分块器的不可变查表（启动期构造并校验唯一性）
     */
    private final Map<Class<? extends Block>, BlockChunker<?>> registry;

    /**
     * 构造期收集全部 {@link BlockChunker} Bean 并建立一对一映射；同一 Block 类型出现重复认领时启动即失败
     */
    public BlockAwareChunkerDispatcher(HeadingHandler headingHandler,
                                       ChunkPacker chunkPacker,
                                       List<BlockChunker<?>> chunkers) {
        this.headingHandler = headingHandler;
        this.chunkPacker = chunkPacker;
        // ① 扫描注册全部 Block 分块器，冲突立即 Fail-Fast，避免运行期依赖 Bean 加载顺序产生不确定行为
        Map<Class<? extends Block>, BlockChunker<?>> table = new HashMap<>();
        for (BlockChunker<?> chunker : chunkers) {
            BlockChunker<?> previous = table.put(chunker.blockType(), chunker);
            if (previous != null) {
                throw new ServiceException(String.format(
                        "Block 分块器注册冲突：类型=%s 同时被 %s 与 %s 认领",
                        chunker.blockType().getSimpleName(),
                        previous.getClass().getSimpleName(), chunker.getClass().getSimpleName()));
            }
        }
        // ② 冻结为不可变映射，运行期只读查表零锁并发安全
        this.registry = Map.copyOf(table);
    }

    /**
     * 把 Block 列表切分为有序成品块，序号从 0 单调递增
     *
     * @param blocks 解析器产出的有序结构块列表
     * @param budget 分块字符预算（目标上限与容忍上限）
     * @return 装配完成、已带展示文本与章节增强向量文本的成品块列表
     */
    public List<Chunk> dispatch(List<Block> blocks, ChunkBudget budget) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }

        // ① 逐块分发阶段：以局部变量维护当前文档的章节路径栈（每次更新返回不可变新 Outline）
        HeadingHandler.Outline outline = HeadingHandler.Outline.EMPTY;
        List<ChunkDraft> drafts = new ArrayList<>();
        for (Block block : blocks) {
            // 为什么标题要先更新 outline 再照常分发：
            // 让标题草稿自身携带「包含自己在内」的完整章节路径，既便于与后续正文归为同一节，
            // 也让整节被切分后的续块在装配阶段能够精准补回父级章节路径前缀
            if (block instanceof HeadingBlock heading) {
                outline = headingHandler.update(outline, heading);
            }
            drafts.addAll(chunkOne(block, ChunkContext.of(outline.path(), budget)));
        }

        // ② 按节打包 + ③ 统一装配：
        // 先由 ChunkPacker 在未拼前缀的裸草稿上按节合并、吸附前导语并计算合并后公共章节前缀，
        // 再交由 ChunkAssembler 分配雪花 chunkId / 递增序号，并只把正文未覆盖的章节路径拼进 embeddingText
        return ChunkAssembler.assembleAll(chunkPacker.pack(drafts, budget));
    }

    /**
     * 按运行时精确类型查表分发单个 Block；找不到认领者立即报错，杜绝静默丢块
     */
    @SuppressWarnings("unchecked")
    private List<ChunkDraft> chunkOne(Block block, ChunkContext ctx) {
        BlockChunker<Block> chunker = (BlockChunker<Block>) registry.get(block.getClass());
        if (chunker == null) {
            throw new ServiceException("没有 chunker 认领 Block 类型：" + block.getClass().getName());
        }
        return chunker.chunk(block, ctx);
    }
}
