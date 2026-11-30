# audit-limit-release-relevance-analyze — 相关性审核技能

| 中文名称 | 相关性审核技能 |
| -------- | -------------- |
| 英文名称 | audit-limit-release-relevance-analyze |

限额解控相关性审核维度：分析申请人与交易对手的关系证明、身份类、来源类材料，判断凭证与可疑交易的相关性，输出强相关 / 弱相关 / 不相关 / 待人工判断的结论。关系证明优先判断，存在且合理直接得出强相关结论。

- **触发词**：相关性审核、关系判断、凭证相关、强相关 / 弱相关
- **输入**：`images`、`image_list`、`applicant_info`（姓名 / 身份证号 / 银行卡号）、`transaction_info`、`risk_category`、`control_duration`
- **输出**：相关性结论 + 推导过程总结
- **关键脚本**：[`scripts/relevance_auditor.py`](scripts/relevance_auditor.py)

详细能力契约（关系证明优先规则、四组并行来源类审核、分场景结论规则、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 上游：[凭证图像分类](../audit-limit-release-img-classify/SKILL.md)
- 并行：[合规性审核](../audit-limit-release-compliance-analyze/SKILL.md)、[完整性审核](../audit-limit-release-integrity-analyze/SKILL.md)
- 冷启动：[审核提示词冷启动生成](../audit-prompt-cold-start/SKILL.md)
