# IntentAgent Builder 0.1.1 部署说明

本文是 `0.1.1` 的当前部署入口。该版本已通过目标仓库 CI/CD 门禁，待创建发布标签；它交付
Intent Ingestion、Data Factory、Intent Agent Developer、Orchestrator、Evaluation 和 WebUI
组成的六模块闭环。

`0.1.0` 的验证记录仍保留在[历史 Release Archive](../releases/0.1.0/README.md)，但不能用来
描述本版的 Orchestrator、Evaluation 或 WebUI 能力。

## 1. 支持范围与边界

| 模块 | 当前入口 | 详细说明 |
| --- | --- | --- |
| Intent Ingestion | `python -m deployment intent-ingestion --config <yaml>` | [使用指南](../guides/intent-ingestion-usage.md) |
| Data Factory | `python -m data_factory --serve-a2a --config <yaml>` | [使用指南](../guides/data-factory-usage.md) |
| Intent Agent Developer | `python -m deployment intent-agent-developer --config <yaml>` | [使用指南](../guides/intent-agent-developer-usage.md) |
| Orchestrator | `python -m orchestrator --config <yaml>` | [L1 架构](../architecture/intent-agent-orchestrator/L1-architecture.md) |
| Evaluation | `python -m evaluation_agent --config <yaml>` | [L1 架构](../architecture/evaluation-agent/L1-architecture.md) |
| WebUI | `python -m webui --config <yaml>` | [WebUI L1](../architecture/webui/L1-architecture.md) / [L2](../architecture/webui/L2-architecture.md) |

本版只承诺单标签、闭集 Intent 分类。OOD / `NO_MATCH`、多机 Workspace Service、跨机器会话数据面、
知识准备管理、容器化、多实例、容量、P95 性能和 Linux/macOS 验证不在本版已验证范围。

## 2. 安装

在 Builder 工作区中先安装 Base，再安装 Intent Builder 及六模块所需 extra：

```powershell
cd community/finance/workshop/builder
python -m pip install -e ".\\base"
python -m pip install -e ".\\intent-agent-builder[test,runtime,data-factory,orchestrator,evaluation,webui]"
```

运行环境要求 Python `>=3.11.4,<3.14`，并使用项目锁定的 `openjiuwen==0.1.16` 兼容组合。

## 3. 配置与安全边界

每个进程入口都需要其对应的 YAML 部署配置。模型地址、凭据、证书、工作区根目录和监听地址仅可
通过环境变量或受控部署配置注入；不得写入源码、示例、日志、Agent Message 或生成产物。

WebUI 只与 Orchestrator 的受信会话入口交互，不直接调用专业 Agent。Data Factory、Orchestrator
和 Evaluation 的 A2A/AgentApp 边界、健康检查和会话语义以各自架构文档为准。具体配置字段和
部署前检查由 `--config <yaml>` 指定的受控配置负责；不要把测试夹具当作生产部署模板。

## 4. 启动与复验

按上表启动需要的模块。每个服务只应使用受控环境中唯一的监听地址、持久化状态目录和工作区根目录。
启动后先验证健康状态，再通过受信入口执行最小调用；WebUI 通过 Orchestrator 驱动完整流程。

发布前验证事实、未执行项和临时风险例外见：

- [0.1.1 发布检查清单](../releases/0.1.1/checklist.md)；
- [0.1.1 Release Notes](../releases/0.1.1/README.md)；
- [Finance Builder 联合 Release Notes](../../../RELEASE_NOTES.md)。

## 5. 已知限制

- Evaluation 的 A2A RPC 不可用时，只能降级调用已预留的 AgentApp 通道；
- 本版不启用 MCP OAuth Proxy、OpenAPI Provider，也不接受用户可控的 MCP/OpenAPI 端点或配置；
- 受控发布实验数据、逐样本运行快照、日志和机构专有材料不随源码或制品分发；
- 发布标签创建前，本文描述的是通过门禁、待标签的版本，而不是已发布制品。
