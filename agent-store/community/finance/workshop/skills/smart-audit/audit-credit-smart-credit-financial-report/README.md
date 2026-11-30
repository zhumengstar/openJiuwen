# audit-credit-smart-credit-financial-report

财报数据单表审核 - 输入资产负债表数据(JSON)，按分类合规性/逻辑自洽性/勾稽关系/异常风险四维度校验并输出结构化审核报告。支持 Python/HTTP/MCP 调用。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-smart-credit-financial-report` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 用户提到"财报审核""资产负债表校验""单表审核""勾稽关系""财务报表数据校验"
- 输入为资产负债表 JSON 数据，要求输出结构化审核结论

## 目录结构

```text
references/prompt.md
scripts/skill_wrapper.py
```
