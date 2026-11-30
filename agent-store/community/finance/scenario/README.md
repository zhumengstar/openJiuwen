# scenario — 金融业务场景

本目录位于 `community/finance/scenario/`，每个子目录是一个业务场景方案（含可选 `agent/`、`dryrun/` 及对 `workshop/` 的引用）。模板目录 `_scenario_template/` 不计入资产清单。

## 当前资产（清单）

| 英文名称 | 中文名称 |
|----------|----------|
| `aml-case-assistant` | 反洗钱案例研判助手 |
| `asset-custody-reconciliation-scene-demo` | 资产托管对账场景演示 |
| `bank-ftp-transfer-pricing` | 银行 FTP 客户转移定价 |
| `bank-liqrisk-kit` | 流动性风险计量开源课题 |
| `bank-mktrisk-kit` | 市场风险计量开源课题 |
| `bank-oprisk-kit` | 操作风险计量开源课题 |
| `bond-assistant` | 债券报价助手 |
| `broker-suitability-desk` | 证券经纪适当性工作台 |
| `corporate-credit-demo` | AI 原生对公信贷系统 |
| `credit-case-agent` | 信贷案件智能体 |
| `customer-facing` | 面客智能体 |
| `customer-profile` | 客户画像 |
| `debt-risk-logistic-model` | 债项信用风险评估 |
| `entity-risk-logistic-model` | 主体违约风险评估引擎 |
| `financial-app-risk-governance` | 金融AI应用风险治理场景 |
| `fintable-extract` | 财报目录提取 |
| `ib-disclosure-assistant` | 投行信息披露助手 |
| `intelligent-training-coach` | 智能陪练 |
| `marketing-assistant` | 营销助手 |
| `mobile-bank` | 手机银行 |
| `post-loan-risk-eval-agent` | 企业贷后风险评估智能体 |
| `privatebank-ai-advisor` | 私银AI决策协同 |
| `privatebank-genrec` | 私银生成式推荐 |
| `quant-factor-mining` | 量化因子挖掘 |
| `question_chain_visualization` | 问题链可视化 |
| `research-compliance-desk` | 研报合规审阅台 |
| `risk-llm-coach` | 银行风控智能交互编排 |
| `sec-qa-prompt-opt-kit` | 证券 QA 提示词优化工具 |
| `smart-audit` | 智能审核 |
| `smart-research` | 金融专业报告生成与核验（FRC） |
| `stock-risk-assessment` | 股票池组合风险评估 |
| `trade-finance-doc-check` | 贸易融资单据审单助手 |
| `wealthpilot` | 财富客户经理助手 |

当前共 **33** 个场景（不含模板）。中文名称以各场景根 `README.md` 为准。

## 贡献说明

新场景从 [`_scenario_template/`](_scenario_template/) 复制，并同步更新本清单与 [`../README.md`](../README.md)。
