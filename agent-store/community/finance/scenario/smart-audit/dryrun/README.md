# 智能审核可运行样板

> 本文件是 smart-audit 场景 **DryRun（可运行样板）** 目录的入口 README，按业务场景 README 模板组织。
> 当 `scenario/<scenario-name>/dryrun/` 有实质内容（非仅 `.gitkeep`）时提供本文件。

| 中文名称 | 智能审核可运行样板       |
| ---- | -------------------- |
| 英文名称 | smart-audit-dryrun   |

本目录承载 smart-audit 场景的可运行样板，端到端演示智能信贷审核全流程：材料录入 → 材料审核 → 信贷审批 → 规则配置，接入云平台 ModelArts 多模态大模型做 AI 流式审核。

## 基本功能

- 材料审核：银行流水凭证预览（SVG 红框高亮）+ OCR 解析 + 校验结论，坏案例可触发驳回重拍
- 信贷审批：4 路并行 AI 流式审核（借款人主体资格 / 收入交叉验证 / 资产负债核实 / 偿债能力）→ 规则判定 → 三态决策（通过 / 风险覆盖 / 拒绝）
- 规则配置：上传政策文件 → AI 流式解析审核要点与规则 → 业务专家编辑启用
- 全流程角色串联：客户经理 → 录审专员 → 审批专家 → 业务专家

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 客户经理、材料录审专员、信贷审批专家、业务规则专家 |
| 典型触发 | 贷款申请提交、材料审核与补件、信贷审批 AI 辅助决策、政策规则解析与启用 |
| 金融子域 | 合规 / 信贷（智能信贷审核、材料审核、规则配置） |
| 输入 | 贷款申请表单、银行流水凭证图片、政策文件、业务规则文档 |
| 输出 | 材料校验结论、4 路 AI 审核结果、审批决策（通过 / 风险覆盖 / 拒绝）、结构化审核规则 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `smart-credit-audit-demo/` | 有内容 | 智能信贷审核可运行样板（Next.js 16 + React 19 全栈），覆盖材料审核 / 信贷审批 / 规则配置全流程；见 [`smart-credit-audit-demo/README.md`](smart-credit-audit-demo/README.md) |
| `.gitkeep` | 占位 | 目录占位（已有实质内容，保留） |

> 原有的 `audit-dev-workbench/`（审核工作台）与 `extractor-dev-workbench/`（提取工作台）两个样板已从本目录移除。

## workshop 引用

- skill：`smart-audit`（组合包）— [`../../../workshop/skills/smart-audit/`](../../../workshop/skills/smart-audit/)
  - 智能信贷审核：`audit-credit-smart-credit-due-diligence`、`audit-credit-smart-credit-financial-report`、`audit-credit-smart-credit-post-loan-inspection`、`audit-credit-smart-credit-report-batch-parsing`、`audit-credit-smart-credit-transaction-analysis`、`audit-credit-smart-credit-transaction-report`、`audit-credit-smart-credit-asset-liability`、`audit-credit-smart-credit-borrower-eligibility`、`audit-credit-smart-credit-income-verification`、`audit-credit-smart-credit-repayment-capacity`、`audit-credit-smart-credit-basic-rules`
- mcp：无
- tool：无

## 如何运行

优先查看 [`smart-credit-audit-demo/README.md`](smart-credit-audit-demo/README.md)。离线演示默认 `USE_LOCAL_DB=true` + `USE_MOCK_WORKFLOW=true`，`npm install && npm run dev` 后访问 http://localhost:3000。

## 合规与免责

- 审核 / 审批结论由 AI 自动生成，仅供参考，不构成最终信贷决策或合规依据，结果须经合格人员复核。
- C2 级个人金融信息（身份证号、银行卡号等）按 JR/T 0171-2020 掩码；演示语料须脱敏，仓库不携带任何真实银行流水图片。

## 架构概览

```
前端 / CLI  →  后端 / Agent  →  Skill / MCP / 外部服务
```

## 快速开始

```bash
# 进入本目录后按 .env.example / 脚本说明配置并启动
```

## 目录说明

| 路径 | 说明 |
|------|------|
| （见本目录） | 按实际子目录补充说明 |

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 演示语料须脱敏，禁止真实客户 PII / 生产地址入库

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop | `../../../workshop/…` |
