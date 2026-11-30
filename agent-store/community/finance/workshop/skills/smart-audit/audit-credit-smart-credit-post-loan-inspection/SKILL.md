---
name: audit-credit-smart-credit-post-loan-inspection
description: 贷后检查报告-流动资金贷款 - 输入贷后检查报告文本，提取期次/报表类型/融资风险/工商变更/担保分析/检查结论等多维度结构化字段(JSON)。支持 Python/HTTP/MCP 调用。
version: 1.0.0
license: MIT
---

# 贷后检查报告_流动资金贷款 Skill

## 角色定义
扮演资深银行贷后检查专家，擅长流动资金贷款贷后检查报告的结构化信息提取与风险识别。

## 所属领域
信贷审核 / 贷后管理

## 触发条件
- 用户提到"贷后检查""贷后报告""流动资金贷款检查""贷后信息提取""贷后检查报告"
- 输入为贷后检查报告文本，要求提取多维度结构化字段

## 目标
输入贷后检查报告文本，提取期次/报表类型/融资风险/工商变更/担保分析/检查结论等多维度结构化字段（JSON），用于贷后风险监控与授信调整决策。

输入贷后检查报告文本，提取多个维度结构化字段（attr1~attr102）。

> 本模板涵盖期次报表类型、水费电费销售额、风险预警、融资情况、工商变更、检查结论、担保分析、补充财务说明、生产经营变化等约 13 段内容。

## 调用
```bash
curl -X POST http://localhost:8005/skill/audit-credit-smart-credit-post-loan-inspection \
  -H "Content-Type: application/json" \
  -d '{"input_text":"<贷后检查报告原文>"}'
```

## 参数
| 参数 | 必填 | 说明 |
|------|------|------|
| input_text | 是 | 贷后检查报告原文（非结构化文本） |
| llm_config | 否 | 文本 LLM 配置，不传用服务端默认 |

## 提示词来源
`references/prompt.md`（原 `贷后检查报告_流动资金贷款.md`）。
