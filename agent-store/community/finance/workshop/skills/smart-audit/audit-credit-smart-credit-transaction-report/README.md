# audit-credit-smart-credit-transaction-report

银行流水报告生成 - 输入流水信息与用户问题，生成核心画像速览/深度流水透视/关键风险雷达/最终信审决议结构化风控报告。支持 Python/HTTP/MCP 调用。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-smart-credit-transaction-report` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 用户提到"流水报告""流水风控报告""信审决议""流水透视""流水画像"
- 输入为银行流水信息+用户问题，要求生成深度风控分析报告

## 目录结构

```text
references/prompt.md
scripts/skill_wrapper.py
```
