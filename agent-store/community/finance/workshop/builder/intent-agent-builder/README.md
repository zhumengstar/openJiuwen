# IntentAgent Builder

| 中文名称 | 意图智能体构建器             |
| ---- | -------------------- |
| 英文名称 | intent-agent-builder |

IntentAgent Builder 是一套用于构造 Intent Agent 的 Agent 工具链。它把意图清单验收、
训练数据准备和 Intent Agent 生成组织为可独立使用、可组合、可验证的能力，降低复杂
意图识别场景的开发和迭代成本。

`0.1.1` 已完成发布范围收口，提供五 Agent 协同构建流程和 WebUI；其正式能力边界是
**单标签、闭集 Intent 分类**。开放域拒识（OOD / `NO_MATCH`）不在本期承诺范围。

## 最新特性

| 模块 | 能力 | 版本/状态 |
| --- | --- | --- |
| Intent Ingestion Agent（意图定义） | 验收已分层的 Intent 清单，检查 Layer 结构和语义冲突，并在人工修订后重新验收 | `0.1.1` |
| Data Factory Agent（数据工厂） | 合成候选样本，执行数据质检、去重、工作区交付和 A2A 协同 | `0.1.1` |
| Intent Agent Developer（Agent 开发） | 生成 Router 配置和可独立部署的 Intent Agent 产物 | `0.1.1` |
| Intent Agent Orchestrator（流程编排） | 按任务状态动态组合和调用核心 Agent | `0.1.1` |
| Evaluation Agent（Agent 测试与分析） | 以冻结规则评测候选，并输出结论和问题归因 | `0.1.1` |
| WebUI | 创建 Builder Session、提交自然语言任务并查看过程与结果 | `0.1.1` |

本版能力边界与已知限制见 [Finance Builder Release Notes](../RELEASE_NOTES.md)
与 [0.1.1 Release Notes](./docs/releases/0.1.1/README.md)。

## Quickstart

### 1. 准备环境

```powershell
cd community/finance/workshop/builder/intent-agent-builder
conda create -n intent-agent-builder-001 python=3.11 -y
conda activate intent-agent-builder-001
python -m pip install -e ".[test,runtime,data-factory,orchestrator,evaluation]"
```

核心模块可按需独立使用：

- 验收 Intent 清单：阅读
  [Intent Ingestion Agent 使用指南](./docs/guides/intent-ingestion-usage.md)；
- 合成、质检、去重或划分数据：阅读
  [Data Factory Agent 使用指南](./docs/guides/data-factory-usage.md)；
- 生成 Intent Agent：阅读
  [Intent Agent Developer 使用指南](./docs/guides/intent-agent-developer-usage.md)；
- 通过 WebUI 编排完整流程：阅读 WebUI 与 Orchestrator 的架构和部署说明。

## 测试数据约定

仓库不提交 `.xlsx` 二进制测试文档。Data Factory 的固定 Excel 验收夹具会在 pytest
收集阶段由 `tests/data_factory/build_inspection_fixture.py` 自动生成；远程测试的意图目录
使用可审阅的 `tests/data_factory/fixtures/my_intent_catalog.csv`。

## 文档

- [Finance Builder Base 公共入口](../base/README.md)
- [Base/场景扩展指南](../base/docs/knowledge/base-extension-guide.md)
- [文档总入口](./docs/README.md)
- [L0 总体架构](./docs/architecture/L0-architecture.md)
- [部署说明](./docs/deployment/README.md)
- [0.1.0 Release Archive](./docs/releases/0.1.0/README.md)
- [0.1.1 Release Notes](./docs/releases/0.1.1/README.md)
- [Finance Builder Release Notes](../RELEASE_NOTES.md)
