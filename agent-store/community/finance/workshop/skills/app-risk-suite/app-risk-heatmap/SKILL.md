---
name: app-risk-heatmap
description: >-
  根据应用列表生成四级风险分布热力矩阵数据（JSON），
  可对接 ECharts/前端渲染。适用于风险全景展示、管理层汇报。
compatibility: >-
  Python 3.8+，依赖 PyYAML。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "风险热力矩阵技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 风险热力矩阵技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 风险热力矩阵技能   |
| ---- | ------------ |
| 英文名称 | app-risk-heatmap |

所属组合包：`app-risk-suite`

## 基本功能

- 根据应用列表生成四级风险分布矩阵数据
- 计算各等级数量与占比
- 生成五维均值雷达数据
- 输出 JSON 可直接对接 ECharts 渲染

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 风险全景展示、管理层汇报、可视化大屏 |
| 与兄弟 Skill 关系 | 前置：app-risk-batch-assess；无后置 |
| 输入 | 应用列表 JSON |
| 输出 | JSON（矩阵数据 + 统计 + 雷达数据） |

## 何时使用

用户提到：`热力矩阵`、`风险分布`、`全景视图`、`可视化`、`风险分布图`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| apps | 是 | 应用列表（含名称/五维/等级） |

## 输出契约

| 输出 | 说明 |
|------|------|
| matrix | 四级热力矩阵数据 |
| stats | 各等级数量 + 占比 |
| radar_data | 五维均值雷达数据 |

## 步骤

1. 接收应用列表
2. 按风险等级分组统计
3. 计算五维等级均值
4. 生成矩阵数据结构
5. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/generate_heatmap.py` | 热力矩阵数据生成脚本 |

```bash
python scripts/generate_heatmap.py --apps apps.json
```

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无
- 配置文件：`../references/dimensions.yaml`

## 目录约定

```
app-risk-heatmap/
├── SKILL.md
└── scripts/
    └── generate_heatmap.py
```
