---
name: app-risk-gap-analysis
description: >-
  对比AI应用的文档定级（official）与规则计算定级（computed），
  识别差异并解释原因。适用于规则引擎调优、合规审计、定级一致性检查。
compatibility: >-
  Python 3.8+，依赖 PyYAML。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "定级差异分析技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 定级差异分析技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 定级差异分析技能   |
| ---- | ------------ |
| 英文名称 | app-risk-gap-analysis |

所属组合包：`app-risk-suite`

## 基本功能

- 对比文档定级（official）与规则计算定级（computed）
- 识别差异应用并解释原因
- 生成差异统计（数量/占比/按等级分布）
- 提供规则调优建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 规则引擎调优、合规审计、定级一致性检查 |
| 与兄弟 Skill 关系 | 前置：app-risk-classify；无后置 |
| 输入 | 应用列表（含 official 和 computed） |
| 输出 | JSON（差异列表 + 统计 + 建议） |

## 何时使用

用户提到：`差异分析`、`定级偏差`、`规则调优`、`一致性检查`、`审计`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| apps | 是 | 应用列表（含 official 和 computed 字段） |
| scope | 否 | 分析范围：all/known/custom，默认 all |

## 输出契约

| 输出 | 说明 |
|------|------|
| gaps | 差异列表（应用名/official/computed/差异原因） |
| summary | 差异统计（差异数量/占比/按等级分布） |
| suggestions | 规则调优建议（如有） |

## 步骤

1. 接收应用列表
2. 筛选有 official 字段的应用
3. 逐条对比 official 与 computed
4. 对差异项分析原因（哪个维度条件导致偏差）
5. 生成统计与建议
6. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/gap_analysis.py` | 差异分析脚本 |

```bash
python scripts/gap_analysis.py --apps apps.json
python scripts/gap_analysis.py  # 使用内置案例库分析
```

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无
- 配置文件：`../references/known_cases.yaml`、`../references/dimensions.yaml`

## 目录约定

```
app-risk-gap-analysis/
├── SKILL.md
└── scripts/
    └── gap_analysis.py
```
