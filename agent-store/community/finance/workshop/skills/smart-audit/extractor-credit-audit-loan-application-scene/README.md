# extractor-credit-audit-loan-application-scene

贷款申请表凭证提取场景 skill — 智能信贷审核场景下，从贷款申请表图片/OCR 文本中结构化提取关键字段（借款人、证件号码、申请金额、期限、用途、还款方式），供借款人资格核实与收入交叉验证消费。

## 定位

本 skill 是通用凭证要素提取框架 [`extractor-general-factor-extract`](../extractor-general-factor-extract/) 的**贷款申请表场景封装**：固定凭证类型、预置审核字段集，调用链路复用通用引擎（自动路由 + VL 模型调用），不重复实现提取逻辑。

## 使用方式

### 输入

| 参数 | 必填 | 说明 |
|---|---|---|
| credential_type | 是 | 固定为 `贷款申请表` |
| 图片列表 / OCR 文本 | 是 | 至少 1 张申请表图片或其 OCR 结果 |
| 关注字段 | 否 | 默认使用审核字段全集 |

### 输出

结构化 JSON：借款人姓名（脱敏）、证件号码（掩码）、申请金额、申请期限、贷款用途、还款方式。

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
  }
}
```

## 下游依赖

- `audit-credit-smart-credit-borrower-eligibility`（借款人主体资格核实）
- `audit-credit-smart-credit-income-verification`（收入核实交叉验证）

## 场景 Prompt

场景专用 prompt 位于引擎目录：`extractor-general-factor-extract/assets/prompts/贷款申请表.md`

## 测试

测试用例见 `tests/test-extractor-credit-audit-loan-application-scene.md`，覆盖：标准申请表提取、手写涂抹字段降级、金额格式归一化、非申请表凭证误路由拒绝。

## 合规

- 输出脱敏遵循 JR/T 0171-2020 C2 级要求
- 提取结果仅供参考，关键审核决策需人工复核
