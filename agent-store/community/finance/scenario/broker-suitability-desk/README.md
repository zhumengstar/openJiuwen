# broker-suitability-desk — 证券经纪适当性工作台

| 中文名称 | 证券经纪适当性工作台              |
| ---- | ----------------------- |
| 英文名称 | broker-suitability-desk |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


面向证券经纪营业部的适当性管理对话工作台：基于客户材料与业务诉求，调用 workshop Skill 完成适当性匹配、双录要点、两融风险话术与开户引导等结构化输出；不构成投资建议或监管结论。

## 基本功能

- openJiuwen ReActAgent + FastAPI 流式对话（`/api/v1/chat/stream`）
- 附件上传与文本抽取，Skill 目录动态加载
- 4 个适当性相关 Skill：匹配闸门、双录清单、两融话术、开户引导
- DryRun Web UI：对话气泡、时间戳、批量附件、快捷业务卡片
- 环境变量前缀 `BSD_*`；默认端口见 `agent/.env.example`

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 证券经纪客户经理、合规专员、双录质检 |
| 典型触发 | 开户/两融业务办理前需适当性匹配或生成双录要点 |
| 金融子域 | 零售经纪 / 适当性管理 |
| 输入 | 客户风险等级、产品信息、业务叙述、附件 |
| 输出 | 匹配结论、双录清单、风险揭示话术、开户引导脚本 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | `broker_suitability_desk` 包 + FastAPI 服务 |
| `dryrun/` | 有内容 | 演示前端与 `scripts/` 启停脚本 |
| `skills/` | 仅引用 | 4 个 `*.ref.yaml` → workshop |
| `mcp/` | 空 | — |
| `tools/` | 空 | — |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | — |
| `testcase/` | 空 | Agent 内含 `agent/testcase/` |

## workshop 引用

- skill: `suitability-match-gate`、`dual-record-checklist`、`margin-risk-script`、`account-open-script`
- mcp: 无
- tool: 无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；Agent 细节见 [`agent/README.md`](agent/README.md)。
