---
name: web-search
description: >-
  对给定查询进行多引擎网页搜索（Tavily 优先，DuckDuckGo / Bing 补充），返回结构化结果列表。
  当 Agent 需要外部资料佐证、寻找事实来源时使用；
  输入为查询字符串和最大结果数，输出为 {title, url, snippet} 列表。
compatibility: >-
  可选 Tavily API Key 提升质量；不依赖 LLM。
metadata:
  author: question_chain_visualization
  version: "0.1.0"
  schema_version: "1.0"
  zh_name: "多引擎网页搜索技能"
  category: "投研"
  scenario_refs: ["question_chain_visualization"]
---

# 多引擎网页搜索技能

| 中文名称 | 多引擎网页搜索技能 |
| ---- | ------------ |
| 英文名称 | web-search |

## 基本功能

- 按优先级调用 Tavily → DuckDuckGo → Bing，自动 fallback
- 返回结构化的标题、链接、摘要
- 支持 web / academic / news 三种 scope

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 需要外部资料佐证研究结论时 |
| 不适用 | 已有充足材料、或问题属于主观判断无需外部证据时 |
| 目标用户 | 投研分析、行业研究人员 |
| 输入 | 查询字符串、最大结果数、scope |
| 输出 | `[{title, url, snippet, content?}]` 列表 |

## 何时使用

用户提到："搜索一下 …"、"找资料 …"、"有什么最新进展"…

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `query` | 是 | 搜索关键词 |
| `max_results` | 否 | 最大返回条数，默认 5 |
| `scope` | 否 | `web`（默认）/ `academic` / `news` |

## 输出契约

| 输出 | 说明 |
|------|------|
| `results` | `list[dict]`，每项 `{title, url, snippet}`，可能含 `content` 字段 |

## 步骤（Agent 执行指引）

1. 优先使用 Tavily（basic 模式），结果充足即返回
2. Tavily 失败/不足时回退 DuckDuckGo，再不足回退 Bing
3. 单次 Tavily 调用超时 20s，超过则进入下一阶段
4. Tavily API Key 连续失败 5 次后自动禁用 Tavily，本任务内不再重试

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `agent/backend/agents/searcher.py::search_web` | 主实现 |

## 依赖

- MCP：无
- 其他 Skill：无
- 环境变量：`TAVILY_API_KEY`（可选）、`TAVILY_USAGE_URL`（可选）

## 目录约定

```
web-search/
└── SKILL.md
```
