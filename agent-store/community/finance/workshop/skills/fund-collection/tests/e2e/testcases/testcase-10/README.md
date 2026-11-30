# testcase-10 — 修改购买金额 2 次仍不足

| 项 | 值 |
|----|-----|
| 别名 | `T10` |
| 分类 | `amount-adjust` · 购买金额调整 |
| 用户 | `U10001` |
| 金额 / 产品 | `20000` / `PRODUCT_A` |
| 脚本确认 | `yes;19000;19500` |
| 期望终态 | `COLLECTION_FAILED` |

改金额两次仍不够 → COLLECTION_FAILED / INSUFFICIENT_FUNDS

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-10
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T10
```
