---
name: app-risk-report-export
description: >-
  根据应用评估数据生成6工作表Excel监管报送报表（封面/矩阵/明细/判定/管控/统计）。
  适用于监管报送、内部存档。
compatibility: >-
  Python 3.8+，依赖 PyYAML、openpyxl。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "监管报表导出技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 监管报表导出技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 监管报表导出技能   |
| ---- | ------------ |
| 英文名称 | app-risk-report-export |

所属组合包：`app-risk-suite`

## 基本功能

- 根据应用评估数据生成 6 个工作表的 Excel 监管报送报表
- 工作表：封面、监管报送矩阵、五维打分明细、风险分级判定、风险管控矩阵、风险等级统计
- 支持封面机构信息自定义（8 项）
- 专业配色与样式（主色 #1A4D8F，风险等级色带，五维等级着色）

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 监管报送、内部存档、年度合规报告 |
| 与兄弟 Skill 关系 | 前置：app-risk-batch-assess；无后置 |
| 输入 | 应用列表 JSON + 封面信息 |
| 输出 | Excel 文件（.xlsx） |

## 何时使用

用户提到：`导出报表`、`监管报送`、`生成Excel`、`报送矩阵`、`报表导出`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| apps | 是 | 应用列表（含名称/五维/等级） |
| cover_info | 是 | 封面信息（机构名称/信用代码/报告期/报送日期/联系人/电话/签章/监管联系人） |
| output_path | 否 | 输出文件路径，默认当前目录 |

## 输出契约

| 输出 | 说明 |
|------|------|
| excel_path | 生成的 xlsx 文件路径 |

## 步骤

1. 接收应用列表与封面信息
2. 标准化应用数据，补全 computed 字段
3. 按风险等级排序
4. 构建 6 个工作表
5. 保存 Excel 文件
6. 返回文件路径

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/export_report.py` | Excel 报表生成脚本 |

```bash
python scripts/export_report.py --apps apps.json --cover cover.json --output report.xlsx
```

## 依赖

- MCP：无
- 其他 Skill：app-risk-classify（内联分级逻辑兜底）
- 环境变量：无
- 配置文件：`../references/dimensions.yaml`、`../references/control_matrix.yaml`

## 目录约定

```
app-risk-report-export/
├── SKILL.md
├── scripts/
│   └── export_report.py
└── assets/
    └── sample_cover_info.json
```
