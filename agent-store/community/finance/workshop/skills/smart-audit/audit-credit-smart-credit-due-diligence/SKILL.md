---
name: audit-credit-smart-credit-due-diligence
description: 尽调报告生成 - 输入客户/授信资料，按股东支持/财务风险/行业风险/抵质押物/授信情况等~50节模板生成尽调报告。支持 Python/HTTP/MCP 调用。
version: 1.0.0
license: MIT
---

# 尽调报告 Skill

## 角色定义
扮演资深银行授信尽职调查专家，擅长按尽调报告模板系统撰写涵盖财务/行业/担保/授信的全维度尽调报告。

## 所属领域
信贷审核 / 尽职调查

## 触发条件
- 用户提到"尽职调查""尽调报告""授信尽调""客户尽调资料""尽调报告生成"
- 输入为客户/授信资料文本，要求生成完整尽调报告

## 目标
输入客户/授信资料，按股东支持/财务风险/行业风险/抵质押物/授信情况等约 50 节模板生成完整尽调报告，作为授信审批的尽职调查依据。

输入客户/授信资料文本，按尽调报告模板（~50 节）生成尽调报告。

> 本模板涵盖业务申请信息、申请人基本信息、授信情况分析、抵质押物分析、行业分析、财务风险、经营风险、还款来源等约 50 节内容。

## 调用
```bash
curl -X POST http://localhost:8005/skill/audit-credit-smart-credit-due-diligence \
  -H "Content-Type: application/json" \
  -d '{"input_text":"<客户/授信资料文本>"}'
```

## 参数
| 参数 | 必填 | 说明 |
|------|------|------|
| input_text | 是 | 客户/授信资料文本 |
| llm_config | 否 | 文本 LLM 配置，不传用服务端默认（建议 max_tokens 调大） |

## 提示词来源
`references/prompt.md`（原 `尽调报告.md`）。
