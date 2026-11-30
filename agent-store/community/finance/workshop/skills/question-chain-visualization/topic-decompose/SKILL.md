---
name: topic-decompose
description: >-
  将一个研究话题拆解为 3-4 个逐步深入的子问题，每个子问题带有简洁的分类关键词。
  当用户提出一个开放性的研究话题、希望从浅到深系统拆解时使用；
  输入为话题字符串，输出为结构化子问题列表（含 question/category）。
compatibility: >-
  需要可用 LLM；调用方须传入研究话题。
metadata:
  author: question_chain_visualization
  version: "0.1.0"
  schema_version: "1.0"
  zh_name: "研究话题拆解技能"
  category: "投研"
  scenario_refs: ["question_chain_visualization"]
---

# 研究话题拆解技能

| 中文名称 | 研究话题拆解技能 |
| ---- | ------------ |
| 英文名称 | topic-decompose |

## 基本功能

- 把一个研究话题拆解为 3-4 个递进子问题
- 为每个子问题标注 2-4 字的简洁主题分类（category）

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 用户提出一个开放性研究话题，需要拆解为可执行的子问题链 |
| 不适用 | 用户只问单一事实型问题、不需要研究流程时 |
| 目标用户 | 投研分析、行业研究、售前调研人员 |
| 输入 | 研究话题字符串 |
| 输出 | 子问题列表，每项含 `question` 与 `category` |

## 何时使用

用户提到："研究一下 …"、"分析 …"、"我想了解 …"、"拆解这个话题"…

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `topic` | 是 | 研究话题字符串，10-200 字 |
| `max_count` | 否 | 子问题数量上限，默认 4 |

## 输出契约

| 输出 | 说明 |
|------|------|
| `questions` | `list[SubQuestion]`，每项 `{question: str, category: str}` |

## 步骤（Agent 执行指引）

1. 第一个子问题聚焦背景和基本事实
2. 后续问题逐步深入：原因分析 → 影响评估 → 趋势预测
3. 每个子问题必须具体、可验证
4. 子问题之间应有逻辑递进关系
5. 每个子问题的 `category` 必须是 2-4 个字的简洁主题关键词，反映该问题的研究方向，
   例如：技术发展、市场规模、竞争格局、风险评估、政策影响、行业趋势

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `agent/backend/agents/decomposer.py::decompose_topic` | 主实现，调用 LLM structured output 产出 DecomposeResult |

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：`LLM_MODEL` / `LLM_PROVIDER` / `OPENAI_BASE_URL` / `OPENAI_API_KEY`

## 目录约定

```
topic-decompose/
└── SKILL.md
```
