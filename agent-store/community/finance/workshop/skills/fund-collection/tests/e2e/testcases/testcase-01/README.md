# testcase-01 — 推荐方案单笔归集

| 项 | 值 |
|----|-----|
| 别名 | `T1` |
| 分类 | `happy-path` · Happy Path（推荐方案成功） |
| 用户 | `U10001` |
| 金额 / 产品 | `10000` / `PRODUCT_A` |
| 脚本确认 | `yes;yes;yes` |
| 期望终态 | `COLLECTION_SUCCESS` |

U10001 买 10000 产品A：归集确认 → 推荐方案(plan0) → 单笔转账成功 + Handoff

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-01
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T1
```
