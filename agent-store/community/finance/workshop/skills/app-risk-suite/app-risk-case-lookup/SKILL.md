---
name: app-risk-case-lookup
description: >-
  检索银行保险AI应用行业典型案例库（22条），支持按名称、风险等级、维度组合筛选。
  返回匹配案例的五维等级与定级结果，用于新应用评估对标参照。
compatibility: >-
  Python 3.8+，依赖 PyYAML。无需 API Key。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "案例参考查询技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# 案例参考查询技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | 案例参考查询技能   |
| ---- | ------------ |
| 英文名称 | app-risk-case-lookup |

所属组合包：`app-risk-suite`

## 基本功能

- 按应用名称关键词模糊检索案例
- 按风险等级筛选案例
- 按维度等级组合筛选案例
- 返回匹配案例的五维等级与定级结果

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 新应用评估时查找相似案例、对标参照 |
| 与兄弟 Skill 关系 | 前置：无；可被 app-risk-dimension-guide 调用 |
| 输入 | 关键词 / 风险等级 / 维度筛选 |
| 输出 | JSON（匹配案例列表 + 总数） |

## 何时使用

用户提到：`案例查询`、`相似案例`、`行业案例`、`案例对标`、`参考案例`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| keyword | 否 | 应用名称关键词（模糊匹配） |
| level | 否 | 风险等级过滤：高风险/中高风险/中风险/低风险 |
| dimension | 否 | 按维度筛选，格式如 scenario=L3 |

## 输出契约

| 输出 | 说明 |
|------|------|
| cases | 匹配案例列表（名称/五维/等级/来源） |
| total | 匹配数量 |

## 步骤

1. 接收查询参数（关键词/等级/维度）
2. 加载已知案例库
3. 逐条匹配筛选条件
4. 对每条案例计算 computed 等级
5. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/case_lookup.py` | 案例检索脚本 |

```bash
python scripts/case_lookup.py --keyword "信贷"
python scripts/case_lookup.py --level 高风险
python scripts/case_lookup.py --dimension scenario=L3
```

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：无
- 配置文件：`../references/known_cases.yaml`、`../references/dimensions.yaml`

## 目录约定

```
app-risk-case-lookup/
├── SKILL.md
└── scripts/
    └── case_lookup.py
```
