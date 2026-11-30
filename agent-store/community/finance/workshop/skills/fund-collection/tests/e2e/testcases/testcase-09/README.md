# testcase-09 — 可用资金不足后修改金额并成功

| 项 | 值 |
|----|-----|
| 别名 | `T9` |
| 分类 | `amount-adjust` · 购买金额调整 |
| 用户 | `U10001` |
| 金额 / 产品 | `20000` / `PRODUCT_A` |
| 脚本确认 | `yes;10000;yes;yes` |
| 期望终态 | `COLLECTION_SUCCESS` |

目标 20000 不足 → AMOUNT_ADJUSTMENT 改为 10000 → 归集成功

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-09
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T9
```
