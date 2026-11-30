# audit-limit-release-img-classify — 凭证图像分类技能

| 中文名称 | 凭证图像分类技能 |
| -------- | ---------------- |
| 英文名称 | audit-limit-release-img-classify |

限额解控审核流程的第一步：通过 VL 视觉语言模型将上传凭证图片分类为 4 大类（身份类、来源类、关系证明、审查表）及其子类型，为下游合规性、完整性、相关性审核提供结构化分类输入。

- **触发词**：图像分类、凭证分类、图片类型识别、审核分类
- **输入**：`images`（文件路径或 base64 列表）、可选 `vl_config`
- **输出**：逐图分类结果（图片编号、大类、子类型）
- **关键脚本**：[`scripts/classifier.py`](scripts/classifier.py)

详细能力契约（角色、审核规则、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 下游：[合规性审核](../audit-limit-release-compliance-analyze/SKILL.md)、[完整性审核](../audit-limit-release-integrity-analyze/SKILL.md)、[相关性审核](../audit-limit-release-relevance-analyze/SKILL.md)
- 冷启动：[审核提示词冷启动生成](../audit-prompt-cold-start/SKILL.md)
