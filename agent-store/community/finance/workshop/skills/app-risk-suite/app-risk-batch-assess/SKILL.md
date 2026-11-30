---
name: app-risk-batch-assess
description: >-
  批量导入AI应用清单（CSV/Excel/JSON），自动执行五维风险分级，
  返回汇总结果（各等级数量/占比/明细）。适用于年度合规自查、存量应用盘点。
compatibility: >-
  Python 3.8+，依赖 PyYAML、openpyxl（Excel读取）。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "批量应用评估技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 批量应用评估技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 批量应用评估技能   |
| ---- | ------------ |
| 英文名称 | app-risk-batch-assess |

所属组合包：`app-risk-suite`

## 基本功能

- 支持 CSV / Excel / JSON 三种文件格式批量导入
- 自动解析应用名称与五维等级，执行风险分级
- 返回每个应用的定级结果与汇总统计
- 输出解析错误明细（行号 + 原因）

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 年度合规自查、存量应用盘点、批量风险评估 |
| 与兄弟 Skill 关系 | 前置：app-risk-classify；后置：app-risk-report-export |
| 输入 | CSV/Excel/JSON 文件（应用名称 + 五维等级） |
| 输出 | JSON（分级结果数组 + 汇总统计 + 错误列表） |

## 何时使用

用户提到：`批量评估`、`批量导入`、`存量盘点`、`合规自查`、`批量分级`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| file | 是 | CSV/Excel/JSON 文件路径 |
| format | 否 | csv/xlsx/json，不填则自动识别 |

## 输出契约

| 输出 | 说明 |
|------|------|
| results | 每个应用的分级结果数组 |
| summary | 四级统计（数量 + 占比） |
| errors | 解析失败的行及原因 |

## 步骤

1. 读取输入文件，自动识别格式
2. 解析每行数据：应用名称 + 五维等级
3. 校验五维值是否为 L1/L2/L3
4. 对每个有效应用调用风险分级引擎
5. 汇总四级统计
6. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/batch_assess.py` | 批量导入与分级脚本 |

```bash
python scripts/batch_assess.py --file apps.csv
python scripts/batch_assess.py --file apps.xlsx
python scripts/batch_assess.py --file apps.json
```

## 依赖

- MCP：无
- 其他 Skill：app-risk-classify（复用分级引擎）
- 环境变量：无
- 配置文件：`../references/dimensions.yaml`

## 目录约定

```
app-risk-batch-assess/
├── SKILL.md
├── scripts/
│   └── batch_assess.py
└── assets/
    └── batch_template.csv
```
