# extractor-credit-audit-bank-statement-scene

银行流水凭证提取场景 skill — 智能信贷审核场景下，从银行流水图片/OCR 文本中结构化提取关键字段（账户信息、交易明细、工资入账统计），供收入核实与偿还能力审核消费。

## 定位

本 skill 是通用凭证要素提取框架 [`extractor-general-factor-extract`](../extractor-general-factor-extract/) 的**银行流水场景封装**：固定凭证类型、预置审核字段集，调用链路复用通用引擎（自动路由 + VL 模型调用），不重复实现提取逻辑。

## 使用方式

### 输入

| 参数 | 必填 | 说明 |
|---|---|---|
| credential_type | 是 | 固定为 `银行流水` |
| 图片列表 / OCR 文本 | 是 | 至少 1 张流水图片或其 OCR 结果 |
| 关注字段 | 否 | 默认使用审核字段全集 |

### 输出

结构化 JSON：账户名（脱敏）、账号（掩码）、逐笔交易明细（日期/摘要/金额/余额）、工资入账统计（笔数/月均）。

```json
{
  "credential_type": "银行流水",
  "fields": {
    "账户名": "客户甲",
    "账号": "00000000****0000000",
    "交易明细": [{ "日期": "2025-09-23", "摘要": "工资", "金额": "+25000.00" }],
    "工资入账统计": { "近12月笔数": 12, "月均": "25000.00" }
  }
}
```

## 下游依赖

- `audit-credit-smart-credit-income-verification`（收入核实）
- `audit-credit-smart-credit-repayment-capacity`（偿还能力审核）

## 场景 Prompt

场景专用 prompt 位于引擎目录：`extractor-general-factor-extract/assets/prompts/银行流水.md`

## 测试

测试用例见 `tests/test-extractor-credit-audit-bank-statement-scene.md`，覆盖：正常流水提取、多页流水合并、模糊图片降级、非流水凭证误路由拒绝。

## 合规

- 输出脱敏遵循 JR/T 0171-2020 C2 级要求
- 提取结果仅供参考，关键审核决策需人工复核
