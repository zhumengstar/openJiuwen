# AI 原生对公信贷智能体集群

| 中文名称 | AI 原生对公信贷智能体集群 |
| ---- | --------------------- |
| 英文名称 | corporate-credit-demo-agent |

以「1 个元调度 + 8 类专业智能体」构成的对公信贷审批协同引擎，遵循 AI 原生设计原则（智能体驱动、统一信贷状态中心、三层决策、人机协同双轨制、金融级可审计）。

## 基本功能

- 元调度智能体：拆解任务目标、动态分配编队、按风险等级调整流转路径
- 尽调智能体编队：工商信息采集、财务报表解析、舆情司法风险穿透、尽调报告生成
- 进件核验智能体：材料完整性/一致性校验、缺件补件清单生成
- 风控评审智能体编队：信用评分、反欺诈核验、合规刚性校验
- 数据驱动违约模型：Logistic 评分卡（WOE/IV → Logistic → 校准 → AUC/KS 评估 → 300~900 评分 L1~L5）
- 财务核验智能体：财报真实性核验、现金流与还款能力测算
- 财务工作台智能体：基于风险的转移定价（FTP）+ 放款流动性风险评估
- 押品管理智能体：押品准入、估值、抵押率、覆盖率与处置测算
- 放款核准智能体：核保条件校验、合同要素校验、放款指令生成
- 合规审计智能体：旁路全流程合规性审计，生成审计意见书

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 对公信贷授信审批总调度 + 领域智能体集群 |
| 触发方式 | HTTP API（dryrun Flask 后端调用） |
| 输入 | 企业名称、贷款金额、贷款用途、贷款期限（月）、模拟企业数据集 |
| 输出 | 结构化审批结果、尽调报告、审批意见书、转移定价与流动性评估、放款凭证、溯源 JSON |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/*.py` | 元调度 + 8 类专业智能体、统一状态中心、三层决策、规则引擎 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 暂无引用，评分/合规逻辑内聚于本目录 |
| 本目录引用声明 | 无 `*.ref.yaml` | 不引用 workshop 资产 |
| 验收 | `tests/` | pytest 单测覆盖低/中/高风险链路 |

## 目录结构

```
agent/
├── README.md
├── metadata.json
├── .env.example
├── llm_env.py      # 大模型配置与调用（OpenAI 兼容）
├── config.py       # 评分权重、阈值、路径
├── state.py        # 统一信贷状态中心 + 事件溯源
├── tools.py        # 信贷工具集（工商/财报/评分/合规/舆情）
├── risk_model.py   # 数据驱动违约模型（Logistic 评分卡，纯 numpy）
├── pricing.py      # 财务工作台：基于风险的转移定价 + 放款流动性风险评估
├── agents.py       # 智能体集群（元调度 + 各编队）
├── report.py       # 尽调/审批报告生成与溯源 HTML
└── engine.py       # 编排主入口 run_credit_application()
```

## 快速开始

```bash
cd community/finance/scenario/corporate-credit-demo
cp .env.example .env
# 将 API_KEY 填为 __YOUR_API_KEY__、API_URL 填为 __YOUR_BASE_URL__、MODEL_ID 填为 __YOUR_MODEL_ID__

pip install -r requirements.txt
python -m agent.engine
```

## 配置与安全

- 严禁将真实密钥写入仓库；`.env` 已被 `.gitignore` 排除，仅本地使用
- 仅使用 `.env.example` 说明变量名，值统一用 `__YOUR_*__` 占位
- 全部演示数据为脱敏模拟数据，不含真实客户资产或敏感信息
- 评分/合规为本地确定性计算，报告生成调用大模型接口