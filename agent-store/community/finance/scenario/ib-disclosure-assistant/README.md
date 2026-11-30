# ib-disclosure-assistant — 投行信息披露助手

| 中文名称 | 投行信息披露助手                |
| ---- | ----------------------- |
| 英文名称 | ib-disclosure-assistant |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


面向投行业务的信息披露辅助对话助手：基于招股书、路演材料等用户输入，调用 workshop Skill 完成披露口径交叉核验、招股书缺漏审阅、分行业尽调清单与路演问答备答；输出须人工复核后对外使用。

## 基本功能

- openJiuwen ReActAgent + FastAPI（流式 SSE、附件抽取）
- 4 个信息披露 Skill：口径交叉核验、招股书缺漏、尽调清单、路演 Q&A
- DryRun 提供 Web 对话演示（左右气泡、批量附件）
- 独立流式解析与附件模块；环境变量前缀 `IBD_*`
- Demo 模式可在无 LLM 配置时做能力展示

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 投行保荐代表、质控、信息披露专员 |
| 典型触发 | 招股书多版本比对、路演前 Q&A 备答、尽调清单生成 |
| 金融子域 | 投资银行 / 信息披露 |
| 输入 | 披露文本、招股书章节、行业背景、附件 |
| 输出 | 一致性差异、缺漏项、尽调清单、路演备答草稿 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | `ib_disclosure_assistant` 包 + FastAPI |
| `dryrun/` | 有内容 | 演示 UI + 启停脚本 |
| `skills/` | 仅引用 | 4 个 `*.ref.yaml` → workshop |
| `mcp/` | 空 | — |
| `tools/` | 空 | — |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | — |
| `testcase/` | 空 | Agent 内含测试 |

## workshop 引用

- skill: `disclosure-cross-check`、`prospectus-gap-review`、`dd-checklist-industry`、`roadshow-qa-draft`
- mcp: 无
- tool: 无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；Agent 见 [`agent/README.md`](agent/README.md)。
