# bond-assistant — 债券报价助手 Agent（DryRun 内嵌）

| 中文名称 | 债券报价助手 Agent                 |
| ---- | ---------------------------- |
| 英文名称 | bond-assistant（dryrun/agent） |

DryRun 内嵌对话入口：加载 workshop `bond-quote-parse` Skill，注册 `bond_parse_*` 解析工具。完整 Agent 说明见 [`../../agent/README.md`](../../agent/README.md)。

## 基本功能

- ReActAgent + `bond-quote-parse` Skill
- 工具：`bond_parse_get_input_template` / `bond_parse_validate` / `bond_parse_batch`

## Workshop 引用

| 角色 | 位置 |
|------|------|
| 唯一精品源 | `community/finance/workshop/skills/bond-quote-parse` |

配置与场景根目录 / dryrun `.env` 共用 `BOND_QUOTE_API_*`。
