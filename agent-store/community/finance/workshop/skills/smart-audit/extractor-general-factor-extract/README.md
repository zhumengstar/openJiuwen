# extractor-general-factor-extract — 凭证要素结构化提取框架技能

| 中文名称 | 凭证要素结构化提取框架技能 |
| -------- | -------------------------- |
| 英文名称 | extractor-general-factor-extract |

通用凭证要素提取框架：支持多种凭证类型（信用证、发票、银行单据等）的智能结构化提取，按优先级自动路由到专用子技能（如信用证提取器）→ 配置 Prompt → 通用 VL+LLM 提取，并透明返回路由匹配状态。

- **触发词**：凭证提取、要素提取、字段提取、信息提取
- **输入**：`credential_type`（凭证类型）、`images`（Base64 列表）、可选 `custom_prompt`
- **输出**：提取的字段数据 + 路由匹配状态（matched_skill / matched_prompt / credential_type）
- **关键脚本**：[`credential_extractor.py`](credential_extractor.py)

详细能力契约（路由规则、错误码、Python / CLI / MCP 调用示例、降级策略）见 [`SKILL.md`](SKILL.md)。

## 关联技能

- 专用子技能：[信用证要素提取](../extractor-credit-letter-factor-extract/SKILL.md)
- 上游：[凭证分类](../extractor-img-classify/SKILL.md)、[字段边界框定位](../extractor-img-bbox-locate/SKILL.md)
- 冷启动：[提取提示词生成](../extractor-prompt-cold-start/SKILL.md)
