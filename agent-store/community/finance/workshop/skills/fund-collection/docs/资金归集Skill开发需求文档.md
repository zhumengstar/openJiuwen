# 资金归集 Skill 开发需求文档

| 文档属性 | 值 |
|----------|-----|
| 文档编号 | FUND-COLLECTION-REQ-v1.0 |
| 当前版本 | **1.0.0** |
| skill-id | `fund-collection` |
| 状态 | 已实现（需求定稿 + 参考运行时可用） |

## 修订历史

| 版本 | 日期 | 作者 | 说明 |
|------|------|------|------|
| 1.0.0 | 2026-07-14 | finance-solution | 定稿：5 类 HITL、AMOUNT_ADJUSTMENT、完整包/契约包、低码对接 Java VersatileClient |

---

> **业务边界**：**仅资金归集**，完成后 Handoff 至下游购买 Skill（本 Skill **不含理财申购**）  
> **编排语言**：Python 3.11+（`scripts/runtime/agent.py` / `strategy.py`，自测参考）  
> **能力依据**：openJiuwen（交互权威 `agent-core-java`；低码 HTTP `VersatileClient`）  
> **社区路径**：`finance/workshop/skills/fund-collection/`

---

## 0. 元信息

| 项 | 值 |
|----|-----|
| skill-id | `fund-collection` |
| 中文名 | 资金归集（低码适配版） |
| 文档/Skill 版本 | **1.0.0** |
| schema_version | 1.0 |
| 交互权威 | `agent-core-java`（`interact` / `INPUT_REQUIRED` / `InteractiveInput`） |
| 低码桥接（生产） | 宿主内部 Java `VersatileClient`（内部组件路径不入库） |
| 低码桥接（自测 Mock） | `scripts/runtime/call_versatile_client.py`（模拟 HTTP，非生产） |
| 单测目标 | ≥ 10 条；当前 **51 passed** |

---
## 1. 背景与目标

### 1.1 痛点

用户购买理财产品时，理财账户余额往往不足，资金分散在多张银行卡中。传统流程需手动查余额、逐笔转账，步骤繁琐、转化率低。

### 1.2 目标

1. **自动归集**：给定目标金额与产品上下文，查询理财余额；不足时从名下银行卡归集  
2. **方案可选**：生成最多 3 种归集方案（最少转账笔数优先）  
3. **逐笔确认**：每笔转账需用户确认  
4. **金额可调**：可用资金总额不足时，允许修改购买金额（最多 2 次）  
5. **可测试**：确定性决策 + pytest + CLI + 表驱动 T1–T10  
6. **标准化加载**：`registerSkill` + `readFile`；`scripts/runtime/` 为可选参考编排  
7. **低码适配**：账户/转账经 **Java VersatileClient** → 低码工作流（自测可用 Python Mock）  

### 1.3 成功标准

- T1–T10 验收场景全部通过  
- Mock 环境归集主路径成功率 ≥ 95%  
- Handoff 仅在 `COLLECTION_SUCCESS` 时输出，且 `collectionSuccess=true`  
- 金额展示与 JSON 字段统一为 `xxxx.xx元`  
- HITL 语义与 `agent-core-java` 中断/恢复契约一致  

### 1.4 openJiuwen 仓能力依据（权威来源）

| 能力 | 仓库 / 组件 | 本 Skill 用法 |
|------|-------------|---------------|
| Skill 注册与契约读取 | `agent-solution` + Agent `readFile` | `registerSkill` → 读 `SKILL.md` / `resources/contracts/` |
| 人机中断 | `agent-core-java`：`NodeSessionApi#interact` | 5 类 HITL（见 §6） |
| 中断载荷 | `agent-core-java`：`InteractionOutput(id, value)` | `nodeId` + Skill 约定 Map（confirmType/guidance/cards/plans） |
| 工作流状态 | `agent-core-java`：`WorkflowExecutionState` | `INPUT_REQUIRED` ↔ 本 Skill `WAITING_CONFIRM` |
| 恢复执行 | `agent-core-java`：`InteractiveInput.update(nodeId, answer)` | `FundCollectionAgent.continue_conversation` |
| 低码桥接（生产） | 宿主内部 Java `VersatileClient`（路径不入库） | 查询/转账禁止 LLM 编造 |
| 低码桥接（自测） | 本 Skill `scripts/runtime/call_versatile_client.py` | Mock HTTP+normalize，仅 CLI/pytest |
| 响应归一化 | 本 Skill `scripts/normalize_result.py` | 可选 analysis scripts |

详细映射见 [resources/contracts/openjiuwen-capabilities.md](../resources/contracts/openjiuwen-capabilities.md)、[resources/contracts/openjiuwen-interaction.md](../resources/contracts/openjiuwen-interaction.md)。

**说明**：HTTP 接入层字段 `pageCards` / `confirmCards` / `workflowStatus` **不是**内核 API，由 Skill/宿主自行约定；内核只保证 `interact` → `INPUT_REQUIRED` → 按 `nodeId` 恢复。

---

## 2. 范围

### 2.1 In Scope

- 意图/槽位：产品 + 金额齐备后进入归集（可跨轮累积）  
- `GET_MYCARD_NO` → `GET_ACCOUNT_BALANCE`（理财）  
- `COLLECTION_PROMPT`：是否从银行卡归集  
- `GET_MYALLCARD_INFO` + 逐卡 `GET_ACCOUNT_BALANCE`  
- `AMOUNT_ADJUSTMENT`：可用资金不足时改购买金额（最多 2 次）  
- 方案生成（≤3）→ `PLAN` → 逐笔 `TRANSFER` → `QUICK_TRANSFER`  
- 多笔拒绝且剩余不足 → `TRANSFER_RECOVERY` → 全卡重规划  
- `COLLECTION_SUCCESS` 时输出 Handoff  
- 拒绝话术每 leg 只播一次（中断重放安全）  
- 金额格式统一 `xxxx.xx元`  

### 2.2 Out of Scope

- **理财购买执行**（申购确认、购买指令）  
- 理财产品推荐  
- 真实银行生产接口（当前 Mock / 可配置切真实 Versatile）  
- 账户绑定关系管理、风控审批  
- 修改 `agent-core-java` / `agent-runtime` 源码  

---

## 3. 架构设计

### 3.1 双层架构

```
┌─────────────────────────────────────────────────────────────┐
│  Agent 调用层：registerSkill + readFile(SKILL.md/resources) │
├─────────────────────────────────────────────────────────────┤
│  Python 编排层：scripts/runtime/agent.py / strategy.py / state.py    │
├─────────────────────────────────────────────────────────────┤
│  桥接层：Java VersatileClient（生产）/ Python Mock（自测） + normalize_result.py │
├─────────────────────────────────────────────────────────────┤
│  低码/Java 执行层：VersatileAdapter → 账户/转账工作流 REST+SSE │
└─────────────────────────────────────────────────────────────┘
```

| 组件 | 职责 |
|------|------|
| LLM（可选） | 意图识别、追问话术 |
| `scripts/runtime/strategy.py` | 缺口计算、方案生成、重选逻辑（确定性） |
| Java VersatileClient / 低码 | 查询、转账执行 |
| **禁止 LLM** | 余额比较、方案排序、Handoff 判定、转账 |

### 3.2 目录与打包

见 [资金归集Skill测试和部署指导文档.md](./资金归集Skill测试和部署指导文档.md) §2（目录结构、分层、scripts/runtime 模块说明）。

---

## 4. 触发与意图

### 4.1 进入本 Skill

同时满足：

- `amount` + `productId`（或解析后的产品名）非空且金额合法  
- 购买/归集意图明确，或上游已带齐字段  

### 4.2 REPLY_ONLY（不启工作流）

| 条件 | 固定回复要点 |
|------|--------------|
| 闲聊、无关 | `该功能尚不支持` |
| 金额非法 | `该产品起步购买金额为{min}，请重新修改购买金额（{lo}~{hi}元）` |
| 产品不在货架 | `此产品无法进行受理，请重新选择产品` |
| 仅缺金额或产品 | 追问缺失项；**金额非法时已识别产品则保留产品槽位** |

### 4.3 槽位累积

- 键：`conversationId` + `userId`  
- 合并：已有字段不被本轮空值覆盖  
- 验收：见 [资金归集Skill测试和部署指导文档.md](./资金归集Skill测试和部署指导文档.md) §4.2  

---

## 5. 业务流程与分支（完整）

> 实现基准：`scripts/runtime/agent.py`。契约摘要亦可对照 [resources/contracts/workflow-branches.md](../resources/contracts/workflow-branches.md)。

### 5.1 逻辑节点链

```
start → check_wealth_balance → trigger_collection(COLLECTION_PROMPT)
     → fetch_bank_cards → check_card_balances
     → [amount_adjustment] → collection_plan(PLAN)
     → aggregate_funds(TRANSFER / TRANSFER_RECOVERY)
     → final_result → handoff
```

| 逻辑 nodeId | confirmType | 说明 |
|-------------|-------------|------|
| `trigger_collection` | `COLLECTION_PROMPT` | 理财不足，是否从银行卡归集 |
| `amount_adjustment` | `AMOUNT_ADJUSTMENT` | 可用资金不足，改购买金额（最多 2 次） |
| `collection_plan` | `PLAN` | 选方案 / 暂不归集 |
| `aggregate_funds` | `TRANSFER` / `TRANSFER_RECOVERY` | 逐笔转账；多笔拒绝且仍缺 → 恢复 |

### 5.2 演示默认数据（U10001）

| 项 | 值 |
|----|-----|
| 理财余额 | 5000.00元 |
| 目标金额 | 10000.00元（缺口 5000.00元） |
| 卡1 / 卡2 / 卡3 | 3000 / 2000 / 8000 |
| plan0（推荐） | 卡3 转 5000 |
| plan1 | 卡2 2000 + 卡1 3000 |

### 5.3 总览流程图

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
    CP1 -->|no| C1[COLLECTION_CANCELLED]
    CP1 -->|yes| G[GET_MYALLCARD_INFO + 逐卡余额]

    G --> H{可归集凑足目标?}
    H -->|总可用 < 目标| AA[AMOUNT_ADJUSTMENT]
    H -->|无可行方案| F1[COLLECTION_FAILED]
    H -->|是| I[PLAN]

    AA --> AA1{用户}
    AA1 -->|no| C1
    AA1 -->|新金额非法| AA
    AA1 -->|合法| AA3{改后仍不足?}
    AA3 -->|理财已够| S1
    AA3 -->|总可用够| I
    AA3 -->|仍不足且次数 < 2| AA
    AA3 -->|仍不足且次数 = 2| F2[COLLECTION_FAILED]

    I --> I1{选方案}
    I1 -->|no| C1
    I1 -->|yes/planN| J[TRANSFER 循环]

    J --> K{本笔}
    K -->|yes| L[QUICK_TRANSFER]
    K -->|no| M{多笔且剩余 < 仍缺?}
    M -->|否| N[跳过]
    M -->|是| O[TRANSFER_RECOVERY]
    O -->|cancel| C1
    O -->|change| I

    L --> J
    N --> J
    J -->|完成| Q{余额 ≥ 目标?}
    Q -->|否| F1
    Q -->|是| S2[COLLECTION_SUCCESS + Handoff]
```

### 5.4 分支明细

#### 5.4.1 意图层

| 分支 | 条件 | 行为 |
|------|------|------|
| 闲聊 | 无购买意图 | `REPLY_ONLY` |
| 金额非法 | 越界或无法解析 | `REPLY_ONLY` + 起步金额话术；保留已识别产品槽位 |
| 无产品 | 不在 `resources/data/products.json` | `REPLY_ONLY` |
| 缺槽位 | 仅产品或仅金额 | 追问，跨轮累积 |
| 齐备 | 产品 + 合法金额 | 进入查理财余额 |

#### 5.4.2 余额充足

`wealthBalance >= targetAmount` → 无 HITL → `COLLECTION_SUCCESS` + Handoff。验收：T2（U10002）。

#### 5.4.3 COLLECTION_PROMPT

理财不足时询问是否归集：`yes` → 拉卡；`no` → `COLLECTION_CANCELLED`。

#### 5.4.4 AMOUNT_ADJUSTMENT

条件：`total_available_funds < targetAmount`（已确认归集且已拉卡）。  
`MAX_AMOUNT_MODIFICATIONS = 2`；非法输入不扣次数；改后理财已够可直接成功；两次仍不足 → `COLLECTION_FAILED` / `INSUFFICIENT_FUNDS`。验收：T9、T10。

#### 5.4.5 无可行方案

`build_plans` 为空或无法凑足 → `COLLECTION_FAILED`。

#### 5.4.6 PLAN

选 `yes`/`planN` → TRANSFER；`no` → `COLLECTION_CANCELLED`（T4）。

#### 5.4.7 TRANSFER / TRANSFER_RECOVERY

同时满足才进 RECOVERY：多笔方案 + 拒绝本笔 + 剩余计划金额 < 仍缺。  
`change` → 排除已拒卡重出 PLAN；`cancel` → `COLLECTION_CANCELLED`。  
拒绝话术每 leg 仅一次。验收：T3。

#### 5.4.8 终态与 Handoff

| resultStatus | Handoff |
|--------------|---------|
| `COLLECTION_SUCCESS` | 有（`collectionSuccess=true`） |
| `COLLECTION_CANCELLED` | 无 |
| `COLLECTION_FAILED` | 无 |

---

## 6. 人机确认（HITL）

对齐 `agent-core-java`：`interact(payload)` → `INPUT_REQUIRED` → `InteractiveInput.update(nodeId, answer)`。  
载荷约定见 [resources/contracts/hitl-confirmations.md](../resources/contracts/hitl-confirmations.md)。

| confirmType | 说明 |
|-------------|------|
| `COLLECTION_PROMPT` | 是否从银行卡归集 |
| `AMOUNT_ADJUSTMENT` | 修改购买金额 |
| `PLAN` | 选方案 / 暂不归集 |
| `TRANSFER` | 逐笔转账确认 |
| `TRANSFER_RECOVERY` | 更改方案 / 彻底取消 |

本 Skill **无购买确认类 HITL**。

---

## 7. 指令码与 Versatile（Java）

见 [resources/contracts/command-codes.md](../resources/contracts/command-codes.md)。

| 步骤 | command |
|------|---------|
| 理财尾号 → 全卡号 | `GET_MYCARD_NO` |
| 名下全部银行卡 | `GET_MYALLCARD_INFO` |
| 查余额 | `GET_ACCOUNT_BALANCE` |
| 卡→理财转账 | `QUICK_TRANSFER` |

生产宿主通过 **Java `VersatileClient`** 发起上述指令；自测 Mock 使用同等 command + `normalize_result.py`。

---

## 8. Handoff 契约

仅 `COLLECTION_SUCCESS`：

```json
{
  "userId": "U10001",
  "productId": "PRODUCT_A",
  "targetAmount": "10000.00元",
  "collectionSuccess": true,
  "finalWealthBalance": "10000.00元",
  "conversationId": "..."
}
```

下游购买由宿主编排路由；本 Skill 不处理购买确认。

---

## 9. 输入/输出 Schema

- 输入：[collection-input-schema-v1.json](../resources/schemas/collection-input-schema-v1.json)  
- 输出：[collection-output-schema-v1.json](../resources/schemas/collection-output-schema-v1.json)  
- 终态：[terminal-states.json](../resources/schemas/terminal-states.json)  

---

## 10. 日志打印要求

> 实现：`scripts/runtime/trace_log.py`；联调入口：`tests/fund_collection_cli_test.py` / `tests/e2e/interactive/cli_chat_loop.py`。

### 10.1 落盘规则

| 项 | 说明 |
|----|------|
| 文件 | `tests/logs/{conversationId}.log`（UTF-8） |
| 双通道 | stderr 一行摘要；完整 JSON 仅写文件 |
| 行格式 | `[ISO时间] [conversationId] [PHASE] message` |

示例：

```text
[2026-07-12T04:13:54.717] [2026071204135409203539530979] [WORKFLOW] start user=U10001 product=PRODUCT_A target=10000.00元
```

### 10.2 阶段（phase）

| phase | 含义 |
|-------|------|
| `SESSION` | 会话生命周期 |
| `USER_INPUT` | 用户输入 |
| `INTENT` | 意图/槽位 |
| `WORKFLOW` | 编排节点 |
| `CALL_VERSATILE:{cmd}` | 工具入参 |
| `VERSATILE_HTTP:{cmd}` | 模拟/真实 REST |
| `VERSATILE_RESPONSE:{cmd}` | 原始回执 |
| `NORMALIZED:{cmd}` | 归一化结果 |
| `ADAPTER` | 适配器摘要 |
| `NORMALIZE_WARN` | 归一化异常回退 |

### 10.3 Versatile 调用打印链

每次账户操作均打印：

```text
CALL_VERSATILE → VERSATILE_HTTP → VERSATILE_RESPONSE → NORMALIZED → ADAPTER
```

（日志前缀沿用历史 `CALL_VERSATILE`；生产对应 Java `VersatileClient`，自测对应 Python Mock。）

查理财：`GET_MYCARD_NO` → `GET_ACCOUNT_BALANCE`。  
确认归集后：`GET_MYALLCARD_INFO` → 逐卡余额 → PLAN → `QUICK_TRANSFER`。

### 10.4 前端/接入层事件（宿主可选）

| 机制 | 字段 | 用途 |
|------|------|------|
| 话术/卡片 | `pageCards[]`（增量） | guidance、余额卡、转账回执 |
| 用户确认 | `confirmCards[]` + `WAITING_CONFIRM` | confirmType / guidance / plans |
| 信息不全 | `REPLY_ONLY` + `assistantMessage` | 槽位追问 |

回执 JSON 形状见 [resources/contracts/response-formats.md](../resources/contracts/response-formats.md)。

### 10.5 CLI

```bash
python tests/fund_collection_cli_test.py --user U10001
python tests/fund_collection_cli_test.py --user U10001 --quiet-trace
python tests/fund_collection_cli_test.py --script "我要买10000元产品A产品;yes;yes;yes"
```

排查：按 `conversationId` 打开 `tests/logs/*.log` → 搜 `VERSATILE_RESPONSE` / `WORKFLOW` / `INTENT`。

---

## 11. 测试方案

见 [资金归集Skill测试和部署指导文档.md](./资金归集Skill测试和部署指导文档.md)：

- §4.1 单元测试（pytest，51 条）  
- §4.2 CLI 交互测试  
- §4.3 表驱动 T1–T10（`tests/e2e/testcases/` + `tests/e2e/test_scenarios.py`）  


---

## 12. 社区提交

见 [docs/PR-checklist.md](PR-checklist.md)。要点：

- 单 Skill 单 PR → `finance` 分支  
- 路径：`finance/workshop/skills/fund-collection/`  
- 不含 `.env`、API Key、`__pycache__/`、`tests/logs/`、`dist/`  

---

## 13. 参考文档（openJiuwen）

| 文档 | 路径 |
|------|------|
| 本 Skill 契约 | `SKILL.md`、`resources/contracts/`、`resources/schemas/` |
| 部署与测试 | [资金归集Skill测试和部署指导文档.md](./资金归集Skill测试和部署指导文档.md) |
| openJiuwen 交互 | [resources/contracts/openjiuwen-interaction.md](../resources/contracts/openjiuwen-interaction.md) |
| openJiuwen 能力 | [resources/contracts/openjiuwen-capabilities.md](../resources/contracts/openjiuwen-capabilities.md) |
| Versatile Java 客户端 | 宿主内部组件（路径不入库） |
| Versatile 适配指南 | 宿主侧内部文档 |
| 内核中断 | `agent-core-java`：`NodeSessionApi`、`InteractiveInput`、`WorkflowExecutionState` |
| 社区贡献 | `agent-solution/CONTRIBUTING.md` |
