# Ragent Understand-Anything 分析

已使用用户指定的 [Understand-Anything](https://github.com/xuhuilun/Understand-Anything) 完成全量扫描、结构提取、中文语义整理、分层与导览、图谱审查、结构指纹及仪表盘验证。工具版本为 `2.9.7`，源码固定到 `e24fcf6d371bcfa529bc110bacb1bb43de1b8d33`；Ragent 分析基线为 `e7d2b05aded449a3802a9d2a778dc967c666500b`。

最终图谱覆盖 **1,397 个文件、5,399 个节点、12,594 条关系、10 个架构分层和 14 步阅读导览**。全部扫描文件均有主节点；370 个文件与 117 个方法有单独核对的语义摘要，其余节点明确标记为 `structural-index`，不宣称已经逐文件深读或运行验证。分析范围见 [忽略规则](../.ua/.understandignore)。

实施与验收步骤见 [分析计划](understand-anything-plan.md)。本次保留既有未跟踪简历文档，不修改业务代码或运行配置。

核对日期：2026-10-24。
分析对象为当前工作区源码、配置、数据库脚本和测试实现；结论不以 README 的能力描述代替调用链证据。
本报告涉及的“默认”均指仓库现有 YAML，外部环境或启动参数可以覆盖。

## 1. 项目定位与架构

Ragent 当前以 AgentScope ReAct 为对话执行框架，将知识检索、MCP 工具、技能手册、用户确认、会话状态和记忆连接成完整应用。
AgentScope 提供 ReAct 循环及其运行时协议；Ragent 的业务实现负责组件装配、状态适配、工具约束、SSE 展示、生命周期和持久化。
框架与项目贡献应分别归属，不能把依赖库的 ReAct 实现写成项目自研。
证据：[根 POM](../pom.xml#L16)、[Agent 装配](../agent/src/main/java/com/nageoffer/ai/ragent/agent/config/ReActAgentProvider.java#L113)。

```mermaid
flowchart TD
    UI[React / TypeScript 前端] --> Settings[系统设置与引擎选择]
    Settings --> AgentAPI[Agent HTTP / SSE]
    Settings --> WorkflowAPI[Workflow HTTP / SSE]
    AgentAPI --> Life[运行闸门与生命周期]
    Life --> Scope[AgentScope ReAct]
    Scope --> Tools[工具目录与 Skills 约束]
    Tools --> RAG[search_knowledge 知识门面]
    Tools --> Confirm[HITL 确认与恢复]
    Confirm --> MCPBridge[MCP 桥接]
    MCPBridge --> MCP[MCP Server 独立进程]
    MCP --> BizDB[电商业务数据库]
    Scope --> Memory[上下文裁剪 / 摘要 / 长期记忆]
    Scope --> State[框架状态 JSONB]
    WorkflowAPI --> Pipeline[记忆 / 改写 / 意图 / 检索 / 生成]
    Pipeline --> Retrieve[多通道检索引擎]
    RAG --> Retrieve
    Retrieve --> Vector[默认 pgvector]
    Retrieve -. 可选 .-> Optional[ES / LightRAG / Web]
    Upload[知识文档上传] --> MQ[事务分块消息]
    MQ --> Kernel[MIME / 解析 / 分块 / 嵌入 / 索引]
    Kernel --> Vector
    Kernel --> PG[关系知识块]
    Memory --> PGState[用户记忆与控制行]
    State --> PGState
    Infra[infra-ai 模型路由] --> Pipeline
    Infra --> Kernel
    Infra --> Memory
    Scope --> MainModel[独立主 Agent 模型]
```

图中的可选检索后端表示代码支持的装配位置，不表示当前配置已启用或已连接。
主 Agent 使用独立模型实例，辅助问答、摘要、嵌入等能力才通过 infra-ai 各自的服务门面调用。

## 2. 模块职责与进程边界

| 模块 | 主要职责 | 优先入口 |
| --- | --- | --- |
| `frontend` | 聊天、工具时间线、确认卡、来源预览与后台管理 | [EngineGate](../frontend/src/components/common/EngineGate.tsx#L8) |
| `agent` | AgentScope 装配、工具、HITL、状态、记忆与生命周期 | [AgentChatServiceImpl](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java#L83) |
| `rag` | 知识检索门面、Workflow、文档解析分块与知识管理 | [KnowledgeSearchFacade](../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacade.java#L65) |
| `infra-ai` | Chat、Embedding、Rerank、VLM 门面和供应商适配 | [ModelSelector](../infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/model/ModelSelector.java#L77) |
| `framework` | SSE、取消、上下文、幂等、MQ、数据库与共享协议 | [StreamTaskManager](../framework/src/main/java/com/nageoffer/ai/ragent/framework/web/StreamTaskManager.java#L45) |
| `system` | 登录、用户角色、审计与基础管理 | [SaTokenConfig](../system/src/main/java/com/nageoffer/ai/ragent/user/config/SaTokenConfig.java#L45) |
| `bootstrap` | Spring Boot 启动、Mapper 聚合、配置与调度装配 | [RagentApplication](../bootstrap/src/main/java/com/nageoffer/ai/ragent/RagentApplication.java#L29) |
| `mcp-server` | 独立 MCP 进程、工具 schema、演示工具与电商读写 | [McpServerConfig](../mcp-server/src/main/java/com/nageoffer/ai/ragent/mcp/config/McpServerConfig.java#L36) |

后端根 POM 声明 Java 17、Spring Boot 4.1.0、AgentScope 2.0.2；这些是依赖声明，本轮没有验证实际运行时版本。
前端使用 React 18、TypeScript、Vite 和 Zustand，依赖入口见 [package.json](../frontend/package.json#L15)。
主应用与 MCP Server 是独立进程，不能把工具服务器画成主应用内部普通 Java 调用。

## 3. Agent 问答、SSE 与取消

1. 前端根据系统设置中的 `engine.type` 选择聊天界面，设置读取失败回退 Workflow。
   来源是系统设置，不是 `/agent/v1/meta`；见 [engineStore](../frontend/src/stores/engineStore.ts#L13)。
2. 初始提问进入 `GET /agent/v1/chat`，控制器创建 SSE emitter。
   确认恢复走 `POST /agent/v1/chat/confirm`，停止走 `POST /agent/v1/stop`；见 [AgentChatController](../agent/src/main/java/com/nageoffer/ai/ragent/agent/controller/AgentChatController.java#L46)。
3. 服务获取用户身份，创建任务并抢占用户运行位，阻止绕过仍待确认的操作。
   入口失败也释放运行位和任务注册；见 [AgentChatServiceImpl](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java#L83)。
4. `ReActAgentProvider` 根据人设与工具目录指纹懒重建 Agent；已有在途流可以继续使用原实例。
   它装配模型、Toolkit、状态存储、中间件和迭代约束，再由 AgentScope 执行推理循环；见 [Provider](../agent/src/main/java/com/nageoffer/ai/ragent/agent/config/ReActAgentProvider.java#L71)。
5. `AgentStreamEventBridge` 将框架流转换为正文、思考、工具块、提示、确认与终态事件。
   失败和主动中断也会保存已产生正文与工具留痕；见 [事件桥](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentStreamEventBridge.java#L151)。
6. `AgentRunHandle` 在同一生命周期锁下串行化启动与收尾，complete/cancel/fail 仅首个终态体执行。
   这是单个 JVM 运行句柄的结算约束，不是跨节点或外部副作用 exactly-once；见 [运行句柄](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentRunHandle.java#L253)。
7. 收尾执行状态补存、清理该实例会话缓存、释放用户运行位，再异步触发长期记忆抽取。
   SSE 超时、错误和连接完成也进入系统取消；见 [服务收尾](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java#L264)。

前端 Agent 流请求不自动重放，避免连接重试重复发起可能包含写工具的一轮运行。
若停止发生在 meta 之前，前端收到 taskId 后补发停止；见 [useAgentStream](../frontend/src/hooks/useAgentStream.ts#L142)、[agentChatStore](../frontend/src/stores/agentChatStore.ts#L232)。

跨节点停止由本地注册表、Redis owner/cancel 标记和 Pub/Sub 配合完成。
注册会检查提前取消，执行端核对任务属主；Pub/Sub 不是可靠消息队列，已注册节点错过广播后没有持续轮询补偿。
证据：[任务管理](../framework/src/main/java/com/nageoffer/ai/ragent/framework/web/StreamTaskManager.java#L101)。
取消只能尽力中断上游，不能撤销远端已经完成的写入；服务端中断提示也要求核对提交结果。

## 4. MCP、HITL 与 Skills

工具目录取意图树配置与已注册 MCP 执行器的交集，排除内置保留名，并形成稳定指纹。
同一工具绑定多个节点时，任一节点要求确认就进入确认；缺少明确只读标记也默认确认。
证据：[AgentToolCatalog](../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/AgentToolCatalog.java#L138)。

确认链路为：工具权限返回 ask → 框架确认事件 → 服务端保存 `AWAITING_CONFIRM` → 前端确认卡 → 用户批准或拒绝 → 框架续跑。
服务端恢复时只接收会话、消息和 approved，从持久化框架状态中重新读取 ASKING 工具块的原始参数。
因此确认卡不能通过前端修改参数来改变本次执行内容；待确认工具已消失则卡片过期。
证据：[恢复入口](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/impl/AgentChatServiceImpl.java#L158)、[确认事件](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentStreamEventBridge.java#L278)。

`McpToolBridge` 复用 rag 的执行器与连接，身份从 RuntimeContext 读取，再经调用元信息转发。
当前结果桥接仅提取 MCP TextContent，不能宣称完整传递全部多模态结果。
证据：[MCP 桥接](../agent/src/main/java/com/nageoffer/ai/ragent/agent/tool/McpToolBridge.java#L128)。

`load_skill` 先在工具说明中披露启用技能清单，实际调用时再加载手册正文。
成功结果带技能标记；遮蔽中间件仅放行当前上下文已成功加载技能包含的工具，工具执行前再次检查。
手册结果被裁剪出上下文后，工具可以重新收回；遮蔽计算异常时仍可能全量继续，不能当成完整授权系统。
证据：[SkillLoadTool](../agent/src/main/java/com/nageoffer/ai/ragent/agent/skill/SkillLoadTool.java#L75)、[技能遮蔽](../agent/src/main/java/com/nageoffer/ai/ragent/agent/skill/AgentSkillMaskingMiddleware.java#L101)。

MCP Server 注册时要求工具声明 readOnlyHint，但 schema 的 `additionalProperties=false` 本身不替代服务端参数校验。
用户 `_meta` 只在当前应用信任边界中限定数据范围，本身不是身份认证。
电商创建订单在服务端事务中重算金额、锁购物车、扣库存、核销券和建订单；会议室工具则包含固定值和模拟回执，不能统称真实 OA 接入。
证据：[参数 schema](../mcp-server/src/main/java/com/nageoffer/ai/ragent/mcp/executor/McpToolSchema.java#L60)、[身份边界](../mcp-server/src/main/java/com/nageoffer/ai/ragent/mcp/executor/McpToolResults.java#L37)、[订单事务](../mcp-server/src/main/java/com/nageoffer/ai/ragent/mcp/executor/bit/BitOrderCreateMcpExecutor.java#L115)。

## 5. RAG：从问题到可用知识答案

Agent 的 `search_knowledge` 进入 `KnowledgeSearchFacade`，该门面不加载会话历史。
主 Agent 负责指代消解，知识门面负责本次问题的改写拆分、KB 意图、歧义澄清、检索和独立知识答案合成。
合成前去除内部 docId，并且工具内关闭行内引用装配；见 [知识门面](../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacade.java#L65)。

`MultiQuestionRewriteService` 先做术语归一化，再用 FAST 档 LLM 拆分改写。
调用或协议解析失败退回归一化单问题；关闭 LLM 改写仍保留归一化和规则拆分。
`IntentResolver` 并发识别子问题；分类失败保留空意图子问题，以允许全库兜底。
Agent 档分类候选只包含 KB，Workflow 档还保留 SYSTEM/MCP。
证据：[改写](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/rewrite/MultiQuestionRewriteService.java#L78)、[意图](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/intent/DefaultIntentClassifier.java#L151)。

多通道检索按子问题创建唯一作用域：最高 KB 意图分足够才收窄，否则搜索全部有效知识库。
定向库与有效库求交，未命中有效库形成保底补充范围，各通道共享这一范围判定。
向量主路和补充路复用一次 embedding，补充失败只损失补充证据。
证据：[作用域](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/channel/RetrievalScopeResolver.java#L54)、[向量通道](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/channel/VectorSearchChannel.java#L113)。

后处理顺序为：块去重 → 加权 RRF → 精排 → 整批证据相关性检查 → 元数据回表。
RRF 比较通道内名次，避免直接混加向量与 BM25 原始分；最终片段按 collection 推导意图归属。
证据闸门仅在全批最高有效精排分低于门槛时丢弃整批，完全缺分则警告后放行。
证据：[多通道引擎](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/MultiChannelRetrievalEngine.java#L80)、[RRF](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/FusionPostProcessor.java#L37)、[证据闸门](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/EvidenceGatePostProcessor.java#L76)。

三段预算分别约束召回、精排候选池和最终上下文，意图节点 topK 只改变向量定向召回深度。
通道超时放弃其结果，但不终止底层线程；后处理异常跳过该处理器。
Agent 档的 `RetrievalEngine` 不执行识别出的 MCP 意图，防止知识工具绕过主 Agent 的确认与技能入口。
证据：[检索编排](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/RetrievalEngine.java#L175)、[通道超时](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/MultiChannelRetrievalEngine.java#L244)。

旧 `/rag/v3/chat` 仍使用独立 Workflow：历史 → 改写 → 意图 → 歧义/SYSTEM 短路 → 检索 → 来源/grounding → 流式回答。
这是仍存在的兼容链路，不能用它代替默认 Agent 主链；见 [StreamChatPipeline](../rag/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java#L82)。

## 6. 文档入库：事务消息与唯一摄取内核

上传先校验知识库、来源、调度和摄取规格，保存对象并检查解析支持，再创建 `PENDING` 文档。
上传本身不等于立即分块；显式开始分块通过事务消息更新文档 `RUNNING` 并发布事件。
消费者恢复操作人上下文后调用 `executeChunk`，最后清理上下文。
证据：[上传与启动](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java#L144)、[消息消费](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/mq/KnowledgeDocumentChunkConsumer.java#L47)。

摄取内核固定执行：bytes 识别真实 MIME → MIME×档位选解析器 → Block 结构化分块 → 批量嵌入 → 索引落点扇出。
空输入、未知 MIME、空分块、嵌入条数或维度不符均显式失败，外层负责文档状态与分阶段日志。
证据：[DefaultIngestionKernel](../rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/DefaultIngestionKernel.java#L66)、[维度校验](../rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/embed/ChunkEmbeddingService.java#L49)。

解析器注册表启动时检查路由冲突与支持格式认领，请求档位无匹配时回退 FAST。
分块按段落、表格、代码、列表、标题、图片等 Block 分发，并保留章节路径后再打包。
默认预算为目标 1024 字符、重叠 128 字符、表格每块 50 行；它是字符预算，完整性容忍使目标不等于严格块长上限。
证据：[ParserRegistry](../rag/src/main/java/com/nageoffer/ai/ragent/core/parser/registry/ParserRegistry.java#L79)、[结构分发](../rag/src/main/java/com/nageoffer/ai/ragent/core/chunk/blockaware/BlockAwareChunkerDispatcher.java#L69)、[ChunkBudget](../rag/src/main/java/com/nageoffer/ai/ragent/core/chunk/model/ChunkBudget.java#L108)。

关系落点保存展示文本、embeddingText、hash 与计数，向量落点先删旧文档再建新块。
落点调用包在本地 Spring 事务中，不代表 Milvus、ES 或 LightRAG 获得跨存储 ACID。
当前 `PIPELINE` 文档模式明确抛出“重构中、暂不可用”，不能将画布与引擎类的存在描述为可用主入库路径。
证据：[落点写入](../rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/sink/ChunkIndexWriter.java#L46)、[当前模式边界](../rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java#L270)。

## 7. 状态、上下文与长期记忆

Agent 短期状态由 AgentScope 编解码，`PgAgentStateStore` 按用户/会话/键保存不透明 JSONB；业务消息另表保存。
状态 mapper 是普通 upsert，没有 revision/fencing 条件，不能声称防止过期旧流覆盖新状态。
运行位 Redis TTL 为 SSE 超时两倍，无持续续租，超时仍存活的旧流存在重叠边界。
证据：[状态存储](../agent/src/main/java/com/nageoffer/ai/ragent/agent/state/PgAgentStateStore.java#L49)、[状态 SQL](../agent/src/main/java/com/nageoffer/ai/ragent/agent/dao/mapper/AgentStateMapper.java#L33)、[运行闸门](../agent/src/main/java/com/nageoffer/ai/ragent/agent/service/handler/AgentRunGate.java#L83)。

Agent 记忆包含三层不同机制：

- 工具裁剪：超过字符预算 50% 后尝试回收白名单历史工具结果，保护近期两轮和未闭合循环。
- 会话摘要：超过 80% 后保留近期约 20% 原文，在安全切点生成摘要，校验成功才替换；失败回到裁剪。
- 用户长期记忆：每轮首轮加载用户快照，运行结束后台抽取；手动 memory flush 共用抽取流水线。

长期抽取顺序为快照/水位 → claim → 事务外 LLM 决策 → 短事务提交。
提交同时检查 revision 和会话水位，持用户控制行锁，过滤非法 ID 和超长条目；容量不足先合并再淘汰，仍不足回滚。
这里的版本并发控制与框架状态普通 upsert 是不同保证。
证据：[裁剪与压缩](../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryProperties.java#L38)、[抽取流水线](../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryPipeline.java#L67)、[提交保护](../agent/src/main/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryRepository.java#L212)。

旧 Workflow 记忆直接读取 JDBC 最近窗口，另外异步维护滑动摘要，与 Agent 长期记忆不是同一实现。
其摘要只在助手消息后触发，按会话与用户加锁，覆盖保留半窗重叠；摘要字符长度在该实现中是提示约束。
证据：[Workflow 记忆](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/DefaultConversationMemoryService.java#L49)、[Workflow 摘要](../rag/src/main/java/com/nageoffer/ai/ragent/rag/core/memory/JdbcConversationMemorySummaryService.java#L103)。

## 8. 模型路由与故障边界

主 Agent 模型是独立 OpenAIChatModel，当前单模型，没有 infra-ai 候选 fallback。
infra-ai Chat 则按 tier 筛选能力与健康候选；同步失败可尝试下一候选，取消不累计模型失败。
流式首包前可以切换候选，首个正文或思考包成功后提交回调，此后错误直接交给下游。
证据：[主模型装配](../agent/src/main/java/com/nageoffer/ai/ragent/agent/config/AgentEngineConfiguration.java#L46)、[同步路由](../infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/model/ModelRoutingExecutor.java#L42)、[首包桥接](../infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/chat/ProbeStreamBridge.java#L44)。

模型健康状态是节点内断路器，半开仅允许一个探测；它不是跨节点共享健康状态。
VLM 当前只选择首个可用模型调用一次，不能因 Routing 名称就宣称失败 fallback。
token 统计是启发式估算，不能当精确 tokenizer。
证据：[健康状态](../infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/model/ModelHealthStore.java#L39)、[VLM](../infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/vlm/RoutingVlmService.java#L70)、[token 估算](../infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/token/HeuristicTokenCounterService.java#L30)。

## 9. 当前配置开关与关键预算

| 项目 | 仓库 YAML 值 | 含义与来源 |
| --- | --- | --- |
| 执行引擎 | `agent` | [application.yaml](../bootstrap/src/main/resources/application.yaml#L35)；类级缺省仍为 Workflow |
| 主 Agent 模型 | `deepseek / deepseek-flash` | [配置](../bootstrap/src/main/resources/application.yaml#L43)，单模型 |
| 迭代 / 尝试次数 | `10 / 1` | [配置](../bootstrap/src/main/resources/application.yaml#L47)，尝试次数含首次 |
| Agent SSE | `900000 ms` | [配置](../bootstrap/src/main/resources/application.yaml#L49)，运行位 TTL 为两倍 |
| Agent 字符预算 | `100000` | [配置](../bootstrap/src/main/resources/application.yaml#L50)，不是 token 窗口 |
| Agent 摘要 / 长期记忆 | `true / true` | [配置](../bootstrap/src/main/resources/application.yaml#L52) |
| Agent Trace / 内容采集 | `false / true` | [配置](../bootstrap/src/main/resources/application.yaml#L55)，Trace 总开关当前关闭 |
| 向量 / 关键词 / 图谱后端 | `pg / none / none` | [配置](../bootstrap/src/main/resources/application.yaml#L85) |
| 向量 / 关键词 / 图谱 / Web 召回 | `true / false / false / false` | [配置](../bootstrap/src/main/resources/application.yaml#L162) |
| 每通道召回 / 精排候选 / 最终上下文 | `20 / 40 / 10` | [配置](../bootstrap/src/main/resources/application.yaml#L152) |
| 意图收窄阈值 / 补充比例 | `0.6 / 0.25` | [配置](../bootstrap/src/main/resources/application.yaml#L158) |
| RRF k / 图谱权重 | `20 / 0.8` | [配置](../bootstrap/src/main/resources/application.yaml#L175)；类级图谱权重为 0.5 |
| 证据最低精排分 / 通道等待 | `0.2 / 15000 ms` | [配置](../bootstrap/src/main/resources/application.yaml#L184)、[等待](../bootstrap/src/main/resources/application.yaml#L163) |
| Workflow 历史 / 摘要触发 / 摘要长度提示 | `8 轮 / 9 轮 / 400 字符` | [配置](../bootstrap/src/main/resources/application.yaml#L126) |
| 演示模式 / eval 模式 | `false / true` | [配置](../bootstrap/src/main/resources/application.yaml#L38)；eval 开启使提交幂等切面绕过锁 |

类默认值与仓库配置可能不同；例如 MemoryProperties 摘要默认关闭、摘要长度 200，但 YAML 为开启和 400。
`ragent.eval.enabled=true` 对幂等的影响见 [IdempotentSubmitAspect](../framework/src/main/java/com/nageoffer/ai/ragent/framework/idempotent/IdempotentSubmitAspect.java#L67)。
数据库、Redis、对象存储、RocketMQ 和配置选择的模型服务构成主链依赖；可选部署资源的存在不代表已启用。

## 10. 优先阅读的 5 个主题

1. **一轮 Agent 如何可靠收尾**：从 Controller → Service → RunHandle → EventBridge → StreamTaskManager 读起，关注失败、断连、停止与状态保存的先后关系。
2. **写工具如何确认和恢复**：连读 ToolCatalog → McpToolBridge → 确认恢复入口 → 前端 confirm 分支，关注参数来源和已执行副作用的边界。
3. **技能如何改变模型工具目录**：连读 SkillLoadTool 与 MaskingMiddleware，再看上下文裁剪，理解手册离开上下文后工具为何重新隐藏。
4. **知识答案如何获得证据**：从 KnowledgeSearchFacade → 改写/意图 → 统一作用域 → 通道 → 后处理链阅读，区分当前启用通道与可选能力。
5. **记忆与文档如何长期维护**：对照 MemoryPipeline/Repository 的版本水位和 IngestionKernel/ChunkIndexWriter 的数据边界，避免混同事务、状态和缓存。

## 11. 已有测试与本轮证据范围

| 范围 | 已有测试实现 | 验证对象 |
| --- | --- | --- |
| Agent 生命周期 | [AgentRunHandleTest](../agent/src/test/java/com/nageoffer/ai/ragent/agent/service/handler/AgentRunHandleTest.java#L1) | 收尾、取消、失败和释放 |
| HITL 与工具 | [McpToolBridgeTest](../agent/src/test/java/com/nageoffer/ai/ragent/agent/tool/McpToolBridgeTest.java#L1) | 权限确认、桥接与工具边界 |
| Skills | [AgentScopeSkillActivationLifecycleTest](../agent/src/test/java/com/nageoffer/ai/ragent/agent/skill/AgentScopeSkillActivationLifecycleTest.java#L1) | 加载、遮蔽、裁剪后的工具可见性 |
| 长期记忆 | [AgentMemoryPipelineTest](../agent/src/test/java/com/nageoffer/ai/ragent/agent/memory/AgentMemoryPipelineTest.java#L1) | 抽取、提交与并发边界 |
| 知识门面 | [KnowledgeSearchFacadeTest](../rag/src/test/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacadeTest.java#L76) | 无历史、内部标识清理、歧义短路 |
| 检索与证据 | [MultiChannelRetrievalEngineTest](../rag/src/test/java/com/nageoffer/ai/ragent/rag/core/retrieval/MultiChannelRetrievalEngineTest.java#L54) | 归因与超时降级 |
| 配额与作用域 | [VectorSearchChannelTest](../rag/src/test/java/com/nageoffer/ai/ragent/rag/core/retrieval/channel/VectorSearchChannelTest.java#L70) | 主补路预算、向量复用与失败隔离 |
| 框架取消 | [StreamTaskManagerTest](../framework/src/test/java/com/nageoffer/ai/ragent/framework/web/StreamTaskManagerTest.java#L77) | 属主、提前取消、广播与注销 |
| MCP 契约 | [McpServerConfigTest](../mcp-server/src/test/java/com/nageoffer/ai/ragent/mcp/config/McpServerConfigTest.java#L35) | 工具读写标记与装配 |
| 前端时间线 | [agent-timeline.check.mjs](../frontend/tests/agent-timeline.check.mjs#L82) | 并行同名工具、确认、中断、持久化回放 |

测试源码存在仅表示项目有相应检查实现，不能推导本轮已通过。
本轮分析没有运行 JUnit、Ragent 前端回归脚本、Redis/PG 集成、真实模型/MCP、Langfuse、Ragent 业务浏览器端到端或性能压测。
真实 You.com 测试受环境变量控制；已有回归 README 的历史记录也不代表本轮复验。
源码静态结构能够说明设计和执行分支，不能证明线上稳定性、检索准确率、响应延迟或吞吐指标。

## 12. Understand-Anything 产物与验证

| 产物 | 用途 |
| --- | --- |
| [knowledge-graph.json](../.ua/knowledge-graph.json) | 原生知识图谱，包含中文摘要、结构与语义关系、架构层和导览 |
| [fingerprints.json](../.ua/fingerprints.json) | 原生脚本生成的 1,397 个文件结构指纹，供后续增量比较 |
| [meta.json](../.ua/meta.json) | 分析时间、源码基线和文件数量 |
| [config.json](../.ua/config.json) | 中文输出；自动更新关闭，不安装提交钩子 |
| [validation-report.json](../.ua/validation-report.json) | Schema、节点/边唯一性、引用、源码范围、文件覆盖和层分配检查结果 |
| [analysis-provenance.json](../.ua/analysis-provenance.json) | 工具版本、原生处理阶段、语义覆盖及分析边界 |
| [supplemental-import-map.json](../.ua/supplemental-import-map.json) | 前端真实编译配置作用域补充的 528 条原生依赖关系 |

文件分类由工具原生扫描器确定：code 1,105、config 117、docs 136、data 32、markup 4、script 3。图谱中的 1,495 个文件级节点包含 1,397 个主文件节点和 98 个表/服务等子定义；因此仪表盘的层内组件数不等于唯一物理文件数。

原生 Tree-sitter 和专用解析器为 1,260 个文件提供结构结果；另外 137 个文件没有原生结构输出，仍保留文件和用途索引，部分配置和显著脚本函数经过人工源码补充。图谱包含 904 个类和 3,000 个函数节点，函数按工具重要性规则筛选，不是完整的编译器符号表。

原生扫描、导入解析、Louvain 分批、结构提取、批次合并和指纹生成均实际执行。80 个原始批次由 3 个代理并行处理并逐组复审，大输出按协议拆为不超过 60 节点或 120 边的分片，再调用原生合并脚本。

合并阶段修正了环境变量伪 Schema、SQL 普通索引伪表、部署服务遗漏等问题。图谱保留 2,347 条根作用域原生 imports，补充前端有效配置解析得到的 528 条，合计 2,875 条；另外通过已有本地 Markdown 链接补充 396 条 documents，并恢复两条有直接测试源码证据、被工具命名规则误删的 tested_by。

最终原始 JSON 通过 `KnowledgeGraphSchema.safeParse`，未依赖工具容错加载器的自动丢弃或补字段来通过检查。文件覆盖、节点/边重复、悬空引用、符号父节点、源码范围、架构层唯一归属和导览引用检查全部通过。另独立核对了 4,002 个源码行号范围。

224 个孤立节点主要是独立文档、配置和数据脚本，作为已记录警告保留，不为消除孤点而虚构关系。原生工具没有跟随 TypeScript `references` 的能力；本次在临时隔离作用域中引用原前端源码，并将真实 `tsconfig.app.json` 作为有效编译配置，使用同一原生解析脚本解决 `@` 别名，没有改动业务配置或工具源码。

仪表盘验证包括：项目概览显示 10 个架构层、14 步导览可启动、节点摘要与关系可查看、根 POM 的 330 行完整源码可在代码查看器中加载。工具依赖仅安装在独立的 Understand-Anything 目录，没有给 Ragent 新增依赖。

## 13. 查看、更新与已知限制

本轮仪表盘仅监听 `127.0.0.1:5175`，访问地址中的一次性 token 由运行进程生成并在交付消息中提供。token 不写入 Git 或本报告；进程重启后以终端打印的新地址为准。

重新打开本地仪表盘可执行：

```bash
export PATH="/Users/alexander/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin:$PATH"
cd /Users/alexander/.understand-anything/repo/understand-anything-plugin/packages/dashboard
GRAPH_DIR=/Users/alexander/LLM/ragent node node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5175
```

后续可让 Codex 按 `/Users/alexander/.understand-anything/repo/understand-anything-plugin/skills/understand/SKILL.md` 更新本项目图谱；本轮没有注册全局技能快捷命令。涉及前端别名依赖变化时，需要同时重做有效 `tsconfig.app.json` 作用域的原生导入补充，不能只依赖当前版本工具的根目录导入解析。

图谱固定记录分析基线。当前版本仪表盘的新鲜度检查会检查 `.ua` 之外的 Git 变化，但不会应用 `.understandignore`，所以本轮新增报告、忽略规则以及原先 4 份被明确排除的未跟踪简历草稿可能触发 freshness 提示。检查提示列出的文件即可区分这些文档与真正的业务源码变化；本轮没有修改业务源码，既有草稿也未纳入提交。

Swift/Dart grammar 未安装，不影响本项目的 Java/TypeScript 等已用语言。部分 Java Mapper 的 interface/default 方法没有被原生提取为函数，XML、properties、模板和二进制测试样本也有已记录解析边界；这些限制不等同于文件缺失或业务能力不存在。新增或修改业务源码后，应重新生成图谱，不将当前快照直接当作最新运行证据。
