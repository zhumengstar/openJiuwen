# aml-case-assistant — 反洗钱案例研判助手

| 中文名称 | 反洗钱案例研判助手          |
| ---- | ------------------ |
| 英文名称 | aml-case-assistant |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


面向反洗钱合规人员的案例研判对话助手：基于用户叙述与附件，调用 workshop Skill 输出可疑交易结构化结论、调查提纲与投诉诉求初分结果；输出仅供业务辅助，关键决策须人工复核。

## 基本功能

- openJiuwen ReActAgent 对话编排，流式 SSE 输出（`/api/v1/chat/stream`）
- 批量附件上传与文本抽取（`/api/v1/upload`）
- 加载 3 个 workshop Skill：案例结构化、调查提纲、投诉诉求初分
- DryRun 提供 Web 对话 UI（案情板、快捷卡片、Skill 标签）
- 支持 Demo 模式（无 LLM 密钥时可降级演示）与 UT/E2E 验收

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 反洗钱合规岗、可疑交易分析员 |
| 典型触发 | 收到可疑交易叙述、需结构化案情或起草调查提纲 |
| 金融子域 | 反洗钱 / 合规 |
| 输入 | 自然语言叙述、批量附件（文本抽取） |
| 输出 | 结构化案例字段、调查提纲、投诉分类建议 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | FastAPI + `aml_case_assistant` 包；环境变量前缀 `AML_*` |
| `dryrun/` | 有内容 | 前后台一体演示（`frontend/` + 启动脚本） |
| `skills/` | 仅引用 | `*.ref.yaml` → `workshop/skills/aml-case-assistant/` |
| `mcp/` | 空 | — |
| `tools/` | 空 | — |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | — |
| `testcase/` | 空 | Agent 内含 `agent/testcase/` |

## workshop 引用

- skill: `aml-case-structurer`、`aml-investigation-outline`、`complaint-intent-triage`
- mcp: 无
- tool: 无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；仅启动 Agent 见 [`agent/README.md`](agent/README.md)。
