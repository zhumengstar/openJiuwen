# IntentAgent Builder 0.1.0 架构快照

本清单锁定 `0.1.0` 发布范围所依据的架构文档。架构正文继续在 `docs/architecture/` 演进，
历史内容以 `manifest.yml` 中的 `source.version_correction.head_commit` 为准；正式标签创建后，
以 `finance-intent-agent-builder-v0.1.0` 为首选读取入口。

| 层级 | 模块 | 文档 |
| --- | --- | --- |
| L0 | IntentAgent Builder | [总体架构](../../architecture/L0-architecture.md) |
| L1 | Intent Ingestion Agent | [L1 架构](../../architecture/intent-ingestion/L1-architecture.md) |
| L2 | Intent Ingestion Agent | [L2 架构](../../architecture/intent-ingestion/L2-architecture.md) |
| L1 | Data Factory Agent | [L1 架构](../../architecture/data-factory-agent/L1-architecture.md) |
| L2 | Data Factory Agent | [L2 架构](../../architecture/data-factory-agent/L2-architecture.md) |
| L1 | Intent Agent Developer | [L1 架构](../../architecture/intent-agent-developer/L1-architecture.md) |
| L2 | Intent Agent Developer | [L2 架构](../../architecture/intent-agent-developer/L2-architecture.md) |
| 专项 | Vector Similarity Router | [Router 架构](../../architecture/intent-agent-developer/vector-similarity-router.md) |

Intent Agent Orchestrator 与 Evaluation Agent 在 `0.1.0` 中仅保留规划边界，不属于已交付架构。

## 快照读取

在标签创建前，可使用以下提交读取冻结内容：

```powershell
git show 181aaeef:community/finance/workshop/builder/intent-agent-builder/docs/architecture/L0-architecture.md
```

发布标签创建后，应优先将上述提交替换为 `finance-intent-agent-builder-v0.1.0`。
