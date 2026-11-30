# audit-prompt-cold-start — 审核提示词冷启动生成技能

| 中文名称 | 审核提示词冷启动生成技能 |
| -------- | ------------------------ |
| 英文名称 | audit-prompt-cold-start |

审核提示词工程能力：根据业务规则文档自动生成结构化的 7 段式审核提示词，支持快速生成（单次）与迭代优化（评估 → 改进 → 再评估，直至达到目标分数）两种模式，为新审核节点提供冷启动提示词。

- **触发词**：提示词生成、冷启动、prompt 生成、审核提示词
- **输入**：`rule_document`（Markdown 规则文档）、可选 `optimize`、`target_score`、`max_iterations`、`llm_config`（文本 LLM，非视觉模型）
- **输出**：7 段式提示词 + 评估分数 + 迭代历史（优化模式）
- **关键脚本**：[`scripts/prompt_generator.py`](scripts/prompt_generator.py)

详细能力契约（5 维度评估权重、快速 / 优化模式流程、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 下游：[凭证图像分类](../audit-limit-release-img-classify/SKILL.md)、[合规性审核](../audit-limit-release-compliance-analyze/SKILL.md)、[完整性审核](../audit-limit-release-integrity-analyze/SKILL.md)、[相关性审核](../audit-limit-release-relevance-analyze/SKILL.md)
