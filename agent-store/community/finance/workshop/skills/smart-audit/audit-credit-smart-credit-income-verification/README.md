# audit-credit-smart-credit-income-verification

收入水平交叉验证 — 交叉比对收入证明、流水明细、个税完税证明、社保参保证明，验证收入真实性和一致性。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-audit-credit-audit-credit-audit-credit-audit-credit-smart-credit-income-verification-202607` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 信贷审核流程中的收入验证步骤
- 关键词：收入验证、收入交叉比对、流水核实、个税核对、社保核对、收入真实性验证

## 输入

### 必需输入
- **审核规则 JSON**：来自 `audit-credit-smart-credit-basic-rules` 生成的规则中，与"收入水平交叉验证"相关的条目
- **凭证内容**（文本形式）：
  - 收入证明
  - 流水明细
  - 个人所得税完税证明
  - 社会保险参保证明

## 输出

```markdown

## 测试

- [`tests/test-audit-credit-audit-credit-smart-credit-income-verification.md`](./tests/test-audit-credit-audit-credit-smart-credit-income-verification.md)

## 目录结构

```text
references/audit-prompt-template.md
references/default-rules.json
tests/test-audit-credit-audit-credit-smart-credit-income-verification.md
```
