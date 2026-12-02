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

package com.nageoffer.ai.ragent.knowledge.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.nageoffer.ai.ragent.audit.constant.BizChangeBizType;
import com.nageoffer.ai.ragent.audit.constant.BizChangeOperationType;
import com.nageoffer.ai.ragent.audit.support.BizChangeLogContext;
import com.nageoffer.ai.ragent.core.chunk.model.EmbeddedChunk;
import com.nageoffer.ai.ragent.core.ingest.DocumentRef;
import com.nageoffer.ai.ragent.core.ingest.IngestionKernel;
import com.nageoffer.ai.ragent.core.ingest.IngestionOutcome;
import com.nageoffer.ai.ragent.core.ingest.IngestionSpec;
import com.nageoffer.ai.ragent.core.ingest.VectorTarget;
import com.nageoffer.ai.ragent.core.ingest.sink.ChunkIndexWriter;
import com.nageoffer.ai.ragent.core.parser.registry.ParserRegistry;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import com.nageoffer.ai.ragent.framework.mq.producer.MessageQueueProducer;
import com.nageoffer.ai.ragent.ingestion.dao.entity.IngestionPipelineDO;
import com.nageoffer.ai.ragent.ingestion.dao.mapper.IngestionPipelineMapper;
import com.nageoffer.ai.ragent.ingestion.domain.context.IngestionContext;
import com.nageoffer.ai.ragent.ingestion.domain.pipeline.PipelineDefinition;
import com.nageoffer.ai.ragent.ingestion.engine.IngestionEngine;
import com.nageoffer.ai.ragent.ingestion.service.IngestionPipelineService;
import com.nageoffer.ai.ragent.knowledge.config.KnowledgeScheduleProperties;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentPageRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentUpdateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentUploadRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentChunkLogVO;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentSearchVO;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentVO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentChunkLogDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentChunkLogMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.knowledge.enums.DocumentStatus;
import com.nageoffer.ai.ragent.knowledge.enums.ProcessMode;
import com.nageoffer.ai.ragent.knowledge.enums.SourceType;
import com.nageoffer.ai.ragent.knowledge.handler.RemoteFileFetcher;
import com.nageoffer.ai.ragent.knowledge.mq.event.KnowledgeDocumentChunkEvent;
import com.nageoffer.ai.ragent.knowledge.schedule.CronScheduleHelper;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeChunkService;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentScheduleService;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentService;
import com.nageoffer.ai.ragent.knowledge.support.IngestionSpecCodec;
import com.nageoffer.ai.ragent.knowledge.support.VectorTargetResolver;
import com.nageoffer.ai.ragent.rag.core.vector.VectorSpaceId;
import com.nageoffer.ai.ragent.rag.core.vector.VectorStoreService;
import com.nageoffer.ai.ragent.rag.dto.StoredFileDTO;
import com.nageoffer.ai.ragent.rag.service.FileStorageService;
import com.nageoffer.ai.ragent.rag.util.DisplayType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 【14天精读 · Day 5】知识库文档全生命周期管理服务（上传建档、异步分块调度与摄取编排入口）
 * <p>
 * <b>本文件职责：</b>
 * 承接文档上传建档（{@code PENDING}）、触发异步分块（RocketMQ 事务消息置 {@code RUNNING}）、
 * 消费端实际执行分块摄取（{@code executeChunk} / {@code runChunkTask}），以及文档的启停、删改查、
 * Markdown 原文预览和分块执行日志查询。
 * <p>
 * <b>上下游调用关系：</b>
 * <ul>
 *   <li>上游调用方：{@code KnowledgeDocumentController}（管理端 HTTP 接口）、URL 定时拉取调度器，
 *       以及 {@code KnowledgeDocumentChunkConsumer}（MQ 消费端回调 {@link #executeChunk(String)}）。</li>
 *   <li>下游依赖：{@link FileStorageService} / {@link RemoteFileFetcher}（文件落盘与远程抓取）、
 *       {@link ParserRegistry}（MIME 前置可解析校验）、{@link MessageQueueProducer}（RocketMQ 事务消息）、
 *       {@link IngestionKernel}（五步摄取核心）、{@link ChunkIndexWriter}（多存储落点删除/替换）、
 *       {@link KnowledgeDocumentScheduleService}（URL 文档定时同步计划）。</li>
 * </ul>
 * <p>
 * <b>解决的痛点与设计取舍：</b>
 * <ul>
 *   <li><b>上传与分块解耦：</b>{@link #upload} 仅完成校验、文件持久化与建档（状态置 {@code PENDING}），
 *       避免解析/向量化长耗时拖垮 HTTP 请求。</li>
 *   <li><b>事务消息保状态一致：</b>{@link #startChunk} 采用 RocketMQ 事务消息，将「DB 条件更新置 {@code RUNNING}」
 *       与「投递分块事件」绑定为最终一致，同时用 {@code status != RUNNING} 乐观锁拦截并发重复触发。</li>
 *   <li><b>状态/日志外置、内核纯净：</b>分块日志落库、阶段耗时汇总与异常转 {@code FAILED} 均收口在
 *       {@link #runChunkTask}，下层 {@link IngestionKernel} 不感知任务状态机。</li>
 *   <li><b>{@code PIPELINE} 模式显式熔断：</b>自定义管道重构期间直接显式报错，绝不静默回退到直接分块，
 *       防止用户拿到与所选模式不符的切分结果。</li>
 * </ul>
 * <p>
 * <b>事务 / 超时 / 降级边界：</b>
 * <ul>
 *   <li>{@link #upload} 不开数据库长事务：先完成纯参数校验再存文件，MIME 拦截失败时补偿删对象存储防孤儿文件。</li>
 *   <li>{@link #startChunk} 依托 RocketMQ Half 消息 + 本地事务回调 + {@code KnowledgeDocumentChunkTransactionChecker} 回查兜底。</li>
 *   <li>{@link #runChunkTask} 不包裹外层大事务（防止解析和远程 Embedding 长时间占用 DB 连接）；
 *       索引写入事务收口于 {@link ChunkIndexWriter}，异常时在 {@code catch} 内通过 {@link #markChunkFailed} 短事务更新状态并落错误日志，
 *       不再向外抛给 MQ 引发无意义重试风暴。</li>
 *   <li>{@link #enable} 将耗时的重新向量化放在事务外执行，再通过 {@link TransactionOperations} 短事务原子切换状态与索引。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {

    // 知识库与文档元数据访问
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    // 摄取与索引核心：MIME 路由校验、五步摄取内核、多落点索引写入器及规格编解码
    private final ParserRegistry parserRegistry;
    private final IngestionKernel ingestionKernel;
    private final ChunkIndexWriter chunkIndexWriter;
    private final IngestionSpecCodec ingestionSpecCodec;
    // 文件与向量/分块运维依赖
    private final FileStorageService fileStorageService;
    private final VectorStoreService vectorStoreService;
    private final KnowledgeChunkService knowledgeChunkService;
    private final ObjectMapper objectMapper;
    // URL 定时拉取与历史 Pipeline 编排依赖（PIPELINE 模式当前重构暂停）
    private final KnowledgeDocumentScheduleService scheduleService;
    private final IngestionPipelineService ingestionPipelineService;
    private final IngestionPipelineMapper ingestionPipelineMapper;
    private final IngestionEngine ingestionEngine;
    // 分块日志与分块表 Mapper
    private final KnowledgeDocumentChunkLogMapper chunkLogMapper;
    private final KnowledgeChunkMapper chunkMapper;
    // 编程式短事务模板与 RocketMQ 事务消息发送器
    private final TransactionOperations transactionOperations;
    private final MessageQueueProducer messageQueueProducer;
    private final KnowledgeScheduleProperties scheduleProperties;
    private final RemoteFileFetcher remoteFileFetcher;
    // 知识库 L2 配置 + 部署 L1 维度 -> 唯一 VectorTarget 派生器
    private final VectorTargetResolver vectorTargetResolver;
    // 操作审计日志上下文（配合 @LogRecord 记录变更前后快照）
    private final BizChangeLogContext bizChangeLogContext;

    /**
     * 文档分块异步任务 Topic，支持通过 {@code unique-name} 做多环境/开发者隔离
     */
    @Value("knowledge-document-chunk_topic${unique-name:}")
    private String chunkTopic;

    /**
     * 上传或登记文档并完成初始建档（状态固定落为 {@code PENDING}）
     * <p>
     * 为什么不在此处顺手执行分块：文档解析（尤其是 PDF 版面/图片）与向量嵌入耗时可达数十秒，
     * 建档与分块解耦后，上传接口能快速返回文档记录，由用户或调度器另行调用 {@link #startChunk(String)} 异步触发。
     */
    @Override
    @LogRecord(
            success = "上传文档：{{#bizChangeName}}",
            fail = "上传文档失败：{{#_errorMsg}}",
            type = BizChangeBizType.KNOWLEDGE_DOCUMENT,
            subType = BizChangeOperationType.CREATE,
            bizNo = "{{#bizChangeBizId != null ? #bizChangeBizId : #kbId}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadRequest requestParam, MultipartFile file) {
        // ① 校验归属知识库存在性，确保后续能取得 collectionName 作为对象存储桶/分区名
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));

        // ② 纯参数校验前置：规范化来源类型（FILE / URL），校验 URL 地址与定时 Cron 合法性
        SourceType sourceType = SourceType.normalize(requestParam.getSourceType());
        validateSourceAndSchedule(sourceType, requestParam);
        // 摄取配置的校验排在存文件之前：它只看请求参数，而一旦落了对象再抛异常，
        // 存储里就留下一个没有文档指向它的孤儿。纯校验一律前置到第一个副作用之前
        ProcessModeConfig modeConfig = resolveProcessModeConfig(requestParam);

        // ③ 执行第一个外部副作用：将本地上传文件或远程 URL 文件持久化到对象存储，并探测文件名/大小/MIME
        StoredFileDTO stored = resolveStoredFile(kbDO.getCollectionName(), sourceType, requestParam.getSourceLocation(), file);
        // ④ 前置拦截：与分块阶段同一套 MIME 路由，无解析器的类型直接拒绝，不落库不发 MQ；
        //    同时补偿删除刚刚落盘的对象文件，防止对象存储堆积无主孤儿文件
        if (!parserRegistry.canParse(stored.getMimeType())) {
            fileStorageService.deleteByUrl(stored.getUrl());
            throw new ClientException("暂不支持的文件类型：" + stored.getDetectedType());
        }

        // ⑤ 构造文档元数据并落库：初始启用（enabled=1）、分块数为 0、状态为 PENDING（待分块）
        KnowledgeDocumentDO documentDO = KnowledgeDocumentDO.builder()
                .kbId(kbId)
                .docName(stored.getOriginalFilename())
                .enabled(1)
                .chunkCount(0)
                .fileUrl(stored.getUrl())
                .fileType(stored.getDetectedType())
                .mimeType(stored.getMimeType())
                .fileSize(stored.getSize())
                .status(DocumentStatus.PENDING.getCode())
                .sourceType(sourceType.getValue())
                .sourceLocation(SourceType.URL == sourceType ? StrUtil.trimToNull(requestParam.getSourceLocation()) : null)
                .scheduleEnabled(isScheduleEnabled(sourceType, requestParam) ? 1 : 0)
                .scheduleCron(isScheduleEnabled(sourceType, requestParam) ? StrUtil.trimToNull(requestParam.getScheduleCron()) : null)
                .processMode(modeConfig.processMode().getValue())
                .ingestionSpec(modeConfig.ingestionSpec())
                .pipelineId(modeConfig.pipelineId())
                .createdBy(UserContext.getUsername())
                .updatedBy(UserContext.getUsername())
                .build();
        documentMapper.insert(documentDO);
        // ⑥ 写入业务变更审计上下文，供 @LogRecord 切面落库操作快照
        bizChangeLogContext.put(String.valueOf(documentDO.getId()), null, documentDO);
        bizChangeLogContext.putName(documentDO.getDocName());

        return toVO(documentDO);
    }

    /**
     * 触发文档异步分块：通过 RocketMQ 事务消息将文档原子置为 {@code RUNNING} 并派发消费事件
     * <p>
     * 为什么必须使用事务消息而非「先改库再发普通 MQ」：
     * 若先改库成功但发 MQ 失败，文档将永久卡在 {@code RUNNING}；若先发 MQ 再改库，消费者可能先于事务提交读取到旧状态。
     * RocketMQ 事务消息先发 Half 消息，再在本地事务回调中执行 DB 乐观更新，成功则 Commit 放行消费、异常则 Rollback 撤销消息；
     * 若应用在本地事务后宕机，Broker 会回调 {@code KnowledgeDocumentChunkTransactionChecker} 检查文档是否已处于 {@code RUNNING}。
     */
    @Override
    @LogRecord(
            success = "开始文档分块：{{#bizChangeName}}",
            fail = "开始文档分块失败：{{#_errorMsg}}",
            type = BizChangeBizType.KNOWLEDGE_DOCUMENT,
            subType = BizChangeOperationType.RUN,
            bizNo = "{{#docId}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public void startChunk(String docId) {
        // ① 前置存在性与启用态校验
        KnowledgeDocumentDO beforeDO = documentMapper.selectById(docId);
        Assert.notNull(beforeDO, () -> new ClientException("文档不存在"));

        // 文档被禁用，无法执行分块操作，否则会检索到不允许的向量
        if (!Integer.valueOf(1).equals(beforeDO.getEnabled())) {
            throw new ClientException("文档未启用，暂不支持分块操作");
        }

        // ② 留存变更前快照，并构造携带当前操作人的异步事件（消费线程无 HTTP 上下文，靠此字段还原操作人）
        bizChangeLogContext.putName(beforeDO.getDocName());
        KnowledgeDocumentDO before = BeanUtil.copyProperties(beforeDO, KnowledgeDocumentDO.class);
        KnowledgeDocumentChunkEvent event = KnowledgeDocumentChunkEvent.builder()
                .docId(docId)
                .operator(UserContext.getUsername())
                .build();

        // ③ 发送 RocketMQ 事务消息：Half 消息成功后执行本地事务回调
        messageQueueProducer.sendInTransaction(
                chunkTopic,
                docId,
                "文档分块",
                event,
                arg -> {
                    // 乐观锁抢占：仅当 status != RUNNING 时才置为 RUNNING，防止并发双击或定时任务重复触发同一文档。
                    // Wrapper 更新不触发 updateTime 自动填充, 显式刷新, 使卡死恢复以分块开始时刻为基准
                    int updated = documentMapper.update(
                            new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                                    .set(KnowledgeDocumentDO::getStatus, DocumentStatus.RUNNING.getCode())
                                    .set(KnowledgeDocumentDO::getUpdatedBy, event.getOperator())
                                    .set(KnowledgeDocumentDO::getUpdateTime, new Date())
                                    .eq(KnowledgeDocumentDO::getId, docId)
                                    .ne(KnowledgeDocumentDO::getStatus, DocumentStatus.RUNNING.getCode())
                    );
                    // 影响行数为 0 说明要么并发被删、要么已有分块任务正在运行，抛异常触发 Half 消息回滚
                    if (updated == 0) {
                        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
                        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
                        throw new ClientException("文档分块操作正在进行中，请稍后再试");
                    }
                    // 补齐事件归属知识库 ID，并在同一本地事务内登记/更新 URL 文档的定时拉取计划
                    KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
                    event.setKbId(documentDO.getKbId());
                    scheduleService.upsertSchedule(documentDO);
                }
        );
        bizChangeLogContext.put(docId, before, documentMapper.selectById(docId));
    }

    /**
     * 分块任务执行入口：由 {@code KnowledgeDocumentChunkConsumer} 在恢复 {@link UserContext} 后调用
     */
    @Override
    public void executeChunk(String docId) {
        // 幂等防护：消息排队期间若文档已被删除，直接跳过并正常消费确认，避免无意义的报错重试
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        if (documentDO == null) {
            log.warn("文档不存在，跳过分块任务, docId={}", docId);
            return;
        }

        runChunkTask(documentDO);
    }

    /**
     * 执行单篇文档的完整摄取任务，并维护任务状态机（{@code RUNNING} → {@code SUCCESS / FAILED}）与分阶段耗时日志
     * <p>
     * <b>设计边界：</b>
     * <ul>
     *   <li>本方法作为外层编排壳，承担「解析配置 → 预写 {@code RUNNING} 日志 → 调用内核 → 回写最终态与日志」职责；</li>
     *   <li>异常全部在 {@code catch} 中收敛为文档 {@code FAILED} 状态与日志错误信息，不再向上抛出，
     *       避免大文档因内容/模型错误在 MQ 侧反复重试消耗算力与 Token。</li>
     * </ul>
     */
    private void runChunkTask(KnowledgeDocumentDO documentDO) {
        // ① 解析执行所需的全部上下文：处理模式、向量落点（模型+维度+分区）、摄取规格与文档轻量引用
        String docId = documentDO.getId();
        ProcessMode processMode = ProcessMode.normalize(documentDO.getProcessMode());
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
        VectorTarget target = vectorTargetResolver.resolve(kbDO);
        IngestionSpec spec = ingestionSpecCodec.read(documentDO.getIngestionSpec());
        DocumentRef doc = documentRef(documentDO);

        // ② 先落一条 RUNNING 状态的分块执行日志，即便任务中途崩溃也能在排查页看到开始时间与所用档位
        KnowledgeDocumentChunkLogDO chunkLog = KnowledgeDocumentChunkLogDO.builder()
                .docId(docId)
                .status(DocumentStatus.RUNNING.getCode())
                .processMode(processMode.getValue())
                .parseProfile(spec.parseProfile().getCode())
                .pipelineId(documentDO.getPipelineId())
                .startTime(new Date())
                .build();
        chunkLogMapper.insert(chunkLog);

        long totalStartTime = System.currentTimeMillis();
        long extractDuration = 0;
        long chunkDuration = 0;
        long embedDuration = 0;
        long persistDuration = 0;

        try {
            // ③ PIPELINE 模式显式边界：管道模式暂停服务，将在后续按自定义代码 / 动态脚本重新设计，
            //    届时分块沿用同一内核，下面这段连同 runPipelineProcess 一并重写。
            //    为什么这里显式抛异常而不是静默回退到默认分块：静默降级会让用户以为走了自定义管道，
            //    产出不符合预期的切块且难以排错，因此宁可明确失败提示改用直接分块。
            if (ProcessMode.PIPELINE == processMode) {
                // long start = System.currentTimeMillis();
                // List<EmbeddedChunk> chunks = runPipelineProcess(documentDO, kbDO, target);
                // chunkDuration = System.currentTimeMillis() - start;
                //
                // long persistStart = System.currentTimeMillis();
                // chunkIndexWriter.replaceDocument(target, doc, chunks);
                // persistDuration = System.currentTimeMillis() - persistStart;
                // savedCount = chunks.size();
                throw new ClientException("管道模式重构中，暂不可用，请改用直接分块：docId=" + docId);
            }

            // ④ 直接分块主路径：读取原始字节并交由 IngestionKernel 执行固定五步摄取（识别→解析→分块→嵌入→写库）
            IngestionOutcome outcome = ingestionKernel.run(doc, readFileBytes(documentDO), spec, target);
            extractDuration = outcome.timings().parseMillis();
            chunkDuration = outcome.timings().chunkMillis();
            embedDuration = outcome.timings().embedMillis();
            persistDuration = outcome.timings().indexMillis();
            int savedCount = outcome.chunkCount();
            // ⑤ 回填字节探测出的真实 MIME；展示用的 file_type 仍由扩展名决定，两者互不导出
            refreshMimeType(docId, outcome.mimeType());

            // ⑥ 全部落点写入成功后，再将文档状态切换为 SUCCESS 并回填最终耗时与分块总数
            markChunkSucceeded(docId, savedCount);
            long totalDuration = System.currentTimeMillis() - totalStartTime;
            updateChunkLog(chunkLog.getId(), DocumentStatus.SUCCESS.getCode(), savedCount,
                    extractDuration, chunkDuration, embedDuration, persistDuration, totalDuration, null);
        } catch (Exception e) {
            // ⑦ 失败收敛：独立短事务置文档 FAILED，并更新日志错误信息，防止文档滞留 RUNNING
            log.error("文档分块任务执行失败：docId={}", docId, e);
            markChunkFailed(documentDO.getId());
            long totalDuration = System.currentTimeMillis() - totalStartTime;
            updateChunkLog(chunkLog.getId(), DocumentStatus.FAILED.getCode(), 0,
                    extractDuration, chunkDuration, embedDuration, persistDuration, totalDuration, e.getMessage());
        }
    }

    /**
     * 构造跨层传递的轻量文档引用，避免下层摄取内核直接依赖持久化实体 {@link KnowledgeDocumentDO}
     */
    private DocumentRef documentRef(KnowledgeDocumentDO documentDO) {
        return new DocumentRef(documentDO.getId(), documentDO.getKbId(), documentDO.getDocName());
    }

    /**
     * 将文档标记为分块成功并回写分块数量与操作人（依赖消费线程已恢复的 {@link UserContext}）
     */
    private void markChunkSucceeded(String docId, int chunkCount) {
        documentMapper.updateById(KnowledgeDocumentDO.builder()
                .id(docId)
                .chunkCount(chunkCount)
                .status(DocumentStatus.SUCCESS.getCode())
                .updatedBy(UserContext.getUsername())
                .build());
    }

    /**
     * 用摄取阶段字节魔数探测出的真实 MIME 修正文档元数据
     */
    private void refreshMimeType(String docId, String mimeType) {
        if (!StringUtils.hasText(mimeType)) {
            return;
        }
        documentMapper.updateById(KnowledgeDocumentDO.builder().id(docId).mimeType(mimeType).build());
    }

    /**
     * 从对象存储完整读取原始文档字节流，供摄取内核执行魔数识别与结构化解析
     */
    private byte[] readFileBytes(KnowledgeDocumentDO documentDO) {
        try (InputStream is = fileStorageService.openStream(documentDO.getFileUrl())) {
            return is.readAllBytes();
        } catch (Exception e) {
            throw new ServiceException("读取文件内容失败：docId=" + documentDO.getId());
        }
    }

    /**
     * 回写分块执行日志的终态、分块数、四阶段耗时、总耗时、结束时间及失败原因
     */
    private void updateChunkLog(String logId, String status, int chunkCount, long extractDuration,
                                long chunkDuration, long embedDuration, long persistDuration,
                                long totalDuration, String errorMessage) {
        KnowledgeDocumentChunkLogDO update = KnowledgeDocumentChunkLogDO.builder()
                .id(logId)
                .status(status)
                .chunkCount(chunkCount)
                .extractDuration(extractDuration)
                .chunkDuration(chunkDuration)
                .embedDuration(embedDuration)
                .persistDuration(persistDuration)
                .totalDuration(totalDuration)
                .errorMessage(errorMessage)
                .endTime(new Date())
                .build();
        chunkLogMapper.updateById(update);
    }

    /**
     * 规范化后的处理模式配置值对象：直接分块只保留 {@code ingestionSpec}，管道模式只保留 {@code pipelineId}
     */
    private record ProcessModeConfig(ProcessMode processMode, String ingestionSpec, String pipelineId) {
    }

    /**
     * 使用 Pipeline 处理文档（当前因管道模式重构而暂未启用），失败直接抛异常，由 runChunkTask 统一处理错误状态
     */
    private List<EmbeddedChunk> runPipelineProcess(KnowledgeDocumentDO documentDO,
                                                   KnowledgeBaseDO kbDO,
                                                   VectorTarget target) {
        String docId = String.valueOf(documentDO.getId());
        String pipelineId = documentDO.getPipelineId();

        if (pipelineId == null) {
            throw new IllegalStateException("Pipeline模式下Pipeline ID为空：docId=" + docId);
        }

        PipelineDefinition pipelineDef = ingestionPipelineService.getDefinition(pipelineId);
        byte[] fileBytes = readFileBytes(documentDO);

        IngestionContext context = IngestionContext.builder()
                .taskId(docId)
                .pipelineId(pipelineId)
                .rawBytes(fileBytes)
                .vectorTarget(target)
                .vectorSpaceId(VectorSpaceId.builder()
                        .logicalName(kbDO.getCollectionName())
                        .build())
                // 由外层统一经 ChunkIndexWriter 写入全部落点，避免 Pipeline 节点私自写库导致多落点不一致
                .skipIndexerWrite(true)
                .build();

        IngestionContext result = ingestionEngine.execute(pipelineDef, context);

        if (result.getError() != null) {
            throw new RuntimeException("Pipeline执行失败：" + result.getError().getMessage(), result.getError());
        }

        List<EmbeddedChunk> chunks = result.getChunks();
        if (chunks == null || chunks.isEmpty()) {
            log.warn("Pipeline执行完成但未产生分块：docId={}", docId);
            return List.of();
        }

        return chunks;
    }

    /**
     * 同步执行文档分块的内部便捷入口（例如定时拉取触发场景），直接复用 {@link #runChunkTask}
     */
    public void chunkDocument(KnowledgeDocumentDO documentDO) {
        if (documentDO == null) {
            return;
        }
        runChunkTask(documentDO);
    }

    /**
     * 在独立短事务中将文档状态置为 {@code FAILED}，确保即使上游异常或事务回滚也能落盘失败态
     */
    private void markChunkFailed(String docId) {
        transactionOperations.executeWithoutResult(status -> {
            KnowledgeDocumentDO update = new KnowledgeDocumentDO();
            update.setId(docId);
            update.setStatus(DocumentStatus.FAILED.getCode());
            update.setUpdatedBy(UserContext.getUsername());
            documentMapper.updateById(update);
        });
    }

    /**
     * 逻辑删除文档并级联清理定时计划、分块日志、关系库/向量库索引与对象存储文件（分块 {@code RUNNING} 时禁止删除）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(
            success = "删除文档：{{#bizChangeName}}",
            fail = "删除文档失败：{{#_errorMsg}}",
            type = BizChangeBizType.KNOWLEDGE_DOCUMENT,
            subType = BizChangeOperationType.DELETE,
            bizNo = "{{#docId}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public void delete(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        bizChangeLogContext.putName(documentDO.getDocName());
        KnowledgeDocumentDO before = BeanUtil.copyProperties(documentDO, KnowledgeDocumentDO.class);

        // 禁止在文档分块运行时删除
        if (DocumentStatus.RUNNING.getCode().equals(documentDO.getStatus())) {
            throw new ClientException("文档正在分块中，无法删除");
        }

        scheduleService.deleteByDocId(docId);
        chunkLogMapper.delete(Wrappers.lambdaQuery(KnowledgeDocumentChunkLogDO.class)
                .eq(KnowledgeDocumentChunkLogDO::getDocId, docId));

        documentDO.setDeleted(1);
        documentDO.setUpdatedBy(UserContext.getUsername());
        documentMapper.deleteById(documentDO);

        // 一次调用覆盖全部落点：关系库块与向量都在扇出里，未来加索引后端也自动跟随
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
        chunkIndexWriter.deleteDocument(vectorTargetResolver.resolve(kbDO), documentRef(documentDO));
        deleteStoredFileQuietly(documentDO);
        bizChangeLogContext.put(docId, before, null);
    }

    /**
     * 按文档 ID 查询单篇文档详情
     */
    @Override
    public KnowledgeDocumentVO get(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        return toVO(documentDO);
    }

    /**
     * 更新文档名称、处理模式/摄取配置及 URL 定时拉取参数（分块 {@code RUNNING} 时禁止修改）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(
            success = "更新文档：{{#bizChangeName}}",
            fail = "更新文档失败：{{#_errorMsg}}",
            type = BizChangeBizType.KNOWLEDGE_DOCUMENT,
            subType = BizChangeOperationType.UPDATE,
            bizNo = "{{#docId}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public void update(String docId, KnowledgeDocumentUpdateRequest requestParam) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        bizChangeLogContext.putName(documentDO.getDocName());
        KnowledgeDocumentDO before = BeanUtil.copyProperties(documentDO, KnowledgeDocumentDO.class);

        // 禁止在文档分块运行时修改
        if (DocumentStatus.RUNNING.getCode().equals(documentDO.getStatus())) {
            throw new ClientException("文档正在分块中，无法修改");
        }

        String docName = requestParam == null ? null : requestParam.getDocName();
        if (!StringUtils.hasText(docName)) {
            throw new ClientException("文档名称不能为空");
        }

        LambdaUpdateWrapper<KnowledgeDocumentDO> updateWrapper = Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getId, documentDO.getId())
                .set(KnowledgeDocumentDO::getDocName, docName.trim())
                .set(KnowledgeDocumentDO::getUpdatedBy, UserContext.getUsername());

        // 如果传了 processMode，校验并更新处理配置
        if (StringUtils.hasText(requestParam.getProcessMode())) {
            ProcessMode processMode = ProcessMode.normalize(requestParam.getProcessMode());
            updateWrapper.set(KnowledgeDocumentDO::getProcessMode, processMode.getValue());

            if (ProcessMode.CHUNK == processMode) {
                String spec = ingestionSpecCodec.normalize(requestParam.getIngestionSpec());
                updateWrapper.setSql("ingestion_spec = CAST({0} AS jsonb)", spec);
                updateWrapper.set(KnowledgeDocumentDO::getPipelineId, null);
            } else {
                if (!StringUtils.hasText(requestParam.getPipelineId())) {
                    throw new ClientException("使用Pipeline模式时，必须指定Pipeline ID");
                }
                try {
                    ingestionPipelineService.get(requestParam.getPipelineId());
                } catch (Exception e) {
                    throw new ClientException("指定的Pipeline不存在: " + requestParam.getPipelineId());
                }
                updateWrapper.set(KnowledgeDocumentDO::getPipelineId, requestParam.getPipelineId());
                updateWrapper.set(KnowledgeDocumentDO::getIngestionSpec, null);
            }
        }

        // 处理定时调度相关字段（仅 URL 类型文档支持）
        boolean scheduleChanged = false;
        if (SourceType.URL.getValue().equalsIgnoreCase(documentDO.getSourceType())) {
            String newSourceLocation = requestParam.getSourceLocation();
            Integer newScheduleEnabled = requestParam.getScheduleEnabled();
            String newScheduleCron = requestParam.getScheduleCron();

            if (StringUtils.hasText(newSourceLocation)) {
                updateWrapper.set(KnowledgeDocumentDO::getSourceLocation, newSourceLocation.trim());
                scheduleChanged = true;
            }
            if (newScheduleEnabled != null) {
                updateWrapper.set(KnowledgeDocumentDO::getScheduleEnabled, newScheduleEnabled);
                scheduleChanged = true;
            }
            if (StringUtils.hasText(newScheduleCron)) {
                try {
                    CronScheduleHelper.nextRunTime(newScheduleCron, new Date());
                    // 验证 cron 周期不能太短（与 upsertSchedule 保持一致）
                    if (CronScheduleHelper.isIntervalLessThan(newScheduleCron, new Date(), 60)) {
                        throw new ClientException("定时周期不能小于 60 秒");
                    }
                } catch (IllegalArgumentException e) {
                    throw new ClientException("定时表达式不合法: " + e.getMessage());
                }
                updateWrapper.set(KnowledgeDocumentDO::getScheduleCron, newScheduleCron.trim());
                scheduleChanged = true;
            }

            // 验证：启用定时拉取时必须有 cron 和 sourceLocation
            if (scheduleChanged) {
                KnowledgeDocumentDO willBe = documentMapper.selectById(docId);
                Integer finalEnabled = newScheduleEnabled != null ? newScheduleEnabled : willBe.getScheduleEnabled();
                String finalCron = StringUtils.hasText(newScheduleCron) ? newScheduleCron.trim() : willBe.getScheduleCron();
                String finalLocation = StringUtils.hasText(newSourceLocation) ? newSourceLocation.trim() : willBe.getSourceLocation();

                if (finalEnabled != null && finalEnabled == 1) {
                    if (!StringUtils.hasText(finalCron)) {
                        throw new ClientException("启用定时拉取时必须设置定时表达式");
                    }
                    if (!StringUtils.hasText(finalLocation)) {
                        throw new ClientException("启用定时拉取时必须设置来源地址");
                    }
                }
            }
        }

        documentMapper.update(updateWrapper);

        if (scheduleChanged) {
            KnowledgeDocumentDO updated = documentMapper.selectById(docId);
            scheduleService.upsertSchedule(updated);
        }
        bizChangeLogContext.put(docId, before, documentMapper.selectById(docId));
    }

    /**
     * 分页查询指定知识库下的文档列表，并补充标注哪些文档存在人工编辑过的分块
     */
    @Override
    public IPage<KnowledgeDocumentVO> page(String kbId, KnowledgeDocumentPageRequest requestParam) {
        Page<KnowledgeDocumentDO> pageParam = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        LambdaQueryWrapper<KnowledgeDocumentDO> queryWrapper = Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getKbId, kbId)
                .eq(KnowledgeDocumentDO::getDeleted, 0)
                .like(requestParam.getKeyword() != null && !requestParam.getKeyword().isBlank(), KnowledgeDocumentDO::getDocName, requestParam.getKeyword())
                .eq(requestParam.getStatus() != null && !requestParam.getStatus().isBlank(), KnowledgeDocumentDO::getStatus, requestParam.getStatus())
                .orderByDesc(KnowledgeDocumentDO::getCreateTime);

        IPage<KnowledgeDocumentVO> result = documentMapper.selectPage(pageParam, queryWrapper)
                .convert(this::toVO);

        List<String> docIds = result.getRecords().stream()
                .map(KnowledgeDocumentVO::getId)
                .collect(Collectors.toList());
        Set<String> editedDocIds = findEditedDocIds(docIds);
        result.getRecords().forEach(vo -> vo.setChunksEdited(editedDocIds.contains(vo.getId())));

        return result;
    }

    /**
     * DO → VO：摄取配置经 codec 归一化后再出参
     * <p>
     * 库里可能留着旧构建写下的 {@code Integer.MAX_VALUE}（整篇不分块的领域内部哨兵），
     * 而线路上的约定是 {@code -1}。归一化放在出参这一层，旧行不刷库也能正确回显；
     * 列为空表示"走默认"，这个语义要留着，所以空值不在此处物化成一份显式 JSON
     */
    private KnowledgeDocumentVO toVO(KnowledgeDocumentDO documentDO) {
        KnowledgeDocumentVO vo = BeanUtil.toBean(documentDO, KnowledgeDocumentVO.class);
        if (StringUtils.hasText(documentDO.getIngestionSpec())) {
            vo.setIngestionSpec(ingestionSpecCodec.write(ingestionSpecCodec.read(documentDO.getIngestionSpec())));
        }
        return vo;
    }

    /**
     * 批量识别存在人工二次编辑分块的文档 ID（以 {@code update_time} 晚于 {@code create_time} 超过 1 秒为判据）
     */
    private Set<String> findEditedDocIds(List<String> docIds) {
        if (docIds == null || docIds.isEmpty()) {
            return Collections.emptySet();
        }
        QueryWrapper<KnowledgeChunkDO> wrapper = new QueryWrapper<>();
        wrapper.select("DISTINCT doc_id")
                .in("doc_id", docIds)
                .apply("update_time > create_time + INTERVAL '1 second'");
        return chunkMapper.selectObjs(wrapper).stream()
                .map(String::valueOf)
                .collect(Collectors.toSet());
    }

    /**
     * 跨知识库按文档名称模糊检索（上限 20 条），并批量回填所属知识库名称
     */
    @Override
    public List<KnowledgeDocumentSearchVO> search(String keyword, int limit) {
        if (!StringUtils.hasText(keyword)) {
            return Collections.emptyList();
        }

        int size = Math.min(Math.max(limit, 1), 20);
        Page<KnowledgeDocumentDO> mpPage = new Page<>(1, size);
        LambdaQueryWrapper<KnowledgeDocumentDO> qw = new LambdaQueryWrapper<KnowledgeDocumentDO>()
                .eq(KnowledgeDocumentDO::getDeleted, 0)
                .like(KnowledgeDocumentDO::getDocName, keyword)
                .orderByDesc(KnowledgeDocumentDO::getUpdateTime);

        IPage<KnowledgeDocumentDO> result = documentMapper.selectPage(mpPage, qw);
        List<KnowledgeDocumentSearchVO> records = result.getRecords().stream()
                .map(each -> BeanUtil.toBean(each, KnowledgeDocumentSearchVO.class))
                .toList();
        if (records.isEmpty()) {
            return records;
        }

        Set<String> kbIds = new HashSet<>();
        for (KnowledgeDocumentSearchVO record : records) {
            if (record.getKbId() != null) {
                kbIds.add(record.getKbId());
            }
        }
        if (kbIds.isEmpty()) {
            return records;
        }

        List<KnowledgeBaseDO> bases = knowledgeBaseMapper.selectByIds(kbIds);
        Map<String, String> nameMap = new HashMap<>();
        if (bases != null) {
            for (KnowledgeBaseDO base : bases) {
                nameMap.put(base.getId(), base.getName());
            }
        }
        for (KnowledgeDocumentSearchVO record : records) {
            record.setKbName(nameMap.get(record.getKbId()));
        }
        return records;
    }

    /**
     * 启用或禁用文档，并同步启停其定时计划、分块记录与向量索引（禁用时删向量，启用时在事务外重算向量再入库）
     */
    @Override
    @LogRecord(
            success = "{{#enabled ? '启用' : '禁用'}}文档：{{#bizChangeName}}",
            fail = "修改文档启用状态失败：{{#_errorMsg}}",
            type = BizChangeBizType.KNOWLEDGE_DOCUMENT,
            subType = "{{#enabled ? 'ENABLE' : 'DISABLE'}}",
            bizNo = "{{#docId}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public void enable(String docId, boolean enabled) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        bizChangeLogContext.putName(documentDO.getDocName());
        KnowledgeDocumentDO before = BeanUtil.copyProperties(documentDO, KnowledgeDocumentDO.class);

        // 禁止在文档分块运行时修改
        if (DocumentStatus.RUNNING.getCode().equals(documentDO.getStatus())) {
            throw new ClientException("文档正在分块中，无法修改");
        }

        // 如果已经是目标状态，直接返回
        int targetEnabled = enabled ? 1 : 0;
        if (documentDO.getEnabled() != null && documentDO.getEnabled() == targetEnabled) {
            bizChangeLogContext.skip();
            return;
        }

        // 提前查知识库，两个分支都需要，避免重复查询
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(documentDO.getKbId());
        String collectionName = kbDO.getCollectionName();

        // 启用时：embed 耗时较长，在事务外提前执行，避免长事务占用连接
        List<EmbeddedChunk> vectorChunks = Collections.emptyList();
        if (enabled) {
            // 向量文本取库里那份，不用展示文本重新组装——否则章节路径与表格 KV 渲染会静默丢失
            vectorChunks = knowledgeChunkService.embedPersistedChunks(docId, vectorTargetResolver.resolve(kbDO));
            if (CollUtil.isEmpty(vectorChunks)) {
                log.warn("启用文档时未找到任何 Chunk，仅更新启用状态并跳过向量重建，docId={}", docId);
            }
        }

        final List<EmbeddedChunk> finalEmbeddedChunks = vectorChunks;
        transactionOperations.executeWithoutResult(status -> {
            documentDO.setEnabled(targetEnabled);
            documentDO.setUpdatedBy(UserContext.getUsername());
            documentMapper.updateById(documentDO);
            scheduleService.syncScheduleIfExists(documentDO);
            knowledgeChunkService.updateEnabledByDocId(docId, String.valueOf(kbDO.getId()), enabled);

            if (!enabled) {
                vectorStoreService.deleteDocumentVectors(collectionName, docId);
            } else if (CollUtil.isNotEmpty(finalEmbeddedChunks)) {
                vectorStoreService.indexDocumentChunks(collectionName, docId, finalEmbeddedChunks);
            }
        });
        bizChangeLogContext.put(docId, before, documentMapper.selectById(docId));
    }

    /**
     * 分页查询文档历史分块日志，并补充管道名称及「其他耗时」统计
     */
    @Override
    public IPage<KnowledgeDocumentChunkLogVO> getChunkLogs(String docId, Page<KnowledgeDocumentChunkLogVO> page) {
        Page<KnowledgeDocumentChunkLogDO> mpPage = new Page<>(page.getCurrent(), page.getSize());
        LambdaQueryWrapper<KnowledgeDocumentChunkLogDO> qw = new LambdaQueryWrapper<KnowledgeDocumentChunkLogDO>()
                .eq(KnowledgeDocumentChunkLogDO::getDocId, docId)
                .orderByDesc(KnowledgeDocumentChunkLogDO::getCreateTime);

        IPage<KnowledgeDocumentChunkLogDO> result = chunkLogMapper.selectPage(mpPage, qw);

        List<KnowledgeDocumentChunkLogDO> records = result.getRecords();
        Map<String, String> pipelineNameMap = new HashMap<>();
        if (CollUtil.isNotEmpty(records)) {
            Set<String> pipelineIds = new HashSet<>();
            for (KnowledgeDocumentChunkLogDO record : records) {
                if (record.getPipelineId() != null) {
                    pipelineIds.add(record.getPipelineId());
                }
            }
            if (!pipelineIds.isEmpty()) {
                List<IngestionPipelineDO> pipelines = ingestionPipelineMapper.selectByIds(pipelineIds);
                if (CollUtil.isNotEmpty(pipelines)) {
                    for (IngestionPipelineDO pipeline : pipelines) {
                        pipelineNameMap.put(pipeline.getId(), pipeline.getName());
                    }
                }
            }
        }

        Page<KnowledgeDocumentChunkLogVO> voPage = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        voPage.setRecords(records.stream().map(each -> {
            KnowledgeDocumentChunkLogVO vo = BeanUtil.toBean(each, KnowledgeDocumentChunkLogVO.class);
            if (each.getPipelineId() != null) {
                vo.setPipelineName(pipelineNameMap.get(each.getPipelineId()));
            }
            Long totalDuration = each.getTotalDuration();
            if (totalDuration != null) {
                long other = getOther(each, totalDuration);
                vo.setOtherDuration(Math.max(0, other));
            }
            return vo;
        }).toList());
        return voPage;
    }

    /**
     * 计算分块总耗时扣除已知子阶段后的剩余开销（例如文件读取、MIME 探测与状态回写等）
     */
    private static long getOther(KnowledgeDocumentChunkLogDO each, Long totalDuration) {
        String mode = each.getProcessMode();
        boolean pipelineMode = ProcessMode.PIPELINE.getValue().equalsIgnoreCase(mode);
        long extract = each.getExtractDuration() == null ? 0 : each.getExtractDuration();
        long chunk = each.getChunkDuration() == null ? 0 : each.getChunkDuration();
        long embed = each.getEmbedDuration() == null ? 0 : each.getEmbedDuration();
        long persist = each.getPersistDuration() == null ? 0 : each.getPersistDuration();
        return pipelineMode
                ? totalDuration - chunk - persist
                : totalDuration - extract - chunk - embed - persist;
    }

    /**
     * 判断是否启用了 URL 来源文档的定时拉取
     */
    private boolean isScheduleEnabled(SourceType sourceType, KnowledgeDocumentUploadRequest request) {
        return SourceType.URL == sourceType && Boolean.TRUE.equals(request.getScheduleEnabled());
    }

    /**
     * 上传前置校验：检查 URL 来源地址、Cron 表达式合法性及最小调度周期限制
     */
    private void validateSourceAndSchedule(SourceType sourceType, KnowledgeDocumentUploadRequest request) {
        String sourceLocation = StrUtil.trimToNull(request.getSourceLocation());
        if (SourceType.URL == sourceType && !StringUtils.hasText(sourceLocation)) {
            throw new ClientException("来源地址不能为空");
        }
        if (!isScheduleEnabled(sourceType, request)) {
            return;
        }
        String scheduleCron = StrUtil.trimToNull(request.getScheduleCron());
        if (!StringUtils.hasText(scheduleCron)) {
            throw new ClientException("定时表达式不能为空");
        }
        try {
            if (CronScheduleHelper.isIntervalLessThan(scheduleCron, new java.util.Date(), scheduleProperties.getMinIntervalSeconds())) {
                throw new ClientException("定时周期不能小于 " + scheduleProperties.getMinIntervalSeconds() + " 秒");
            }
        } catch (IllegalArgumentException e) {
            throw new ClientException("定时表达式不合法");
        }
    }

    /**
     * 上传前置解析处理模式：直接分块归一化 {@code ingestionSpec}，管道模式校验 {@code pipelineId} 存在性
     */
    private ProcessModeConfig resolveProcessModeConfig(KnowledgeDocumentUploadRequest request) {
        ProcessMode processMode = ProcessMode.normalize(request.getProcessMode());
        if (ProcessMode.CHUNK == processMode) {
            return new ProcessModeConfig(processMode, ingestionSpecCodec.normalize(request.getIngestionSpec()), null);
        } else {
            if (!StringUtils.hasText(request.getPipelineId())) {
                throw new ClientException("使用Pipeline模式时，必须指定Pipeline ID");
            }
            try {
                ingestionPipelineService.get(request.getPipelineId());
            } catch (Exception e) {
                throw new ClientException("指定的Pipeline不存在: " + request.getPipelineId());
            }
            return new ProcessModeConfig(processMode, null, request.getPipelineId());
        }
    }

    /**
     * 按来源类型保存原始文件：本地文件直接上传对象存储，URL 类型由远程抓取器拉取并转存
     */
    private StoredFileDTO resolveStoredFile(String bucketName, SourceType sourceType, String sourceLocation, MultipartFile file) {
        if (SourceType.FILE == sourceType) {
            Assert.notNull(file, () -> new ClientException("上传文件不能为空"));
            return fileStorageService.upload(bucketName, file);
        }
        return remoteFileFetcher.fetchAndStore(bucketName, sourceLocation);
    }


    /**
     * 预览 Markdown 文档的 UTF-8 原始文本内容
     */
    @Override
    public String preview(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        if (DisplayType.from(documentDO.getFileType()) != DisplayType.MARKDOWN) {
            throw new ClientException("仅支持预览 markdown 格式文档");
        }
        try (InputStream in = fileStorageService.openStream(documentDO.getFileUrl())) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (ClientException e) {
            throw e;
        } catch (Exception e) {
            throw new ClientException("读取文档内容失败: " + e.getMessage());
        }
    }

    /**
     * 尽力删除对象存储中的原始文件，失败仅记录告警不阻断数据库删除主流程
     */
    private void deleteStoredFileQuietly(KnowledgeDocumentDO documentDO) {
        if (documentDO == null || !StringUtils.hasText(documentDO.getFileUrl())) {
            return;
        }
        try {
            fileStorageService.deleteByUrl(documentDO.getFileUrl());
        } catch (Exception e) {
            log.warn("删除文档存储文件失败, docId={}, fileUrl={}", documentDO.getId(), documentDO.getFileUrl(), e);
        }
    }
}
