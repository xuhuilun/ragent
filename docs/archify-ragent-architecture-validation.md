# Ragent Archify 架构图验证记录

核对日期：2026-12-02。源码基线：`9057ae2730e92879440b05591384519ce509d201`。本报告仅描述本次文档与图的验证，不替代业务测试。

## 当前有效产物

| 图 | 节点源码范围引用次数 | 结果 | 当前自动门禁回执 | 当前视觉证据 |
| --- | ---: | --- | --- | --- |
| [系统总览](archify/ragent-overview.html) | 21 | 四门禁通过 | [finalize](archify/review-overview-2/ragent-overview.finalize-summary.json) | [截图与回执](archify/visual-review/overview-2/ragent-overview.visual-check.html) |
| [Agent 执行与工具](archify/ragent-agent.html) | 32 | 四门禁通过 | [finalize](archify/ragent-agent.finalize-summary.json) | [截图与回执](archify/visual-review/agent/ragent-agent.visual-check.html) |
| [检索与 Workflow](archify/ragent-retrieval.html) | 33 | 四门禁通过 | [finalize](archify/ragent-retrieval.finalize-summary.json) | [截图与回执](archify/visual-review/retrieval/ragent-retrieval.visual-check.html) |
| [文档摄取与索引](archify/ragent-ingestion.html) | 19 | 四门禁通过 | [finalize](archify/review-ingestion-2/ragent-ingestion.finalize-summary.json) | [截图与回执](archify/visual-review/ingestion/ragent-ingestion.visual-check.html) |

合计核验 105 次节点源码范围引用，含跨节点/跨图重复。四张候选 JSON 与 HTML 的当前字节摘要均匹配回执；所有子图和返回链接的目标文件存在。使用说明中的 25 个本地文件链接及源码行号也已核对。

总览与入库图各有一次语义修订，其旧回执及旧总览截图保留用于追溯；旧回执记录的是先前 HTML 字节，不属于当前验证依据。应使用上表链接，而非目录中同名的早期回执。

## 自动检查

- Archify `doctor` 通过，Node.js v26.13.1，工具版本 3.3.4。
- 四图 finalize 的 validate、deliver、check、browser-check 均通过，诊断为空。
- 结构检查验证 JSON、节点/关系、布局与源文件范围，严格 HTML 检查覆盖九项产物规则。
- Chrome 浏览器门禁检查 1440×900、1600×1000、1920×1080、2048×1320 桌面尺寸的可读性、容纳情况与界面边界。
- 额外 visual-check 为每张当前图生成两种主题、1440×900 与 2048×1320 的截图，共 16 张当前截图；旧总览的 4 张截图不计入当前证据。
- 文档与产物完整性检查：当前 candidate、HTML、交付与截图回执摘要一致；同目录跨图导航无缺失目标。

## 人工视觉与语义复核

已实际查看四张当前图在 1440×900 的浅色和深色截图，并查看入库图 2048×1320 浅色截图。节点中文正常，主链和分支可跟踪，未见文字压盖或主路径穿过其他节点；入库图采用页面纵向滚动，较小视口不能一屏容纳整张图，这是当前版式的可见限制。

工具生成的 visual-check 回执将 `visualReview` 留为 `pending`，表示工具本身不作视觉判断；本段是另行进行的人工查看记录，未篡改工具回执。

独立源码审查后修正了三处会影响阅读的表达：

1. URL 抓取同样先保存原文，分块时统一读取 fileUrl。
2. URL 定时刷新直接调用共享摄取任务，不经过手动分块的 RocketMQ 路径。
3. MCP 调用以允许或所需批准为条件；摄取失败回填的断言仅覆盖相应 try/catch。

已核对主 Agent 知识工具返回原文与规则、Workflow 单独生成答案、默认向量通道与可选后端、模型路由边界、PG 本地事务和用户记忆游标的说明。

## 当前 HTML 摘要

- `ragent-overview.html`：`57bc82c1fb4496bef79fe8756e776c37761793db4e599053cfc54b77dcc2697b`
- `ragent-agent.html`：`441b5790abff1f33e463d4854b3bbaedc38cbdf6f45348b70746186d13d68ade`
- `ragent-retrieval.html`：`860b2947d92eee6eb043310720751e23420eb26c7fee7caba5d34068ccf03c15`
- `ragent-ingestion.html`：`a289b4fd4adb63372cba4b6dedb2c95623842f5937e239092cd37d692384f894`

## 没有执行的检查

本次未启动 Ragent、真实模型、PG、Redis、RocketMQ 或 MCP，未执行 Maven/JUnit、前端构建、业务端到端测试、质量/性能评估，未运行架构循环依赖或复杂度诊断。没有修改业务实现或应用配置，因此交付验证集中在图、证据引用和文档。

## Git 文本检查

Markdown、候选 JSON 和回执的暂存差异通过空白检查。官方生成的四个 HTML 各包含 15 行仅由空白组成的模板行，因此完整 `git diff --cached --check` 报出尾随空白；为保持 HTML 与交付回执的字节一致性，保留官方输出，没有手工改写。排除生成 HTML 后的文本检查通过，不将完整空白检查描述为通过。

## Git 交付

当前 origin 为上游 `nageoffer/ragent`，推送 dry-run 返回 403；未改动 origin。已核实个人 `xuhuilun/ragent` 具有写权限，且远程 main 在交付前指向相同源码基线；本任务通过功能分支提交、合并本地 main 后，按正常非强制推送交付至个人仓库。最终提交号以 Git 交付结果为准。
