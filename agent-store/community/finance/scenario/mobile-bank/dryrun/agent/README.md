# agent - openJiuwen 智能体平台 DryRun 资产

本目录存放 [openJiuwen](https://gitcode.com/openJiuwen) 智能体平台** DryRun 演示环境**专用的可导入工作流与多智能体资产（`.jsonl` 格式）。

与正式资产 [`../../agent/`](../../agent/)（场景 agent 实现目录）的区别：

- **独立 `resource_id`**：DryRun 版本使用全新的资源 ID，避免与正式环境冲突，可在 DryRun 工作空间独立导入与迭代
- **DryRun 专用子工作流**：包含 `direct_intention`（转账直达意图）、`kehuhuaxiang`（客户画像）、`transfercontroller`（转账主控）等仅在 DryRun 中验证的子工作流

## 目录结构

```
agent/
├── mobile-bank-1.0/     # v1.0 DryRun 资产（主控多智能体 + 转账汇款主流工作流）
├── mobile-bank-2.0/     # v2.0 DryRun 资产（意图 2.0 主控多智能体）
└── README.md
```

## 资产清单

| 子目录 | 文件 | 资源数 | 说明 |
|---|---|---|---|
| `mobile-bank-1.0/` | `Multi-agent_手机银行-Agent-智能助理管家_DryRun版本.jsonl` | 24 | 手机银行智能助理管家主控 + 转账链路子工作流集合 |
| `mobile-bank-1.0/` | `workflow_手机银行转账汇款-主流_DryRun版本.jsonl` | 16 | 转账汇款主流工作流（独立可导入版本） |
| `mobile-bank-2.0/` | `Multi-agent_手机银行-Agent-智能助理管家_意图2_0版本_DryRun版本.jsonl` | 26 | 意图 2.0 版本主控 + 三路召回 + 转账意图识别子工作流集合 |

## 资源类型

| `resource_type` | `resource_level` | 说明 |
|---|---|---|
| `controller` | 1 | 多智能体主控（顶层入口） |
| `workflow` | 1 / 2 | 单工作流（level 1 为顶层工作流，level 2 为子工作流） |
| `tool` | 2 | 工具节点（如 `示例混合检索工具` 混合检索数据库） |
| `model` | - | 模型集成声明（`示例大模型A` 等） |
| `provider` | - | 模型服务提供方（`云端模型服务`、`import-default`） |


## 导入后需配置的字段

以下字段导入后需在 agent-studio 中重新配置：

- `workspace_id` / `project_id` / `domain_id`：需重新关联到 DryRun 工作空间
- `service_key` 中的 `integration_id`：需重新绑定模型集成（保留 `integration::<模型名>` 结构）
- `system_prompt` / 业务 `template_content`：需参照内部文档恢复业务 prompt
- `model_deployment_id` 等模型部署引用：若目标环境无对应部署需手动重选模型

## 子目录说明

- [`mobile-bank-1.0/`](./mobile-bank-1.0/) — v1.0 DryRun 资产，主控多智能体 + 转账汇款主流工作流
- [`mobile-bank-2.0/`](./mobile-bank-2.0/) — v2.0 DryRun 资产，意图 2.0 主控多智能体（含三路召回混合检索）

详细资产清单见各子目录 README。
