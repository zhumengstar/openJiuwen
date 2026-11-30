# dryrun - DryRun 演示环境

| 中文名称 | 客户画像可运行样板      |
| ---- | ---------------- |
| 英文名称 | customer-profile-dryrun |

本目录是客户画像场景的 **DryRun 演示环境**，包含 FastAPI 后端（Agent 运行时 + Agent Skills + Alembic 迁移）与 Vue 3 前端，用于本地端到端联调与功能验证。

## 基本功能

- FastAPI 后端：认证、客户画像、事件、关系图谱、行动、Agent、A2A、治理、名单、渠道、专业人员共 11 组路由
- OpenJiuwen Agent Core 驱动的 ReAct/DeepAgent 主链，AG-UI 流式对话与 A2A 1.0 出口
- 9 个符合 Agent Skills 开放规范的技能（`backend/.agents/skills/`）
- Alembic 迁移与启动 schema 校验（空库建基线并打 head 戳，既有库核对版本）
- 合成演示数据：`app.cli seed` 显式生成，不入库；客户手机号在仓库内均为脱敏占位（`138****0001`）
- Vue 3 + TypeScript + Vite 前端，`base: '/cp/'`，开发代理 `/api`、`/auth` 至后端

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 客户画像 Agent 研发/测试人员、客户经理演示 |
| 典型触发 | 本地启动 DryRun 后登录前端，进行客户查询、名单圈选、行动跟进与 Agent 问询 |
| 金融子域 | 客户画像（[`../`](../) `customer-profile`） |
| 输入 | 合成客户事件与画像、自然语言问询、行动记录 |
| 输出 | 画像解读、时间线、关系网络、NBA 依据、行动草稿、漏斗统计 |

## 架构概览

```
Vue3 前端 (/cp/, :25173)
        │  /api  /auth   (vite proxy)
        ▼
FastAPI 后端 (:28030)
        ├── app/api/*           11 组路由
        ├── app/services/*      Agent 运行时、AG-UI、A2A、技能、记忆适配
        ├── app/domain/*        契约、策略、资格、reducer、评分、校验
        ├── app/security/*      授权、同意、Principal
        ├── .agents/skills/*    9 个业务 Skill（SKILL.md + scripts/ + references/）
        └── alembic/*           schema 迁移
```

## 快速开始

前置条件：Python 3.11、Node.js ≥ 18、npm。

```bash
# 一键启动（Windows）
start.bat

# 一键启动（macOS / Linux）
chmod +x start.sh && ./start.sh
```

等价的手动步骤：

```bash
# 后端
cd backend
python3.11 -m venv .venv
# Windows: .venv\Scripts\python.exe -m pip install -r requirements.txt
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -m alembic upgrade head
.venv/bin/python -m app.cli seed
.venv/bin/python -m uvicorn app.main:app --host 0.0.0.0 --port 28030

# 前端（另开终端）
cd frontend
npm install
npm run dev
```

访问：

| 服务 | 地址 |
| --- | --- |
| 前端 | http://127.0.0.1:25173/cp/ |
| 后端 | http://127.0.0.1:28030 |
| API 文档 | http://127.0.0.1:28030/docs |

> 端口按项目约定：后端 28030（避开 Windows 动态排除段 27927–28026），前端 25173。

## 目录说明

```
dryrun/
├── backend/                  # FastAPI 后端
│   ├── app/
│   │   ├── api/              # 路由：auth/customers/events/graph/actions/agent/a2a/governance/prospects/channels/professionals
│   │   ├── core/             # 时钟、错误、ID、时间窗口
│   │   ├── db/               # 会话、模型、UnitOfWork
│   │   ├── domain/           # 契约、枚举、策略、资格、reducer、评分、校验
│   │   ├── governance/       # 字典审批
│   │   ├── schemas/          # DTO
│   │   ├── security/         # 授权、同意、Principal
│   │   ├── services/         # Agent 运行时、AG-UI、A2A、技能、记忆、指标、RFM 等
│   │   ├── cli.py            # 命令行（seed 等）
│   │   ├── config.py         # 配置（CDP_ 前缀，口令/密钥仅为占位符）
│   │   └── main.py           # 应用装配与启动校验
│   ├── alembic/              # 迁移脚本（versions/ 共 10 个）
│   ├── alembic.ini
│   ├── .agents/skills/       # 9 个 Agent Skills（技能真源）
│   ├── .env.example          # 环境变量模板（不含真实凭据）
│   ├── pyproject.toml
│   └── requirements.txt
├── frontend/                 # Vue 3 + TypeScript + Vite
│   ├── src/
│   │   ├── api/              # HTTP 客户端与类型
│   │   ├── components/       # CustomerList
│   │   ├── stores/           # customer / session（Pinia）
│   │   ├── utils/            # 标签映射
│   │   ├── views/            # Home/Login/Customers/CustomerDetail/Events/Actions/Agent/Governance
│   │   ├── App.vue
│   │   ├── main.ts
│   │   ├── router.ts
│   │   └── styles.css
│   ├── eslint.config.js
│   ├── index.html
│   ├── package.json
│   ├── tsconfig.json
│   └── vite.config.ts
├── .gitignore
├── start.bat                 # Windows 一键启动
├── start.sh                  # macOS/Linux 一键启动
└── README.md
```

## 配置与安全

- **不提交任何密钥**：`config.py` 中演示口令与 JWT 密钥均为占位符（`__YOUR_PASSWORD__` / `__YOUR_JWT_SECRET__`），必须通过 `CDP_DEMO_PASSWORD`、`CDP_JWT_SECRET` 注入；服务器模式下仍会拒绝开发默认凭据启动
- **仅提供 `.env.example`**：真实 `.env` 由 `.gitignore` 排除；外部模型 Key 走 `CDP_LLM_API_KEY`，未配置时主链降级为规则路径
- **数据隔离**：默认 SQLite（`var/cp.db`）；演示数据由 `app.cli seed` 生成显式合成数据，测试库/日志/缓存均不进入仓库
- **个人数据最小化**：仓库内 `backend/app/data/demo_seed.json` 的客户手机号只保留脱敏值（`138****0001` 形式）；完整演示手机号由本机不入库的初始化脚本装载，随本场景分发的代码与数据不含完整号码
- **记忆默认 shadow**：`CDP_MEMORY_MODE=shadow`，记忆可审计、可回退，不作为业务真源

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/`](../agent/) |
| 技能索引 | [`../skills/README.md`](../skills/README.md) |
| 技能真源 | [`backend/.agents/skills/`](./backend/.agents/skills/) |
