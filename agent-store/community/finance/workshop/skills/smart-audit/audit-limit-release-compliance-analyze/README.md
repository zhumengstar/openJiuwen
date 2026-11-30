# audit-limit-release-compliance-analyze — 合规性审核技能

| 中文名称 | 合规性审核技能 |
| -------- | -------------- |
| 英文名称 | audit-limit-release-compliance-analyze |

限额解控合规审核维度：对已分类的凭证图片逐图对照审核要点，判断是否符合审核标准，输出通过 / 不通过 / 待人工审核的合规性结论。须先调用图像分类技能获取分类结果。

- **触发词**：合规审核、合规性判断、审核通过率、凭证合规
- **输入**：`images`、`image_list`（来自图像分类）、可选 `vl_config`
- **输出**：逐图合规结论 + 推导过程总结
- **关键脚本**：[`scripts/compliance_auditor.py`](scripts/compliance_auditor.py)

详细能力契约（审核思维链、三类图片审核要点、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 上游：[凭证图像分类](../audit-limit-release-img-classify/SKILL.md)
- 并行：[完整性审核](../audit-limit-release-integrity-analyze/SKILL.md)、[相关性审核](../audit-limit-release-relevance-analyze/SKILL.md)
- 冷启动：[审核提示词冷启动生成](../audit-prompt-cold-start/SKILL.md)
