# testcase-06 — 拒绝第二笔后彻底取消

| 项 | 值 |
|----|-----|
| 别名 | `T6` |
| 分类 | `cancel` · 用户取消 |
| 用户 | `U10001` |
| 金额 / 产品 | `10000` / `PRODUCT_A` |
| 脚本确认 | `yes;plan1;yes;no;cancel` |
| 期望终态 | `COLLECTION_CANCELLED` |

备选方案第二笔拒绝 → recovery 选 cancel → COLLECTION_CANCELLED

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-06
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T6
```
