# bond-quote-parse — 债券群聊报价解析 Skill

| 中文名称 | 债券群聊报价解析 Skill   |
| ---- | ---------------- |
| 英文名称 | bond-quote-parse |

债券申购群聊语料的模板交付、BCCP 校验指引与解析流程说明。完整步骤见 [`SKILL.md`](SKILL.md)。

## 关联场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/bond-assistant/`](../../../scenario/bond-assistant/) |
| 目标用户 | 固收销售、交易员、运营人员 |

## 配置

1. 复制 `references/config.example.env` → `references/config.local.env`（或场景 / DryRun `.env`）
2. 填写 `BOND_QUOTE_API_URL`、`BOND_QUOTE_API_KEY`、`BOND_QUOTE_MODEL_ID`
3. 由场景 Agent 工具 `bond_parse_*` 执行解析；提示词文本位于 `references/`
