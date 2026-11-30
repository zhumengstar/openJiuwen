# 资金归集工作流 · 分支梳理（fund-collection）

> **范围**：仅归集，**无购买执行**；成功时输出 Handoff。  
> **代码基准**：`scripts/runtime/agent.py`（交互语义对齐 `agent-core-java`）  
> **完整需求（分支+日志）**：[docs/资金归集Skill开发需求文档.md](../docs/资金归集Skill开发需求文档.md) §5 / §10  
> **相关**：[hitl-confirmations.md](hitl-confirmations.md)、[terminal-states.json](terminal-states.json)、[openjiuwen-capabilities.md](openjiuwen-capabilities.md)

---

## 1. 逻辑节点链（Python 编排）

```
start → check_wealth_balance → trigger_collection(COLLECTION_PROMPT)
     → fetch_bank_cards → check_card_balances
     → [amount_adjustment] → collection_plan(PLAN)
     → aggregate_funds(TRANSFER / TRANSFER_RECOVERY)
     → final_result → handoff
```

| 逻辑 nodeId | confirmType | 说明 |
|-------------|-------------|------|
| `trigger_collection` | `COLLECTION_PROMPT` | 理财不足，询问是否从银行卡归集 |
| `amount_adjustment` | `AMOUNT_ADJUSTMENT` | 可用资金总额不足，修改购买金额（**最多 2 次**） |
| `collection_plan` | `PLAN` | 选择归集方案 / 暂不归集 |
| `aggregate_funds` | `TRANSFER` / `TRANSFER_RECOVERY` | 逐笔转账；多笔拒绝且仍缺 → 恢复追问 |

---

## 2. 演示默认数据（客户甲 · U10001 · 3 卡）

| 项 | 值 |
|----|-----|
| 理财余额 | 5000 |
| 目标金额 | 10000（缺口 **5000**） |
| 卡1 | 3000 |
| 卡2 | 2000 |
| 卡3 | 8000 |

**初始方案：**

| 索引 | 内容 |
|------|------|
| plan0（推荐） | 卡3 转 5000 |
| plan1 | 卡2 2000 + 卡1 3000 |

---

## 3. 总览流程图

```mermaid
flowchart TD
    A[输入: amount + productId] --> B{意图/槽位}
    B -->|非法金额/无产品/闲聊| R1[REPLY_ONLY]
    B -->|缺槽位| R2[追问 reply]
    B -->|齐备| C[check_wealth_balance]

    C --> D{理财余额 ≥ 目标?}
    D -->|是| S1[COLLECTION_SUCCESS + Handoff]
    D -->|否| CP[COLLECTION_PROMPT]

    CP --> CP1{用户}
    CP1 -->|no/暂不归集| C1[COLLECTION_CANCELLED]
    CP1 -->|yes| G[GET_MYALLCARD_INFO + 逐卡余额]

    G --> H{可归集凑足目标?}
    H -->|否，总可用 < 目标| AA[AMOUNT_ADJUSTMENT]
    H -->|否，卡总和 < gap| F1[COLLECTION_FAILED]
    H -->|是| I[PLAN]

    AA --> AA1{用户}
    AA1 -->|no| C1
    AA1 -->|输入新金额| AA2{校验}
    AA2 -->|非法| AA
    AA2 -->|合法| AA3{改后仍不足?}
    AA3 -->|理财已够| S1b[COLLECTION_SUCCESS 无需归集]
    AA3 -->|总可用够| I
    AA3 -->|仍不足且次数 < 2| AA
    AA3 -->|仍不足且次数 = 2| F2[COLLECTION_FAILED 修改次数用尽]

    I --> I1{用户选方案}
    I1 -->|no| C1
    I1 -->|yes/plan1/plan2| J[TRANSFER 循环]

    J --> K{本笔转账}
    K -->|yes| L[QUICK_TRANSFER]
    K -->|no| M{多笔且剩余计划 < 仍缺?}

    M -->|否| N[跳过该笔]
    M -->|是| O[TRANSFER_RECOVERY]

    O --> O1{用户}
    O1 -->|cancel| C1
    O1 -->|change| P1[排除已拒卡，全卡重出 PLAN]
    P1 --> P2{够?}
    P2 -->|否| F1
    P2 -->|是| I

    L --> J
    N --> J

    J -->|完成| Q{余额 ≥ 目标?}
    Q -->|否| F1
    Q -->|是| S2[COLLECTION_SUCCESS + Handoff]
```

---

## 4. 分支明细

### 4.1 意图层（CLI / 宿主入口）

| 分支 | 条件 | 终态 / 行为 |
|------|------|-------------|
| 闲聊 | 无购买意图 | `REPLY_ONLY`：该功能尚不支持 |
| 金额非法 | `< min` 或 `> max` 或无法解析 | `REPLY_ONLY`：起步金额话术；**已识别产品则保留产品槽位** |
| 无此产品 | 产品不在 `resources/data/products.json` | `REPLY_ONLY`：此产品无法进行受理… |
| 缺槽位 | 仅产品或仅金额 | 追问 reply，跨轮累积 |
| 齐备 | 产品 + 合法金额 | 进入 `check_wealth_balance` |

**验收**：意图相关单测 + CLI `买1块产品A` → 提示改金额且保留产品A槽位。

---

### 4.2 余额充足（跳过归集）

**条件**：`wealthBalance >= targetAmount`

| 步骤 | 用户可见 | 终态 |
|------|----------|------|
| 无 HITL | 「理财账户余额充足，无需从银行卡归集。」 | `COLLECTION_SUCCESS` |
| Handoff | `collectionSuccess=true` | — |

**验收**：T2（客户乙 U10002，理财 12000，目标 10000）

---

### 4.3 COLLECTION_PROMPT（是否归集）

**条件**：理财余额 < 目标金额

| 用户回答 | 结果 |
|----------|------|
| `yes` / 确认 / 是 | 查名下全卡 → 进入 §4.4 或 §4.5 |
| `no` / 暂不归集 / 取消 | `COLLECTION_CANCELLED` |

**验收**：T5

---

### 4.4 可用资金不足 · AMOUNT_ADJUSTMENT

**条件**：`total_available_funds(理财 + 全部卡) < targetAmount`（在已确认归集、已拉卡之后）

与 §4.5「卡总和 < gap」区分：前者总资金不够买这么多，后者是 gap 凑不出（无可行 plan）。

| 用户行为 | 结果 |
|----------|------|
| `no` | `COLLECTION_CANCELLED` |
| 输入非法金额 | 停留 `AMOUNT_ADJUSTMENT`，不消耗修改次数 |
| 输入合法新金额 | `amount_modify_count += 1` |
| 改后理财已够 | `COLLECTION_SUCCESS`（无需归集） |
| 改后总可用够 | 重新 `PLAN` |
| 改后仍不足且 `count < 2` | 再次 `AMOUNT_ADJUSTMENT` |
| 改后仍不足且 `count = 2` | `COLLECTION_FAILED`，`failureReason=INSUFFICIENT_FUNDS` |

**配置**：`scripts/runtime/config.py` → `MAX_AMOUNT_MODIFICATIONS = 2`

**验收**：T6（一次修改成功）、T7（两次修改后失败）

---

### 4.5 余额不足 · 无可行归集方案

**条件**：`can_satisfy_purchase` 为 false 且非 §4.4（或 `build_plans` 返回空）

| 终态 | 话术要点 |
|------|----------|
| `COLLECTION_FAILED` | 名下银行卡暂无可归集资金… |

---

### 4.6 PLAN 取消

| 用户回答 | 结果 |
|----------|------|
| `no` / 暂不归集 | `COLLECTION_CANCELLED` |

**验收**：T4

---

### 4.7 TRANSFER 拒绝与 TRANSFER_RECOVERY

**条件**（同时满足才进入 RECOVERY）：

1. 当前为多笔方案
2. 用户拒绝本笔（`no`）
3. 剩余计划转账金额 **<** 仍缺金额（`stillNeeded`）

| 用户选择 | 结果 |
|----------|------|
| `change` / 更改方案 | 排除已拒卡，从**全部可用卡**重出 `PLAN` |
| `cancel` / 彻底取消 | `COLLECTION_CANCELLED` |

**单笔方案拒绝**：不进入 RECOVERY，跳过该笔或最终 `COLLECTION_FAILED`

**拒绝话术**：「您已拒绝从{卡}转账。」**每 leg 仅一次**（`rejection_announced`）

**验收**：T3（plan1 拒卡2 → change → 卡3 单笔）

---

### 4.8 归集完成

| 终态 | Handoff |
|------|---------|
| `COLLECTION_SUCCESS` | `handoffState` 含 userId、productId、targetAmount（`xxxx.xx元`）、finalWealthBalance、collectionSuccess |

转账成功后更新卡余额快照；完成行打印「已归集 / 转账笔数 / 理财余额」。

**验收**：T1、T8–T10

---

## 5. 已知约束

| # | 说明 | 状态 |
|---|------|------|
| 1 | 拒绝话术重放重复 | `rejection_announced` 去重 |
| 2 | 槽位跨轮 | `conversationId` + `userId` 双键 |
| 3 | call_versatile 与直连 REST | `VersatileMockAdapter` / 生产 HTTP 双模式 |
| 4 | 金额格式 | 展示与 JSON 统一 `xxxx.xx元` |
