# extractor-prompt-cold-start — 凭证要素提取提示词生成技能

| 中文名称 | 凭证要素提取提示词生成技能 |
| -------- | -------------------------- |
| 英文名称 | extractor-prompt-cold-start |

凭证提取提示词工程能力：通过 VL 视觉模型分析凭证图片样例，自动生成结构化的要素提取提示词（含角色设定、提取指南、JSON 输出格式），为新类型凭证提供冷启动提取能力。支持要素编码映射以对接统一编码体系。

- **触发词**：提取提示词生成、冷启动、凭证 prompt 生成
- **输入**：`images`（凭证图片样例）、可选 `field_code_mapping`、`vl_config`
- **输出**：结构化提取提示词（角色设定 / 提取指南 / JSON 格式）
- **关键脚本**：[`scripts/prompt_generator.py`](scripts/prompt_generator.py)

详细能力契约（提示词结构、输入输出示例、不适用场景、降级策略）见 [`SKILL.md`](SKILL.md)，模板说明见 [`references/prompt-template-guide.md`](references/prompt-template-guide.md)。

## 关联技能

- 下游：[凭证要素提取框架](../extractor-general-factor-extract/SKILL.md)、[信用证要素提取](../extractor-credit-letter-factor-extract/SKILL.md)
- 上游：[凭证分类](../extractor-img-classify/SKILL.md)
- 类比：[审核提示词冷启动生成](../audit-prompt-cold-start/SKILL.md)
