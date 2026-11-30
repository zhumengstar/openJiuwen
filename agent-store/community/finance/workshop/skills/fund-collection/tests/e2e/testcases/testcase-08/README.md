# testcase-08 — 备选两笔全部确认

| 项 | 值 |
|----|-----|
| 别名 | `T8` |
| 分类 | `multi-transfer` · 多笔归集 |
| 用户 | `U10001` |
| 金额 / 产品 | `10000` / `PRODUCT_A` |
| 脚本确认 | `yes;plan1;yes;yes` |
| 期望终态 | `COLLECTION_SUCCESS` |

选 plan1，两笔转账均确认 → COLLECTION_SUCCESS

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-08
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T8
```
