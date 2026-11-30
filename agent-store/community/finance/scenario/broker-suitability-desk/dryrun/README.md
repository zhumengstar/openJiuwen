# broker-suitability-desk — 证券经纪适当性工作台 DryRun

| 中文名称 | 证券经纪适当性工作台 DryRun       |
| ---- | ----------------------- |
| 英文名称 | broker-suitability-desk |

Web 对话演示：适当性业务快捷卡片 + 流式对话终端，支持左右气泡、时间戳与批量附件；后台为同场景 `agent/` FastAPI（`BSD_*` 环境变量）。

## 基本功能

- 启动脚本自动 `pip install -e ../agent[runtime]` 并设置 `BSD_ROOT`
- `/health` 展示已加载 Skill 与 Demo 状态
- SSE 对话、附件上传、Skill 标签展示
- 快捷入口：适当性匹配、双录要点、两融风险、开户引导
- Linux / Windows 启停脚本

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 经纪适当性销售 Demo、联调验收 |
| 对应场景 | [`../`](../) broker-suitability-desk |
| 依赖 Agent | [`../agent/`](../agent/) |

## 架构概览

```
frontend (静态 UI)
  →  broker_suitability_desk FastAPI
  →  workshop skills (suitability-match-gate 等)
  →  LLM API（可选）
```

## 快速开始

```bash
cd community/finance/scenario/broker-suitability-desk/dryrun
cp .env.example .env

bash scripts/start_linux.sh
# 或 powershell -File scripts/start_windows.ps1
```

验收：`http://localhost:8130/`（`BSD_AGENT_PORT`），`curl http://localhost:8130/health`。

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 对话与业务卡片 UI |
| `backend/` | 占位；API 在 `../agent/` |
| `scripts/` | 启停脚本 |

## 配置与安全

- 密钥仅放 `.env`；`BSD_DEMO_MODE=1` 支持无 LLM 演示
- 输出不构成投资建议；须人工复核后用于客户沟通

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop | [`../../../workshop/skills/broker-suitability-desk/`](../../../workshop/skills/broker-suitability-desk/) |
