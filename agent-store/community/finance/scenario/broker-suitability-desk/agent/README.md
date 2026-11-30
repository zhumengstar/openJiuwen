# broker-suitability-desk-agent — 证券经纪适当性工作台 Agent

| 中文名称 | 证券经纪适当性工作台 Agent              |
| ---- | ----------------------------- |
| 英文名称 | broker-suitability-desk-agent |

openJiuwen ReActAgent + FastAPI：为证券经纪适当性场景提供流式对话与 workshop Skill 调用；包名 `broker_suitability_desk`，环境变量前缀 `BSD_*`，流式解析与附件抽取为本场景独立模块。

## 基本功能

- ReAct 编排 + 4 个适当性 Skill 运行时加载
- SSE 流式输出、批量附件文本抽取
- `/health`、`/api/v1/skills`、`/api/v1/upload`、`/api/v1/chat/stream`
- 可挂载 dryrun 静态前端（`BSD_SERVE_FRONTEND`）
- `testcase/` UT/E2E

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 适当性工作台对话后端 |
| 触发方式 | HTTP SSE / dryrun UI |
| 输入 | 业务叙述、客户与产品信息、附件 |
| 输出 | 匹配结论、清单、话术等结构化结果 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `broker_suitability_desk/` | Agent、FastAPI、Skill 运行时 |
| workshop 精品真源 | `community/finance/workshop/skills/broker-suitability-desk/` | Skill 唯一源，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 指向 workshop 资产 |
| 验收 | `testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── broker_suitability_desk/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py / skill_runtime.py
│   └── AgentRule.md
└── testcase/
    ├── ut/
    └── e2e/
```

## 快速开始

```bash
cd community/finance/scenario/broker-suitability-desk/agent
cp .env.example .env
pip install -e ".[runtime]"
python -m broker_suitability_desk.service_cli --port 8130
curl http://localhost:8130/health
```

## Workshop 引用

| Skill | 说明 |
|------|------|
| `suitability-match-gate` | 适当性匹配闸门 |
| `dual-record-checklist` | 双录要点清单 |
| `margin-risk-script` | 两融风险话术 |
| `account-open-script` | 证券开户引导话术 |

## 配置与安全

- 变量前缀 `BSD_*`；见 `.env.example`
- 禁止提交 API Key；演示数据须脱敏
