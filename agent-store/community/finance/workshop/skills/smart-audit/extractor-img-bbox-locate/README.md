# extractor-img-bbox-locate — 图像字段边界框定位技能

| 中文名称 | 图像字段边界框定位技能 |
| -------- | ---------------------- |
| 英文名称 | extractor-img-bbox-locate |

凭证字段定位能力：通过 VL 视觉语言模型在凭证 / 文档图像中精确定位指定字段区域的边界框，输出千分制绝对坐标格式的 bbox，支持单字段、批量多字段及多页凭证定位，为下游要素提取提供精确定位依据。

- **触发词**：bbox 定位、字段定位、坐标识别、区域定位
- **输入**：`fields`（字段名 → 字段值映射）、`images`（Base64 图片列表）；或单字段 `field_name` + `field_value`
- **输出**：逐字段 bbox 坐标（含 page_index）、处理耗时
- **关键脚本**：[`scripts/field_locator.py`](scripts/field_locator.py)

详细能力契约（坐标系统、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)，处理流程见 [`references/processing-flow.md`](references/processing-flow.md)。

## 关联技能

- 上游：[凭证分类](../extractor-img-classify/SKILL.md)、[图像特征与元素等级](../extractor-img-feature-judge/SKILL.md)
- 下游：[凭证要素提取框架](../extractor-general-factor-extract/SKILL.md)
- 冷启动：[提取提示词生成](../extractor-prompt-cold-start/SKILL.md)
