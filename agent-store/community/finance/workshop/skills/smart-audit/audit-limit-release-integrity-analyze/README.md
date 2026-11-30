# audit-limit-release-integrity-analyze — 完整性审核技能

| 中文名称 | 完整性审核技能 |
| -------- | -------------- |
| 英文名称 | audit-limit-release-integrity-analyze |

限额解控完整性审核维度：对照关系证明、身份类、来源类三类材料的齐全标准，结合业务场景（风险等级 + 管控时长），判断凭证材料是否完整，输出通过 / 部分通过 / 不通过 / 待人工判断的完整性结论及缺失材料说明。

- **触发词**：完整性审核、材料齐全判断、凭证完整性、审核材料缺失
- **输入**：`images`、`image_list`、`risk_category`（普通 / 加强）、`control_duration`（是 / 否）
- **输出**：完整性结论 + 推导过程总结 + 缺失材料说明
- **关键脚本**：[`scripts/completeness_auditor.py`](scripts/completeness_auditor.py)

详细能力契约（三类材料完整性标准、分场景结论规则、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 上游：[凭证图像分类](../audit-limit-release-img-classify/SKILL.md)
- 并行：[合规性审核](../audit-limit-release-compliance-analyze/SKILL.md)、[相关性审核](../audit-limit-release-relevance-analyze/SKILL.md)
- 冷启动：[审核提示词冷启动生成](../audit-prompt-cold-start/SKILL.md)
