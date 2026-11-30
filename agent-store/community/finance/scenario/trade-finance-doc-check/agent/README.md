# trade-finance-doc-check-agent — 贸易融资单据审单助手 Agent

| 中文名称 | 贸易融资单据审单助手 Agent              |
| ---- | ----------------------------- |
| 英文名称 | trade-finance-doc-check-agent |

openJiuwen ReActAgent + FastAPI；包名 `trade_finance_doc_check`，前缀 `TFD_*`。加载 2 个贸易融资 workshop Skill，提供 SSE 审单对话与附件处理。

## 基本功能

- ReAct + Skill 运行时（清单核对、不符点提示）
- `/health`、`/api/v1/skills`、`/api/v1/upload`、`/api/v1/chat/stream`
- Demo 模式与 dryrun 前端挂载
- `testcase/` UT/E2E

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 贸易融资审单对话后端 |
| 触发方式 | HTTP SSE |
| 输入 | L/C 条款、单据描述、附件 |
| 输出 | 清单核对结果、不符点列表 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `trade_finance_doc_check/` | Agent + FastAPI |
| workshop 精品真源 | `community/finance/workshop/skills/trade-finance-doc-check/` | Skill 唯一源，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 指向 workshop 资产 |
| 验收 | `testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── trade_finance_doc_check/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py / skill_runtime.py
│   └── AgentRule.md
└── testcase/
    ├── ut/
    └── e2e/
```

## 快速开始

```bash
cd community/finance/scenario/trade-finance-doc-check/agent
cp .env.example .env
pip install -e ".[runtime]"
python -m trade_finance_doc_check.service_cli --port 8150
curl http://localhost:8150/health
```

## Workshop 引用

| Skill | 说明 |
|------|------|
| `lc-document-checklist` | 信用证单据清单核对 |
| `trade-doc-discrepancy` | 贸易单据不符点提示 |

## 配置与安全

- 见 `.env.example`；禁止提交密钥
- 审单输出须人工复核
