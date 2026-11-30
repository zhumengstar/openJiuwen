# quant-factor-mining — 量化因子挖掘 Skill

| 中文名称 | 量化因子挖掘              |
| ---- | ------------------- |
| 英文名称 | quant-factor-mining |

根据自然语言需求，由大模型设计仅依赖 OHLCV 的 pandas 因子，在 Agent 本地完成校验与回测。**不依赖 MCP。**

## 关系

| 组件 | 路径 | 职责 |
|------|------|------|
| **本 Skill** | `workshop/skills/quant-factor-mining/` | 工作流指引、系统提示词、本地校验脚本 |
| **Agent** | `scenario/quant-factor-mining/agent/` | openjiuwen + LLM + 本地 `factor_core` |
| **dryrun（可选）** | `scenario/quant-factor-mining/dryrun/` | Web 全栈演示，与 Agent 无强制耦合 |

详细步骤见 [SKILL.md](SKILL.md)。
