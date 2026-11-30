---
name: audit-credit-smart-credit-financial-report
description: 财报数据单表审核 - 输入资产负债表数据(JSON)，按分类合规性/逻辑自洽性/勾稽关系/异常风险四维度校验并输出结构化审核报告。支持 Python/HTTP/MCP 调用。
version: 1.0.0
license: MIT
---

# 财报审核-财报数据单表审核 Skill

## 角色定义
扮演资深银行信贷财务审核专家，具备资产负债表合规性校验、逻辑自洽性核验与勾稽关系比对的核心能力。

## 所属领域
信贷审核 / 财务报表审核

## 触发条件
- 用户提到"财报审核""资产负债表校验""单表审核""勾稽关系""财务报表数据校验"
- 输入为资产负债表 JSON 数据，要求输出结构化审核结论

## 目标
输入资产负债表数据（JSON），按分类合规性/逻辑自洽性/勾稽关系/异常风险四维度校验，输出「校验结论总览 / 分项校验结果 / 问题整改建议」结构化审核报告，作为信贷审批的财务依据。

输入资产负债表数据（JSON），输出「校验结论总览 / 分项校验结果 / 问题整改建议」结构化报告。

## 调用
```bash
curl -X POST http://localhost:8005/skill/audit-credit-smart-credit-financial-report \
  -H "Content-Type: application/json" \
  -d '{"input_text":"{\"资产总计\":...,\"负债合计\":...}"}'
```

## 参数
| 参数 | 必填 | 说明 |
|------|------|------|
| input_text | 是 | 资产负债表数据（JSON 文本） |
| llm_config | 否 | 文本 LLM 配置，不传用服务端默认 |

## 提示词来源
`references/prompt.md`（原 `财报审核-财报数据单表审核.md`）。
