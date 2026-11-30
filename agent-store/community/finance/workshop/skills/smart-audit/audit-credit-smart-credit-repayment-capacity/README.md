# audit-credit-smart-credit-repayment-capacity

个人偿债能力计算 — 基于个税证明、流水明细和贷款申请表，计算月均还款额/月均稳定收入比率，评估偿债能力。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-audit-credit-audit-credit-audit-credit-audit-credit-smart-credit-repayment-capacity-202607` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 信贷审核流程中的偿债能力计算步骤
- 关键词：偿债能力计算、还款能力评估、月供收入比、偿债比率、收入稳定性分析

## 输入

### 必需输入
- **审核规则 JSON**：来自 `audit-credit-smart-credit-basic-rules` 生成的规则中，与"个人偿债能力计算"相关的条目
- **凭证内容**（文本形式）：
  - 个人所得税完税证明
  - 流水明细
  - 贷款申请表

## 输出

```markdown

## 测试

- [`tests/test-audit-credit-audit-credit-smart-credit-repayment-capacity.md`](./tests/test-audit-credit-audit-credit-smart-credit-repayment-capacity.md)

## 目录结构

```text
references/audit-prompt-template.md
references/default-rules.json
tests/test-audit-credit-audit-credit-smart-credit-repayment-capacity.md
```
