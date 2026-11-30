# mobile-bank-1.0 - 手机银行 v1.0 智能体资产

openJiuwen 智能体平台手机银行场景 v1.0 版本的可导入资产，包含主控多智能体、转账汇款主流工作流及意图测试工作流。

## 目录结构

```
mobile-bank-1.0/
├── Multi-agent_手机银行-Agent-智能助理管家_1.0版本.jsonl   # 多智能体主控 + 子工作流集合
├── workflow_手机银行转账汇款-主流_1.0版本.jsonl            # 转账汇款主流工作流（含子工作流）
├── workflow_微调模型意图测试工作流_1.0版本.jsonl           # 意图识别测试工作流
└── README.md
```

## 资产清单

### Multi-agent_手机银行-Agent-智能助理管家_1.0版本.jsonl

手机银行场景的**多智能体主控**资产，包含 1 个主控 + 多个转账汇款子工作流 + 模型与提供方声明，共 25 个资源。

| 角色 | 资源类型 | 关键资源（resource_name / description） |
|---|---|---|
| 主控 | `controller` (level 1) | `手机银行-Agent-智能助理管家` — 手机银行智能助理管家主控制器 |
| 子主控 | `controller` (level 2) | `手机银行-Agent-转账` — 转账汇款 Agent |
| 闲聊 | `workflow` | `chatwlk` — 手机银行闲聊工作流 |
| 主控制器 | `workflow` | `maincontroller` / `maincontroller_1` — 意图识别 |
| 转账前处理 | `workflow` | `ctrlAgent4Trans_3_1_1_3_1_1_2` — 转账汇款前处理 |
| 交互意图识别 | `workflow` | `ctrlAgent4Trans_3_1_1_3_1_1_2_1_1` — 交互意图识别 |
| 校验付款卡 | `workflow` | `PaymentCardCheckWorkflow_2_1_1_2` — 校验付款卡 |
| 校验金额 | `workflow` | `RemittanceAmountProcessingWorkflow_1_1` — 境内汇款校验金额 |
| 参数校验 | `workflow` | `MobileBankingTransferTransactionCheck0527_1_1_1` — 境内汇款参数校验 |
| 校验收款人 | `workflow` | `Recipientlnputworkflow_1_1` — 境内汇款校验收款人 |
| 汇款确认 | `workflow` | `RemittanceConfirmationWorkflow_1_1_1_1_1` — 汇款确认 |
| 客户信息治理 | `workflow` | `aaa` — 转账汇款客户信息治理 |
| 对象提取 | `workflow` | `sjyh` — 手机银行对象提取节点 |
| 提参后处理 | `workflow` | `mobile_bank_after` — 提参后处理 |
| 多路检索工具 | `tool` | `mutl_retrieval` |
| 模型 | `model` | `示例大模型A`、`示例大模型C` |
| 提供方 | `provider` | `云端模型服务`、`import-default` |

### workflow_手机银行转账汇款-主流_1.0版本.jsonl

**转账汇款主流工作流**（level 1）及其依赖的子工作流集合，共 16 个资源。是 `Multi-agent_*.jsonl` 中转账链路的独立可导入版本，便于单独验证转账流程。

- 主工作流：`手机银行转账汇款-主流`（`手机银行转账汇款优化-对象提取版本`）
- 包含与主控资产相同的转账子工作流（前处理 / 意图识别 / 校验 / 汇款确认）

### workflow_微调模型意图测试工作流_1.0版本.jsonl

**意图识别测试工作流**（level 1），用于验证微调模型的意图分类效果，共 3 个资源。

- 主工作流：`微调模型意图测试工作流`（`意图测试工作流`）
- 依赖模型：`示例大模型A`

## 导入顺序建议

1. 先导入 `Multi-agent_手机银行-Agent-智能助理管家_1.0版本.jsonl`（建立主控 + 完整子工作流拓扑）
2. 按需导入 `workflow_手机银行转账汇款-主流_1.0版本.jsonl`（独立验证转账链路）
3. 按需导入 `workflow_微调模型意图测试工作流_1.0版本.jsonl`（测试意图识别）

## 导入后配置

参见上级目录 [README](../README.md#导入后需手动恢复的配置)。
