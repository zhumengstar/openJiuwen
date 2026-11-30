---
name: gap-detect
description: >-
  评估当前研究结论是否存在知识缺口，并在有缺口时给出 2-3 个具体可搜索的后续追问。
  当 Agent 完成一轮 result-analyze、需要决定是否继续深挖时使用；
  输入为 question + conclusion + is_conclusive + depth/max_depth，
  输出为 {has_gaps, gap_summary, follow_up_questions}。
compatibility: >-
  需要可用 LLM。
metadata:
  author: question_chain_visualization
  version: "0.1.0"
  schema_version: "1.0"
  zh_name: "知识缺口检测技能"
  category: "投研"
  scenario_refs: ["question_chain_visualization"]
---

# 知识缺口检测技能

| 中文名称 | 知识缺口检测技能 |
| ---- | ------------ |
| 英文名称 | gap-detect |

## 基本功能

- 判断当前结论是否还有未覆盖的知识缺口
- 有缺口时给出 2-3 个具体、可搜索的后续问题
- 为每个追问按 5 维度量化打分（score 0-1）

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 完成一轮 result-analyze 后，决定是否继续深挖 |
| 不适用 | 已达到 max_depth 或用户明确停止研究时 |
| 目标用户 | 投研分析、行业研究人员 |
| 输入 | question + conclusion + is_conclusive + depth + max_depth |
| 输出 | `{has_gaps, gap_summary, follow_up_questions: [{question, category, score}]}` |

## 何时使用

Agent："这个结论够全面吗？"、"还有什么没覆盖到？"、"需要继续追问吗？"…

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `question` | 是 | 原始研究问题 |
| `conclusion` | 是 | 当前结论（来自 result-analyze） |
| `is_conclusive` | 是 | 结论是否明确（来自 result-analyze） |
| `depth` | 是 | 当前研究深度 |
| `max_depth` | 是 | 最大允许深度 |

## 输出契约

| 输出 | 说明 |
|------|------|
| `has_gaps` | bool，是否存在缺口 |
| `gap_summary` | str，缺口简述（≤80 字） |
| `follow_up_questions` | `list[FollowUpQuestion]`，每项 `{question, category, score}` |

## 步骤（Agent 执行指引）

1. 结论明确且充分时，`has_gaps=false`，`follow_up_questions=[]`
2. 存在缺口时，`has_gaps=true`，**必须**给出 2-3 个具体、可搜索的后续问题，禁止为空
3. 问题要比原问题更深入、更具体；`category` 用 2-4 个字
4. `gap_summary` 用不超过 80 字概括缺口，不要重复材料
5. `score` 按以下五维度量化打分，取加权平均（保留两位小数）：
   - 相关度 30% + 信息增量 25% + 问题具体性 20% + 深度推进 15% + 可验证性 10%
   - 每个维度取 0.0 / 0.25 / 0.5 / 0.75 / 1.0，score 范围为 0-1
6. 若无法给出可搜索的具体问题，必须将 `has_gaps` 设为 false，不得返回空追问

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `agent/backend/agents/gap_detector.py::detect_gaps` | 主实现，含重试与超时降级 |

## 依赖

- MCP：无
- 其他 Skill：result-analyze（提供 conclusion 输入）
- 环境变量：`LLM_MODEL` / `LLM_PROVIDER` / `OPENAI_BASE_URL` / `OPENAI_API_KEY`

## 目录约定

```
gap-detect/
└── SKILL.md
```
