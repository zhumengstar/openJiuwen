# testcase-03 — 拒绝首笔后更改方案

| 项 | 值 |
|----|-----|
| 别名 | `T3` |
| 分类 | `transfer-recovery` · 转账拒绝与方案变更 |
| 用户 | `U10001` |
| 金额 / 产品 | `10000` / `PRODUCT_A` |
| 脚本确认 | `yes;plan1;no;change;yes;yes` |
| 期望终态 | `COLLECTION_SUCCESS` |

拒绝推荐方案首笔 → TRANSFER_RECOVERY → change → 备选方案成功；拒绝话术仅 1 次

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-03
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T3
```
