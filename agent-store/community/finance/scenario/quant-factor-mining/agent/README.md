# quant-factor-mining — 量化因子挖掘助手

| 中文名称 | 量化因子挖掘助手            |
| ---- | ------------------- |
| 英文名称 | quant-factor-mining |

OpenJiuwen Agent：基于 `openjiuwen` 的 ReActAgent + workshop Skill，由**大模型生成因子 JSON**，在 Agent 进程内完成校验与合成面板回测。

**不依赖 MCP，不依赖外部因子/行情 MCP 服务。**

**本仓路径**：`community/finance/scenario/quant-factor-mining/agent/`

## 基本功能

- ReActAgent + workshop Skill：大模型生成因子 JSON，本地 `factor_core` 校验与合成面板回测
- HTTP SSE 对话入口（`quant-factor-agent-serve`）；可选 `FACTOR_DEMO_MODE=1` 无 LLM 联调
- 加载 [`../../../workshop/skills/quant-factor-mining`](../../../workshop/skills/quant-factor-mining/) 精品 Skill

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 量化研究员 |
| 典型触发 | 启动 Agent 后通过 `POST /api/v1/chat/stream` 描述因子需求 |
| 金融子域 | 量化因子（本场景 `quant-factor-mining`） |
| 输入 | 用户自然语言因子需求 |
| 输出 | 因子 JSON、截面多空回测摘要（SSE 流式报告） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `quant_factor_mining/` | Skill 加载、LLM 调用、本地 `factor_core` 回测、HTTP SSE |
| workshop 精品真源 | [`../../../workshop/skills/quant-factor-mining`](../../../workshop/skills/quant-factor-mining/) | 流程与系统提示词，本目录不维护副本 |
| 本目录引用声明 | [`../skills/quant-factor-mining.ref.yaml`](../skills/quant-factor-mining.ref.yaml) | 指向 workshop Skill；**无 MCP** |
| 可选 dryrun | [`../dryrun`](../dryrun/) | Web 全栈演示，与 Agent 无强制耦合 |

## 目录结构

```
agent/
├── README.md
├── pyproject.toml
├── .env.example
├── quant_factor_mining/
│   ├── agent.py / service.py / service_cli.py
│   ├── config.py / workshop_loader.py / llm_client.py
│   ├── factor_core/
│   └── AgentRule.md
├── scripts/               # deploy / stop / verify
├── templates/
└── testcase/
    ├── ut/
    └── e2e/
```

## 数据流

```
用户需求 → Skill 系统提示 + LLM → factor_code JSON
         → 本地 validate → 合成 OHLCV 面板 exec → 截面多空摘要 → SSE 报告
```

## 快速开始

```bash
cd community/finance/scenario/quant-factor-mining/agent
cp .env.example .env
# 填写 FACTOR_AGENT_API_URL / API_KEY / MODEL_ID
# 无 LLM 联调：FACTOR_DEMO_MODE=1

pip install -e ".[runtime]"
quant-factor-agent-serve
# GET http://127.0.0.1:8092/health
```

## Workshop 归一引用

| 角色 | 位置 |
|------|------|
| **唯一精品源** | `community/finance/workshop/skills/quant-factor-mining` |
| **场景侧声明** | `scenario/quant-factor-mining/skills/quant-factor-mining.ref.yaml` |
| **加载** | `workshop_loader` 直接 `register_skill` |

## API

| 路径 | 说明 |
|------|------|
| `GET /health` | 健康检查（skills / llm_configured / demo_mode） |
| `POST /api/v1/chat/stream` | 对话 SSE；可选 `"demo": true` |

## 测试

```bash
pytest testcase/ut -q
# e2e：本地 pipeline，无需外部服务
pytest testcase/e2e -q
```

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 密钥与模型地址只放 `.env`
- 回测基于合成面板，输出不构成投资建议
