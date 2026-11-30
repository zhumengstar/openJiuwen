# openJiuwen 交互机制（权威来源：agent-core-java）

> **Skill 开发必须以 `agent-core-java` 为准**，不要只对照 `fund-consolidation`。  
> `fund-consolidation` 是社区参考实现；其中的 `ChatResponse` / `pageCards` / `confirmCards` 是**接入层适配**，不是 openJiuwen 内核契约。

---

## 1. 内核契约（agent-core-java）

源码路径（仓库根 `agent-core-java/src/main/java/`）：

| 能力 | 类 | 说明 |
|------|-----|------|
| 触发人机中断 | `com.openjiuwen.core.session.NodeSessionApi#interact(Object value)` | 节点内调用；`value` 为**任意 Object**（String、Map 等） |
| 中断输出 | `com.openjiuwen.core.session.interaction.WorkflowInteraction` | 写出 `OutputSchema(type=interaction)`，payload 为 `InteractionOutput` |
| 中断载荷 | `com.openjiuwen.core.session.interaction.InteractionOutput` | 仅两字段：`id`（节点/可执行体 ID）、`value`（即 `interact()` 传入值） |
| 工作流状态 | `com.openjiuwen.core.workflow.WorkflowExecutionState` | `INPUT_REQUIRED` / `COMPLETED` / `ERROR` |
| 同步返回 | `com.openjiuwen.core.workflow.Workflow#invoke` | 遇中断返回 `WorkflowOutput(state=INPUT_REQUIRED, result=List<OutputSchema>)` |
| 恢复执行 | `com.openjiuwen.core.session.interaction.InteractiveInput` | `update(nodeId, answer)` 或首轮 `new InteractiveInput(rawAnswer)` |
| 断点 | `com.openjiuwen.core.session.checkpointer.Checkpointer` | 恢复时重放被中断节点（见系统测试 `WorkflowInterruptSystemTest`） |
| 流式侧信道 | `NodeSessionApi#writeStream` / `writeCustomStream` | 非中断类输出走 output stream，与 interaction chunk 并列收集 |

**内核中没有**：`pageCards`、`confirmCards`、`ChatResponse`、`workflowStatus`、`confirmType`、`messageCards`。  
这些字段在 `agent-core-java` 全仓 **grep 无匹配**，属于上层应用/Skill 自行定义的 HTTP 或前端协议。

### 1.1 一次中断的时序（内核视角）

```
节点 session.interact(payload)
  → WorkflowInteraction 写出 OutputSchema(INTERACTION, InteractionOutput(nodeId, payload))
  → 抛出 GraphInterrupt
  → Workflow.invoke 返回 INPUT_REQUIRED + interaction chunks

调用方 InteractiveInput.update(nodeId, userAnswer)
  → 再次 invoke
  → Checkpointer 从断点恢复；被中断节点重放，interact 消费历史答案后继续
```

### 1.2 interact 的 value 放什么？

**内核不规定结构**。Skill 自行约定。  
`fund-consolidation` 使用 `WorkflowInteract.payload(confirmType, guidance, cards, plans)` 生成 `Map`，作为 `interact(value)` 的载荷——这是 **Skill 层约定**，不是 core API。

---

## 2. fund-consolidation 在 core 之上的适配层

| 层级 | 组件 | 职责 |
|------|------|------|
| Skill 节点 | `CollectionPlanStep` / `AggregateFundsStep` | 调用 `session.interact(WorkflowInteract.payload(...))` |
| Skill 运行器 | `InteractiveWorkflowRunner` | 解析 `INPUT_REQUIRED` 结果中的 `InteractionOutput`，提取 `PendingConfirm` |
| HTTP 接入 | `ChatOrchestratorService` + `ChatResponse` | 将 `PendingConfirm` 映射为 `confirmCards[]`；将 messageCards 增量映射为 `pageCards[]` |
| 前端 | `web/App.vue` + `normalizeMessage.js` | 渲染 `pageCards`；`confirmCards[0]` 驱动操作卡与 `/confirm` |

### 2.1 与内核的一致性（已核实）

`fund-consolidation` **正确使用了** openJiuwen 内核机制：

- ✅ `session.interact()` 触发 `INPUT_REQUIRED`
- ✅ 从 `OutputSchema` + `InteractionOutput` 解析 `nodeId` 与 `value`
- ✅ `InteractiveInput.update(nodeId, answer)` 恢复
- ✅ interact 载荷中的 `cards` 由 Runner **合并进 `pageCards`**，**不**写入 `confirmCards`（对齐 `ChatResponse.ConfirmCard` 五字段）

### 2.2 属于适配层、非内核的部分

- `confirmCards` / `pageCards` 拆分与增量 `takeNewCards`
- `workflowStatus` 枚举名 `WAITING_CONFIRM`（Runner 自定义，对应 core 的 `INPUT_REQUIRED`）
- `assistantMessage` / `REPLY_ONLY`（`ChatOrchestratorService` 意图阶段）
- `messageCards` 侧信道（`FundConsolidationContext`，避免重放重复展示）

---

## 3. fund-collection（Python）应对齐什么

本 Skill 为 Python 参考运行时 + Versatile 桥接，**不嵌入** openJiuwen Java 引擎，但语义须与内核一致：

| 内核概念 | Python 对应 |
|----------|-------------|
| `interact(payload)` | `build_interact_payload()` + `WaitingConfirm.interact` |
| `InteractionOutput(id, value)` | `confirmCards[0].nodeId` + interact 载荷（value 部分） |
| `INPUT_REQUIRED` | `workflowStatus=WAITING_CONFIRM` |
| `InteractiveInput.update(nodeId, answer)` | `continue_conversation(conversationId, answer)` |
| output stream 增量 | `state.take_new_page_cards()` |
| interact 内 `cards` | `merge_page_cards_delta()` 合并进当次 `pageCards` |

实现文件：`scripts/runtime/workflow_events.py`、`scripts/runtime/state.py`、`scripts/runtime/agent.py`。  
Java VersatileClient 与宿主能力映射见 [openjiuwen-capabilities.md](openjiuwen-capabilities.md)。

**HTTP 若对接手机银行**：`collection-output-schema-v1.json` 的 `ChatResponse` 形状可沿用 `fund-consolidation` 接入层惯例，但文档与代码注释应标明其为 **HTTP 适配层**，权威交互语义以本文 §1 为准。

---

## 4. 开发检查清单

- [ ] 中断由「等待用户输入」触发，恢复时按 `nodeId` 回填答案
- [ ] `interact` 载荷结构在 Skill `resources/contracts/` 有文档（confirmType / guidance / cards / plans）
- [ ] 仅展示一次的话术/卡片：放 interact `cards` 或显式去重状态（重放安全）
- [ ] 不把 `pageCards` 字段当作 openJiuwen 内核 API 向 core 提需求
- [ ] 引用源码时写清 `agent-core-java` 类路径，而非仅写 `fund-consolidation`

---

## 5. 延伸阅读（仓库内）

- `agent-core-java/.../WorkflowInterruptSystemTest.java` — 端到端中断/恢复
- `agent-core-java/.../WorkflowInteractionTest.java` — interact 写出 InteractionOutput
- `agent-core-java/.../WorkflowEventHandler.java` — Controller 层 `TaskStatus.INPUT_REQUIRED`
- `fund-consolidation/.../InteractiveWorkflowRunner.java` — HTTP 适配参考（非权威）
