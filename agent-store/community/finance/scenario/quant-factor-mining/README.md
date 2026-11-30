# quant-factor-mining — 量化因子挖掘

| 中文名称 | 量化因子挖掘              |
| ---- | ------------------- |
| 英文名称 | quant-factor-mining |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


自然语言驱动的量化因子设计与本地校验/回测场景。大模型生成仅依赖 OHLCV 的 pandas 因子 JSON，在 Agent 进程内完成校验与合成面板回测；可选 Flask Web dryrun 做全栈演示。

**不依赖 MCP。**

## 基本功能

- **自然语言因子设计**：大模型根据用户描述生成仅依赖 OHLCV 的 pandas 因子 JSON 定义
- **本地校验与合成回测**：Agent 进程内完成因子语法校验、面板合成与回测，无需外部 MCP
- **workshop Skill 联动**：场景通过 `*.ref.yaml` 引用 `quant-factor-mining` 技能包
- **可选 Web dryrun**：Flask 全栈演示，默认端口 `8520`，便于展示端到端流程
- **合成数据默认**：回测默认使用合成 OHLCV 面板，不依赖真实行情授权

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 量化研究员、因子工程师、策略开发入门者 |
| 典型触发 | 提出「用 20 日动量与波动率构造因子并回测」类自然语言需求 |
| 金融子域 | 量化投研 / 因子挖掘 |
| 输入 | 自然语言因子描述、可选参数与回测窗口 |
| 输出 | 因子 JSON、校验结果、合成面板回测指标 |

## 本目录资产

| 子目录 | 状态 |
| --- | --- |
| `agent/` | 有内容 |
| `dryrun/` | 有内容 |
| `skills/` | 有内容（`*.ref.yaml` 指向 workshop） |
| `mcp/` | 空占位（本场景不依赖 MCP，保留标准目录） |
| `tools/` | 空占位（能力在 workshop skill / agent 本地 `factor_core`） |
| `dataset/` | 空占位（回测默认使用合成 OHLCV 面板） |
| `model/` | 空占位 |
| `doc/` | 空占位 |
| `testcase/` | 空占位（用例在 `agent/testcase`、`dryrun/testcase`） |

## workshop 引用

- skill: `quant-factor-mining`

## 如何运行

- Agent：见 [`agent/README.md`](agent/README.md)（默认 `http://127.0.0.1:8092`）
- Dryrun（可选）：见 [`dryrun/README.md`](dryrun/README.md)（默认 `http://127.0.0.1:8520`）
