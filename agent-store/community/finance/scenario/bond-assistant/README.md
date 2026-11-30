# bond-assistant — 债券报价助手

| 中文名称 | 债券报价助手         |
| ---- | -------------- |
| 英文名称 | bond-assistant |

> ⚠️ **合规声明**：本资产仅用于教学/演示，样例数据均为虚构或已脱敏；禁止提交真实客户 PII、生产密钥或未脱敏业务语料。详见 [`SECURITY.md`](SECURITY.md)。


面向债券申购群聊的报价解析与协作场景：Web 前台 + Flask 业务后台 + OpenJiuwen ReActAgent，经 workshop Skill 完成 BCCP 校验与报价解析，并支持采纳落库。

## 基本功能

- 群聊语料解析：工具 `bond_parse_get_input_template`、`bond_parse_validate`、`bond_parse_batch` 获取模板、校验并批量解析为 BCCP
- Agent 对话：基于 openJiuwen 的 ReActAgent，加载 `bond-quote-parse` Skill，HTTP 流式对话（`/api/v1/chat/stream`）
- Web 协作：登录、房间、语料展示、报价采纳与 MySQL 落库（`dryrun/` 完整工程）
- 验收：`testcase/ut`（BCCP 无 LLM）与 `testcase/e2e`（解析工具链）

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 固收销售、交易员、运营人员 |
| 典型触发 | 收到债券申购群聊消息，需整理结构化报价表 |
| 金融子域 | 固收 |
| 输入 | 群聊语料、Excel/CSV/Markdown 空白或填好模板 |
| 输出 | 结构化报价表（BCCP JSON）、采纳落库记录 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | OpenJiuwen Agent 包（`bond-assistant-agent`）；含 `agent/README.md` |
| `dryrun/` | 有内容 | Web + Flask + Agent 端到端样板；含 `dryrun/README.md` |
| `skills/` | 仅引用 | `bond-quote-parse.ref.yaml` → `workshop/skills/bond-quote-parse` |
| `mcp/` | 空 | — |
| `tools/` | 空 | — |
| `dataset/` | 空 | — |
| `model/` | 空 | — |
| `doc/` | 空 | — |
| `testcase/` | 有内容 | UT（BCCP）+ E2E（解析工具链） |

## workshop 引用

- skill: `bond-quote-parse`
- mcp: 无
- tool: 无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)（Windows 见 [`dryrun/README_windows.md`](dryrun/README_windows.md)，Ubuntu 见 [`dryrun/README_ubuntu.md`](dryrun/README_ubuntu.md)）；仅需 Agent 对话服务时查看 [`agent/README.md`](agent/README.md) 与部署脚本。
