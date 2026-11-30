---
name: app-risk-classify
description: >-
  输入应用名称和五维风险等级（业务场景重要性/应用规模/对客影响度/模型依赖度/模型复杂度），
  输出四级风险等级（高/中高/中/低）及完整判定过程。适用于AI应用上线前评估。
compatibility: >-
  Python 3.8+，依赖 PyYAML。无需 API Key，无需联网。
  核心脚本 scripts/classify.py 可独立运行。
metadata:
  author: finance-workshop
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "AI应用风险定级技能"
  category: "合规"
  parent_pack: "app-risk-suite"
---

# AI应用风险定级技能

> 叶子 Skill 模板（位于组合包子目录）。

| 中文名称 | AI应用风险定级技能   |
| ---- | ------------ |
| 英文名称 | app-risk-classify |

所属组合包：`app-risk-suite`

## 基本功能

- 五维风险等级（L1/L2/L3）输入，输出四级风险等级（高风险/中高风险/中风险/低风险）
- 返回完整判定过程（每级条件1与条件2的满足状态及描述）
- 返回五维雷达图数据（用于可视化展示）
- 支持命令行单次调用与 JSON 批量调用

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 用户需要评估AI应用风险等级、上线前风险评估 |
| 与兄弟 Skill 关系 | 前置：app-risk-dimension-guide；后置：app-risk-control-query |
| 输入 | 应用名称 + 五维等级（L1/L2/L3） |
| 输出 | JSON（风险等级 + 判定过程 + 雷达数据） |

## 何时使用

用户提到：`风险定级`、`风险评估`、`风险分级`、`判定等级`、`五维评估`

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| name | 是 | 应用名称 |
| scenario | 是 | 业务场景重要性：L1/L2/L3 |
| scale | 是 | 应用规模：L1/L2/L3 |
| impact | 是 | 对客影响度：L1/L2/L3 |
| dependency | 是 | 模型依赖度：L1/L2/L3 |
| complexity | 是 | 模型复杂度：L1/L2/L3 |

## 输出契约

| 输出 | 说明 |
|------|------|
| level | 风险等级：高风险/中高风险/中风险/低风险 |
| trace | 判定过程数组（每级条件1/条件2的满足状态与描述） |
| radar_data | 五维雷达图数据（各维度数值与指标） |

## 步骤

1. 接收应用名称与五维风险等级输入
2. 校验五维值是否为 L1/L2/L3
3. 调用规则引擎计算四级判定条件
4. 短路判定：从高风险起逐级判断，命中即止
5. 生成五维雷达图数据
6. 返回 JSON 结果

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/classify.py` | 核心风险分级引擎，支持命令行调用 |

```bash
python scripts/classify.py --name "大额资金转账" --scenario L3 --scale L2 --impact L3 --dependency L3 --complexity L3
```

## 依赖

- MCP：无
- 其他 Skill：无（可独立运行）
- 环境变量：无
- 配置文件：`../references/dimensions.yaml`

## 目录约定

```
app-risk-classify/
├── SKILL.md
├── scripts/
│   └── classify.py
└── assets/
    └── sample_input.json
```
