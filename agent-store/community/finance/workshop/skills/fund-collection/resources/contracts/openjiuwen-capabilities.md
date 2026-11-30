# openJiuwen 仓能力说明（fund-collection 对接）

> 本文说明本 Skill **调用 openJiuwen 生态哪些能力**、宿主如何挂载、与 Python 参考运行时的对应关系。  
> 交互内核语义以 [openjiuwen-interaction.md](openjiuwen-interaction.md)（agent-core-java）为准。  
> **低码桥接权威**：宿主内部 Java `VersatileClient`（内部组件路径不入库），见 [command-codes.md](command-codes.md)。

---

## 1. 能力总览

```mermaid
flowchart LR
    subgraph Host["宿主 Agent / 编排层"]
        RS[registerSkill]
        RF[readFile]
        VC[VersatileClient Java]
        WR[Workflow Runner]
    end

    subgraph Skill["fund-collection"]
        SM[SKILL.md + resources/]
        RT[scripts/runtime 可选]
    end

    subgraph LowCode["低码 / Java 工作流"]
        VA[VersatileAdapter]
        CMD[GET_* / QUICK_TRANSFER]
    end

    RS --> SM
    RF --> SM
    WR -->|interact / INPUT_REQUIRED| SM
    VC --> VA --> CMD
    RT -.->|参考实现| WR
    RT -.->|Mock 自测| VA
```

| 层级 | openJiuwen / 仓库组件 | 本 Skill 如何使用 |
|------|----------------------|-------------------|
| **Skill 注册** | `agent.registerSkill(path)` | 契约包解压到 `skills/fund-collection/` |
| **契约读取** | Agent `readFile` 工具 | 读 `SKILL.md`、`resources/contracts/*.md`、`resources/data/*.json`、`resources/schemas/*.json` |
| **人机中断** | `agent-core-java` `NodeSessionApi#interact` | 5 类 HITL：`COLLECTION_PROMPT` / `AMOUNT_ADJUSTMENT` / `PLAN` / `TRANSFER` / `TRANSFER_RECOVERY` |
| **工作流恢复** | `InteractiveInput.update(nodeId, answer)` | 对应 Python `FundCollectionAgent.continue_conversation()` |
| **低码桥接（生产）** | `VersatileClient`（Java） | 账户查询、转账；见 §3 |
| **响应归一化** | `scripts/normalize_result.py` | 可选；对 Versatile 原始响应做 `data`/`pageData` 归一化 |
| **参考编排** | `fund-consolidation` Java Workflow | 交互语义对齐；本 Skill **无 PURCHASE**，成功输出 Handoff |

---

## 2. 仓库内源码索引

| 能力 | 仓库路径 | 说明 |
|------|----------|------|
| **Versatile Java 客户端（生产权威）** | 宿主内部组件（路径与类名不入库） | HTTP + SSE |
| Versatile 运行时接入 | 宿主内部组件（类名不入库） | 运行时调度入口 |
| Versatile 适配指南 | 宿主侧内部文档 | 配置与对接说明 |
| 内核中断 API | `agent-core-java/.../NodeSessionApi.java` | `interact(value)` → `INPUT_REQUIRED` |
| 中断恢复 | `agent-core-java/.../InteractiveInput.java` | `update(nodeId, answer)` |
| HTTP 适配参考 | `fund-consolidation/.../InteractiveWorkflowRunner.java` | `WAITING_CONFIRM` / `confirmCards` 映射（非内核契约） |
| Python Mock 客户端 | `scripts/runtime/call_versatile_client.py` | **仅** pytest/CLI 自测；非生产 |
| Python 参考运行时 | `scripts/runtime/agent.py` 等 | 完整包自带；契约包可选引入 |

> **已删除作为权威的引用**：`agent-store/community/EDPAgent/tool/call_versatile.py`（Python 工具）。本 Skill 生产路径基于 **Java VersatileClient**，与该 Python 工具无直接依赖。

---

## 3. Versatile 调用链

本 Skill **所有账户操作**须经 Java `VersatileClient`（或宿主等价 HTTP），禁止 LLM 直接编造余额或执行转账。完整包自测可用 Python Mock。

```
[生产] 宿主编排 / Java Workflow
  → VersatileClient (宿主内部实现)
    → VersatileAdapter HTTP/SSE → 低码工作流
    → 可选 normalize_result.py

[自测] FundCollectionAgent (scripts/runtime/agent.py)
  → AccountAdapter (scripts/runtime/adapter.py)
    → CallVersatileClient.invoke() (scripts/runtime/call_versatile_client.py)  # Mock
      → scripts/normalize_result.py
```

### 3.1 指令与参数

| 业务步骤 | command | query_intent | normalize 脚本 |
|----------|---------|--------------|----------------|
| 理财尾号 → 全卡号 | `GET_MYCARD_NO` | `Query_Account` / `查询账户余额` | `--cmd GET_MYCARD_NO` |
| 名下全部银行卡 | `GET_MYALLCARD_INFO` | `Query_Account` | `--cmd GET_MYALLCARD_INFO` |
| 按卡号查余额 | `GET_ACCOUNT_BALANCE` | `Query_Account` | `--cmd GET_ACCOUNT_BALANCE` |
| 卡 → 理财转账 | `QUICK_TRANSFER` | `Quick_Transfer` / `快速转账` | `--cmd QUICK_TRANSFER` |

完整映射：[command-codes.md](command-codes.md)。

### 3.2 宿主 HTTP / 工具入参形状（与低码约定）

```json
{
  "query_intent": "查询账户余额",
  "query_description": "GET_ACCOUNT_BALANCE userId=U10001 accountType=WEALTH",
  "query_response_analysis_scripts": "python scripts/normalize_result.py --cmd GET_ACCOUNT_BALANCE"
}
```

生产侧由 Java `VersatileClient` 发起 REST/SSE；若宿主仍暴露 Function Calling，参数形状可与上表对齐。`query_response_analysis_scripts` 在响应返回后由宿主执行，产出 `data` + `pageData` 供编排层消费。

### 3.3 本 Skill 不使用的指令

| 指令 | 原因 |
|------|------|
| `GET_MYCARD_INFO`（绑定卡列表） | 理财仅一张卡，直接 `GET_MYCARD_NO` + `GET_ACCOUNT_BALANCE` |
| `PURCHASEINVEST` | 归集成功后 Handoff 至下游购买 Skill |

---

## 4. HITL 与 openJiuwen 内核映射

| 内核（agent-core-java） | Python 参考（scripts/runtime/） | HTTP 适配（可选） |
|-------------------------|----------------------------------|-------------------|
| `session.interact(payload)` | `build_interact_payload()` + `WaitingConfirm` | `confirmCards[0]` |
| `InteractionOutput(id, value)` | `nodeId` + interact 载荷 | `confirmType` / `guidanceText` / `plans` |
| `WorkflowExecutionState.INPUT_REQUIRED` | `workflowStatus=WAITING_CONFIRM` | 同左 |
| `InteractiveInput.update(nodeId, answer)` | `continue_conversation(id, answer)` | `POST /confirm` |
| output stream 增量 | `state.take_new_page_cards()` | `pageCards[]` |

5 类 confirmType 载荷结构：[hitl-confirmations.md](hitl-confirmations.md)。

---

## 5. 两种部署形态与能力依赖

### 5.1 完整包（自测）

| 依赖 | 来源 |
|------|------|
| Python 3.11+ | 宿主环境 |
| pytest | `pip install pytest` |
| Versatile | **内置 Mock**（`CallVersatileClient`），无需真实服务 |
| openJiuwen Java | **不需要** |
| Agent registerSkill | **不需要** |

验证：`python -m pytest tests/unit -q` + `python tests/fund_collection_cli_test.py --script "..."`。

### 5.2 契约包（宿主生产）

| 依赖 | 宿主须提供 |
|------|------------|
| `agent.registerSkill` | openJiuwen Agent SDK |
| `readFile` | Agent 系统工具 |
| **Java `VersatileClient`** 或等价 HTTP | 接 VersatileAdapter / 低码 |
| Workflow Runner | 实现 interact / INPUT_REQUIRED 循环 |
| `normalize_result.py` | 随 Skill 包部署，可选回调执行 |

可选：引入 `scripts/runtime/` 作为已验证编排器，由宿主 HTTP 层包装 `start_conversation` / `continue_conversation`。

---

## 6. Handoff 与下游 Skill

归集成功（`COLLECTION_SUCCESS`）时输出 Handoff，字段见 `SKILL.md`。下游购买 Skill 通过宿主编排接收 `handoffState`，**不再**调用本 Skill 的转账指令。

---

## 7. 对接检查清单

- [ ] `registerSkill` 路径目录名 = `fund-collection`
- [ ] Agent 具备 `readFile`，能读 `resources/contracts/workflow-branches.md`
- [ ] Java `VersatileClient` 已映射 4 条指令 + normalize 脚本路径正确
- [ ] HITL 恢复按 `nodeId` 回填，支持 5 类 confirmType
- [ ] 方案生成走确定性逻辑（`scripts/runtime/strategy.py` 或宿主等价），非 LLM 编造
- [ ] 金额展示统一 `xxxx.xx元`；JSON Handoff 字段同格式
- [ ] 完整包自测：见 [资金归集Skill测试和部署指导文档.md](../../docs/资金归集Skill测试和部署指导文档.md) §6（51 pytest + T1–T10）
