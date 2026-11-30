# 银行保险AI应用风险分级技能组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）；英文名称填 `app-risk-suite`（与根目录名一致）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）；英文名称填 `<sub-skill-name>`（与子目录名一致）  
> - 原子 Skill（无子目录）：只需根目录 `SKILL.md`，英文名称填 `<skill-name>`，可不设本 README  

| 中文名称 | 银行保险AI应用风险分级技能组合包     |
| ---- | ----------------- |
| 英文名称 | app-risk-suite |

基于《银行业保险业人工智能应用风险分类分级》方法，覆盖五维风险评估、四级风险判定、管控矩阵查询、批量盘点、案例对标、热力可视化、监管报表导出、定级差异分析全链路。

## 基本功能

- 五维风险等级输入 → 四级风险判定（高/中高/中/低），含判定过程明细
- 批量应用导入（CSV/Excel/JSON）与分级汇总
- 监管报送 Excel 报表生成（6 个工作表：封面、监管报送矩阵、五维打分明细、风险分级判定、风险管控矩阵、风险等级统计）
- 风险管控矩阵查询（上线前 + 上线后）
- 四级风险分布热力矩阵数据生成
- 行业典型案例库检索与对标（22 条已知案例）
- 五维评估等级推荐与指引
- 文档定级与规则计算定级差异分析
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [financial-app-risk-governance](../../../scenario/financial-app-risk-governance/) |
| 可运行样板 | [dryrun](../../../scenario/financial-app-risk-governance/dryrun/) — Flask 后端 + 华为风格前端 UI |
| 单元测试 | [testcase](../../../scenario/financial-app-risk-governance/testcase/) — 84 个用例，覆盖引擎/状态/路由/Excel 生成 |
| 典型流程 | 维度指引 → 案例对标 → 风险定级 → 管控查询 → 差异审计 → 批量盘点 → 热力可视化 → 报表导出 |
| 目标用户 | 合规人员、风险管理岗、IT 安全部门、监管报送人员 |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `app-risk-classify/` | app-risk-classify | AI应用风险定级技能 | 五维输入→四级判定+判定过程 | 是 |
| `app-risk-batch-assess/` | app-risk-batch-assess | 批量应用评估技能 | CSV/Excel批量导入→批量分级→汇总 | 是 |
| `app-risk-report-export/` | app-risk-report-export | 监管报表导出技能 | 应用数据→6工作表Excel监管报表 | 是 |
| `app-risk-control-query/` | app-risk-control-query | 管控矩阵查询技能 | 风险等级→上线前/后管控要求 | 是 |
| `app-risk-heatmap/` | app-risk-heatmap | 风险热力矩阵技能 | 应用列表→四级分布可视化数据 | 是 |
| `app-risk-case-lookup/` | app-risk-case-lookup | 案例参考查询技能 | 检索22条行业典型案例对标 | 是 |
| `app-risk-dimension-guide/` | app-risk-dimension-guide | 五维评估指引技能 | 应用描述→推荐五维等级+依据 | 是 |
| `app-risk-gap-analysis/` | app-risk-gap-analysis | 定级差异分析技能 | official vs computed 差异分析 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
app-risk-suite/
├── README.md                          # 组合包必填
├── USAGE.md                           # 使用文档（命令行示例 + 工作流）
├── app-risk-classify/                 # AI应用风险定级
│   ├── SKILL.md
│   ├── scripts/
│   │   └── classify.py
│   └── assets/
│       └── sample_input.json
├── app-risk-batch-assess/             # 批量应用评估
│   ├── SKILL.md
│   ├── scripts/
│   │   └── batch_assess.py
│   └── assets/
│       └── batch_template.csv
├── app-risk-report-export/            # 监管报表导出
│   ├── SKILL.md
│   ├── scripts/
│   │   └── export_report.py
│   └── assets/
│       └── sample_cover_info.json
├── app-risk-control-query/            # 管控矩阵查询
│   ├── SKILL.md
│   └── scripts/
│       └── query_control.py
├── app-risk-heatmap/                  # 风险热力矩阵
│   ├── SKILL.md
│   └── scripts/
│       └── generate_heatmap.py
├── app-risk-case-lookup/              # 案例参考查询
│   ├── SKILL.md
│   └── scripts/
│       └── case_lookup.py
├── app-risk-dimension-guide/          # 五维评估指引
│   ├── SKILL.md
│   └── scripts/
│       └── dimension_guide.py
├── app-risk-gap-analysis/             # 定级差异分析
│   ├── SKILL.md
│   └── scripts/
│       └── gap_analysis.py
├── examples/                          # 示例文件
│   ├── README.md
│   ├── single_app_input.json          # 单应用输入示例
│   ├── batch_input.csv                # 批量导入 CSV 示例
│   ├── batch_input.json               # 批量导入 JSON 示例
│   ├── apps_list.json                 # 应用列表 JSON 示例
│   ├── cover_info.json                # 封面信息 JSON 示例
│   ├── sample_apps.json               # 样例应用数据
│   ├── sample_apps.csv                # 样例应用 CSV
│   ├── sample_cover.json              # 样例封面信息
│   ├── demo_report.xlsx               # 演示报表
│   └── demo_workflow.sh               # 演示工作流脚本
└── references/                        # 共享配置
    ├── dimensions.yaml                # 五维定义
    ├── control_matrix.yaml            # 四级管控矩阵
    └── known_cases.yaml               # 22 条已知案例
```
