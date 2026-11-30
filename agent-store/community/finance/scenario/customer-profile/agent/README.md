# agent - 客户画像智能体

| 中文名称 | 客户画像智能体            |
| ---- | ------------------ |
| 英文名称 | customer-profile-agent |

本目录声明客户画像场景的 Agent 资产与元数据。Agent 的可运行实现（后端服务、Agent 运行时、业务技能）位于 [`../dryrun/backend/`](../dryrun/backend/)，本目录不维护代码副本。

## 基本功能

- **三层信息模型**：Evidence / Claim / State 分层，客户陈述与推断、争议、未知分开陈述
- **双时态语义**：业务发生时间、系统接收时间、状态生效时间分离，避免「什么时候说的」与「什么时候生效」混淆
- **受控可见性**：Principal 缺失默认拒绝；图谱私有边裁剪后仅计数；名单统计只覆盖授权范围
- **规则化 NBA**：给出命中依据与被排除原因，不把建议写成客户 State
- **行动闭环**：行动草稿生成不等于发送，结果记录不等于成交结论
- **技能渐进加载**：基于 OpenJiuwen `SkillUseRail`，系统提示只放技能目录，正文按需读取
- **双出口**：AG-UI 流式对话与 A2A 1.0 协议出口

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行客户经理的客户画像与经营助手对话入口 |
| 触发方式 | DryRun 前端 AG-UI 流式对话；A2A 1.0 协议编程调用 |
| 输入 | 客户 ID、自然语言问询、名单筛选条件、会话 ID |
| 输出 | 客户画像解读、时间线、关系网络、NBA 候选与依据、行动草稿、漏斗统计 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 元数据与说明 | `agent/metadata.json`、本 README | Agent id / version / licence / tags 与能力说明 |
| 智能体实现 | [`../dryrun/backend/`](../dryrun/backend/) | FastAPI 后端、Agent 运行时、业务技能；本目录不维护代码副本 |
| 技能真源 | `../dryrun/backend/.agents/skills/` | 9 个 Agent Skills；[`../skills/customer-profile-skills.ref.yaml`](../skills/customer-profile-skills.ref.yaml) 为索引声明 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 当前未引用 |
| 验收 | `../testcase/` | 暂空，本次提交不含测试代码 |

## 目录结构

```
agent/
├── metadata.json   # Agent 元数据（id/version/licence/tags 等）
└── README.md
```

## 快速开始

Agent 随 DryRun 后端一同部署，安装步骤见 [`../dryrun/README.md`](../dryrun/README.md)：

```bash
cd ../dryrun/backend
python3.11 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -m alembic upgrade head
.venv/bin/python -m app.cli seed
.venv/bin/python -m uvicorn app.main:app --host 0.0.0.0 --port 28030
```

1. 启动后端（28030）与前端（25173），访问 `http://127.0.0.1:25173/cp/`
2. 使用演示账号登录后进入「Agent」页发起自然语言问询
3. 也可通过 A2A 1.0 出口以编程方式调用

常用问法示例：

- 「这个客户现在怎么样」
- 「这个客户最近发生了什么」
- 「这个客户和谁有关系」
- 「这个客户下一步做什么，为什么没推荐其他产品」
- 「找一批 AUM 100 万以上的客户」
- 「这类行动的转化率怎么样」

依赖：Python ≥ 3.11；FastAPI / SQLAlchemy / Alembic / Pydantic v2；OpenJiuwen Agent Core（`openjiuwen==0.1.19.post2`）、`JiuwenMemory==0.2.0`、`filelock==3.32.7`；前端 Vue 3 + TypeScript + Vite + Element Plus。

## 配置与安全

通过环境变量配置（`CDP_` 前缀），示例见 [`../dryrun/backend/.env.example`](../dryrun/backend/.env.example)：

| 变量 | 说明 |
| --- | --- |
| `CDP_DB_URL` | 数据库连接（默认本地 SQLite） |
| `CDP_DEMO_PASSWORD` | 本地演示登录口令，必须由环境注入 |
| `CDP_JWT_SECRET` | 会话签名密钥，必须由环境注入 |
| `CDP_LLM_BASE_URL` / `CDP_LLM_MODEL` | 外部模型服务地址与模型名 |
| `CDP_MEMORY_MODE` | 记忆模式 `disabled` / `shadow` / `main_read`，默认 `shadow` |

- 仓库内不包含任何大模型 API Key、Token 或口令；`config.py` 中的口令/密钥仅为占位符，必须由 `CDP_DEMO_PASSWORD`、`CDP_JWT_SECRET` 注入
- 外部模型 Key 通过 `CDP_LLM_API_KEY` 注入，未配置时主链降级为规则路径
- 请勿在任何文档、日志或提交中回显真实密钥
- 缺 Principal 默认拒绝，不因来源不同而扩权
- 客户 PII 与真实数据不得入库；演示数据由 `app.cli seed` 生成显式合成数据
- 记忆默认 `shadow` 模式，可审计、可回退，不作为业务真源
