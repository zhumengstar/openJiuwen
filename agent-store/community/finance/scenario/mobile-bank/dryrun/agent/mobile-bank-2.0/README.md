# mobile-bank-2.0 (DryRun) - 手机银行 v2.0 DryRun 资产

openJiuwen 智能体平台手机银行场景 v2.0 版本的 **DryRun 演示资产**，引入意图 2.0 主控与三路召回混合检索能力，用于 DryRun 环境联调与功能验证。

## 目录结构

```
mobile-bank-2.0/
├── Multi-agent_手机银行-Agent-智能助理管家_意图2_0版本_DryRun版本.jsonl   # 意图 2.0 主控多智能体（26 资源）
└── README.md
```

## 资产清单

### Multi-agent_手机银行-Agent-智能助理管家_意图2_0版本_DryRun版本.jsonl

手机银行场景 v2.0 的 **DryRun 多智能体主控**资产，整合意图 2.0 主控、三路召回混合检索与转账意图识别子工作流，共 26 个资源。

| 角色 | 资源类型 | 关键资源（resource_name / description） |
|---|---|---|
| 主控 | `controller` (level 1) | `手机银行-Agent-智能助理管家_意图2_0版本` — 手机银行智能助理管家主控制器 |
| 子主控 | `controller` (level 2) | `手机银行-Agent-转账_意图2_0版本` — 转账汇款 Agent |
| 三路召回引擎 | `workflow` | `duoluzhaohuihunhejiansuo-sanluzhaohui` — 混合检索意图引擎 |
| 主控意图识别 | `workflow` | `Demo_W_zhukong_yitushibie2_0` — 主控制器意图识别工作流 |
| 转账意图识别 | `workflow` | `shoujiyinhang-zhuanzhang-yitushibie2_0` — 转账汇款意图识别工作流 |
| 转账直达意图 | `workflow` | `direct_intention` — 转账直达意图-对象提取 |
| 客户画像 | `workflow` | `kehuhuaxiang` — 通过客户画像识别客户转账意图 |
| 转账前处理 | `workflow` | `ctrlAgent4Trans_3_1_1_3_1_1_2` — 转账汇款前处理 |
| 交互意图识别 | `workflow` | `ctrlAgent4Trans_3_1_1_3_1_1_2_1` — 交互意图识别 |
| 校验付款卡 | `workflow` | `PaymentCardCheckWorkflow_2_1_1_2` — 校验付款卡 |
| 校验金额 | `workflow` | `RemittanceAmountProcessingWorkflow_1_1` — 境内汇款校验金额 |
| 参数校验 | `workflow` | `MobileBankingTransferTransactionCheck0527_1_1_1` — 境内汇款参数校验 |
| 校验收款人 | `workflow` | `Recipientlnputworkflow_1_1` — 境内汇款校验收款人 |
| 汇款确认 | `workflow` | `RemittanceConfirmationWorkflow_1_1_1_1_1` — 汇款确认 |
| 客户信息治理 | `workflow` | `aaa` — 转账汇款客户信息治理 |
| 对象提取 | `workflow` | `sjyh` — 手机银行对象提取节点 |
| 提参后处理 | `workflow` | `mobile_bank_after` — 提参后处理 |
| 主流工作流 | `workflow` | `mobile_bank_test` — 手机银行转账汇款优化-对象提取版本 |
| 闲聊 | `workflow` | `chatwlk` — 手机银行闲聊工作流 |
| 提示工作流 | `workflow` | `tips` / `tips_1` |
| 混合检索工具 | `tool` | `示例混合检索工具` |
| 模型 | `model` | `示例大模型A` |
| 提供方 | `provider` | `云端模型服务`、`import-default` |


## 导入说明

直接导入 `Multi-agent_手机银行-Agent-智能助理管家_意图2_0版本_DryRun版本.jsonl` 即可建立完整的 v2.0 DryRun 拓扑。无需分步导入。

## 导入后配置

参见上级目录 [README](../README.md#导入后需手动恢复的配置)。
