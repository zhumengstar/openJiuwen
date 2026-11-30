# audit-credit-smart-credit-borrower-eligibility

借款人主体资格核实 — 基于审核规则和凭证内容，审核借款人身份合法性、年龄合规性、身份一致性。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-smart-credit-borrower-eligibility-202607` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 信贷审核流程中的借款人资格核实步骤
- 关键词：借款人资格审核、身份核实、年龄合规、身份一致性校验、主体资格审查

## 输入

### 必需输入
- **审核规则 JSON**：来自 `audit-credit-smart-credit-basic-rules` 生成的规则中，与"借款人主体资格核实"相关的条目
- **凭证内容**（文本形式）：
  - 身份证（人像面）
  - 户口本（本人页）
  - 结婚证（电子版）
  - 贷款申请表

## 输出

使用 Markdown 格式输出审核报告：

```markdown

## 测试

- [`tests/test-audit-credit-smart-credit-borrower-eligibility.md`](./tests/test-audit-credit-smart-credit-borrower-eligibility.md)

## 目录结构

```text
references/audit-prompt-template.md
references/default-rules.json
tests/test-audit-credit-smart-credit-borrower-eligibility.md
```
