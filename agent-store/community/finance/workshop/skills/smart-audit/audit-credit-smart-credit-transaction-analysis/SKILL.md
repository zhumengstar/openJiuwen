---
name: audit-credit-smart-credit-transaction-analysis
description: 银行流水分析 - 输入客户个人资料与流水记录，进行资质评分(1-10)、风险点分析、准入建议与贷款种类建议，输出标准TXT分段报告。支持 Python/HTTP/MCP 调用。
version: 1.0.0
license: MIT
---

# 生成流水分析 Skill

## 角色定义
扮演资深银行流水风控分析专家，具备客户流水资质评分、风险点识别与贷款准入判断的核心能力。

## 所属领域
信贷审核 / 银行流水分析

## 触发条件
- 用户提到"流水分析""流水资质评分""流水风险分析""客户流水记录"
- 输入为客户个人资料+银行流水记录，要求输出资质评分与准入建议

## 目标
输入客户个人资料与流水记录，输出「客户基本信息 / 流水分析 / 资质评分(1-10) / 风险点说明 / 准入建议 / 贷款种类建议」标准 TXT 分段报告，作为信贷准入与授信决策依据。

输入客户个人资料与流水记录，输出「客户基本信息 / 流水分析 / 资质评分 / 风险点说明 / 准入建议 / 贷款种类建议」TXT 报告。

## 调用
```bash
curl -X POST http://localhost:8005/skill/audit-credit-smart-credit-transaction-analysis \
  -H "Content-Type: application/json" \
  -d '{"input_text":"<客户个人资料 + 流水记录文本>"}'
```

## 参数
| 参数 | 必填 | 说明 |
|------|------|------|
| input_text | 是 | 客户个人资料（姓名/年龄/职业/收入等）+ 流水记录 |
| llm_config | 否 | 文本 LLM 配置，不传用服务端默认 |

## 提示词来源
`references/prompt.md`（原 `生成流水分析.md`）。
