# 信贷案件智能体可运行样板

| 中文名称 | 信贷案件智能体可运行样板      |
| ---- | ------------------ |
| 英文名称 | credit-case-agent-dryrun |

本目录是信贷案件智能体场景的 **DryRun 演示环境**：FastAPI 后端承载 Agent 编排、业务状态与协议网关，Vue 3 + Vite 前端提供业务工作台，可在本地一键联调，无需接入真实银行系统。

## 基本功能

- 本地可运行的信贷案件调查工作台（11 个业务页面）
- FastAPI 后端：Agent 任务、AG-UI SSE、A2A v1、业务读写 API
- SQLite WAL 权威状态存储，启动自动建库并按种子脚本装载虚构演示案件
- 运行模式可切换：真实模型 / 替身模型 / 离线桩
- 演示场景可切换：`case-story`（干净起点）/ `standard-demo`（预载多周期状态）
- 本地单账号登录（HMAC 签名 Cookie），演示账号为 mock 值，不使用真实姓名

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 信贷案件智能体研发/测试人员、演示讲解人员 |
| 典型触发 | 本地启动前后端，选择案件发起调查对话，或直接浏览证据/风险/审批页面 |
| 金融子域 | 对公信贷（[`../`](../) `credit-case-agent`） |
| 输入 | 自然语言调查指令、业务页面操作 |
| 输出 | Agent 对话流、证据与假设、风险版本报告、审批与放款门禁结果 |

## 架构概览

```
Vue 3 工作台（5173） ──/api、/agui 代理──► FastAPI（8710）
                                   │
                                   ├─ Agent 主控 + 5 领域子代理（openJiuwen DeepAgent）
                                   ├─ 15 个 Skill（SKILL.md + 确定性实现）
                                   ├─ SQLite WAL 权威状态 + 审计哈希链
                                   └─ A2A v1 网关（AgentCard / JSON-RPC / REST）
```

## 目录说明

```
dryrun/
├── backend/                 # FastAPI 后端
│   ├── app.py               # 入口：/api 业务路由、AG-UI、场景与工作空间管理
│   ├── agent.py             # 主控 Agent、子代理定义、模型接入与 Skill 工具适配
│   ├── skills.py            # 15 个 Skill 的确定性实现
│   ├── money_facts.py       # 金额事实索引/校验（四态、factRef、确定性渲染）
│   ├── auth.py              # 本地单账号登录（HMAC 签名 Cookie）
│   ├── demo_identity.py     # 演示主体目录（代码用 ID，展示名称可替换为数据库主数据）
│   ├── skills/              # Skill 定义（Anthropic SKILL.md 规范目录）
│   ├── state_store.py       # SQLite WAL、schema 迁移、审计哈希链、秒内追加序
│   ├── domain.py            # 证据 / 假设 / 发现等业务对象写入与校验
│   ├── caseops.py           # 版本报告、历史报告投影、复查
│   ├── approval.py          # 审批条件、合同修订、政策 DSL、放款门禁
│   ├── events.py            # 外部事件、贷后处置
│   ├── dashboard.py         # 驾驶舱、关联图谱、组合风险、Playbook、评测
│   ├── workspace.py         # business / presentation 双工作空间
│   ├── worker.py            # 任务执行与事件总线
│   ├── seed.py              # 演示数据种子
│   ├── a2a_gateway.py       # A2A v1 协议网关
│   ├── .env.example         # 环境变量模板（不含任何真实凭据）
│   └── requirements.txt     # Python 依赖
├── frontend/                # Vue 3 + Vite 工作台
│   ├── src/views/           # 11 个业务页面 + 登录页
│   ├── src/api.js           # 后端 API 封装
│   ├── src/composables.js   # 状态归一化与轮询、当前登录身份
│   ├── vite.config.js       # 端口 5173，/api 与 /agui 代理到 8710
│   └── package.json
├── .gitignore
└── README.md
```

## 快速开始

### 1. 后端

```bash
cd dryrun/backend

# 建议使用 Python 3.13 虚拟环境
python -m venv .venv
# Windows
.venv\Scripts\activate
# Linux / macOS
source .venv/bin/activate

# 国内网络建议使用镜像源
pip install -r requirements.txt -i https://mirrors.aliyun.com/pypi/simple/

# 复制环境变量模板并填写模型接入信息
cp .env.example .env

# 在 backend 目录下启动（模块为平铺导入，必须在 backend 内运行）
python -m uvicorn app:app --host 127.0.0.1 --port 8710
```

启动后访问 `http://127.0.0.1:8710/api/health` 应返回 `{"ok": true, "mode": "...", "agentReady": true}`。

### 2. 前端

```bash
cd dryrun/frontend
npm install
npm run dev
```

打开 `http://localhost:5173` 即可使用。`/api` 与 `/agui` 已由 Vite 代理到 `127.0.0.1:8710`。

### 3. 离线快速体验

不配置模型时可将 `AGENT_MODE` 设为 `demo`：使用 SDK 可控替身模型，仍走与真实模型相同的 Agent/工具执行路径，可完整演示九步调查流程。

## 环境变量

变量名与说明见 [`backend/.env.example`](./backend/.env.example)：

| 变量 | 作用 | 是否必需 |
|------|------|----------|
| `AGENT_MODE` | 运行模式：`real` / `demo` / `mock` | 是 |
| `AGENT_MODEL_CONF` | `base\|key\|model` 三段式模型端点配置 | `real` 时必需 |
| `LLM_API_BASE` / `LLM_API_KEY` / `LLM_MODEL` | 分项模型配置（`AGENT_MODEL_CONF` 未设置时生效） | `real` 时分项必需 |
| `LLM_PROVIDER` | 模型提供方类型（如 `OpenAI` 兼容） | 否 |
| `STATE_DB` | 业务空间 SQLite 路径，默认 `data/state.db` | 否 |
| `DEMO_STATE_DB` | 演示空间 SQLite 路径 | 否 |
| `MEMORY_BACKEND` | 记忆后端（默认 `in_memory`） | 否 |
| `AUTH_USERNAME` / `AUTH_PASSWORD` | 演示登录账号/口令（mock 值；未配置时拒绝登录） | 是 |
| `AUTH_SECRET` | 会话签名密钥（未配置时进程内随机） | 建议 |
| `AUTH_SESSION_HOURS` | 会话有效期（小时，默认 12） | 否 |
| `AUTH_REQUIRED` | `auto`（默认，仅默认生产库启用）/ `1` / `0` | 否 |

> **密钥只放 `.env`**：仓库提交的只有 `.env.example` 占位符；`.env` 已被 `.gitignore` 排除，请勿提交任何真实 Key、令牌或内网地址。

## 演示登录账号（Mock）

演示环境使用 mock 账号，不使用真实姓名或“甲乙丙丁”式占位：

| 项 | 值 |
|---|---|
| 用户名 | `demo_analyst`（可在 `.env` 的 `AUTH_USERNAME` 覆盖为其他 mock 账号） |
| 密码 | `.env` 的 `AUTH_PASSWORD`（仓库仅提供 `__YOUR_DEMO_PASSWORD__` 占位符） |

- 演示数据中的人员统一使用角色 ID（如 `RM-001` 客户经理、`APR-001` 审批人、`PL-001` 贷后岗），企业主体以 `caseId` / `entityId` 引用；展示名称来自数据库种子与演示主数据目录，可替换为部署方主数据。
- 前端操作人/审批人取自当前登录账号，不在代码内硬编码人名。

## 运行模式与演示场景

- **运行模式**（`AGENT_MODE`，重启后端生效）：
  - `real`：真实大模型，经自建网关调用；
  - `demo`：SDK 可控替身模型，与 real 共用同一条 Agent/工具执行路径；
  - `mock`：离线桩，仅供冒烟。
- **演示场景**（页面左栏「运行环境」卡片切换，等价全量重置）：
  - `case-story`：九步黄金故事起点，主案从 V0 干净状态开始；
  - `standard-demo`：预载多周期状态（首查 / 定向核实 / 流水异常）。
- **双工作空间**：`business`（业务空间，`STATE_DB`）与 `presentation`（演示空间，`DEMO_STATE_DB`），业务路由经 `X-Workspace` 头路由，缺省 `business`。
- **单案重置**：重置接口带 `caseId` 时只重置该案；运行中任务返回 409。

## 协议端点

| 协议 | 端点 | 说明 |
|------|------|------|
| AG-UI | `POST /agui/run` | RunAgentInput → SSE 事件流，前端 `@agui/client` 官方客户端调用 |
| A2A v1 | `GET /.well-known/agent-card.json` | AgentCard |
| A2A v1 | `POST /a2a` | JSON-RPC 风格方法名，需 `A2A-Version: 1.0` |
| A2A v1 | `POST /a2a/rest/message:send` | REST 通道 |
| 业务 | `GET /api/health`、`GET /api/cases`、`GET /api/cases/{id}/state` 等 | 只读面与业务写入面 |

## 前端页面

案件总览、调查工作台、证据与假设、风险状态、政策检查、审批与合同、贷后监测、审计记录、驾驶舱、关联图谱、组合风险（共 11 个业务页面）。

## 配置与安全

- 仓库内**不含**任何模型 API Key、令牌、密码或数据库凭据；`.env` 由 `.env.example` 复制后本地填写。
- 演示数据全部为虚构内容（企业、金额、流水、司法与政策事件），不指向真实机构或个人。
- 真实接入请在企业内网环境替换数据源，禁止把真实客户资料、生产地址或凭据提交回仓库。

## 已知边界

- 认证与权限、高可用部署、真实银行接口对接不在本样板范围。
- 政策引擎为确定性 DSL 重放，未知运算符或缺失事实一律转人工，不默认放行。
- 单进程 SQLite 存储，适合同机演示与联调，不作为生产部署方案。

## 测试

DryRun 冒烟验证入口见 [`../testcase/README.md`](../testcase/README.md)。

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/`](../agent/) |
| 技能索引 | [`../skills/README.md`](../skills/README.md) |
