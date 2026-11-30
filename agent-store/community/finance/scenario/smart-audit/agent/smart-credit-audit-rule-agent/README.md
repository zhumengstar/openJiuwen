# smart-credit-audit-rule-agent - 规则审核工作流资产

openJiuwen 智能体平台智能信贷审核场景的**规则审核工作流**可导入资产。基于预设规则对个人信贷材料进行审核，输出审核结论。

## 目录结构

```
smart-credit-audit-rule-agent/
├── smart-credit-audit-rule-agent.jsonl   # 规则审核工作流 + 模型与提供方声明，共 5 个资源
└── README.md
```

## 资产清单

### smart-credit-audit-rule-agent.jsonl

**规则审核工作流**（level 1，`规则审核_All_file`）及其依赖的模型与提供方声明，共 5 个资源。

| 角色 | 资源类型 | 关键资源（resource_name / description） |
|---|---|---|
| 主工作流 | `workflow` (level 1) | `规则审核_All_file` — 基于规则，进行个人信贷审核 |
| 模型 | `model` | `qwen3-32b`、`Qwen/Qwen3-30B-A3B-Thinking-2507` |
| 提供方 | `provider` | `云端模型服务`、`示例模型服务` |

## 导入顺序建议

1. 先导入本 `.jsonl`（建立工作流拓扑 + 模型 / 提供方声明）
2. 在平台中重新绑定 `云端模型服务` / `示例模型服务` 提供方的 API Key（资产中为空值）
3. 关联 `Qwen/Qwen3-30B-A3B-Thinking-2507` 等模型的部署

## 安全说明

- 已通过 harness-gate-scan 静态扫描：Gate 规则 0 失败；PII 无 error / warning 级命中
- 身份证号等 C2 级 PII 已脱敏掩码（保留前 3 末 4）
- `auth_info` 中的 `API Key` 字段为空值 `""`，无密钥泄露

## 导入后配置

参见上级目录 [README](../README.md#导入后需手动恢复的配置)。
