---
name: app-risk-dimension-guide
description: >-
  根据AI应用业务描述，推荐五维风险等级（L1/L2/L3）并给出依据。
  基于维度定义与填写提示，辅助用户完成评估前的维度定级。
compatibility: >-
  Python 3.8+，依赖 PyYAML。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "五维评估指引技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 五维评估指引技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 五维评估指引技能   |
| ---- | ------------ |
| 英文名称 | app-risk-dimension-guide |

所属组合包：`app-risk-suite`

## 基本功能

- 根据应用业务描述推荐五维风险等级（L1/L2/L3）
- 引用维度定义给出推荐依据
- 返回五维填写提示
- 支持自然语言输入

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 用户不知道如何填写五维等级时 |
| 与兄弟 Skill 关系 | 前置：无；后置：app-risk-classify |
| 输入 | 应用业务描述（自然语言） |
| 输出 | JSON（推荐等级 + 依据 + 填写提示） |

## 何时使用

用户提到：`维度指引`、`如何评估`、`等级推荐`、`评估建议`、`怎么填`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| description | 是 | 应用业务描述（自然语言） |
| app_name | 否 | 应用名称 |

## 输出契约

| 输出 | 说明 |
|------|------|
| recommendation | 五维推荐等级（scenario/scale/impact/dependency/complexity） |
| rationale | 每个维度的推荐依据（引用维度定义） |
| hints | 五维填写提示 |

## 步骤

1. 接收应用业务描述
2. 加载维度定义与填写提示
3. 对每个维度匹配描述关键词与等级定义
4. 生成推荐等级与依据
5. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/dimension_guide.py` | 维度等级推荐脚本 |

```bash
python scripts/dimension_guide.py --description "面向客户的智能投顾系统，管理千万级用户资产"
```

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无
- 配置文件：`../references/dimensions.yaml`

## 目录约定

```
app-risk-dimension-guide/
├── SKILL.md
└── scripts/
    └── dimension_guide.py
```
