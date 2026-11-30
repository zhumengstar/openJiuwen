# entity-risk-logistic-model — 主体违约风险 Agent

| 中文名称 | 主体违约风险评估引擎                               |
| ---- | ---------------------------------------- |
| 英文名称 | entity-risk-logistic-model / risk_engine |

纯 Python 计算引擎：基于 Logistic 回归的主体违约二分类建模（模拟数据，无真实隐私）。与 `stock-risk-assessment`（组合市场风险 / CAPM）互补。

## 基本功能

- 模拟样本生成 → WOE/IV/VIF 特征工程 → L1/L2 Logistic（sklearn + statsmodels）→ Platt 校准
- 评估：AUC、KS、PSI、Gini、混淆矩阵及 ROC/KS 等可视化
- 风险评分卡（600/50/PDO）+ 五级风险分层 + 阈值优化
- 一键演示：`run_pipeline.py`；Web 演示见同场景 `../dryrun/`（端口 5300）

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 信贷/资管风控建模与教学演示 |
| 触发方式 | CLI 流水线 / DryRun Web |
| 输入 | 样本量、违约比例、随机种子等配置（`risk_engine/config.yaml`） |
| 输出 | 违约概率、评分、等级、CSV 与图表（`output/`） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/run_pipeline.py`、`agent/risk_engine/` | 模拟样本生成、特征工程、Logistic 训练与校准、评估、评分卡与可视化 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 引擎为目录内自实现 |
| 验收 | `../testcase/{ut,e2e}/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── run_pipeline.py
├── __init__.py
└── risk_engine/
    ├── simulator.py
    ├── feature_engineering.py
    ├── logistic_model.py
    ├── model_evaluation.py
    ├── risk_scorer.py
    ├── visualizer.py
    └── config.yaml
```

## 快速开始

```bash
cd community/finance/scenario/entity-risk-logistic-model/agent
pip install -r ../dryrun/requirements.txt   # 或按场景根 README 依赖
python run_pipeline.py
```

场景总览与 DryRun 说明见 [`../README.md`](../README.md)、[`../dryrun/README.md`](../dryrun/README.md)。

## 配置与安全

- 全部建模参数集中在 `risk_engine/config.yaml`，不在代码中硬编码
- 禁止提交 API Key；大模型相关变量仅通过 `.env.example` 说明变量名
- 全部数据为模拟生成，不含任何真实企业信息，模型不构成信贷决策依据
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
