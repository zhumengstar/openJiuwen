# smart-credit-audit-integration-of-recording-and-review-agent - 录审一体工作流资产

openJiuwen 智能体平台智能信贷审核场景的**录审一体工作流**可导入资产。将多模态文档解析（OCR）、规则审核与大模型审核串联，实现信贷材料的录审一体处理。

## 目录结构

```
smart-credit-audit-integration-of-recording-and-review-agent/
├── smart-credit-audit-integration-of-recording-and-review-agent.jsonl   # 录审一体工作流 + 模型与提供方声明，共 6 个资源
└── README.md
```

## 资产清单

### smart-credit-audit-integration-of-recording-and-review-agent.jsonl

**录审一体工作流**（level 1）及其依赖的模型与提供方声明，共 6 个资源。

| 角色 | 资源类型 | 关键资源（resource_name / description） |
|---|---|---|
| 主工作流 | `workflow` (level 1) | `录审一体工作流` — 录审一体 |
| 模型 | `model` | `Qwen/Qwen3-30B-A3B-Instruct-2507`、`DeepSeek-R1`、`Qwen/Qwen3-VL-32B-Instruct`（多模态文档解析） |
| 提供方 | `provider` | `示例模型服务`、`import-default` |

## 导入顺序建议

1. 先导入本 `.jsonl`（建立工作流拓扑 + 模型 / 提供方声明）
2. 在平台中重新绑定 `示例模型服务` 等提供方的 API Key（资产中为空值）
3. 关联多模态模型 `Qwen/Qwen3-VL-32B-Instruct` 的部署，用于证件 / 财报等文档解析节点

## 安全说明

- 已通过 harness-gate-scan 静态扫描：Gate 规则 438 项检查 0 失败；PII 无 error / warning 级命中
- 身份证号等 C2 级 PII 已脱敏掩码（保留前 3 末 4）
- `auth_info` 中的 `API Key` 字段为空值 `""`，无密钥泄露

## 导入后配置

参见上级目录 [README](../README.md#导入后需手动恢复的配置)。
