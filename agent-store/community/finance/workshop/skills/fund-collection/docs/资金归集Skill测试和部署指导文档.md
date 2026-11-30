# 资金归集 Skill 测试和部署指导文档

| 文档属性 | 值 |
|----------|-----|
| 文档编号 | FUND-COLLECTION-TEST-DEPLOY-v1.0 |
| 当前版本 | **1.0.0** |
| skill-id | `fund-collection` |

## 修订历史

| 版本 | 日期 | 说明 |
|------|------|------|
| 1.0.0 | 2026-07-14 | 定稿：统一部署与测试入口；演示用户/产品；T1–T10；SKILL.md 渐进披露；Java VersatileClient |

---

> **本文档为部署与测试的唯一入口**：打包、两种场景、目录说明、演示数据、pytest、CLI、T1–T10。

---

## 1. 两种使用场景

| 场景 | 打包 Profile | 产物 | 适用方 |
|------|--------------|------|--------|
| **A. 完整包 · 自测验收** | `Full`（默认） | `dist/*-full-*.zip` | 开发/QA：解压即可跑 pytest 与 CLI |
| **B. 契约包 · 宿主对接** | `Contract` | `dist/*-contract-*.zip` | 生产宿主：SKILL + resources + examples |

```powershell
cd community/finance/workshop/skills/fund-collection

# 完整包（默认）
.\scripts\package-skill.ps1

# 契约包
.\scripts\package-skill.ps1 -Profile Contract -Version 1.0.0
```

**前置**：Python 3.11+；跑单测需 `pip install pytest`。生产低码调用使用 **Java `VersatileClient`**（见需求文档 §1.4 / `command-codes.md`）。

---

## 2. 目录结构与分层

### 2.1 打包分层

| 层级 | 内容 | 位置 | 完整包 | 契约包 |
|------|------|------|--------|--------|
| **L1 契约** | `SKILL.md`（Agent 渐进披露）+ `resources/` + `examples/` + `metadata.json` | 根 / resources | ✅ | ✅ |
| **L2 工具脚本** | 归一化、打包 | `scripts/` | ✅ | ✅（仅 normalize） |
| **L3 参考运行时** | Python 编排 + Mock Versatile | `scripts/runtime/` | ✅ | ❌ |
| **L4 测试与文档** | pytest、CLI、需求 | `tests/`（含 CLI 入口）、`docs/` | ✅ | ❌ |

### 2.2 完整包目录树

```text
fund-collection/
├── SKILL.md / metadata.json / CHANGELOG.md / README.md
├── examples/                 # 标准 I/O 示例
├── resources/
│   ├── config.yaml
│   ├── contracts/            # HITL、分支、指令、能力说明
│   ├── schemas/              # 输入输出 JSON Schema
│   └── data/                 # demo-users.json、products.json
├── scripts/
│   ├── normalize_result.py
│   ├── package-skill.ps1
│   └── runtime/              # Python 参考运行时
├── tests/
│   ├── fund_collection_cli_test.py  # CLI 自测入口
│   ├── unit/ / interactive/ / e2e/
│   └── logs/                # CLI/pytest 运行 trace（.gitignore）
└── docs/                     # 开发需求、部署指导（人读）
```

### 2.3 契约包目录树

```text
__YOUR_PROJECT__/skills/fund-collection/
├── SKILL.md / metadata.json
├── examples/
├── resources/
└── scripts/normalize_result.py
```

### 2.4 scripts/runtime/ 模块一览

| 文件 | 功能 |
|------|------|
| **agent.py** | 编排核心：HITL 状态机、5 类 confirm、Handoff |
| **strategy.py** | 确定性归集方案、资金总额校验 |
| **state.py** | 会话状态、Handoff 序列化 |
| **models.py** | BankCard / Plan / HandoffState / WaitingConfirm |
| **adapter.py** | 账户适配 |
| **call_versatile_client.py** | **Mock** Versatile HTTP（自测；生产用 Java VersatileClient） |
| **mock_store.py** | 演示账本（resources/data） |
| **response_formats.py** | pageCards JSON |
| **workflow_events.py** | WAITING_CONFIRM / COMPLETED |
| **intent.py** | CLI 规则意图 |
| **config.py** | URL、指令码、金额修改次数上限 |
| **money_format.py** | `xxxx.xx元` |
| **trace_log.py** | tests/logs/ |
| **conversation_id.py** / **paths.py** | 会话 ID / SKILL_ROOT |

### 2.5 tests/ 验收路径

| 路径 | 功能 |
|------|------|
| `tests/unit/*.py` | pytest 单测（用例即测试函数 / parametrize） |
| `tests/e2e/test_scenarios.py` | 端到端 pytest（testcase-01…10） |
| `tests/e2e/testcases/testcase-NN/` | 验收用例权威落盘（别名 T1–T10） |
| `tests/e2e/scenarios.json` | 聚合索引 |
| `tests/e2e/interactive/cli_chat_loop.py` | 自然语言 HITL（由 tests/fund_collection_cli_test.py 调用） |
| `tests/e2e/interactive/cli_confirm_loop.py` | 表驱动 CLI |
| `tests/conftest.py` | 将 skill 根、`scripts/`、`e2e/` 加入 sys.path |

运行产物 `tests/logs/`、`.pytest_cache/`、`dist/` 已写入 `.gitignore`。

> **说明**：`SKILL.md` 按 Anthropic Agent Skills 渐进披露约定撰写（L1 元数据触发 + L2 执行指令 + L3 按需读 `resources/`）。**安装、打包、pytest、CLI 只写在本文档与 README，不写进 SKILL.md。**

---

## 3. 测试演示数据（用户与产品）

数据来源：`resources/data/demo-users.json`、`resources/data/products.json`。完整包与契约包均含 `resources/data/`；Mock 运行时与 CLI 默认读取这些文件。

### 3.1 演示用户

默认用户：**U10001（客户甲）**。CLI 通过 `--user` 切换。

| userId | 姓名 | 理财余额 | 银行卡 | 总可用资金 | 典型用途 |
|--------|------|----------|--------|------------|----------|
| **U10001** | 客户甲 | 5000.00元 | 卡1 3000 / 卡2 2000 / 卡3 8000 | **18000.00元** | T1/T3/T4/T6/T8/T9/T10；缺口归集、拒绝重选、金额修改 |
| **U10002** | 客户乙 | 12000.00元 | 卡1 5000 / 卡2 3000 | **20000.00元** | T2 余额充足，无 HITL |
| **U10003** | 客户丙 | 2000.00元 | 卡1 1500 / 卡2 1500 | **5000.00元** | T5 两笔归集；T7 更改方案后仍不足 |

**U10001 卡明细**（理财尾号 ****，全卡号 00000000****0000000）：

| 卡 | 尾号 | 余额 |
|----|------|------|
| 卡1 | 0000 | 3000.00元 |
| 卡2 | 0000 | 2000.00元 |
| 卡3 | 0000 | 8000.00元 |

**U10001 + 目标 10000 元**时的初始方案：plan0 卡3 转 5000（推荐）；plan1 卡2 2000 + 卡1 3000。

### 3.2 可售产品

| productId | 名称 | 风险 | 起购金额 | 上限 | 说明 |
|-----------|------|------|----------|------|------|
| **PRODUCT_A** | 产品A | R2 | 100.00元 | 100000.00元 | 短期稳健；**T1–T10 默认产品** |
| PRODUCT_B | 产品B | R1 | 1000.00元 | 100000.00元 | 30 天封闭；槽位累积 CLI 示例 |
| PRODUCT_C | 产品C | R2 | 100.00元 | 100000.00元 | 灵活申赎 |
| PRODUCT_D | 产品D | R3 | 5000.00元 | 100000.00元 | 黄金主题 |

CLI 默认：`--product PRODUCT_A`。自然语言可说「产品A」「产品B」等，由 `scripts/runtime/intent.py` 规则解析。

---

## 4. 场景 A：完整包 · 部署与测试

完整包自带 **Mock 账本**（`resources/data/demo-users.json`）与 **Mock Versatile**（`scripts/runtime/call_versatile_client.py`），无需真实 Versatile 或 openJiuwen Java 引擎。

### 4.1 单元测试（L1 · pytest）

```bash
cd fund-collection
python -m pytest tests/unit -q
python -m pytest tests/e2e -q
# 详细：python -m pytest tests/unit tests/e2e -v
```

预期：**51 passed**。

| 测试文件 | 覆盖内容 |
|----------|----------|
| `test_strategy.py` | 方案生成、余额比较、拒绝卡排除 |
| `test_adapter.py` | Mock 适配器、call_versatile 归一化 |
| `test_agent.py` | 编排主流程、T9/T10 表驱动 |
| `test_state.py` | 会话状态、Handoff 序列化 |
| `test_workflow_events.py` | `WAITING_CONFIRM` / `COMPLETED` 载荷 |
| `test_intent.py` / `test_intent_invalid_amount.py` | 意图、槽位累积、非法金额话术 |
| `test_amount_parse.py` | 金额解析 |
| `test_money_format.py` | `xxxx.xx元` 格式 |
| `test_versatile_flow.py` | Versatile 全链路 Mock |
| `test_conversation_id.py` | 会话 ID |

路径配置：`tests/conftest.py` 将 skill 根目录加入 `sys.path`，测试统一 `from runtime.*` 导入。

### 4.2 CLI 交互测试（L3 · 推荐验收）

#### 自然语言全链路

```bash
python tests/fund_collection_cli_test.py --user U10001
# 等价：python tests/e2e/interactive/cli_chat_loop.py --user U10001
```

示例会话（U10001，买 10000 元产品A）：

```text
您 > 我要买10000元产品A产品
助手 > 已收到您的请求，正在为您处理。
--- [COLLECTION_PROMPT] ---
您 > yes
--- [PLAN] ---
您 > yes
--- [TRANSFER] ---
您 > yes
=== 完成: COLLECTION_SUCCESS ===
```

#### 非交互脚本

```bash
python tests/fund_collection_cli_test.py --user U10001 --script "我要买10000元产品A产品;yes;yes;yes"
```

#### 表驱动（跳过意图层）

```bash
# 自定义用户/金额/产品
python tests/e2e/interactive/cli_confirm_loop.py --user U10001 --amount 10000 --product PRODUCT_A

# 跑验收场景（推荐编号）
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-01

# 别名 T1–T10 仍可用
python tests/e2e/interactive/cli_confirm_loop.py --scenario T3
```

#### CLI 参数

| 参数 | 说明 | 默认 |
|------|------|------|
| `--user` | 演示用户 userId（§3.1） | U10001 |
| `--amount` | 目标金额（`cli_confirm_loop`） | 10000 |
| `--product` | productId（§3.2） | PRODUCT_A |
| `--scenario` | `testcase-01`…`10` 或别名 `T1`…`T10`，读 `tests/e2e/testcases/` | — |
| `--script` | 分号分隔输入序列（`tests/fund_collection_cli_test.py`） | — |
| `--quiet-trace` | call_versatile trace 仅写日志 | false |
| `--conversation-id` | 固定会话 ID | 自动生成 |

#### 交互循环逻辑

```text
loop:
  1. 首次：意图解析 → agent.start()；否则 agent.continue(conversation_id, answer)
  2. workflowStatus == WAITING_CONFIRM → 打印 confirmType / guidance / plans，等待输入
  3. workflowStatus == COMPLETED → 打印 resultStatus、Handoff、归集摘要，退出 0
  4. FAILED → 打印 error，退出 1
```

日志：`tests/logs/<conversationId>.log`；stderr 实时打印 Versatile 入参/出参（`--quiet-trace` 关闭 stderr）。

#### 槽位累积（手动 CLI，非表驱动 T9/T10）

在 `tests/fund_collection_cli_test.py` 交互模式下分两轮输入，验证跨轮补全：

| 用例 | 第 1 轮 | 第 2 轮 | 预期 |
|------|---------|---------|------|
| 先金额后产品 | `我要买6000元理财产品` | `产品B` | 进入归集，不重复问金额 |
| 先产品后金额 | `产品B` | `6000元` | 进入归集，不重复问产品 |

单测覆盖：`tests/unit/test_intent.py::test_slot_accumulation_amount_then_product`。

### 4.3 表驱动验收场景（L2 · testcase-01…10 / T1–T10）

权威落盘：`tests/e2e/testcases/testcase-NN/case.json`（索引见 [`tests/e2e/testcases/README.md`](../tests/e2e/testcases/README.md)）。一键执行：

```bash
python tests/e2e/interactive/cli_confirm_loop.py --scenario testcase-01
# … testcase-02 … testcase-10
# 或别名 T1 … T10
```

| ID | 用户 | 金额 | 产品 | 确认序列 | 预期 resultStatus | 关键断言 |
|----|------|------|------|----------|-------------------|----------|
| T1 | U10001 | 10000 | PRODUCT_A | `yes;yes;yes` | `COLLECTION_SUCCESS` | plan0 卡3 转 5000；Handoff |
| T2 | U10002 | 10000 | PRODUCT_A | （无） | `COLLECTION_SUCCESS` | 无 HITL，`needed=false` |
| T3 | U10001 | 10000 | PRODUCT_A | `yes;plan1;no;change;yes;yes` | `COLLECTION_SUCCESS` | TRANSFER_RECOVERY；拒绝话术仅 1 次 |
| T4 | U10001 | 10000 | PRODUCT_A | `yes;no` | `COLLECTION_CANCELLED` | PLAN 取消 |
| T5 | U10003 | 5000 | PRODUCT_A | `yes;yes;yes;yes` | `COLLECTION_SUCCESS` | 两笔转账，`transferCount≥2` |
| T6 | U10001 | 10000 | PRODUCT_A | `yes;plan1;yes;no;cancel` | `COLLECTION_CANCELLED` | 第二笔拒绝后 recovery 取消 |
| T7 | U10003 | 5000 | PRODUCT_A | `yes;plan1;no;change` | `COLLECTION_FAILED` | 更改方案后仍不足 |
| T8 | U10001 | 10000 | PRODUCT_A | `yes;plan1;yes;yes` | `COLLECTION_SUCCESS` | 两笔全部确认 |
| T9 | U10001 | 20000 | PRODUCT_A | `yes;10000;yes;yes` | `COLLECTION_SUCCESS` | `AMOUNT_ADJUSTMENT` 改至 10000 后归集成功 |
| T10 | U10001 | 20000 | PRODUCT_A | `yes;19000;19500` | `COLLECTION_FAILED` | 修改 2 次仍不足，`INSUFFICIENT_FUNDS` |

#### T1 详细步骤（Happy path）

前置：U10001，理财 5000，目标 10000，产品产品A。

| 步 | 用户输入 | 系统 |
|----|----------|------|
| 1 | 启动 | `COLLECTION_PROMPT` |
| 2 | `yes` | `PLAN`：plan0 卡3 5000 |
| 3 | `yes` | `TRANSFER` 卡3 |
| 4 | `yes` | `COLLECTION_SUCCESS`，Handoff `targetAmount=10000.00元` |

#### T3 详细步骤（拒绝 → 更改方案）

| 步 | 输入 | 预期 |
|----|------|------|
| 1 | `yes` → `plan1` | TRANSFER 卡2 |
| 2 | `no` | 「您已拒绝从卡2转账。」+ `TRANSFER_RECOVERY` |
| 3 | `change` | 新 PLAN（如卡3 5000） |
| 4 | `yes` → `yes` | `COLLECTION_SUCCESS` |

**禁止**：步骤 3 之后再次出现「您已拒绝从卡2转账。」

---

## 5. 场景 B：契约包 · 宿主部署

### 5.1 注册 Skill

```java
agent.registerSkill(skillsRoot.resolve("fund-collection").toString());
```

### 5.2 宿主前置能力

| 能力 | 说明 |
|------|------|
| `readFile` | 读 `SKILL.md`、`resources/contracts/` |
| `call_versatile`（或等价 HTTP/MCP） | 低码指令，禁止 LLM 编造余额/转账 |
| 工作流 Runner | `interact()` → `INPUT_REQUIRED`；`InteractiveInput.update(nodeId, answer)` 恢复 |

### 5.3 对接步骤

1. 解压契约包到 `skills/fund-collection/`。
2. `registerSkill` + 确保 Agent 具备 `readFile`。
3. 挂载 call_versatile：`GET_MYCARD_NO` / `GET_MYALLCARD_INFO` / `GET_ACCOUNT_BALANCE` / `QUICK_TRANSFER`；响应经 `scripts/normalize_result.py` 归一化。
4. 实现 HITL 循环（5 类 confirmType，见 `resources/contracts/hitl-confirmations.md`）。
5. `COLLECTION_SUCCESS` 时输出 Handoff 给下游购买 Skill。

openJiuwen 能力映射：[resources/contracts/openjiuwen-capabilities.md](resources/contracts/openjiuwen-capabilities.md)。

### 5.4 宿主冒烟验证

使用 §3 演示用户与产品，在宿主环境验证：

| 测试 | 用户/输入 | 预期 |
|------|-----------|------|
| 正例 | U10001，`我要买10000元产品A` | 进入归集（非「不支持」） |
| 反例 | 任意，`今天天气怎么样` | `REPLY_ONLY` |
| 余额充足 | U10002，10000 元产品A | 无 HITL，`COLLECTION_SUCCESS` + Handoff |

完整回归：在宿主侧重放 §4.3 的 T1–T10（或引入完整包 `scripts/runtime/` 对照）。

### 5.5 可选：引用 Python 参考运行时

```python
from runtime.agent import FundCollectionAgent

agent = FundCollectionAgent(use_mock=False)
result = agent.start_conversation({
    "userId": "U10001",
    "amount": 10000,
    "productId": "PRODUCT_A",
    "conversationId": "conv_xxx",
})
# WAITING_CONFIRM → agent.continue_conversation(conversation_id, user_answer)
```

---

## 6. 验收检查表

### 6.1 自动化（完整包）

- [ ] `python -m pytest tests/unit -q` 通过
- [ ] `python -m pytest tests/e2e -q` 通过
- [ ] `python tests/e2e/interactive/cli_confirm_loop.py --scenario T1` … `T10` 全部通过

### 6.2 业务（两种场景通用）

- [ ] T1 推荐方案单笔 → `COLLECTION_SUCCESS` + Handoff
- [ ] T2 余额充足 → 无 HITL
- [ ] T3 拒绝 → change → 成功；拒绝话术仅 1 次
- [ ] T4 PLAN 取消 → `COLLECTION_CANCELLED`
- [ ] T5 客户丙两笔归集成功
- [ ] T6 recovery 后取消 → `COLLECTION_CANCELLED`
- [ ] T7 更改方案仍不足 → `COLLECTION_FAILED`
- [ ] T8 备选两笔成功
- [ ] T9 金额修改 1 次后归集成功
- [ ] T10 金额修改 2 次仍失败
- [ ] Handoff 含 `userId`、`productId`、`targetAmount`、`collectionSuccess`、`finalWealthBalance`（`xxxx.xx元`）

---

## 7. 相关契约与需求（非部署/测试操作步骤）

| 文档 | 内容 |
|------|------|
| [资金归集Skill开发需求文档.md](./资金归集Skill开发需求文档.md) | 需求定稿：分支全景、HITL、日志打印、openJiuwen 依据 |
| [resources/contracts/workflow-branches.md](../resources/contracts/workflow-branches.md) | 分支树摘要（Agent 按需读） |
| [resources/contracts/hitl-confirmations.md](../resources/contracts/hitl-confirmations.md) | 5 类 HITL 载荷 |
| [resources/contracts/openjiuwen-capabilities.md](../resources/contracts/openjiuwen-capabilities.md) | openJiuwen 仓能力 |
| [resources/contracts/command-codes.md](../resources/contracts/command-codes.md) | 低码指令映射 |
