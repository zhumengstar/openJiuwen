# bond-assistant — 债券报价助手 Agent

| 中文名称 | 债券报价助手 Agent                          |
| ---- | ------------------------------------- |
| 英文名称 | bond-assistant / bond-assistant-agent |

OpenJiuwen Agent 对话入口：基于 `openjiuwen` 的 ReActAgent，加载 workshop Skill `bond-quote-parse`，通过 `bond_parse_*` 工具完成语料模板、校验与报价解析。解析编排在本目录 `bond_quote/`，提示词文本读自 Skill `references/`。

**本仓路径**：`community/finance/scenario/bond-assistant/agent/`

## 基本功能

- ReActAgent 对话：基于 openJiuwen，HTTP 流式接口（`/api/v1/chat/stream`）
- Workshop 加载：运行时直接 register `bond-quote-parse` Skill（见 `workshop_loader`）
- 解析工具：`bond_parse_get_input_template`、`bond_parse_validate`、`bond_parse_batch` 等
- 不编造报价字段；解析结果须来自工具返回
- 部署验收：Linux/Windows 部署、停止与 verify 脚本

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 债券报价助手对话入口 |
| 触发方式 | HTTP API；可由 DryRun 前端或 curl 调用 |
| 输入 | 用户对话、群聊语料或模板 |
| 输出 | 工具返回的结构化 BCCP / 报价表 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `bond_assistant/` | Agent 对话、`AgentRule`、HTTP（`/api/v1/chat/stream`） |
| workshop 精品真源 | [`../../../workshop/skills/bond-quote-parse`](../../../workshop/skills/bond-quote-parse/) | Skill 流程、模板与提示词文本，本目录不维护副本 |
| 解析编排 | `bond_quote/` | BCCP、LLM 调用、`parse_api`、`bond_parse_*` |
| 本目录引用声明 | `../skills/bond-quote-parse.ref.yaml` | 指向 workshop 资产 |
| 验收 | `../testcase/` | UT（BCCP）+ E2E（解析工具链） |

Agent **运行时直接引用** `community/finance/workshop` 下的 `bond-quote-parse`（见 `workshop_loader`）。LLM 由 `.env` 中 `BOND_QUOTE_API_*` 配置。

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── bond_assistant/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py
│   ├── tool/local_parse_tools.py
│   └── AgentRule.md
├── scripts/               # deploy / stop / verify
└── templates/             # 部署指南
```

## 快速开始

```bash
cd community/finance/scenario/bond-assistant/agent
cp .env.example .env
# 必填：BOND_QUOTE_API_URL / BOND_QUOTE_API_KEY / BOND_QUOTE_MODEL_ID

# Windows:
./scripts/deploy_agent_windows.ps1
# Linux:
./scripts/deploy_agent_linux.sh
```

`deploy` 要求本地已有 `community/finance/workshop`（与本 Agent 同 monorepo）。

## Workshop 引用

| 角色 | 位置 |
|------|------|
| 唯一精品源 | `community/finance/workshop/skills/bond-quote-parse` |
| Agent 依赖声明 | `../skills/bond-quote-parse.ref.yaml` |
| 加载 | 直接 register workshop 目录 + 注册 `bond_parse_*` 工具 |

改 Skill 请只改 `workshop/`。

## 部署与验收

| 平台 | 部署 | 停止 | 验收 |
|------|------|------|------|
| Linux | `scripts/deploy_agent_linux.sh` | `scripts/stop_agent_linux.sh` | `scripts/verify_agent_linux.sh` |
| Windows | `scripts/deploy_agent_windows.ps1` | `scripts/stop_agent_windows.ps1` | `scripts/verify_agent_windows.ps1` |

详见 [templates/部署指南_Linux.md](templates/部署指南_Linux.md)、[templates/部署指南_Windows.md](templates/部署指南_Windows.md)。

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 密钥与模型地址只放 `.env`
