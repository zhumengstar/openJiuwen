# testcase-05 — 客户丙两笔归集

| 项 | 值 |
|----|-----|
| 别名 | `T5` |
| 分类 | `multi-transfer` · 多笔归集 |
| 用户 | `U10003` |
| 金额 / 产品 | `5000` / `PRODUCT_A` |
| 脚本确认 | `yes;yes;yes;yes` |
| 期望终态 | `COLLECTION_SUCCESS` |

U10003 目标 5000，推荐方案需两笔转账全部确认后成功

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-05
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T5
```
