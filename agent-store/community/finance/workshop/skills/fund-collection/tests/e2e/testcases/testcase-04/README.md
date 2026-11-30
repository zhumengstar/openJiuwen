# testcase-04 — PLAN 暂不归集

| 项 | 值 |
|----|-----|
| 别名 | `T4` |
| 分类 | `cancel` · 用户取消 |
| 用户 | `U10001` |
| 金额 / 产品 | `10000` / `PRODUCT_A` |
| 脚本确认 | `yes;no` |
| 期望终态 | `COLLECTION_CANCELLED` |

方案确认阶段选 no → COLLECTION_CANCELLED，无 Handoff

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-04
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T4
```
