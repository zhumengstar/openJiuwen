# research-compliance-desk — 研报合规审阅台 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）  

| 中文名称 | 研报合规审阅台 Skill 组合包        |
| ---- | ------------------------ |
| 英文名称 | research-compliance-desk |

覆盖研报禁语扫描、公告要素检查与监管新规解读等研报合规审阅工作流，仅基于用户提供文本/结构化字段产出，不强制外部数据或 MCP。

## 基本功能

- 扫描研报中的禁语与绝对收益承诺等合规风险
- 检查临时公告要素完整性
- 生成监管新规一页解读
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/research-compliance-desk/`](../../../scenario/research-compliance-desk/) |
| 典型流程 | 接收研报/公告/新规文本 → `research-compliance-scan` 禁语扫描 → `announcement-element-check` 公告要素检查 → `reg-rule-brief` 新规解读 → 交付审阅结论 |
| 目标用户 | 研报合规审核岗、研究所质控人员、信息披露专员 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `research-compliance-scan/` | 研报禁语扫描 | 扫描研报中的禁语、绝对收益承诺等合规风险 | 是 |
| `announcement-element-check/` | 公告要素检查 | 检查临时公告要素完整性与规范性 | 是 |
| `reg-rule-brief/` | 监管新规一页解读 | 生成监管新规的一页式解读摘要 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
research-compliance-desk/
├── README.md
├── research-compliance-scan/
│   └── SKILL.md
├── announcement-element-check/
│   └── SKILL.md
└── reg-rule-brief/
    └── SKILL.md
```
