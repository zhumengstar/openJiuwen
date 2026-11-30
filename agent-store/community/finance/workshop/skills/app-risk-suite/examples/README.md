# app-risk-suite 示例文件说明

本目录包含 `app-risk-suite` 组合包全部 8 个子 Skill 的示例输入文件。

## 文件清单

| 文件 | 用途 | 对应子 Skill |
|------|------|-------------|
| `single_app_input.json` | 单应用定级输入 | app-risk-classify |
| `batch_input.csv` | 批量评估 CSV 输入 | app-risk-batch-assess |
| `batch_input.json` | 批量评估 JSON 输入 | app-risk-batch-assess |
| `apps_list.json` | 应用列表（热力矩阵/报表导出/差异分析通用） | app-risk-heatmap / app-risk-report-export / app-risk-gap-analysis |
| `cover_info.json` | 监管报表封面信息 | app-risk-report-export |
| `demo_workflow.sh` | 完整工作流演示脚本 | 全部 |

## 快速验证

```bash
# 进入组合包目录
cd app-risk-suite

# 1. 单应用定级
python app-risk-classify/scripts/classify.py --json < examples/single_app_input.json

# 2. 批量评估（CSV）
python app-risk-batch-assess/scripts/batch_assess.py --file examples/batch_input.csv

# 3. 批量评估（JSON）
python app-risk-batch-assess/scripts/batch_assess.py --file examples/batch_input.json

# 4. 管控矩阵查询
python app-risk-control-query/scripts/query_control.py --level 高风险

# 5. 热力矩阵
python app-risk-heatmap/scripts/generate_heatmap.py --apps examples/apps_list.json

# 6. 案例查询
python app-risk-case-lookup/scripts/case_lookup.py --keyword "信贷"

# 7. 五维评估指引
python app-risk-dimension-guide/scripts/dimension_guide.py --description "面向客户的智能投顾系统，管理千万级用户资产"

# 8. 差异分析
python app-risk-gap-analysis/scripts/gap_analysis.py

# 9. 导出监管报表
python app-risk-report-export/scripts/export_report.py --apps examples/apps_list.json --cover examples/cover_info.json --output examples/demo_report.xlsx
```

## 示例数据说明

- 10 条应用数据涵盖四级风险：高风险 3 条、中高风险 4 条、中风险 1 条、低风险 2 条
- 数据来源混合了已知案例（如大额信贷审批、反洗钱监测）和自定义应用（如智能投顾系统）
- 封面信息为示例值，实际使用时请替换为真实机构信息
