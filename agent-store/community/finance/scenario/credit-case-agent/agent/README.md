# 信贷案件智能体

| 中文名称 | 信贷案件智能体      |
| ---- | -------------- |
| 英文名称 | credit-case-agent |

基于 openJiuwen DeepAgent 的对公信贷案件调查智能体：主控 Case Agent 通过 `task_tool` 把调查任务委派给 5 个领域子代理，子代理按需调用 15 个专业 Skill；全部业务结论落到 SQLite WAL 权威状态，并保留可追溯的风险版本与审计哈希链。

## 基本功能

- 主控编排：意图识别 → 任务拆解 → 子代理委派 → 收口核对 → 结论落库
- 领域子代理：`financial-analyst`（财务与偿债）、`transaction-analyst`（流水与征信）、`collateral-related-analyst`（押品与关联）、`legal-policy-analyst`（涉诉与政策）、`contract-analyst`（合同审阅）
- 主控直持技能：案件清单、记忆沉淀、记忆召回、异常提交、假设提交、发现记录
- 结构化提交双通道：工具调用优先，收口 JSON 块兜底；终态结论强制校验依据（verified 需支持证据、falsified 需反证）
- 金额事实门禁：提交、JSON 收口、记忆、正文与报告共用同一校验；不一致/未核验不得进入可信业务产物
- 演示主体以 ID 引用（caseId / entityId / 角色 ID），展示名称由演示主数据与数据库种子提供
- 运行模式：`real`（真实模型）/ `demo`（可控替身模型，同一执行路径）/ `mock`（离线桩）
- 对外协议：AG-UI SSE（`/agui/run`）与 A2A v1（AgentCard / JSON-RPC / REST）

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 银行对公信贷调查岗、风险经理；智能体平台配置与测试人员 |
| 典型触发 | 首查采集、定期复检、异常事件触发的定向核实、审批前合规校验 |
| 金融子域 | 对公信贷 / 风险管理 |
| 输入 | 案件基础信息、财报、流水、征信、押品、合同、司法与政策事件、自然语言调查指令 |
| 输出 | 证据/假设/发现、七因子风险评级与版本报告、审批条件、贷后处置建议、审计记录 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `../dryrun/backend/` | 主控、子代理、Skill、状态存储、协议网关全部代码 |
| Skill 定义 | `../dryrun/backend/skills/<name>/SKILL.md` | Anthropic Agent Skills 规范目录；执行由 `skills.py` 确定性实现 |
| 模型接入 | `../dryrun/backend/.env`（由 `.env.example` 复制） | 环境变量注入，仓库不含任何凭据 |
| workshop 真源 | 无 | 本场景 Skill 不引用 `workshop/`，无重复副本 |
| 验收 | `../testcase/` | DryRun 冒烟验证入口 |

## 目录结构

```
agent/
├── README.md        # 本文件
└── metadata.json    # Agent 元数据（id / version / 标签 / 许可）
```

实现代码不在此目录重复存放，统一位于 `../dryrun/backend/`，避免场景内出现两份实现。

## 编排结构

```
主控 Case Agent（openJiuwen DeepAgent / ReAct）
├── task_tool ─► financial-analyst        （financial_analysis / repayment_capacity）
├── task_tool ─► transaction-analyst      （cashflow_analysis / credit_report）
├── task_tool ─► collateral-related-analyst（collateral_check / related_party）
├── task_tool ─► legal-policy-analyst     （litigation_check / policy_check）
├── task_tool ─► contract-analyst         （contract_read）
└── 直持技能：list_cases / memory_save / memory_recall /
             submit_anomaly / submit_hypothesis / record_finding
```

## 配置与安全

模型接入通过环境变量注入（`AGENT_MODEL_CONF` 或 `LLM_API_BASE` + `LLM_API_KEY` + `LLM_MODEL`），变量名见 `../dryrun/backend/.env.example`。仓库内不保存任何密钥；运行期 `.env` 已被 `.gitignore` 排除。

## 快速开始

参见 [`../dryrun/README.md`](../dryrun/README.md)。
