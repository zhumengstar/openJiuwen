# extractor-img-classify — 凭证分类技能

| 中文名称 | 凭证分类技能 |
| -------- | ------------ |
| 英文名称 | extractor-img-classify |

凭证要素提取流程的入口：通过 VL 视觉语言模型将凭证图片分类到预定义类型（发票 / 收据 / 银行单据 / 合同等），为下游要素提取与 bbox 定位提供类型路由依据。多张图片视为同一凭证的多页，返回单一分类结果。

- **触发词**：凭证分类、单据类型识别、发票识别、银行单据分类
- **输入**：`images`（文件路径或 base64 列表）、可选 `vl_config`
- **输出**：凭证类型名称、置信度、是否在预定义列表、页数
- **关键脚本**：[`scripts/classifier.py`](scripts/classifier.py)

详细能力契约（分类策略、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)，类型列表见 [`references/voucher-types.md`](references/voucher-types.md)。

## 关联技能

- 下游：[凭证要素提取框架](../extractor-general-factor-extract/SKILL.md)、[字段边界框定位](../extractor-img-bbox-locate/SKILL.md)
- 并行：[图像特征与元素等级](../extractor-img-feature-judge/SKILL.md)
- 冷启动：[提取提示词生成](../extractor-prompt-cold-start/SKILL.md)
