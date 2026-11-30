# trade-finance-doc-check — 贸易融资单据审单助手 DryRun

| 中文名称 | 贸易融资单据审单助手 DryRun       |
| ---- | ----------------------- |
| 英文名称 | trade-finance-doc-check |

Web 对话演示：信用证审单 Skill 快捷卡片 + 流式对话，支持批量附件；后台 `../agent/` FastAPI（`TFD_*`）。

## 基本功能

- 启停脚本安装 Agent 依赖并挂载 UI
- SSE 审单对话、附件文本抽取
- 快捷示例：单据清单核对、不符点提示
- `/health` 返回 Skill 与端口

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 贸易融资审单 Demo、单证联调 |
| 对应场景 | [`../`](../) trade-finance-doc-check |
| 依赖 Agent | [`../agent/`](../agent/) |

## 架构概览

```
frontend  →  trade_finance_doc_check FastAPI  →  workshop skills  →  LLM
```

## 快速开始

```bash
cd community/finance/scenario/trade-finance-doc-check/dryrun
cp .env.example .env
bash scripts/start_linux.sh
```

验收：`http://localhost:8150/`（`TFD_AGENT_PORT`），`curl http://localhost:8150/health`。

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 审单对话 UI |
| `backend/` | 占位（见 `backend/README.md`） |
| `scripts/` | 启停脚本 |

## 配置与安全

- `TFD_*` 见 `.env.example`
- 审单结论须单证人员确认；演示 L/C 须脱敏

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop | [`../../../workshop/skills/trade-finance-doc-check/`](../../../workshop/skills/trade-finance-doc-check/) |
