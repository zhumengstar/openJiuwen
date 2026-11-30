# aml-case-assistant-agent — 反洗钱案例研判助手 Agent

| 中文名称 | 反洗钱案例研判助手 Agent          |
| ---- | ------------------------ |
| 英文名称 | aml-case-assistant-agent |

openJiuwen ReActAgent 服务：加载 workshop 反洗钱 Skill 包，提供 FastAPI 健康检查、Skill 目录、附件抽取与 SSE 流式对话；英文包名 `aml_case_assistant`，环境变量前缀 `AML_*`。

## 基本功能

- ReAct 对话编排 + workshop Skill 运行时（`workshop_loader`）
- 流式 SSE（`react_sse`）与附件文本抽取（`evidence_files`）
- REST：`/health`、`/api/v1/skills`、`/api/v1/upload`、`/api/v1/chat/stream`
- 可选挂载 dryrun 前端（`AML_SERVE_FRONTEND=1`）
- UT（`testcase/ut/`）与 E2E（`testcase/e2e/`）

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 反洗钱案例研判对话入口 |
| 触发方式 | HTTP SSE；由 dryrun 前端或 curl 调用 |
| 输入 | 用户消息、会话 ID、附件列表 |
| 输出 | 流式事件、结构化 Skill 结果 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `aml_case_assistant/` | Agent 编排、FastAPI、Skill 运行时 |
| workshop 精品真源 | `community/finance/workshop/skills/aml-case-assistant/` | Skill 定义与脚本，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 指向 workshop 资产 |
| 验收 | `testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── aml_case_assistant/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py
│   └── AgentRule.md
└── testcase/
    ├── ut/
    └── e2e/
```

## 快速开始

```bash
cd community/finance/scenario/aml-case-assistant/agent
cp .env.example .env
# 填写 AML_AGENT_API_URL、AML_AGENT_API_KEY、AML_AGENT_MODEL_ID（Demo 可留空并设 AML_DEMO_MODE=1）

pip install -e ".[runtime]"
python -m aml_case_assistant.service_cli --port 8140

# 探活
curl http://localhost:8140/health
```

挂载 dryrun UI 时设 `AML_ROOT=../dryrun` 且 `AML_SERVE_FRONTEND=1`，或直接使用 dryrun 启动脚本。

## Workshop 引用

| 角色 | 位置 |
|------|------|
| 唯一精品源 | `community/finance/workshop/skills/aml-case-assistant/` |
| 本 Agent 声明 | `../skills/aml-case-structurer.ref.yaml` 等 |

## 配置与安全

- 禁止提交 API Key；变量名见 `.env.example`
- 输出不构成监管结论；关键决策须人工复核
- Skill 仅基于用户提供材料，不强制外部 MCP
