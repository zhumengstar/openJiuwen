# 信贷案件智能体 —— 架构与模块说明

> 本文件是场景的**技术说明文档**，面向需要理解或二次开发的读者。运行方式见 [`../dryrun/README.md`](../dryrun/README.md)，业务概览见 [`../README.md`](../README.md)。

## 1. 系统定位

针对对公信贷「持续调查」场景的智能体系统：以 openJiuwen DeepAgent 为编排内核，把非结构化的调查指令转成可核对、可追溯的业务结论，并把结论落到具备版本与审计能力的权威状态库中。

设计上坚持两条边界：

1. **LLM 只做调查与建议**：放款、政策阈值、阶段迁移由确定性系统控制，模型不能直接决定放款；
2. **结论必须有依据**：`verified` 假设需支持证据、`falsified` 假设需反证，否则拒绝写入并留审计记录。

## 2. 总体架构

```
┌──────────────────────────────────────────────┐
│ 前端工作台（Vue 3 + Vite，5173）              │
│ 11 个业务页面 / AG-UI 官方客户端              │
└───────────────┬──────────────────────────────┘
                │ /api、/agui（Vite 代理）
┌───────────────▼──────────────────────────────┐
│ FastAPI 服务（8710）                          │
│  ├── 业务读写 API（/api/*）                   │
│  ├── AG-UI SSE（/agui/run）                   │
│  ├── A2A v1 网关（AgentCard / JSON-RPC / REST）│
│  └── 任务执行器 + 事件总线                    │
└───────────────┬──────────────────────────────┘
                │
┌───────────────▼──────────────────────────────┐
│ Agent 层（openJiuwen DeepAgent）              │
│  ├── 主控 Case Agent（ReAct）                 │
│  ├── 5 个领域子代理（task_tool 委派）         │
│  └── 15 个 Skill（SKILL.md + 确定性实现）     │
└───────────────┬──────────────────────────────┘
                │
┌───────────────▼──────────────────────────────┐
│ 状态层（SQLite WAL）                          │
│  30 张表 / 风险版本快照 / 审计哈希链          │
└──────────────────────────────────────────────┘
```

## 3. 后端模块职责

| 模块 | 职责 |
|------|------|
| `app.py` | 应用入口；注册业务路由、AG-UI 端点、场景重置、双工作空间与 A2A 网关 |
| `agent.py` | 主控 Agent 构建、子代理定义、模型端点解析、Skill 工具适配、模型请求计数 |
| `skills.py` | 15 个 Skill 的确定性实现与注册表（工具名 → 实现） |
| `money_facts.py` | 金额事实索引与校验：证据字段绑定、`factRef`、Decimal 四态（VERIFIED/MISMATCH/UNVERIFIED/ERROR）、受控复算与确定性渲染 |
| `auth.py` | 本地单账号登录：HMAC 签名 HttpOnly 会话 Cookie，未配置凭据时 fail closed |
| `demo_identity.py` | 演示主体主数据：代码只持有 `caseId`/`entityId`/角色ID，展示名称集中在此，生产环境替换为数据库主数据 |
| `skills/<name>/SKILL.md` | Skill 定义（Anthropic Agent Skills 规范），供模型理解可用能力 |
| `state_store.py` | SQLite WAL 建库与幂等迁移、事务、审计哈希链、秒内追加序取号 |
| `domain.py` | 证据、假设、发现等业务对象的写入、去重、终态依据校验 |
| `caseops.py` | 七因子风险评级、版本快照与报告、历史报告投影、复查 |
| `approval.py` | 政策 DSL 求值/重放、审批条件、合同修订与一致性、放款门禁与放款执行 |
| `events.py` | 外部事件送达与核验、贷后处置动作 |
| `dashboard.py` | 驾驶舱、关联图谱与传导扫描、组合风险、Playbook 蒸馏与套用、案件评测 |
| `workspace.py` | `business` / `presentation` 双工作空间路由与运行期管理 |
| `worker.py` | 任务队列、执行器、事件总线（含订阅回放，消除竞态） |
| `seed.py` | 演示数据种子与场景重置（虚构数据） |
| `a2a_gateway.py` | A2A v1 协议：AgentCard、JSON-RPC 方法、REST 通道 |
| `memory_layer.py` | 记忆层适配（召回/沉淀），SQLite 为权威、记忆为召回层 |
| `case_state.py` | 案件状态聚合视图 |

## 4. Agent 编排

主控 Agent 持有 6 个技能（案件清单、记忆沉淀、记忆召回、异常提交、假设提交、发现记录），其余 9 个调查技能下放到 5 个领域子代理，由主控通过 `task_tool` 委派：

| 子代理 | 技能 | 负责范围 |
|--------|------|----------|
| `financial-analyst` | `financial_analysis`、`repayment_capacity` | 财务报表分析、偿债能力测算 |
| `transaction-analyst` | `cashflow_analysis`、`credit_report` | 对公流水分析、征信报告调取 |
| `collateral-related-analyst` | `collateral_check`、`related_party` | 押品核查、关联交易核查 |
| `legal-policy-analyst` | `litigation_check`、`policy_check` | 司法涉诉核查、政策合规检查 |
| `contract-analyst` | `contract_read` | 授信合同关键条款审阅 |

结构化提交采用**双通道**：工具调用优先，收口 JSON 块兜底；两条通道共用同一套 domain 写入口与校验规则。

## 5. 数据模型（要点）

状态库共 30 余张表，按职责分组：

| 分组 | 主要表 |
|------|--------|
| 案件与版本 | `cases`、`case_snapshots`、`investigation_cycles`、`risk_factors`、`reports` |
| 调查对象 | `evidence`、`anomalies`、`hypotheses`、`findings`、`investigation_plans` |
| 审批与放款 | `decisions`、`approval_conditions`、`contracts`、`contract_comparisons`、`disbursements` |
| 政策 | `policy_packs`、`rule_hits`、`policy_exceptions` |
| 贷后与事件 | `external_events`、`inbox_items`、`post_loan_actions`、`post_loan_plans`、`playbooks`、`playbook_applications` |
| 运行与审计 | `runs`、`tasks`、`task_events`、`audit_events`、`dashboard_dispositions`、`meta` |

两个关键机制：

- **风险版本快照**：每次出报告时写入 `case_snapshots`（含版本号、风险等级、状态 JSON），历史报告按快照重放，不随后续写入变化；
- **秒内追加序**：时间戳为秒精度，同秒内多个写入无法仅靠时间区分「快照前/后」。系统为业务表维护 `seq`（同案同秒写入序）与快照侧 `snap_seq`，投影时用 `(created_at, seq) <= (cutoff, snap_seq)` 元组比较，保证同秒内落版前后对象不混淆；假设表另设 `updated_seq` 承载「更新生效序」，与「创建归属序」分离，避免更新覆盖导致历史报告中的既有假设整条消失。

- **审计哈希链**：`audit_events` 逐条哈希链接，支持按案件与全局两级校验；`seq` 不进入哈希签名体，历史链口径保持不变。

## 6. 风险评级与版本报告

- 七因子风险评级由确定性规则产出分数与等级；模型只能贡献各因子的说明性理由，且需有对应维度证据支撑；
- 每次评级生成版本与快照；历史版本报告按快照投影，当前事实（live）与历史报告（historical）语义分离；
- 复查（recheck）支持按版本或按范围重放。

## 7. 审批、政策与放款门禁

- 政策以 DSL 表达，求值为确定性重放；未知运算符或缺失事实一律转人工，不默认放行；
- 审批条件可新增、豁免（留痕），决策可更正（留痕）；
- 合同支持修订与版本对比、一致性检查；
- 放款门禁在阶段、条件、合同一致性全部满足时才允许放款，放款动作独立留痕。

## 8. 金额事实门与本地登录

**金额事实门**（`money_facts.py`）：工具提交、最终 JSON 收口、记忆保存/召回、摘要/正文、因子理由、报告读取共用同一套金额事实解析与校验。

- 金额必须绑定同空间/同案/同主体/同指标口径与期间的权威证据字段，或经代码复算；
- 精确十进制比对，`61,000,000 元`、`6,100 万元`、`0.61 亿元` 等价，`60,100,000 元` 判不一致；
- 四态分列：`VERIFIED` / `MISMATCH` / `UNVERIFIED` / `ERROR`；不一致与校验异常阻断，未知/不支持显式待核，不静默放行；
- 历史错误对象按追加更正/失效关联处理，原件与 hash 保留，读取时附更正/未核验提示。

**本地登录**（`auth.py`）：单账号 + HMAC 签名 HttpOnly Cookie，保护 `/api`、`/agui`、A2A 路由；未配置账号/口令时拒绝任何登录（fail closed）。仅用于演示环境 access 控制，不构成生产级认证/RBAC。

## 9. 协议层

| 协议 | 用途 | 说明 |
|------|------|------|
| AG-UI SSE | 前端实时对话 | `POST /agui/run`，事件含工具调用参数/结果、步骤开始/结束、状态快照、单终态 |
| A2A v1 | 外部系统接入 | AgentCard + JSON-RPC（`SendMessage` / `SendStreamingMessage`）+ REST |

两条通道复用同一套任务执行链，不产生第二套业务逻辑。

## 10. 运行模式与工作空间

- `AGENT_MODE=real`：真实模型；`demo`：SDK 可控替身模型（同一执行路径，用于稳定演示）；`mock`：离线桩；
- 工作空间：`business`（业务空间，`STATE_DB`）与 `presentation`（演示空间，`DEMO_STATE_DB`），业务路由经 `X-Workspace` 头选择，缺省 `business`；
- 演示场景：`case-story`（干净起点）与 `standard-demo`（预载多周期状态），切换等价全量重置。

## 11. 边界与非目标

- 认证仅本地单账号演示登录，不含 SSO、多用户、RBAC、限流或高可用部署，也不含真实银行接口；
- SQLite 单机存储面向演示与联调，不是生产数据库方案；
- 全部演示数据为虚构内容，仓库不含任何真实客户资料或模型凭据；代码以 ID 引用主体，展示名称来自演示主数据（部署时由数据库主数据替换）。
