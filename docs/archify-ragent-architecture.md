# Ragent 交互式架构图

本次使用 [Archify](https://archify.si/) 官方 skill，基于当前 Ragent 源码生成中文交互式架构图。入口为 [系统总览](archify/ragent-overview.html)，可继续查看 [Agent 执行与工具](archify/ragent-agent.html)、[知识检索与 Workflow](archify/ragent-retrieval.html)、[文档摄取与索引](archify/ragent-ingestion.html)。

## 如何查看

直接用浏览器打开 HTML，无需启动 Ragent、数据库或本地 Web 服务。总览中的「业务主应用」提供三张详细图的导航；详细图左上角可返回总览。带单个子图的节点点击进入子图，按 Alt 点击可聚焦节点；多个子图时通过节点面板选择。其他节点可查看职责说明与源码范围。

浏览器中可以切换深浅色、缩放、定位节点及导出。文档入库图使用较长画布，在小窗口需要纵向滚动。对外分享时将四个 HTML 保存在同一目录，可保留跨图导航；各文件本身均内嵌显示所需的运行资源。

## 源码基准与可追溯性

- 核对日期：2026-12-02。
- 分析提交：`9057ae2730e92879440b05591384519ce509d201`。
- 源仓库标识：`https://github.com/nageoffer/ragent`，来自当前 origin；它不表示交付时向该上游推送。
- 引用模式：`local-only`，避免把本地修订误链接到上游尚未拥有的提交。
- Archify 稳定版：`3.3.4`；安装包来源固定到官方 `tt-a1i/archify` 提交 `3dccf81688933b5a019b2487c806ccf2c54e840b`。
- 每个节点保留最多三段源码范围；本次四图共核验 105 次节点源码范围引用，包含跨图重复引用，不能理解为 105 个不同文件。

生成时工作区已有未跟踪的简历文档和 `.DS_Store`，未将它们纳入源码证据、修改或本次提交。原有 `.ua` 分析产物未作为本图的事实权威；本次重新核对了代码、模块清单和默认配置。

## 图中需要保留的事实

1. **双引擎入口。** 前端按系统设置中的 `engine.type` 选择页面，读取失败回退 Workflow；后端配置默认 `rag.orchestration.type=agent`。AgentScope 提供 ReAct、Toolkit 和事件协议，项目代码承担业务装配、生命周期、工具策略、SSE 和持久化。
2. **知识工具返回证据。** 当前 `KnowledgeSearchFacade.search` 执行改写、意图、歧义检测、检索后返回原文与答题规则，由主 Agent 生成最终回答。独立 `/rag/v3/chat` 的 Workflow 才将检索结果转为 Prompt，经 LLMService 生成 SSE 回答。
3. **默认与可选配置分开。** 当前默认 PostgreSQL/pgvector，检索通道只启用 vector。关键词、图谱、联网是按配置开启的能力；Milvus、ES、LightRAG 不代表当前默认运行的服务。
4. **工具执行有条件。** MCP 代理先复查技能遮蔽；显式要求确认或未明确声明只读的工具需要批准。只读且无需确认的工具可直接允许。确认恢复使用服务端保存的真实入参。Skills 的异常路径可能 fail-open，不是完整授权系统；服务端业务校验仍独立存在。
5. **状态与记忆分层。** 会话执行状态、推理前上下文处理和轮后用户长期记忆学习分别维护。当前学习链是 Learner → Judge → Repository，以消费游标 CAS 和记忆变更在同一短事务中提交，不沿用旧文档的 revision-watermark 描述。
6. **入库有两个触发入口。** 上传建档仅置 PENDING；显式开始分块通过 RocketMQ 事务消息触发消费。URL 定时刷新在内容变化、租约有效并抢占文档成功后直接调用 `chunkDocument`，不经过分块 MQ。两者复用摄取内核。
7. **原始文档统一保存后读取。** 文件上传或 URL 抓取都先保存原文；摄取阶段通过 `fileStorageService.openStream(fileUrl)` 读取。自定义 PIPELINE 模式当前明确失败，直接分块内核才是可用主路。
8. **事务与异常范围有限。** 默认 PG 关系块和 pgvector 共用数据源时支持本地事务；外部索引不受 JDBC 回滚控制。内核调用所在 try/catch 的异常回填 FAILED，初始上下文构造或日志写入异常不在此范围。Redis 锁和游标 CAS 不构成远程工具 exactly-once。

## 关键证据入口

| 事实 | 源码 |
| --- | --- |
| 引擎页面选择 | [engineStore](../frontend/src/stores/engineStore.ts#L13)、[EngineGate](../frontend/src/components/common/EngineGate.tsx#L35) |
| 模块聚合与启动 | [bootstrap/pom.xml](../bootstrap/pom.xml#L14)、[RagentApplication](../bootstrap/src/main/java/com/nageoffer/ai/ragent/RagentApplication.java#L29) |
| AgentScope 装配 | [ReActAgentProvider](../agent/src/main/java/com/nageoffer/ai/ragent/agent/config/ReActAgentProvider.java#L148) |
| Agent 编排、事件与确认 | [AgentChatServiceImpl](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java#L124)、[AgentStreamEventBridge](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentStreamEventBridge.java#L340) |
| MCP 条件门控 | [McpToolProxy](../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/McpToolProxy.java#L111)、[AgentToolCatalog](../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/AgentToolCatalog.java#L218) |
| 工具返回原文与规则 | [KnowledgeSearchFacade](../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacade.java#L98) |
| Workflow 生成回答 | [StreamChatPipeline](../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java#L159) |
| 默认向量后端与通道 | [application.yaml](../bootstrap/src/main/resources/application.yaml#L97)、[通道开关](../bootstrap/src/main/resources/application.yaml#L171) |
| 用户记忆学习 | [AgentMemoryLearner](../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryLearner.java#L120)、[AgentMemoryRepository](../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryRepository.java#L253) |
| 手动分块与原文读取 | [startChunk](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java#L269)、[readFileBytes](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java#L444) |
| 调度直接摄取 | [ScheduleRefreshProcessor](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/schedule/ScheduleRefreshProcessor.java#L149)、[chunkDocument](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java#L522) |
| 统一摄取内核与事务 | [DefaultIngestionKernel](../rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/DefaultIngestionKernel.java#L103)、[ChunkIndexWriter](../rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/sink/ChunkIndexWriter.java#L54) |

## 文件与复现

| 文件 | 用途 |
| --- | --- |
| `docs/archify/ragent-{overview,agent,retrieval,ingestion}.html` | 四张最终交互图 |
| `docs/archify/ragent-*.architecture.json` | 可编辑图源，包含固定提交与源码范围 |
| `docs/archify/*.delivery.json` | 对应最终 HTML 的交付依据 |
| `docs/archify/*.finalize*.json`、`review-*-2/` | finalize 回执；最新路径以验证报告为准 |
| `docs/archify/visual-review/` | 深浅色、两种桌面尺寸截图与浏览器回执 |
| `docs/archify-ragent-architecture-validation.md` | 当前产物与有效回执的对应关系、人工查看结论 |
| `docs/archify-ragent-architecture-plan.md` | 实施计划与设计 |

从项目根目录可使用下列命令重新交付某张图；每次覆盖已有图时使用新的证据目录，避免覆盖旧图字节对应的浏览器回执：

```bash
node /Users/alexander/.codex/skills/archify/bin/archify.mjs finalize architecture \
  docs/archify/ragent-overview.architecture.json \
  docs/archify/ragent-overview.html \
  --repo-root /Users/alexander/LLM/ragent \
  --quality showcase --out-dir docs/archify/review-overview-3 --json
```

两项 skill 安装在用户级 `~/.codex/skills/archify` 和 `~/.codex/skills/archify-pr`，后续对话可直接使用。生成工具使用已有 Node.js 和 Chrome；未给 Ragent 增加 Maven/npm 依赖，也未修改应用配置。安装入口和运行要求以 [官方 llms.txt](https://github.com/tt-a1i/archify/blob/3dccf81688933b5a019b2487c806ccf2c54e840b/llms.txt) 与 [SKILL.md](https://github.com/tt-a1i/archify/blob/3dccf81688933b5a019b2487c806ccf2c54e840b/archify/SKILL.md) 为准。

## 验证范围

四图均通过 finalize 的结构、布局、交付、HTML 和真实 Chrome 浏览器门禁，并已查看当前图的深浅色截图；详情见 [验证记录](archify-ragent-architecture-validation.md)。这些检查验证图的结构、显示和引用有效性，不等于 Ragent 业务集成测试、模型质量或生产性能测试。本次未启动模型、数据库、MQ 或 MCP，也未执行自动循环依赖/复杂度诊断。

本次产物不包含实际凭证、部署地址或数据库内容；源码文件路径、类名及行号仍属于代码架构信息，分享时应按项目公开范围处理。
