# ib-disclosure-assistant-agent — 投行信息披露助手 Agent

| 中文名称 | 投行信息披露助手 Agent                |
| ---- | ----------------------------- |
| 英文名称 | ib-disclosure-assistant-agent |

openJiuwen ReActAgent 服务，包名 `ib_disclosure_assistant`，前缀 `IBD_*`。加载 4 个信息披露 workshop Skill，提供 FastAPI SSE 对话与附件处理；流式解析模块本场景独立实现。

## 基本功能

- ReAct + workshop Skill 运行时
- `/health`、`/api/v1/skills`、`/api/v1/upload`、`/api/v1/chat/stream`
- 可选静态前端挂载（`IBD_SERVE_FRONTEND`）
- Demo 模式与真实 LLM 可切换
- UT/E2E 在 `testcase/`

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 投行信息披露对话后端 |
| 触发方式 | HTTP SSE |
| 输入 | 披露文本、附件、会话 ID |
| 输出 | 交叉核验、缺漏、清单、Q&A 草稿 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `ib_disclosure_assistant/` | Agent + FastAPI |
| workshop 精品真源 | `community/finance/workshop/skills/ib-disclosure-assistant/` | Skill 唯一源，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 指向 workshop 资产 |
| 验收 | `testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── ib_disclosure_assistant/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py / skill_runtime.py
│   └── AgentRule.md
└── testcase/
    ├── ut/
    └── e2e/
```

## 快速开始

```bash
cd community/finance/scenario/ib-disclosure-assistant/agent
cp .env.example .env
pip install -e ".[runtime]"
python -m ib_disclosure_assistant.service_cli --port 8120
curl http://localhost:8120/health
```

## Workshop 引用

| Skill | 说明 |
|------|------|
| `disclosure-cross-check` | 披露口径交叉核验 |
| `prospectus-gap-review` | 招股书缺漏审阅 |
| `dd-checklist-industry` | 分行业尽调清单 |
| `roadshow-qa-draft` | 路演问答备答 |

## 配置与安全

- 见 `.env.example`；禁止提交密钥
- 输出仅供辅助，不构成法律或监管意见
