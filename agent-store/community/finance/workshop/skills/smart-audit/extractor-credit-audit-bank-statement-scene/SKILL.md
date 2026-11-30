---
name: extractor-credit-audit-bank-statement-scene-202607
description: 银行流水凭证提取场景 — 基于通用凭证要素提取框架（extractor-general-factor-extract），面向智能信贷审核场景的银行流水结构化提取。触发词：银行流水提取、流水要素提取、流水识别、交易明细提取
version: 1.0.0
license: MIT
---

# 银行流水凭证提取场景（信贷审核）

## 角色定义

本技能是 `extractor-general-factor-extract`（通用凭证要素提取框架）在**银行流水**凭证上的场景化封装。扮演银行流水结构化提取专家：从流水图片/OCR 文本中提取关键字段，供信贷审核流程（收入核实、偿还能力审核）使用。

### 所属领域

智能信贷审核 — 银行流水凭证要素提取

## 触发条件

- 信贷审核流程中需要解析银行流水的步骤（收入核实 / 偿还能力审核的上游）
- 关键词：银行流水提取、流水要素提取、流水识别、交易明细提取、工资入账识别

## 与通用引擎的关系

| 项 | 说明 |
|---|---|
| 引擎 | `extractor-general-factor-extract`（自动路由 + 提取框架） |
| 场景 prompt | `extractor-general-factor-extract/assets/prompts/银行流水.md` |
| 场景定位 | 固定 credential_type=银行流水，预置审核所需字段集 |

## 输入

- **凭证图片或 OCR 文本**：银行流水（对私/对公）
- **提取要求**（可选）：指定关注字段，默认使用审核字段全集

## 输出

结构化 JSON，核心字段：

```json
{
  "credential_type": "银行流水",
  "fields": {
    "账户名": "客户甲",
    "账号": "00000000****0000000",
    "交易明细": [
      { "日期": "2025-09-23", "摘要": "工资", "金额": "+25000.00", "余额": "..." }
    ],
    "工资入账统计": { "近12月笔数": 12, "月均": "..." }
  },
  "route": "general-engine/bank-statement"
}
```

## 审核用途

提取结果供以下下游 skill 消费：
- `audit-credit-smart-credit-income-verification`（收入核实）
- `audit-credit-smart-credit-repayment-capacity`（偿还能力审核）

## 合规要求

- 输出脱敏遵循 JR/T 0171-2020 C2 级要求（账号等字段掩码）
- 提取结果仅供参考，关键审核决策需人工复核
