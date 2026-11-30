# 示例

## 输入

见 `assets/sample_input.json`。

## 期望

- 返回结构化结果，字段与 `output_schema.json` / `scripts/run.py` 一致
- 含 `summary`、`disclaimer`、`present_themes`（可选 `gap_themes`）
- 风险缺口以 `gap_themes` 主题列表呈现（本技能不输出「可执行下一步」字段）
