---
name: extractor-credit-audit-loan-application-scene-202607
description: 贷款申请表凭证提取场景 — 基于通用凭证要素提取框架（extractor-general-factor-extract），面向智能信贷审核场景的贷款申请表结构化提取。触发词：贷款申请表提取、申请表要素提取、借款信息提取、申请表识别
version: 1.0.0
license: MIT
---

# 贷款申请表凭证提取场景（信贷审核）

## 角色定义

本技能是 `extractor-general-factor-extract`（通用凭证要素提取框架）在**贷款申请表**凭证上的场景化封装。扮演贷款申请表结构化提取专家：从申请表图片/OCR 文本中提取借款人、金额、期限、用途等关键字段，供信贷审核流程（借款人资格核实、收入核实交叉验证）使用。

### 所属领域

智能信贷审核 — 贷款申请表凭证要素提取

## 触发条件

- 信贷审核流程中需要解析贷款申请表的步骤（借款人资格核实 / 交叉验证的上游）
- 关键词：贷款申请表提取、申请表要素提取、借款信息提取、申请表识别

## 与通用引擎的关系

| 项 | 说明 |
|---|---|
| 引擎 | `extractor-general-factor-extract`（自动路由 + 提取框架） |
| 场景 prompt | `extractor-general-factor-extract/assets/prompts/贷款申请表.md` |
| 场景定位 | 固定 credential_type=贷款申请表，预置审核所需字段集 |

## 输入

- **凭证图片或 OCR 文本**：贷款申请表（个人/小微）
- **提取要求**（可选）：指定关注字段，默认使用审核字段全集

## 输出

结构化 JSON，核心字段：

```json
{
  "credential_type": "贷款申请表",
  "fields": {
    "借款人姓名": "客户甲",
    "证件号码": "000000********0000",
    "申请金额": "800000.00",
    "申请期限": "120个月",
    "贷款用途": "购房",
    "还款方式": "等额本息"
  },
  "route": "general-engine/loan-application"
}
```

## 审核用途

提取结果供以下下游 skill 消费：
- `audit-credit-smart-credit-borrower-eligibility`（借款人主体资格核实：姓名/证件一致性）
- `audit-credit-smart-credit-income-verification`（收入核实：申请金额与收入证明交叉验证）

## 合规要求

- 输出脱敏遵循 JR/T 0171-2020 C2 级要求（证件号码等字段掩码）
- 提取结果仅供参考，关键审核决策需人工复核
