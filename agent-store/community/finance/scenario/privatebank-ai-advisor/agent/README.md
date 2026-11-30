# 私银AI决策协同智能体

| 中文名称 | 私银AI决策协同智能体 |
| ---- | ------------------ |
| 英文名称 | privatebank-ai-advisor-agent |

基于 FastAPI + openJiuwen DeepAgent 的私人银行投资决策协同智能体：1 个主 Agent 编排 9 个子 Agent 与 14 个 Skill，经 SSE 流式返回多智能体协作过程与结构化结论，覆盖客户画像与适当性、持仓穿透、资本市场假设、战略资产配置、另类资产估值、流动性压力、产品资格映射、合规预检、证据包与投委会备忘录；配套 Vue 3 八个业务页面。

**本仓路径**：`community/finance/scenario/privatebank-ai-advisor/agent/`

> ⚠️ **合规声明**：本工程**不携带真实客户资料与真实模型密钥**。演示库由后端首次启动生成的合成数据构成，接口返回显式标记 `synthetic`。业务效果指标标记 `not_established`，开发自测通过不代表独立验收或生产准入。

## 基本功能

- **多智能体编排**：`pba-main-agent` 负责入口、计划、预算、合并、冲突升级与交付；SA01-SA09 分别承担客户画像与适当性、持仓穿透与数据质量、资本市场假设、战略配置、另类估值、流动性、产品资格映射、合规挑战、证据与投委会报告
- **14 个 Skill**：`skills/<归属>/<技能名>/SKILL.md` 物理布局，`private-bank-suitability-check` 为 SA01/SA08 共用（`skills/shared/`）
- **流式任务**：`POST /api/tasks` 创建任务，`GET /api/tasks/{id}/events` SSE 订阅事件；支持取消、恢复、人工交互提问与回答
- **容量与背压**：容量守卫（含冷启动按 DB 真实 `task_id` 重建）超限返回 429，不归零泄漏额度
- **引擎层**：`engines/` 提供穿透（lookthrough）、SAA、另类估值（valuation）、流动性（liquidity）四类确定性计算，Agent 结论可回溯到引擎数值
- **评测治理**：母案例与变体、独立 N、观测与统计、专家复核、评测协议与准入资格校验（`evaluation/`）
- **治理与审计**：JWT + RBAC 四角色（admin / reviewer / expert / publisher）、append-only 审计哈希链、正式报告发布阻断
- **前端**：Vue 3 + Pinia + vue-router，八个业务页面（总览 / 战略配置 / 另类估值 / 流动性 / 业务复核 / 智能体 / 评测治理 / 报告与发布）+ 登录

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 私人银行投资顾问、投资经理、投委会成员、合规与技术治理人员 |
| 典型触发 | 私银客户资产配置方案编制、另类资产估值复核、流动性预警处置、投委会材料准备 |
| 输入 | 客户画像与适当性信息、持仓与现金流、资本市场假设、另类资产条款与估值材料、自然语言诉求 |
| 输出 | 穿透与配置结果、估值区间、流动性缺口与预警、产品映射清单、证据包与投委会备忘录、SSE 过程事件 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `backend/pba_backend/` | Agent 编排、FastAPI 路由、容量/审计治理 |
| Skill 真源 | `backend/pba_backend/skills/` | SA01-SA09 + shared 共 14 个 `SKILL.md`，随本工程维护，不在 `workshop/` 另存副本 |
| 计算引擎 | `backend/pba_backend/engines/` | 穿透 / SAA / 另类估值 / 流动性确定性计算 |
| 前端实现 | `frontend/` | Vue 3 八个业务页面 + 登录 |
| 验收脚本 | `frontend/scripts/` | 视图冒烟与验收探针 |

本工程未引用 `community/finance/workshop/skills/` 下的资产，Skill 以本地真源随包发布。

## 技术栈

| 层 | 选型 |
|----|------|
| 后端 | Python 3.11+ / FastAPI / Uvicorn / SQLite（SQLAlchemy）/ Pydantic v2 |
| Agent | openJiuwen `openjiuwen==0.1.19.post2`（DeepAgent）、`jiuwenmemory`、`a2a-sdk`、`ag-ui-protocol` |
| 计算 | numpy |
| 前端 | Vite 6 + Vue 3.5 + Pinia 2 + vue-router 4（开发代理 `/api` → `:8010`） |
| 测试 | pytest 8 / pytest-asyncio / httpx；前端 `node scripts/smoke_views.mjs` |

## 目录结构

```
agent/
├── README.md
├── metadata.json
├── .env.example                  # 环境变量模板（禁止提交 .env）
├── .gitignore
├── backend/
│   ├── requirements.txt
│   ├── requirements.lock
│   ├── start_backend_8010.ps1    # 装载 .env 后启动 uvicorn（:8010）
│   └── pba_backend/
│       ├── app.py                # FastAPI 入口（中间件、路由注册）
│       ├── config.py             # 数据模式 / 模型模式 / 密钥来源（环境变量）
│       ├── auth.py rbac.py       # JWT、四角色、审计哈希链
│       ├── db.py models.py seed.py registry.py
│       ├── agent/                # 运行时：capacity dispatch events rails runtime stream tools faults interactions
│       ├── api/                  # 路由：auth clients tasks agents analysis evaluation reports reviews memory health
│       ├── engines/              # lookthrough saa valuation liquidity
│       ├── evaluation/           # episode manifest observations pair protocol statistics variant_runner
│       └── skills/               # SA01-SA09 + shared（14 个 SKILL.md）
└── frontend/
    ├── index.html
    ├── package.json / package-lock.json
    ├── vite.config.js            # :5180 strictPort，/api 代理 :8010
    ├── start_frontend_5180.ps1
    ├── src/                      # api / components / lib / router / stores / styles / views（八个业务页面 + 登录）
    └── scripts/                  # 视图冒烟与验收探针
```

## 快速开始

前置：Python 3.11+、Node.js 18+。

```powershell
# 0) 工作目录
cd community/finance/scenario/privatebank-ai-advisor/agent

# 1) 环境变量（首次）：复制模板，按需填写；不填则使用 mock 模式与自动生成的演示密码
Copy-Item .env.example .env

# 2) 后端依赖（建议虚拟环境）
python -m venv .venv
.venv\Scripts\python -m pip install -r backend\requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple

# 3) 启动后端（:8010，首次启动自动建表并生成合成演示数据）
backend\start_backend_8010.ps1

# 4) 前端依赖与启动（:5180）
cd frontend
npm install --registry=https://registry.npmmirror.com
.\start_frontend_5180.ps1
```

浏览器打开 `http://localhost:5180`。健康检查 `GET http://127.0.0.1:8010/api/health`。

演示账户：`admin` / `reviewer01` / `expert01` / `publisher01`。**初始密码不写入源码**：优先取环境变量 `PBA_PWD_<用户名>`，否则首次启动随机生成并写入 `agent/.secrets/initial_passwords.json`（已 gitignore）。

## 配置

全部经环境变量注入（`pba_backend/config.py`），`.env` 由启动脚本装载。

| 变量 | 说明 | 默认值 |
|------|------|--------|
| `PBA_ENV` | 运行环境标识 | `development` |
| `PBA_PORT` | 启动脚本使用的端口（不设置则为 8010） | `8010` |
| `PBA_DATABASE_URL` | SQLAlchemy 连接串 | `sqlite:///<agent>/backend/pba.db` |
| `PBA_DATA_MODE` | 数据来源：`mock` / `reference` / `snapshot` / `real` | `mock` |
| `PBA_MODEL_MODE` | 模型模式：`mock_llm` / `real_llm` | `mock_llm` |
| `PBA_JWT_SECRET` | JWT 签名密钥；为空时本地生成并持久化到 `.secrets/` | 空 |
| `PBA_REAL_LLM_PROVIDER` | 真实模型 Provider（按部署环境显式配置，源码不写死厂商名） | `__YOUR_LLM_PROVIDER__` |
| `PBA_REAL_LLM_BASE_URL` | 真实模型网关地址 | 空 |
| `PBA_REAL_LLM_API_KEY` | 真实模型 API Key | 空 |
| `PBA_REAL_LLM_MODEL` | 真实模型名称 | 空 |
| `PBA_PWD_ADMIN` 等 | 演示账户初始密码（按用户名大写） | 首次随机生成 |

`real_llm` 模式凭据不全时**显式不可用**，不静默回落 `mock_llm`。

## 主要 API

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/health` | 健康检查（含启动状态、数据/模型模式） |
| GET | `/api/capacity` | 容量与背压状态 |
| POST | `/api/auth/login` | 登录（JWT） |
| GET | `/api/auth/me` | 当前主体与角色 |
| GET | `/api/audit/verify` | 审计哈希链校验 |
| POST/GET | `/api/tasks` | 创建任务 / 任务列表 |
| GET | `/api/tasks/{id}` | 任务详情 |
| GET | `/api/tasks/{id}/events` | SSE 事件流 |
| POST | `/api/tasks/{id}/cancel` · `/resume` | 取消 / 恢复 |
| GET/POST | `/api/tasks/{id}/interactions` | 人工交互查询 / 回答 |
| POST | `/api/agent/run` | 直接运行 Agent（流式） |
| GET | `/api/agents` · `/api/agent-cards` · `/api/skills` · `/api/skills/verify` | 主/子 Agent 与 Skill 注册表、契约校验 |
| POST | `/api/analysis/lookthrough` · `saa` · `goal-simulation` · `valuation` · `liquidity` | 引擎计算 |
| POST | `/api/analysis/product-eligibility` · `evidence-pack` · `alert-transition` | 资格映射 / 证据包 / 预警流转 |
| POST | `/api/evaluation/cases` · `runs` · `expert-reviews` · `protocols` | 评测治理 |
| POST/GET | `/api/business-reviews` | 业务复核与决策 |
| POST/GET | `/api/reports` | 报告生成与发布（formal 报告受发布阻断约束） |

除 `/api/health` 与 `/api/auth/login` 外，其余 `**/api/**` 需携带 `Authorization: Bearer {token}`；权限以后端 RBAC 判定，前端路由守卫只做 UX。

## 测试

```powershell
# 后端（在 agent/backend 下）
python -m pytest -q

# 前端视图冒烟（需后端已启动）
cd frontend
node scripts/smoke_views.mjs
```

开发自测记录：全量 `212 passed, 1 skipped`（M0 33 + M1 86 + M2 93）。该结果仅为开发自测证据，**不构成独立复评、专家确认或正式试点结论**。

## 配置与安全

- **禁止提交密钥**：API Key / Token / 密码 / 私钥一律经环境变量或 `.secrets/`（已 gitignore）注入；仓库只保留 `.env.example` 中的变量名与 **占位符**（`__YOUR_API_KEY__` 等）
- **禁止提交业务数据**：`*.db`、`*.log`、`.secrets/`、`node_modules/`、`dist/`、`.venv/` 均在 `.gitignore` 中排除
- **演示数据为合成数据**：不含真实客户 PII、真实机构名称；接口返回带 `synthetic` 标记
- **诚实边界**：合成候选、专家确认母案例、运行产物评审分开记录；formal 报告在未满足治理条件时阻断发布
