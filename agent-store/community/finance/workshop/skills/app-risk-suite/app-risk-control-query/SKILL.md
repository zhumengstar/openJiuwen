---
name: app-risk-control-query
description: >-
  根据风险等级查询对应的管控要求（上线前+上线后）。
  适用于合规人员快速查阅管控措施、制定整改计划。
compatibility: >-
  Python 3.8+，依赖 PyYAML。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "管控矩阵查询技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 管控矩阵查询技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 管控矩阵查询技能   |
| ---- | ------------ |
| 英文名称 | app-risk-control-query |

所属组合包：`app-risk-suite`

## 基本功能

- 根据风险等级查询上线前管控要求
- 根据风险等级查询上线后管控要求
- 支持查询全部四级管控矩阵
- 返回管控要求清单与颜色标识

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 合规人员查阅管控措施、制定整改计划 |
| 与兄弟 Skill 关系 | 前置：app-risk-classify；无后置 |
| 输入 | 风险等级（高风险/中高风险/中风险/低风险） |
| 输出 | JSON（上线前 + 上线后管控要求列表） |

## 何时使用

用户提到：`管控要求`、`管控矩阵`、`上线前管控`、`上线后管控`、`整改计划`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| level | 否 | 风险等级：高风险/中高风险/中风险/低风险，不填则返回全部 |

## 输出契约

| 输出 | 说明 |
|------|------|
| pre_controls | 上线前管控要求列表 |
| post_controls | 上线后管控要求列表 |
| color | 风险等级对应颜色 |

## 步骤

1. 接收风险等级参数
2. 加载管控矩阵配置
3. 匹配对应等级的管控要求
4. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/query_control.py` | 管控矩阵查询脚本 |

```bash
python scripts/query_control.py --level 高风险
python scripts/query_control.py  # 返回全部四级
```

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无
- 配置文件：`../references/control_matrix.yaml`

## 目录约定

```
app-risk-control-query/
├── SKILL.md
└── scripts/
    └── query_control.py
```
