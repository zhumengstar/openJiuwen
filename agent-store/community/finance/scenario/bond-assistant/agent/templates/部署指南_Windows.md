# bond-assistant Agent 部署指南（Windows）

**agent-store** — 路径 `community/finance/scenario/bond-assistant/agent/`。

本文档描述本工程 **OpenJiuwen Agent** 服务的部署与验收。加载 workshop Skill `bond-quote-parse`，通过 `bond_parse_*` 工具完成语料模板、校验与解析；Skill **精品源**在 `community/finance/workshop/skills/bond-quote-parse`，场景内以 `skills/*.ref.yaml` 声明引用。

## 前置

- Python **3.11+**（已加入 PATH）
- 同 monorepo 已存在 `community\finance\workshop\skills\bond-quote-parse`
- 已填写 `bond-assistant\agent\.env`：
  - **LLM**：`BOND_QUOTE_API_URL`、`BOND_QUOTE_API_KEY`、`BOND_QUOTE_MODEL_ID`（对话与解析共用）

## 1. 配置环境

```powershell
cd community\finance\scenario\bond-assistant\agent
Copy-Item .env.example .env
# 编辑 .env
```

## 2. 一键部署 Agent HTTP 服务

```powershell
.\scripts\deploy_agent_windows.ps1
```

部署脚本会：

1. 检查本地 workshop 下 `bond-quote-parse` Skill 是否存在
2. 安装 agent 包与依赖
3. 启动服务；`workshop_loader` **直接 register** workshop 下的 Skill，并注册 `bond_parse_*` 工具

默认监听 `0.0.0.0:8090`（端口以 `.env` 中 `BOND_AGENT_PORT` 为准）。

验证：

```powershell
Invoke-WebRequest -Uri http://127.0.0.1:8090/health -UseBasicParsing
```

`health` 应包含 `workshop_loaded: true`，以及已注册的 skill / 工具相关字段。

## 3. 停止服务

```powershell
.\scripts\stop_agent_windows.ps1
```

## 4. 运行验收测试

**前置：** Agent 已启动；已配置 `BOND_QUOTE_API_*`。E2E 经工具 `bond_parse_validate` → `bond_parse_batch`。

```powershell
$env:BOND_AGENT_URL = "http://127.0.0.1:8090"
.\scripts\verify_agent_windows.ps1
```

## 5. API 端点

| 路径 | 说明 |
|------|------|
| `GET /health` | 健康检查（含 skill / 工具加载信息） |
| `POST /api/v1/chat/stream` | Agent 对话 SSE |
| `POST /api/v1/parse/batch` | 联调解析接口（如已启用） |
