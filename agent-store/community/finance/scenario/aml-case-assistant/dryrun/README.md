# aml-case-assistant — 反洗钱案例研判助手 DryRun

| 中文名称 | 反洗钱案例研判助手 DryRun   |
| ---- | ------------------ |
| 英文名称 | aml-case-assistant |

Web 对话演示环境：案情板快捷卡片 + 终端式对话区，支持左右气泡、时间戳与批量附件；后台由同场景 `agent/` FastAPI 提供 SSE 与静态前端挂载。

## 基本功能

- 一键启动脚本安装 Agent 依赖并挂载 `frontend/`
- 健康检查 `/health` 展示 Skill 目录与 Demo 模式状态
- 流式对话 `/api/v1/chat/stream`、附件 `/api/v1/upload`
- 快捷示例：案例结构化、调查提纲
- Windows / Linux 启停脚本（`scripts/`）

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 反洗钱合规 Demo、内部联调、E2E 验收 |
| 对应场景 | [`../`](../) aml-case-assistant |
| 依赖 Agent | [`../agent/`](../agent/)（`AML_ROOT` 指向本 dryrun 目录） |

## 架构概览

```
frontend (静态 HTML/JS/CSS)
  →  agent FastAPI (aml_case_assistant)
  →  workshop skills (aml-case-structurer 等)
  →  LLM API（可选，Demo 模式可降级）
```

## 快速开始

```bash
cd community/finance/scenario/aml-case-assistant/dryrun
cp .env.example .env
# 可选：填写 AML_AGENT_API_URL / AML_AGENT_API_KEY / AML_AGENT_MODEL_ID

# Linux
bash scripts/start_linux.sh

# Windows
powershell -ExecutionPolicy Bypass -File scripts/start_windows.ps1
```

验收：浏览器打开 `http://localhost:8140/`（端口以 `.env` 中 `AML_AGENT_PORT` 为准），`curl http://localhost:8140/health` 返回 `status: ok`。

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 对话 UI（index.html、styles.css、app.js） |
| `backend/` | 结构占位；实际 API 在 `../agent/` |
| `scripts/` | start/stop（Linux shell + Windows ps1） |
| `testcase/` | DryRun 级测试（如有） |

## 配置与安全

- 敏感配置仅放 `.env`（参考 `.env.example`），禁止提交 API Key
- `AML_DEMO_MODE=1` 可在无 LLM 时演示 Skill 编排；生产须关闭并配置真实模型
- 演示语料须脱敏

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop Skill | [`../../../workshop/skills/aml-case-assistant/`](../../../workshop/skills/aml-case-assistant/) |
