# DA Java 移植 · 架构决策记录（ADR）

> 状态：活文档——新决策追加，已裁决项标注终态。
> 消费方式：协作者可用 LLM 扫描本文档快速理解全部架构裁定与理由。
> 最后更新：2026-10-02

---

## ADR-001 蓝图=中立 IR，执行=可插拔后端（用户裁决 2026-10-02）

**问题**：家族有四层编排（DeepAgent SubAgent / core WorkflowAgent / studio-dsl / 我们的蓝图调度器），如何收敛？

**裁决**：不合并、不对齐、分层共存。蓝图 YAML schema 作为中立中间表示（IR），执行后端按场景可插拔。

**理由**：
- core WorkflowAgent 有 HITL/Loop/结构化输出但**无并行执行**（jar 实核组件清单）
- studio-dsl 是 Python 1:1 strict 移植——**演进冻结**，交叉验证第五图纸无法加入
- DeepAgent SubAgent 是轻量进程内委派——无图纸概念
- 我们的 BlueprintScheduler 是四硬要求（图纸确定性+并行+团队 Agent+留痕）的**唯一可行解**（不 fork core、不动冻结件）

**实现**：
- 第一后端：`BlueprintScheduler`（并行+TraceForest+声明序留痕）
- 第二后端：`BlueprintWorkflowCompiler`（蓝图→core WorkflowAgent 组件图；HITL/结构化输出场景）

**验证**：27+6 确定性测 + 4 真机 e2e + 1 DAG 模板真机

---

## ADR-002 think/finish 不移植（用户裁决 2026-10-02）

**问题**：原版 DA 有 think/finish 两个"框架工具"——是否移植？

**裁决**：**不移植**。openJiuwen 原生机制替代。

**理由**：
- `think` = 推理槽——core ReActAgent 循环的 reasoning_content 原生支持，工具是多余中间层
- `finish` = 完成信号 + 5 条质量验证清单（幻觉检查/输出完整性/批次覆盖）——core `TaskCompletionRail` + react-rails `PreCompletionChecklistRail`/`CriteriaVerificationRail` 程序化强制，不靠模型自觉调工具
- 原版 agent-runner 内联 `if (toolCall.name == "finish")` 读工具名控制循环=**架构反模式**（引擎控制流伪装成工具协议）

**映射表**：`deepanalyze-java/docs/runtime-controls-mapping.md`

---

## ADR-003 send_message 保留（用户裁决 2026-10-02）

**问题**：原版 send_message 在源码中零消费者（全仓 grep 无读取方）——是否保留？

**裁决**：**保留**。

**理由**：并行层成员间横向协调是真实需求；原版想做但没做完（架构意图存在）。实现为消息暂存区 + drain()（编排调度器投影时自动消费），作为编排引擎通信面保留。

---

## ADR-004 原版 62"工具"中 12 个不是工具（R10 审计结论）

**发现**：原版把引擎机制（think/finish/context_expand）、编排原语（6 个工作流工具）、观测查询（subagent_transcript）、输出通道（push_*×3）全塞进平铺工具注册表——**缺了三层抽象**（引擎层/编排层/观测层）。

**我们的修正**：
- 编排 6 工具 → 建在编排引擎 + TraceForest 上（不是工具注册表）
- think → ReAct 循环原生推理
- finish → rail 程序化强制
- push_* → DaToolEnv.outputChannel（§2.6 冻结面）
- subagent_transcript → TraceForest 查询面包装

---

## ADR-005 工具治理三件套（§2.1/§2.5 规约对齐）

**裁决**：每个工具佩齐三件——**ToolCard 本体 + ToolOutput 信封 + §2.5 治理行**。

- ToolCard：description/inputParams（模型选择工具的唯一依据）
- ToolOutput：错误语义单通道走 error 字段、失败 data=null（core `String.valueOf(invoke)` 直达模型——Map.toString 丢错误语义）
- 治理行：name(snake_case 冻结)/channel/risk-level/default-visibility/conditional-on/external-deps/ts-source

**状态**：8 工具全部佩齐；ToolTelemetry/ToolContract/ToolMetadataLoader 已下沉 `reactrails.toolkit`（core-ext）。

---

## ADR-006 engine 代码预算 ≤20,000 行（用户裁定 2026-10-01）

**裁决**：deepanalyze-engine 自有主代码不超过 20,000 行（含 javadoc 宽口径即严预算）。

**强制函数**：预算是落仓规则的量化——超额时通用能力下沉 core-ext，而不是膨胀 engine。

**现状**：~10,300/20,000（51%）；预算门禁测试 `DaEngineCodeBudgetTest` 已上锁。

---

## ADR-007 架构边界门禁（用户裁定 2026-10-01）

**裁决**：DA 是 solution 的 agent，只能依赖 core 组件与 core 的 extension；禁止依赖同仓其他 solution agent 模块。

**实现**：`DaArchitectureBoundaryTest` 源码级锁 import 面（main 范围；test 不扫因为 pom 无 agent 依赖=编译即死的第一道闸已够）。

---

## ADR-008 KB 读路径保契约不升向量（碰撞报告立法 2026-10-01；修正 2026-10-02）

**原裁定**：FTS-only 与原版 fts-search.ts 逐句对齐，不引入向量。

**修正**（R5 工具组文档揭示）：原版检索内核完整形态=向量(pgvector)+zhparser 全文+RRF 融合——我们的 FTS-only **取窄了**。

**修正后定位**：我们的 JDBC 版=共享库直读的临时形态 + parity 判据载体；正身=工具组 MCP 交付（向量+RRF）。工具本体归属工具组。

---

## ADR-009 DaToolEnv 六字段契约冻结（2026-10-02）

**裁决**：按《DA工具交付约定》§2.6 冻结六字段接口：sysOperation/workspaceRoot/knowledgeBaseContext/skillHubAccess/externalServices/outputChannel。

**实现**：`engine/tools/env/` 包 + 冻结锁测试 `DaToolEnvFreezeTest`（签名破坏即红）。占位接口三件（KnowledgeBaseAccess/SkillHubRuntimeAccess/SessionOutputChannel）——工具团队可面向接口名先行开工。

---

## ADR-010 mcps 配置面管道（2026-10-02）

**裁决**：spring properties（运维权威）+ yaml 文件（工具组交付面）合并注入 `DeepAgentConfig.mcps`。

**实现**：`DaMcpsFileLoader` + `DaEngineConfiguration.mergeMcps()`；工具组 MVP 三件套联调解阻。

---

## ADR-011 编排模块解冻（GEPA 探索 2026-10-02）

**事件**：R6 发现 studio-dsl 流引擎与我们的蓝图编排同域，模块冻结待裁决。

**解冻**：GEPA 12 候选×7 目标探索结论=蓝图调度器是 P0-1 硬要求的唯一可行解（不 fork core、不动冻结件），**零返工**。studio-dsl 不动（strict 移植件不加自有特性，规约背书）。

---

## ADR-012 cron 工具直接复用 core CronTool 单件（通道①，2026-10-02）

**问题**：原版 cron_create/cron_list/cron_delete 三件分立——是照搬三件还是复用 core？

**裁决**：**直接复用 core `CronTool` 单件**（`invoke(action, params)` + `CronToolBackend` 接口），不拆三件。

**理由**：
- core CronTool 单工具+action 分发已覆盖原版三件的全部能力（createJob/listJobs/deleteJob/runNow/status/getRuns 七面）
- 三件分立是原版平铺注册表的产物（ADR-004 同族问题）
- frame-bench 站台：claude-code 的 cron 也是单工具+action 模式
- 宿主侧只需实现 `CronToolBackend` 接口（PG 落盘）——**通道①"注册责任在宿主，不占工具团队交付量"**（规约 §4 原文）

**原版差异处理**：
- 结果投递（deliverResponse + channel + chatId）→ `DaToolEnv.outputChannel` 承载
- sessionId 续传 → `CronToolContext.sessionId` 等价

**编排域 9/9 全覆盖**：三件套✅ + 运行时三件✅ + cron=core 复用✅ + sleep=工具组做✅

---

## 待外部裁决项（已发对齐消息，等回复）

| # | 项 | 等谁 | 影响 |
|---|---|---|---|
| 1 | DaToolEnv 草案确认 | 工具组 | build() 形参可开工 |
| 2 | 三件套归属确认 | 工具组 | 防重复开发 |
| 3 | kb 内核定位确认 | 工具组 | MCP 交付接管后 JDBC 版退役 |
| 4 | 管线模块结构×20K 预算 | 架构师 | 兄弟 Maven 模块 vs 同模块 |
| 5 | ⑤ 进度 | xiaoming | 1130 排期 |
| 6 | core 三项排期 | core 团队 | #191/#171/#172 消费验收 |
| 7 | 命名前缀 | 规约作者 | da.前缀 vs 保持裸名（建议裸名） |
| 8 | 知识域统一 | 架构师 | DA wiki_pages vs scaffold 知识包 |
| 9 | MR 拆分顺序 | 架构师 | 四分支两栈怎么拆 |
| 10-15 | R-B/R-C/build()/向量/合入顺序/引擎团队协调 | 架构师 | 详见对齐消息 §三 |

---

## 已关闭项

| # | 项 | 结论 |
|---|---|---|
| studio-dsl 三层收敛 | 不需要裁决——分层共存+IR 互通（ADR-001） |
| think/finish 移植 | 不移植（ADR-002） |
| send_message 去留 | 保留（ADR-003） |
| ⑤ 压缩标识符审计 | xiaoming 认领（已划出） |
| 向量检索升级 | 不实现（契约漂移，挂账） |
