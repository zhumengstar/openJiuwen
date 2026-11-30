# research-compliance-desk — 研报合规审阅台 DryRun

| 中文名称 | 研报合规审阅台 DryRun           |
| ---- | ------------------------ |
| 英文名称 | research-compliance-desk |

Web 对话演示：研报合规 Skill 快捷入口 + 流式对话区，支持附件与 Skill 标签；后台 `../agent/` FastAPI（`RCD_*`）。

## 基本功能

- 脚本启动 Agent 并挂载 `frontend/`
- SSE 流式审阅对话、附件上传抽取
- 快捷示例：禁语扫描、公告要素、监管新规解读
- `/health` 展示 Skill 加载与 Demo 模式

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 研究所合规 Demo、质控验收 |
| 对应场景 | [`../`](../) research-compliance-desk |
| 依赖 Agent | [`../agent/`](../agent/) |

## 架构概览

```
frontend  →  research_compliance_desk FastAPI  →  workshop skills  →  LLM
```

## 快速开始

```bash
cd community/finance/scenario/research-compliance-desk/dryrun
cp .env.example .env
bash scripts/start_linux.sh
```

验收：`http://localhost:8160/`（`RCD_AGENT_PORT`），`curl http://localhost:8160/health`。

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 审阅台 UI |
| `backend/` | 占位（见 `backend/README.md`） |
| `scripts/` | 启停脚本 |

## 配置与安全

- `RCD_*` 见 `.env.example`；禁止提交 API Key
- 合规扫描结果须人工确认后作为外发依据

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop | [`../../../workshop/skills/research-compliance-desk/`](../../../workshop/skills/research-compliance-desk/) |
