# audit-credit-smart-credit-transaction-analysis

银行流水分析 - 输入客户个人资料与流水记录，进行资质评分(1-10)、风险点分析、准入建议与贷款种类建议，输出标准TXT分段报告。支持 Python/HTTP/MCP 调用。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-smart-credit-transaction-analysis` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 用户提到"流水分析""流水资质评分""流水风险分析""客户流水记录"
- 输入为客户个人资料+银行流水记录，要求输出资质评分与准入建议

## 目录结构

```text
references/prompt.md
scripts/skill_wrapper.py
```
