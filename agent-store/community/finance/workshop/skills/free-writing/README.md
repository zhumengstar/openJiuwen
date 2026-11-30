# 自由写作技能组合包

| 中文名称 | 自由写作技能组合包 |
| ---- | ---- |
| 英文名称 | free-writing |

面向金融专业报告「自由写作」能力的 Skill 组合包。

## 基本功能

- 提供可组合的自由写作与质检类子 Skill
- 支撑 smart-research 等场景的报告生成流程

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/smart-research/`](../../../scenario/smart-research/) |
| 典型流程 | 接收写作要求 → 子 Skill 生成/质检 → 交付 |
| 目标用户 | 业务写作用户、场景管理员 |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `consulting-analysis/` | `consulting-analysis` | 自由写作子技能 | 见子目录 SKILL.md | 是 |
| `consulting-quality/` | `consulting-quality` | 自由写作子技能 | 见子目录 SKILL.md | 是 |

## 目录约定

```
free-writing/
├── README.md
├── consulting-analysis/
│   └── SKILL.md
└── consulting-quality/
    └── SKILL.md
```
