# testcase-07 — 更改方案后仍不足

| 项 | 值 |
|----|-----|
| 别名 | `T7` |
| 分类 | `failure` · 归集失败 |
| 用户 | `U10003` |
| 金额 / 产品 | `5000` / `PRODUCT_A` |
| 脚本确认 | `yes;plan1;no;change` |
| 期望终态 | `COLLECTION_FAILED` |

U10003 拒绝后 change，仍无法凑齐 → COLLECTION_FAILED

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-07
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T7
```
