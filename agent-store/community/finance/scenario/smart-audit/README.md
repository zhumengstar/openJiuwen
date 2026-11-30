# smart-audit — 智能审核

| 中文名称 | 智能审核       |
| ---- | -------------- |
| 英文名称 | smart-audit |

围绕银行凭证的智能审核场景：对限额解控等业务的凭证图片做图像分类与合规 / 完整性 / 相关性多维度审核，并对各类凭证做分类 → 质量评估 → 字段定位 → 要素结构化提取，覆盖审核与提取两条工作流的冷启动、标注、自进化与运营迭代。

## 基本功能

- 限额解控凭证审核：图像分类（身份类 / 来源类 / 关系证明 / 审查表）→ 合规性、完整性、相关性并行审核 → 结构化审核结论
- 凭证要素提取：凭证分类 → 图像质量与元素等级评估 → 字段边界框定位 → 要素结构化提取（含信用证专用两阶段流水线）
- 审核与提取提示词冷启动生成与迭代优化
- 可运行全栈工作台：审核工作台（冷启动 / 标注 / 自进化 / 助手 / 运营）与提取工作台（基线 / 入库 / 分类 / 提取 / 演进）

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 银行限额解控审核岗、凭证要素录入岗、合规审核员 |
| 典型触发 | 限额解控申请提交凭证、新类型凭证需结构化提取、审核提示词需冷启动或迭代 |
| 金融子域 | 合规 / 运营（限额解控、凭证审核、要素提取） |
| 输入 | 凭证图片（文件路径 / base64）、申请人 / 交易信息、业务场景参数、规则文档 |
| 输出 | 审核结论（通过 / 不通过 / 待人工）、结构化字段、提示词、标注与 Badcase |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 空 | 无独立 Agent 实现；编排逻辑内嵌于 `dryrun/` 工作台后端 |
| `dryrun/` | 有内容 | 智能信贷审核可运行样板（Next.js 全栈：材料审核 / 信贷审批 / 规则配置）；见 [`dryrun/README.md`](dryrun/README.md) |
| `skills/` | 仅引用 | 11 个 `*.ref.yaml` → `workshop/skills/smart-audit/`（审核 5 + 提取 6） |
| `mcp/` | 空 | 无 |
| `tools/` | 空 | 无 |
| `dataset/` | 空 | 无脱敏样例数据 |
| `model/` | 空 | 无模型资产 |
| `testcase/` | 空 | 无独立测试用例（测试在各 Skill 与 dryrun 子工程内） |

## workshop 引用

- skill：`smart-audit`（组合包，24 个子 Skill）— [`../../workshop/skills/smart-audit/`](../../workshop/skills/smart-audit/)
  - 限额解控审核：`audit-limit-release-img-classify`、`audit-limit-release-compliance-analyze`、`audit-limit-release-integrity-analyze`、`audit-limit-release-relevance-analyze`、`audit-prompt-cold-start`
  - 凭证要素提取：`extractor-img-classify`、`extractor-img-feature-judge`、`extractor-img-bbox-locate`、`extractor-general-factor-extract`、`extractor-credit-letter-factor-extract`、`extractor-prompt-cold-start`
  - 银行流水/贷款申请表场景提取：`extractor-credit-audit-bank-statement-scene`、`extractor-credit-audit-loan-application-scene`
  - 智能信贷审核：`audit-credit-smart-credit-due-diligence`、`audit-credit-smart-credit-financial-report`、`audit-credit-smart-credit-post-loan-inspection`、`audit-credit-smart-credit-report-batch-parsing`、`audit-credit-smart-credit-transaction-analysis`、`audit-credit-smart-credit-transaction-report`、`audit-credit-smart-credit-asset-liability`、`audit-credit-smart-credit-borrower-eligibility`、`audit-credit-smart-credit-income-verification`、`audit-credit-smart-credit-repayment-capacity`、`audit-credit-smart-credit-basic-rules`
- mcp：无
- tool：无

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；可运行样板见：
- 智能信贷审核：[`dryrun/smart-credit-audit-demo/README.md`](dryrun/smart-credit-audit-demo/README.md)（Next.js，前端 3000，离线 mock / 真实 AI 双模式）

## 合规与免责

- 审核 / 提取结论由 AI Agent 自动生成，仅供参考，不构成最终监管报送、法律意见或合规决策依据，结果须经合格人员复核。
- C2 级个人金融信息（身份证号、银行卡号等）按 JR/T 0171-2020 掩码；演示语料须脱敏。
