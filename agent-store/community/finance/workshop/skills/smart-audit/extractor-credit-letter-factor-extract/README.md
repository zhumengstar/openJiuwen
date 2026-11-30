# extractor-credit-letter-factor-extract — 信用证要素结构化提取技能

| 中文名称 | 信用证要素结构化提取技能 |
| -------- | ------------------------ |
| 英文名称 | extractor-credit-letter-factor-extract |

信用证专用要素提取能力：采用两阶段流水线（VL 视觉模型将信用证图像转换为 HTML，8 个文本 LLM 提示词并行提取不同字段组），从信用证图像中提取 50+ 个结构化字段（BIC、信用证号、金额、申请人、受益人、货物描述、单据要求等）。可通过 `credential-extractor` 框架自动路由调用。

- **触发词**：信用证提取、LC 提取、信用证字段、Letter of Credit
- **输入**：`images`（Base64 信用证图片列表）、可选 `llm_config`、`custom_prompt`
- **输出**：50+ 字段提取数据 + VL 阶段 HTML + 8 LLM 原始响应
- **关键脚本**：[`scripts/extractor.py`](scripts/extractor.py)、配置 [`scripts/configs/SKILL.yaml`](scripts/configs/SKILL.yaml)

详细能力契约（两阶段架构、字段分配、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 上游框架：[凭证要素提取框架](../extractor-general-factor-extract/SKILL.md)、[凭证分类](../extractor-img-classify/SKILL.md)
- 冷启动：[提取提示词生成](../extractor-prompt-cold-start/SKILL.md)
