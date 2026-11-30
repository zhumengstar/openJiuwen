# ib-disclosure-assistant — 投行信息披露助手 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）  

| 中文名称 | 投行信息披露助手 Skill 组合包      |
| ---- | ----------------------- |
| 英文名称 | ib-disclosure-assistant |

覆盖 IPO 尽调清单、招股书审阅、披露口径交叉核验与路演问答备答等投行信息披露工作流，仅基于用户提供文本/结构化字段产出，不强制外部数据或 MCP。

## 基本功能

- 按行业生成尽调（DD）清单
- 审阅招股书缺漏与风险因素披露
- 交叉核验多份材料的披露口径一致性
- 起草路演 Q&A 备答草稿
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/ib-disclosure-assistant/`](../../../scenario/ib-disclosure-assistant/) |
| 典型流程 | 接收招股书/尽调材料 → `dd-checklist-industry` 生成清单 → `prospectus-gap-review` 审阅缺漏 → `disclosure-cross-check` 口径核验 → `roadshow-qa-draft` 备答草稿 → 交付 |
| 目标用户 | 投行保荐代表人、信息披露专员、质控审核人员 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `dd-checklist-industry/` | 分行业尽调清单 | 按行业生成尽职调查（DD checklist）清单 | 是 |
| `prospectus-gap-review/` | 招股书缺漏审阅 | 审阅招股书缺漏与风险因素披露完整性 | 是 |
| `disclosure-cross-check/` | 披露口径交叉核验 | 交叉核验多份材料的披露口径一致性 | 是 |
| `roadshow-qa-draft/` | 路演问答备答 | 起草路演 Q&A 备答草稿 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
ib-disclosure-assistant/
├── README.md
├── dd-checklist-industry/
│   └── SKILL.md
├── prospectus-gap-review/
│   └── SKILL.md
├── disclosure-cross-check/
│   └── SKILL.md
└── roadshow-qa-draft/
    └── SKILL.md
```
