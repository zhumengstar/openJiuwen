# AI 原生对公信贷可运行样板

| 中文名称 | AI 原生对公信贷可运行样板 |
| ---- | ---------------------- |
| 英文名称 | corporate-credit-demo-dryrun |

对公信贷授信全链路的可运行 Web 演示：Flask 后端 + 前端工作台，通过浏览器发起一笔授信申请，观察「元调度 + 8 类专业智能体」协同完成进件核验、贷前尽调、风控评审、财务审核、财务工作台、押品管理、放款核准，并查看全链路可审计报告与溯源。

## 基本功能

- Web 端发起授信申请（选择模拟企业 + 填写贷款金额/用途）
- 后台 job 执行多智能体协同，前端轮询进度（含风险等级/信用评分）
- 中/高风险申请触发人工复核面板（审批通过 / 附条件通过 / 审批拒绝）
- 结果页展示审批报告、尽调报告、审批意见书、放款凭证与全链路溯源

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 内部联调 / 对公信贷流程验收 |
| 对应场景 | [`../`](../) `corporate-credit-demo` |
| 依赖 Agent | `../agent`（元调度 + 8 类专业智能体） |

## 架构概览

```
浏览器前端  →  Flask 后端（backend/app.py、backend/config.py）  →  agent.engine.run_credit_application  →  LLM API
   │                     │
   └── 进度/结果轮询 ─────┘
```

## 快速开始

> 依赖：Python 3.10+，`flask`、`flask-cors`、`python-dotenv`、`openai`（见 `../requirements.txt`）。

```powershell
# 1. 配置
#    复制项目根目录 .env.example 为 .env，填写 OpenAI 兼容接口的 API_KEY / API_URL / MODEL_ID

# 2. 安装依赖
pip install -r ../requirements.txt

# 3. 启动（Windows）
cd dryrun
.\start.ps1

# 3. 启动（macOS / Linux）
bash start.sh

# 4. 验收
#    浏览器打开 http://127.0.0.1:5310/ ，发起一次授信申请
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `backend/app.py` | Flask 后端：REST API + 后台 job 执行 |
| `backend/config.py` | 运行参数（host / port / debug / log） |
| `frontend/index.html` | 客户经理工作台 |
| `frontend/app.js` | 前端交互（发起 / 轮询 / 复核 / 报告展示） |
| `frontend/core.css` | 工作台样式 |
| `frontend/wiki.html` | 业务逻辑说明（工程主要内容与设计思路） |
| `start.ps1` / `start.sh` | Windows / macOS·Linux 启动脚本 |
| `.env.example` | 运行参数模板（可选覆盖 FLASK_*） |

## 配置与安全

- 敏感配置仅放 `.env`（参考根目录 `.env.example`），禁止提交密钥
- 演示语料须脱敏（模拟企业为合成数据，不含真实客户资产）
- 未配置大模型或调用失败时，智能体语义分析自动回退确定性规则模板（仍在溯源中留痕）

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 暂无引用 |

## 使用流程

1. 在「发起授信申请」表单选择模拟企业（低/中/高风险各 1 家）、填写贷款金额（万元）与用途，点击「一键发起申请」。
2. 观察「执行进度」：智能体依次完成进件核验 → 贷前尽调 → 风险审核 → 财务审核 → 财务工作台 → 押品管理 → 决策分流 → 放款核准。
3. 中/高风险申请会弹出「人工复核」面板，展示风险等级与信用评分，人工选择「审批通过 / 附条件通过 / 审批拒绝」后流程继续。
4. 审批完成后，右侧展示「审批报告」（含信用评分明细、尽调报告、风控/财务意见、放款凭证、全链路溯源）与「审批意见书」。

## REST API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 健康检查 |
| GET | `/api/companies` | 模拟企业列表 |
| POST | `/api/apply` | 发起授信申请，返回 `job_id` |
| GET | `/api/progress/<job_id>` | 查询执行进度（含风险等级/评分） |
| GET | `/api/result/<job_id>` | 查询最终报告（HTML + 意见书 + 溯源） |
| POST | `/api/review/<job_id>` | 提交人工复核决策 |

## 说明与边界

- 演示数据为脱敏模拟企业，不包含真实客户资产或敏感信息。
- job 存储在内存中，服务重启后清空（仅供本地演示）。
- 金额单位统一为「万元」。
- 本 Demo 用于提示词/信贷流程演示与学习研究，不构成任何信贷建议。