# 验收用例目录（testcase-NN）

> 表驱动验收场景的**权威落盘**。历史别名 `T1`–`T10` 仍可用。
>
> 机器可读：各目录下 `case.json`；聚合索引见 [`../scenarios.json`](../scenarios.json)。

## 按编号

| 编号 | 别名 | 分类 | 标题 | 期望 |
|------|------|------|------|------|
| [testcase-01](testcase-01/) | T1 | `happy-path` | 推荐方案单笔归集 | `COLLECTION_SUCCESS` |
| [testcase-02](testcase-02/) | T2 | `sufficient-balance` | 余额充足无需归集 | `COLLECTION_SUCCESS` |
| [testcase-03](testcase-03/) | T3 | `transfer-recovery` | 拒绝首笔后更改方案 | `COLLECTION_SUCCESS` |
| [testcase-04](testcase-04/) | T4 | `cancel` | PLAN 暂不归集 | `COLLECTION_CANCELLED` |
| [testcase-05](testcase-05/) | T5 | `multi-transfer` | 客户丙两笔归集 | `COLLECTION_SUCCESS` |
| [testcase-06](testcase-06/) | T6 | `cancel` | 拒绝第二笔后彻底取消 | `COLLECTION_CANCELLED` |
| [testcase-07](testcase-07/) | T7 | `failure` | 更改方案后仍不足 | `COLLECTION_FAILED` |
| [testcase-08](testcase-08/) | T8 | `multi-transfer` | 备选两笔全部确认 | `COLLECTION_SUCCESS` |
| [testcase-09](testcase-09/) | T9 | `amount-adjust` | 可用资金不足后修改金额并成功 | `COLLECTION_SUCCESS` |
| [testcase-10](testcase-10/) | T10 | `amount-adjust` | 修改购买金额 2 次仍不足 | `COLLECTION_FAILED` |

## 按分类

### Happy Path（推荐方案成功） (`happy-path`)

- [testcase-01](testcase-01/)（T1）— 推荐方案单笔归集

### 余额充足（无 HITL） (`sufficient-balance`)

- [testcase-02](testcase-02/)（T2）— 余额充足无需归集

### 转账拒绝与方案变更 (`transfer-recovery`)

- [testcase-03](testcase-03/)（T3）— 拒绝首笔后更改方案

### 用户取消 (`cancel`)

- [testcase-04](testcase-04/)（T4）— PLAN 暂不归集
- [testcase-06](testcase-06/)（T6）— 拒绝第二笔后彻底取消

### 多笔归集 (`multi-transfer`)

- [testcase-05](testcase-05/)（T5）— 客户丙两笔归集
- [testcase-08](testcase-08/)（T8）— 备选两笔全部确认

### 归集失败 (`failure`)

- [testcase-07](testcase-07/)（T7）— 更改方案后仍不足

### 购买金额调整 (`amount-adjust`)

- [testcase-09](testcase-09/)（T9）— 可用资金不足后修改金额并成功
- [testcase-10](testcase-10/)（T10）— 修改购买金额 2 次仍不足

## 一键跑单条

```powershell
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-01
python tests/e2e/interactive/cli_confirm_loop.py --scenario T1
```
