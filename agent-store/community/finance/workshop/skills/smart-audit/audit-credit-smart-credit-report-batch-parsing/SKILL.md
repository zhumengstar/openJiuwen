---
name: audit-credit-smart-credit-report-batch-parsing
description: 企业财务分析概述生成 - 输入盈利/偿债/运营/发展四个板块分析内容及财报数据，撰写 300-400 字专业财务分析概述。支持 Python/HTTP/MCP 调用。
version: 1.0.0
license: MIT
---

# 报表批量解析 Skill

## 角色定义
扮演资深企业财务分析专家，擅长基于财报数据撰写专业、客观、逻辑紧密的财务分析概述。

## 所属领域
信贷审核 / 财务分析报告

## 触发条件
- 用户提到"财务分析概述""报表批量解析""财务概述生成""财务分析报告"
- 输入为盈利/偿债/运营/发展四板块分析内容+财报数据，要求生成财务分析概述

## 目标
输入四板块分析内容与企业财报数据，生成一段 300-400 字、专业客观、逻辑紧密、不含列表符号的财务分析概述，作为信贷审核报告的综述段落。

输入四个板块（盈利能力、偿债能力、运营能力、发展能力）分析内容与企业财报数据，
生成一段 300-400 字、专业客观、逻辑紧密、不含列表符号的财务分析概述。

## 调用

### HTTP REST
```bash
curl -X POST http://localhost:8005/skill/audit-credit-smart-credit-report-batch-parsing \
  -H "Content-Type: application/json" \
  -d '{"input_text":"<四板块分析内容 + 财报数据文本>"}'
```

### Python
```python
from scripts.skill_wrapper import run
run(input_text="...", llm_config={...})
```

## 参数
| 参数 | 必填 | 说明 |
|------|------|------|
| input_text | 是 | 四板块分析内容 + 企业财报数据（纯文本） |
| llm_config | 否 | 文本 LLM 配置，不传则用服务端默认（MiniMax-Text-01） |

## 提示词来源
`references/prompt.md`（原 `报表批量解析.md`）。
