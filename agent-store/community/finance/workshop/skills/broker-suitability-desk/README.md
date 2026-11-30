# broker-suitability-desk — 证券经纪适当性工作台 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）  

| 中文名称 | 证券经纪适当性工作台 Skill 组合包    |
| ---- | ----------------------- |
| 英文名称 | broker-suitability-desk |

覆盖证券开户引导、适当性匹配、双录要点与两融风险告知等经纪适当性管理工作流，仅基于用户提供文本/结构化字段产出，不强制外部数据或 MCP。

## 基本功能

- 生成证券开户引导话术
- 校验客户与产品的适当性匹配
- 输出双录（录音录像）要点清单
- 提供两融（维保比例、追加保证金等）风险告知话术
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/broker-suitability-desk/`](../../../scenario/broker-suitability-desk/) |
| 典型流程 | 客户开户/产品推介 → `suitability-match-gate` 适当性校验 → `account-open-script` 或 `margin-risk-script` 生成话术 → `dual-record-checklist` 输出双录要点 → 交付 |
| 目标用户 | 证券经纪客户经理、合规岗、双录审核人员 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `account-open-script/` | 证券开户引导话术 | 生成证券开户引导与账户开立话术 | 是 |
| `suitability-match-gate/` | 适当性匹配闸门 | 校验客户风险等级与产品的适当性匹配 | 是 |
| `dual-record-checklist/` | 双录要点清单 | 输出录音录像合规要点清单 | 是 |
| `margin-risk-script/` | 两融风险话术 | 生成两融维保比例、追加保证金等风险告知话术 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
broker-suitability-desk/
├── README.md
├── account-open-script/
│   └── SKILL.md
├── suitability-match-gate/
│   └── SKILL.md
├── dual-record-checklist/
│   └── SKILL.md
└── margin-risk-script/
    └── SKILL.md
```
