# ib-disclosure-assistant — 投行信息披露助手 DryRun

| 中文名称 | 投行信息披露助手 DryRun         |
| ---- | ----------------------- |
| 英文名称 | ib-disclosure-assistant |

Web 对话演示环境，展示信息披露 Skill 能力：流式对话、批量附件、快捷业务卡片；后台为 `../agent/` FastAPI（`IBD_*`）。

## 基本功能

- 启停脚本一键安装 Agent 并挂载 `frontend/`
- SSE 对话与附件抽取
- 快捷示例：披露交叉核验、招股书缺漏、尽调清单、路演 Q&A
- `/health` 返回 Skill 目录与端口信息

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 投行信息披露 Demo、质控联调 |
| 对应场景 | [`../`](../) ib-disclosure-assistant |
| 依赖 Agent | [`../agent/`](../agent/) |

## 架构概览

```
frontend  →  ib_disclosure_assistant FastAPI  →  workshop skills  →  LLM
```

## 快速开始

```bash
cd community/finance/scenario/ib-disclosure-assistant/dryrun
cp .env.example .env
bash scripts/start_linux.sh
# Windows: powershell -File scripts/start_windows.ps1
```

验收：`http://localhost:8120/`（`IBD_AGENT_PORT`），`curl http://localhost:8120/health`。

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 对话 UI |
| `backend/` | 占位 |
| `scripts/` | 启停脚本 |

## 配置与安全

- `.env` 管理 `IBD_*`；`IBD_DEMO_MODE=1` 可无 LLM 演示
- 披露结论须人工复核；禁止提交真实未公开信息

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop | [`../../../workshop/skills/ib-disclosure-assistant/`](../../../workshop/skills/ib-disclosure-assistant/) |
