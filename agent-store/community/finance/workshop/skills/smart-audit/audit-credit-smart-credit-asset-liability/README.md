# audit-credit-smart-credit-asset-liability

资产与负债状况核实 — 核实不动产权证书、不动产信息查询结果、贷款结清证明，确认抵押物权属和负债状况。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-audit-credit-audit-credit-audit-credit-audit-credit-smart-credit-asset-liability-202607` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 信贷审核流程中的资产负债核实步骤
- 关键词：资产核实、负债核实、抵押物权属、不动产查询、贷款结清、权利限制审查

## 输入

### 必需输入
- **审核规则 JSON**：来自 `audit-credit-smart-credit-basic-rules` 生成的规则中，与"资产与负债状况核实"相关的条目
- **凭证内容**（文本形式）：
  - 不动产权证书
  - 不动产信息查询结果
  - 贷款结清证明

## 输出

```markdown

## 测试

- [`tests/test-audit-credit-audit-credit-smart-credit-asset-liability.md`](./tests/test-audit-credit-audit-credit-smart-credit-asset-liability.md)

## 目录结构

```text
references/audit-prompt-template.md
references/default-rules.json
tests/test-audit-credit-audit-credit-smart-credit-asset-liability.md
```
