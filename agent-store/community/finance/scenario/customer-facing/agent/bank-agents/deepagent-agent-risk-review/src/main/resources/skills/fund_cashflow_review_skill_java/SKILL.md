---
name: fund_cashflow_review_skill_java
description: 经营流水下滑场景评估
---

# fund_cashflow_review_skill_java

## 触发条件

一期 COT/结论含：经营流水下滑、负现金流、收入持续下降、长期无收入。

## 工具调用

本 Skill 直接调用 DeepAgent 框架注册的 Java 工具 `cashflow_review`（读取本地
CSV 数据文件 data/demo_flow_analysis.csv，该文件为演示用样例流水数据）。

```json
{
  "party_id": "...",
  "company_id": "..."
}
```

- `party_id`: 必填，客户号（对应 CSV 的 `CUST_ID` 字段）
- `company_id`: 企业ID（可选，原样透传到返回结果）

`party_id` 必填。

## 逻辑

1. 在 CSV 中匹配 `CUST_ID = party_id` 的行
2. 按 `DATA_DT` 降序取最新一行
3. 返回经营性四字段（字符串原样）：`INCOME_AMT` / `INCOME_TXN_CNT` / `EXPENSE_AMT` / `EXPENSE_TXN_CNT`，以及 `CUST_ID`、`DATA_DT`
4. 无数据时 `operating_cashflow` 为 null，摘要提示未取到

## 返回字段

- `operating_cashflow`: CUST_ID, DATA_DT, INCOME_AMT, INCOME_TXN_CNT, EXPENSE_AMT, EXPENSE_TXN_CNT
- `assessment_summary`: 事实摘要（仅陈述事实，不做是否下滑的布尔判断，交主复核）
- 与 Python 版 `fund_cashflow_review_skill` 输出结构完全一致（success / total / company_id /
  operating_cashflow / assessment_summary / history_info / history_params）
