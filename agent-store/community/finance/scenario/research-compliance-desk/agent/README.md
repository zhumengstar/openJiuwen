# research-compliance-desk-agent — 研报合规审阅台 Agent

| 中文名称 | 研报合规审阅台 Agent                  |
| ---- | ------------------------------ |
| 英文名称 | research-compliance-desk-agent |

openJiuwen ReActAgent + FastAPI；包名 `research_compliance_desk`，前缀 `RCD_*`。加载研报合规 workshop Skill，提供 SSE 流式审阅与附件抽取。

## 基本功能

- ReAct 编排 + 3 个合规 Skill
- `/health`、`/api/v1/skills`、`/api/v1/upload`、`/api/v1/chat/stream`
- Demo 模式（`RCD_DEMO_MODE`）与前端挂载（`RCD_SERVE_FRONTEND`）
- `testcase/ut/` 与 `testcase/e2e/`

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 研报合规审阅对话后端 |
| 触发方式 | HTTP SSE / dryrun UI |
| 输入 | 研报段落、公告、监管文本、附件 |
| 输出 | 禁语命中、要素检查、规则解读 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `research_compliance_desk/` | Agent 编排、FastAPI、Skill 运行时 |
| workshop 精品真源 | `community/finance/workshop/skills/research-compliance-desk/` | Skill 唯一源，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 指向 workshop 资产 |
| 验收 | `testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── research_compliance_desk/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py / skill_runtime.py
│   └── AgentRule.md
└── testcase/
    ├── ut/
    └── e2e/
```

## 快速开始

```bash
cd community/finance/scenario/research-compliance-desk/agent
cp .env.example .env
pip install -e ".[runtime]"
python -m research_compliance_desk.service_cli --port 8160
curl http://localhost:8160/health
```

## Workshop 引用

| Skill | 说明 |
|------|------|
| `research-compliance-scan` | 研报禁语扫描 |
| `announcement-element-check` | 公告要素检查 |
| `reg-rule-brief` | 监管新规一页解读 |

## 配置与安全

- 变量见 `.env.example`；禁止提交密钥
- 不构成最终合规认定
