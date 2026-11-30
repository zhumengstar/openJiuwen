# 结果来源与转化边界（action-outcome 参考）

按需读取。

## 1. 状态与结果

| 概念 | 含义 | 易错点 |
|---|---|---|
| `status=contacted` | 系统记录已触达 | 不等于客户有回应 |
| `status=converted` | 系统记录转化（终态） | 不等于真实成交/金额/同意 |
| `status=lost` | 记录流失 | 不推断流失原因 |
| `Outcome.outcome_type` | 结果类型（feedback/converted/lost…） | 与行动状态是两套记录 |

## 2. 两个独立维度

- `is_drill`：行动流程性质（正式 / 演练）。
- `Outcome.evidence.source`：结果证据来源（`synthetic`/`demo` = 合成演示，不代表真实交易）。
- 两者可并存（演示包跑正式流程），分别说明，不互相推翻。

## 3. 幂等

- 同一 `idempotency_key` 重复回流不新增结果；计数按去重后的记录。

## 4. 表述边界

- 不承诺收益、不做因果归因（"因为这次触达所以成交"需要对照设计，不在本 Skill 范围）。
- 谁改的、为什么改：以迁移历史 `actor/action/reason` 为准，不推测动机。
