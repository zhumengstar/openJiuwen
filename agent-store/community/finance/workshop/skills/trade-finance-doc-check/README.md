# trade-finance-doc-check — 贸易融资单据审单助手 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）  

| 中文名称 | 贸易融资单据审单助手 Skill 组合包    |
| ---- | ----------------------- |
| 英文名称 | trade-finance-doc-check |

覆盖信用证单据清单核对与贸易单据不符点提示等贸易融资审单工作流，仅基于用户提供文本/结构化字段产出，不强制外部数据或 MCP。

## 基本功能

- 核对信用证项下单据清单完整性
- 识别贸易单据之间的不符点与差异
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/trade-finance-doc-check/`](../../../scenario/trade-finance-doc-check/) |
| 典型流程 | 接收信用证与单据材料 → `lc-document-checklist` 清单核对 → `trade-doc-discrepancy` 不符点提示 → 交付审单结论 |
| 目标用户 | 贸易融资审单岗、国际结算人员、单证审核人员 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `lc-document-checklist/` | 信用证单据清单核对 | 核对信用证项下单据清单完整性与合规性 | 是 |
| `trade-doc-discrepancy/` | 贸易单据不符点提示 | 识别并提示贸易单据之间的不符点与差异 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
trade-finance-doc-check/
├── README.md
├── lc-document-checklist/
│   └── SKILL.md
└── trade-doc-discrepancy/
    └── SKILL.md
```
