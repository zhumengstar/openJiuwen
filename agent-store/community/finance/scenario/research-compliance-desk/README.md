# research-compliance-desk — 研报合规审阅台

| 中文名称 | 研报合规审阅台                  |
| ---- | ------------------------ |
| 英文名称 | research-compliance-desk |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


面向卖方研究所合规与质控岗位的研报审阅对话台：对用户提交的研报草稿、公告与监管文本，调用 workshop Skill 进行禁语扫描、公告要素检查与监管新规解读；不构成最终合规认定。

## 基本功能

- openJiuwen ReActAgent + FastAPI 流式对话与附件处理
- 3 个合规 Skill：研报禁语扫描、公告要素检查、监管新规一页解读
- DryRun Web 演示（对话 UI、Skill 快捷入口、健康检查）
- 环境变量前缀 `RCD_*`；流式解析模块本场景独立实现
- 支持 Demo 模式与 workshop Skill 热加载

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 研究所合规、质控、研报编辑 |
| 典型触发 | 研报外发前合规扫描、临时公告要素核对 |
| 金融子域 | 卖方研究 / 合规 |
| 输入 | 研报段落、公告全文、监管文件摘要 |
| 输出 | 禁语命中、要素缺漏、规则解读摘要 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | `research_compliance_desk` 包 |
| `dryrun/` | 有内容 | 前后台演示 + `scripts/` |
| `skills/` | 仅引用 | 3 个 `*.ref.yaml` |
| `mcp/` | 空 | — |
| `tools/` | 空 | — |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | — |
| `testcase/` | 空 | Agent 内含 UT/E2E |

## workshop 引用

- skill: `research-compliance-scan`、`announcement-element-check`、`reg-rule-brief`
- mcp: 无
- tool: 无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；Agent 见 [`agent/README.md`](agent/README.md)。
