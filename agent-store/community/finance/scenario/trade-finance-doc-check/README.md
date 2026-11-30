# trade-finance-doc-check — 贸易融资单据审单助手

| 中文名称 | 贸易融资单据审单助手              |
| ---- | ----------------------- |
| 英文名称 | trade-finance-doc-check |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


面向贸易融资与国际结算业务的单据审单对话助手：基于信用证条款与用户提交的单据描述，调用 workshop Skill 生成单据清单核对结果与不符点提示；审单结论须人工确认。

## 基本功能

- openJiuwen ReActAgent + FastAPI（SSE 流式、附件上传抽取）
- 2 个审单 Skill：信用证单据清单核对、贸易单据不符点提示
- DryRun Web 对话演示，支持批量附件与 Skill 标签
- 环境变量前缀 `TFD_*`；默认端口见 `agent/.env.example`
- Demo 模式与真实 LLM 模式可切换

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 贸易融资客户经理、单证中心审单员 |
| 典型触发 | 收到 L/C 项下单据 bundle，需清单核对或不符点初判 |
| 金融子域 | 贸易金融 / 国际结算 |
| 输入 | 信用证条款、发票/提单/保单等单据文本或附件 |
| 输出 | 单据清单勾选、不符点列表与说明 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | `trade_finance_doc_check` 包 |
| `dryrun/` | 有内容 | 演示前端 + 启停脚本 |
| `skills/` | 仅引用 | 2 个 `*.ref.yaml` |
| `mcp/` | 空 | — |
| `tools/` | 空 | — |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | — |
| `testcase/` | 空 | Agent 内含测试 |

## workshop 引用

- skill: `lc-document-checklist`、`trade-doc-discrepancy`
- mcp: 无
- tool: 无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；Agent 见 [`agent/README.md`](agent/README.md)。
