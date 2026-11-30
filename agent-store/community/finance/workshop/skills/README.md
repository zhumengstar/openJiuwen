# skills — 金融精品 Skill

本目录位于 `workshop/skills/`，存放跨场景可复用的精品 Skill（**实现真源**）。场景侧通过 `scenario/*/skills/*.ref.yaml` 引用，不在此维护业务工程。

## 目录定位

`skills` 聚焦「能做什么」——将金融领域能力封装为 Agent 可加载的 Skill。

## 当前资产（清单）

当前共 **26** 个 Skill 资产目录（不含 `_skill_template`）；按叶子（`SKILL.md`）计 **89**。

### 已挂场景

| 英文名称 | 形态 | 中文名称 | 关联场景 | 叶子 |
|----------|------|----------|----------|------|
| `aml-case-assistant` | 组合包 | 反洗钱案例研判助手 Skill 组合包 | [`aml-case-assistant`](../../scenario/aml-case-assistant/) | 3 |
| `app-risk-suite` | 组合包 | 银行保险AI应用风险分级技能组合包 | [`financial-app-risk-governance`](../../scenario/financial-app-risk-governance/) | 8 |
| `asset-custody-reconciliation-scene-demo` | 组合包 | 资产托管对账场景 Skill 组合包 | [`asset-custody-reconciliation-scene-demo`](../../scenario/asset-custody-reconciliation-scene-demo/) | 4 |
| `bond-quote-parse` | 原子 | 债券群聊报价解析 Skill | [`bond-assistant`](../../scenario/bond-assistant/) | 1 |
| `broker-suitability-desk` | 组合包 | 证券经纪适当性工作台 Skill 组合包 | [`broker-suitability-desk`](../../scenario/broker-suitability-desk/) | 4 |
| `faq-mining-pipeline` | 原子 | FAQ 挖掘流水线 | [`marketing-assistant`](../../scenario/marketing-assistant/) | 1 |
| `free-writing` | 组合包 | 自由写作技能组合包 | [`smart-research`](../../scenario/smart-research/) | 2 |
| `ib-disclosure-assistant` | 组合包 | 投行信息披露助手 Skill 组合包 | [`ib-disclosure-assistant`](../../scenario/ib-disclosure-assistant/) | 4 |
| `intelligent-training-coach` | 组合包 | 智能陪练技能组合包 | [`intelligent-training-coach`](../../scenario/intelligent-training-coach/) | 5 |
| `post-loan-risk-eval-agent` | 原子 | 企业贷后风险评估技能 | [`post-loan-risk-eval-agent`](../../scenario/post-loan-risk-eval-agent/) | 1 |
| `quant-factor-mining` | 原子 | 量化因子挖掘 | [`quant-factor-mining`](../../scenario/quant-factor-mining/) | 1 |
| `question-chain-visualization` | 组合包 | 问题链可视化技能组合包 | [`question_chain_visualization`](../../scenario/question_chain_visualization/) | 5 |
| `research-compliance-desk` | 组合包 | 研报合规审阅台 Skill 组合包 | [`research-compliance-desk`](../../scenario/research-compliance-desk/) | 3 |
| `smart-audit` | 组合包 | 智能审核技能组合包 | [`smart-audit`](../../scenario/smart-audit/) | 24 |
| `trade-finance-doc-check` | 组合包 | 贸易融资单据审单助手 Skill 组合包 | [`trade-finance-doc-check`](../../scenario/trade-finance-doc-check/) | 2 |
| `wealth_purchase` | 组合包 | 理财购买技能组合包 | 理财购买相关场景 / 面客组网 | 4 |
| `wealthpilot` | 组合包 | 财富客户经理助手 Skill 组合包 | [`wealthpilot`](../../scenario/wealthpilot/) | 6 |

### 未挂场景（横切 / 仅能力件）

| 英文名称 | 形态 | 中文名称 | 叶子 | 说明 |
|----------|------|----------|------|------|
| `bank-business-analysis` | 原子/组合包 README | 银行经营分析 | 1 | 覆盖效益、存贷规模、利差、中收、资产质量五维分析 |
| `convertible-terms-digest` | 原子 | 可转债条款速读 | 1 | 独立沉淀，无强制绑定场景 |
| `esg-passage-review` | 原子 | ESG 披露段落审阅 | 1 | 独立沉淀，无强制绑定场景 |
| `fraud-pattern-mining` | 原子 | 个人反欺诈涉案模式挖掘 | 1 | 基于黑样本特征做涉案模式聚类 |
| `fund-collection` | 原子 | 资金归集 | 1 | 查理财余额并 Handoff 下游购买 Skill |
| `ic-minutes-structurer` | 原子 | 投委会纪要结构化 | 1 | 独立沉淀，无强制绑定场景 |
| `openjiuwen-memory-adapter-design` | 原子 | openJiuwen 记忆对接适配设计技能 | 1 | 生成记忆对接适配设计文档 |
| `peer-comps-narrative` | 原子 | 可比公司文字对照 | 1 | 独立沉淀，无强制绑定场景 |
| `sec-core-kunpeng-perf` | 组合包 | 证券核心场景鲲鹏950性能测试与调优 | 3 | 性能测试 / 执行监控 / 诊断调优 |

合规/风控类 Skill 不可用于正式监管报送、法律意见或合规决策；结果须经合格人员复核。

## 与其他目录的关系

| 目录 | 职责 |
|------|------|
| `scenario/*/skills/` | 场景侧引用入口（多为 `.ref.yaml`） |
| `workshop/mcp/` | 精品 MCP |
| `workshop/tools/` | 精品 Tools |

## 目录约定

原子 Skill 与组合包结构不同：

- **原子 Skill**：仅需根目录 `SKILL.md`，**不需要** `README.md`
- **技能组合包**：根目录 `README.md` 必填；每个子目录各含 `SKILL.md`

```
# 原子 Skill
<skill-name>/
├── SKILL.md           # 必填
├── scripts/           # 可选
├── references/        # 可选
└── assets/            # 可选

# 技能组合包
<skill-pack-name>/
├── README.md          # 组合包必填（含中英文名称表）
├── <sub-skill-a>/
│   └── SKILL.md
├── <sub-skill-b>/
│   └── SKILL.md
└── scripts/ references/ assets/   # 可选共享
```

## 贡献说明

1. 真源只放本目录；场景侧加 ref，勿长期拷贝
2. 不提交密钥与未脱敏语料
3. 遵循仓库 [贡献指南](../../../../CONTRIBUTING.md)
