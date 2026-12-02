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

package com.nageoffer.ai.ragent.core.ingest;

import com.nageoffer.ai.ragent.core.chunk.ChunkingService;
import com.nageoffer.ai.ragent.core.chunk.model.Chunk;
import com.nageoffer.ai.ragent.core.chunk.model.EmbeddedChunk;
import com.nageoffer.ai.ragent.core.ingest.embed.ChunkEmbeddingService;
import com.nageoffer.ai.ragent.core.ingest.sink.ChunkIndexWriter;
import com.nageoffer.ai.ragent.core.parser.DocumentParser;
import com.nageoffer.ai.ragent.core.parser.mime.MimeTypeDetector;
import com.nageoffer.ai.ragent.core.parser.model.Block;
import com.nageoffer.ai.ragent.core.parser.model.ParsedDocument;
import com.nageoffer.ai.ragent.core.parser.registry.ParserRegistry;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 【14天精读 · Day 5】摄取内核默认实现：固定五步骨架，全文唯一一条摄取执行序列
 * <p>
 * <b>本文件职责：</b>
 * 严格按「① identity（字节魔数识别） → ② parse（按 MIME 与解析档位路由解析器） → ③ chunk（结构化分块）
 * → ④ embed（批量向量化与维度强校验） → ⑤ index（多存储落点事务替换）」五步完成单篇文档的标准化摄取，
 * 并通过 {@link IngestionOutcome} 返回真实 MIME、解析器类型、块数与四阶段耗时。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code KnowledgeDocumentServiceImpl#runChunkTask}（直接分块模式的唯一编排入口）。</li>
 *   <li>下游依赖：{@link MimeTypeDetector}（字节级 MIME 识别）、{@link ParserRegistry}（解析器路由）、
 *       {@link ChunkingService}（整文档或 Block-Aware 分块）、{@link ChunkEmbeddingService}（嵌入与维度校验）、
 *       {@link ChunkIndexWriter}（关系库 + 向量库等落点扇出写入）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>入口不收 MIME 也不收嵌入模型：</b>MIME 必须基于真实字节重算，避免被伪造扩展名误导；
 *       嵌入模型与维度必须统一来自 {@link VectorTarget}，杜绝调用方各自回退默认模型污染同一向量分区。</li>
 *   <li><b>任务状态与摄取日志一概不碰：</b>内核保持纯粹的数据变换语义，不感知 {@code PENDING/RUNNING/SUCCESS/FAILED}
 *       和日志表，使解析/切块/嵌入链路高度可单测、可复用于未来的重构管道。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li><b>无大事务：</b>本方法刻意不加 {@code @Transactional}，避免第 ② 步解析与第 ④ 步远程 Embedding 长时间占用数据库连接；
 *       本地事务边界精确收口在第 ⑤ 步 {@link ChunkIndexWriter#replaceDocument} 内。</li>
 *   <li><b>Fail-Fast 无静默降级：</b>空文件、无法识别 MIME、无匹配解析器、零分块、向量维度漂移或写库异常均立即抛出，
 *       由上游 {@code runChunkTask} 统一收敛为文档 {@code FAILED} 状态，杜绝「写入残缺索引却显示成功」。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DefaultIngestionKernel implements IngestionKernel {

    /**
     * 解析器 options 键：原始文件名，写进块来源信息（{@code provenance}）
     */
    private static final String OPT_SOURCE_FILE = "sourceFile";

    /**
     * 解析器 options 键：文档 ID，决定图片资产的归属目录 {@code assets/{docId}/...}
     */
    private static final String OPT_DOCUMENT_ID = "documentId";

    // 五步摄取骨架对应的四大核心协作组件
    private final ParserRegistry parserRegistry;
    private final ChunkingService chunkingService;
    private final ChunkEmbeddingService chunkEmbeddingService;
    private final ChunkIndexWriter chunkIndexWriter;

    /**
     * 执行单篇文档的五步标准摄取流程并返回各阶段耗时与统计结果
     *
     * @param doc    文档轻量引用（docId / kbId / filename）
     * @param bytes  文档原始字节数组，不可为空
     * @param spec   摄取规格（解析档位与分块预算），为空时回退 {@link IngestionSpec#defaults()}
     * @param target 向量落点（分区名、嵌入模型与物理空间维度）
     * @return 摄取产物快照（含真实 MIME、解析器类型、块数与四阶段耗时）
     */
    @Override
    public IngestionOutcome run(DocumentRef doc,
                                byte[] bytes,
                                IngestionSpec spec,
                                VectorTarget target) {
        // 前置防空守卫：零字节文件没有解析意义，立即失败
        if (bytes == null || bytes.length == 0) {
            throw new ClientException("文件内容为空：docId=" + doc.docId());
        }
        IngestionSpec effectiveSpec = spec == null ? IngestionSpec.defaults() : spec;

        // ① identity：全链路唯一一次类型识别
        // 为什么不复用上传时存库的 mimeType：库里字段可能来自旧数据或仅靠扩展名推断，
        // 在摄取入口按真实字节魔数 + 文件名重算，才能保证解析器路由绝对可靠
        String mimeType = MimeTypeDetector.detect(bytes, doc.filename());
        if (!StringUtils.hasText(mimeType)) {
            throw new ClientException("无法识别文件类型：docId=" + doc.docId() + ", filename=" + doc.filename());
        }

        // ② parse：(MIME × 档位) → 解析器，输出结构化 Block 列表（标题/段落/表格/代码/图片等）
        long parseStart = System.currentTimeMillis();
        DocumentParser parser = parserRegistry.require(mimeType, effectiveSpec.parseProfile());
        ParsedDocument parsed = parser.parseStructured(bytes, mimeType, parserOptions(doc));
        List<Block> blocks = parsed.blocks() == null ? List.of() : parsed.blocks();
        long parseMillis = System.currentTimeMillis() - parseStart;
        log.info("摄取-解析完成 docId={} mime={} 档位={} 解析器={} blocks={}",
                doc.docId(), mimeType, effectiveSpec.parseProfile().getCode(), parser.getParserType(), blocks.size());

        // ③ chunk：按预算决定走整文档单块，还是交由 BlockAwareChunkerDispatcher 按 Block 类型分发 + 打包 + 装配
        long chunkStart = System.currentTimeMillis();
        List<Chunk> chunks = chunkingService.chunk(blocks, effectiveSpec.budget());
        long chunkMillis = System.currentTimeMillis() - chunkStart;

        // 为什么零分块要直接抛异常：若继续进入第 ⑤ 步 replaceDocument，会把文档原有旧块全部删光却不写入新块，
        // 还会让上层误标 SUCCESS(chunkCount=0)
        if (chunks.isEmpty()) {
            throw new ClientException("分块结果为空：docId=" + doc.docId() + ", mime=" + mimeType);
        }

        // ④ embed：模型与维度都来自落点 VectorTarget，内部逐条校验向量维度防静默漂移
        long embedStart = System.currentTimeMillis();
        List<EmbeddedChunk> embedded = chunkEmbeddingService.embed(chunks, target);
        long embedMillis = System.currentTimeMillis() - embedStart;

        // ⑤ index：扇出到全部落点（关系库 t_knowledge_chunk + 向量库等），事务边界严格收口在写入器内
        long indexStart = System.currentTimeMillis();
        chunkIndexWriter.replaceDocument(target, doc, embedded);
        long indexMillis = System.currentTimeMillis() - indexStart;

        // 汇总真实 MIME、解析器类型、切块集合与四阶段耗时交回上层记日志
        return new IngestionOutcome(mimeType, parser.getParserType(), blocks.size(), chunks,
                new IngestionOutcome.IngestionTimings(parseMillis, chunkMillis, embedMillis, indexMillis));
    }

    /**
     * 组装解析器入参：docId 必须传，解析器用它给图片资产命名，漏传则资产与文档失联
     */
    private Map<String, Object> parserOptions(DocumentRef doc) {
        Map<String, Object> options = new HashMap<>();
        if (StringUtils.hasText(doc.filename())) {
            options.put(OPT_SOURCE_FILE, doc.filename());
        }
        options.put(OPT_DOCUMENT_ID, doc.docId());
        return options;
    }
}
