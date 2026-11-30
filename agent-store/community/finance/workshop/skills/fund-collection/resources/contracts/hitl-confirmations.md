# 人机确认（HITL）— fund-collection

> **openJiuwen 内核机制**见 [openjiuwen-interaction.md](openjiuwen-interaction.md)（权威：`agent-core-java`）。  
> **完整分支**见 [workflow-branches.md](workflow-branches.md)。  
> **本 Skill 不含 PURCHASE 确认**；归集完成后输出 Handoff。

## COLLECTION_PROMPT — 是否进行归集

余额不足、查完理财账户可用余额后触发（理财账户仅对应一张卡，**不展示绑定卡列表**）。

| 项 | 值 |
|----|-----|
| nodeId | `trigger_collection` |
| confirmType | `COLLECTION_PROMPT` |

| answer | 含义 |
|--------|------|
| `yes` | 确认归集 → `GET_MYALLCARD_INFO` + 逐卡查余额 → PLAN |
| `no` | 暂不归集 → `COLLECTION_CANCELLED` |

## PLAN — 选择归集方案

| 项 | 值 |
|----|-----|
| nodeId | `collection_plan`（首次）；拒绝后重选在 `aggregate_funds` 内 |
| confirmType | `PLAN` |
| 操作卡标题 | 请选择资金归集方案 |

| answer | 含义 |
|--------|------|
| `yes` | 采纳推荐方案（plan0） |
| `plan1` | 备选方案 1 |
| `plan2` | 备选方案 2 |
| `no` | 暂不归集 → `COLLECTION_CANCELLED` |

## TRANSFER — 单笔转账确认

| 项 | 值 |
|----|-----|
| nodeId | `aggregate_funds` |
| confirmType | `TRANSFER` |

**规则**：转一笔确认一笔。

| answer | 含义 |
|--------|------|
| `yes` | 执行本笔 `QUICK_TRANSFER` |
| `no` | 拒绝本笔；满足 [workflow-branches.md §4.3](workflow-branches.md#43-transfer-拒绝与-transfer_recovery) 则进入 **TRANSFER_RECOVERY**，否则跳过该笔继续 |

**禁止**：拒绝话术重复播报（每 leg 仅一次）。

## TRANSFER_RECOVERY — 拒绝后追问

| 项 | 值 |
|----|-----|
| nodeId | `aggregate_funds` |
| confirmType | `TRANSFER_RECOVERY` |
| 操作卡标题 | 归集方案调整 |

| answer | 含义 |
|--------|------|
| `change` | 基于**全部可用银行卡**（排除已拒卡）重新 PLAN |
| `cancel` | 彻底取消 → `COLLECTION_CANCELLED` |

**不触发**：单笔方案拒绝；或拒绝后剩余计划金额仍 ≥ 仍缺金额。

## AMOUNT_ADJUSTMENT — 修改购买金额

查完全部银行卡后，若「理财余额 + 名下银行卡可用余额」仍不足以覆盖购买金额，进入本确认（**最多修改 2 次**）。

| 项 | 值 |
|----|-----|
| nodeId | `amount_adjustment` |
| confirmType | `AMOUNT_ADJUSTMENT` |

| answer | 含义 |
|--------|------|
| 有效金额（如 `15000`、`15000元`） | 更新 `targetAmount` 并重新校验；充足则进入 PLAN，理财已足则直接成功 |
| `cancel` / `no` | 取消归集 → `COLLECTION_CANCELLED` |

连续 2 次修改后仍不足 → `COLLECTION_FAILED`（`INSUFFICIENT_FUNDS`）。

## 中断恢复约束

- 对齐 `agent-core-java`：`session.interact(payload)` 触发 `INPUT_REQUIRED`；恢复时 `InteractiveInput.update(nodeId, answer)`（见 [openjiuwen-interaction.md](openjiuwen-interaction.md)）
- 引擎重放被中断节点时，引导语应通过 interact 载荷或 `rejectionAnnounced` 类状态避免重复
- 一次用户路径可能连续：`TRANSFER` → `TRANSFER_RECOVERY` → `PLAN` → `TRANSFER`…
