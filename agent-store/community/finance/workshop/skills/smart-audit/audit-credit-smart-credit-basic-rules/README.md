# audit-credit-smart-credit-basic-rules

信贷审核规则生成 — 从贷款管理文档和凭证列表生成结构化审核规则JSON。。

> 完整技能定义（角色设定、审核/提取要求、默认规则）见本目录 [`SKILL.md`](./SKILL.md)，本 README 为使用索引。

## 基本信息

| 项 | 值 |
|---|---|
| 技能名 | `audit-credit-smart-credit-basic-rules-202607` |
| 版本 | 1.0.0 |
| 许可 | MIT |
| 所属系列 | community/finance/workshop/skills/smart-audit |

## 触发条件

- 首次配置信贷审核流程时
- 法规更新需要重新生成审核规则
- 关键词：生成审核规则、信贷规则梳理、法规文档转规则、审核配置初始化

## 输入

### 必需输入
- **贷款管理文档内容**：如《个人贷款管理办法》、《示例分行个人信贷业务审核实施细则》等法规文档的文本
- **凭证清单**：贷款审核中涉及的所有凭证类型列表

### 可选输入
- **已有规则**：如需在已有规则基础上增量更新，提供现有规则 JSON

## 输出

输出纯 JSON，不要使用 ```json``` 等标签包围。格式如下：

```json
{
  "审核规则与要点": [
    {
      "审核要点": "要点名称",
      "审核规则": ["1. 具体规则描述...", "2. 具体规则描述..."],
      "所需凭证": ["凭证A", "凭证B"],
      "引用法规": "《文档名》第X条，具体内容..."
    }
  ]
}
```

## 测试

- [`tests/test-audit-credit-smart-credit-basic-rules.md`](./tests/test-audit-credit-smart-credit-basic-rules.md)

## 目录结构

```text
references/rule-generation-prompt-template.md
references/sample-rules.json
tests/test-audit-credit-smart-credit-basic-rules.md
```
