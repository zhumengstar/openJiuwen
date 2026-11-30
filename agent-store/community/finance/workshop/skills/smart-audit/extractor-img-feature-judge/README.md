# extractor-img-feature-judge — 图像特征维度分析与元素等级判断技能

| 中文名称 | 图像特征维度分析与元素等级判断技能 |
| -------- | -------------------------------- |
| 英文名称 | extractor-img-feature-judge |

凭证图像质量与元素分析能力：通过 VL 视觉语言模型对凭证图像进行多维度特征分析，包括 6 个图像质量属性评估、15 种元素类型检测与 L1-L4 等级判断，输出 bbox 坐标与质量评估报告，辅助下游字段定位与提取。

- **触发词**：图像质量分析、元素检测、凭证质量评估、特征维度
- **输入**：`image_input`（单张图片路径或 base64）、可选 `include_crop_base64`、`output_format`
- **输出**：图片尺寸、6 维质量评估、15 种元素检测结果、元素等级与 bbox、统计信息
- **关键脚本**：[`scripts/analyzer.py`](scripts/analyzer.py)

详细能力契约（等级标准、输入输出示例、降级策略）见 [`SKILL.md`](SKILL.md)，等级标准见 [`references/grade-standards.md`](references/grade-standards.md)。

## 关联技能

- 下游：[字段边界框定位](../extractor-img-bbox-locate/SKILL.md)
- 并行：[凭证分类](../extractor-img-classify/SKILL.md)
- 冷启动：[提取提示词生成](../extractor-prompt-cold-start/SKILL.md)
