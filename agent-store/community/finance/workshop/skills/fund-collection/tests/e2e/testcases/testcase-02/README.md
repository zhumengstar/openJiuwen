# testcase-02 — 余额充足无需归集

| 项 | 值 |
|----|-----|
| 别名 | `T2` |
| 分类 | `sufficient-balance` · 余额充足（无 HITL） |
| 用户 | `U10002` |
| 金额 / 产品 | `10000` / `PRODUCT_A` |
| 脚本确认 | `（无）` |
| 期望终态 | `COLLECTION_SUCCESS` |

U10002 理财余额已够，无 HITL，直接 COLLECTION_SUCCESS + Handoff

## 运行

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-02
# 或
python tests/e2e/interactive/cli_confirm_loop.py --scenario T2
```
