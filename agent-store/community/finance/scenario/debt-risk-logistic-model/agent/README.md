# 债项信用风险评估引擎

| 中文名称 | 债项信用风险评估引擎             |
| ---- | ---------------------- |
| 英文名称 | debt-risk-logistic-model-agent |

纯 Python 计算引擎：基于 Logistic 回归的债项违约二分类建模，覆盖模拟数据生成 → WOE/IV/VIF 特征工程 → 模型训练与概率校准 → 评估 → 评分卡与风险分层 → 可视化，并提供全流程 CLI 脚本。

## 基本功能

- **模拟数据生成**：生成债项样本与违约标签（11 个风险维度），样本量、违约比例、随机种子等参数集中在 `risk_engine/config.yaml`
- **特征工程**：分位数分箱 → WOE 编码 → IV 值筛选 → VIF 多重共线性剔除
- **模型训练与校准**：Logistic 回归（L1/L2）+ Platt Scaling 概率校准（Brier Score / ECE）
- **模型评估**：AUC、KS、Gini、Precision/Recall/F1、PSI、混淆矩阵及 ROC/KS 等可视化
- **评分与可解释性**：标准评分卡刻度（600/50/PDO）、五级风险分层、SHAP 归因分析
- **一键演示**：`run_pipeline.py` 串联全流程；大模型分析未配置时回退规则建议

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 债项违约概率建模与评分卡引擎，供 CLI 与 Web DryRun 复用 |
| 触发方式 | CLI 流水线（`python agent/run_pipeline.py`）/ DryRun Web（`../dryrun/`） |
| 输入 | 债项特征数据规模与建模参数（正则化类型、IV/VIF 阈值、评分卡刻度等） |
| 输出 | 违约概率、风险评分与等级、AUC/KS 等指标、CSV 与图表（`output/`） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/run_pipeline.py`、`agent/risk_engine/` | 数据生成、特征工程、模型训练与校准、评估、评分与可视化 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 引擎为目录内自实现 |
| 验收 | `../testcase/` | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── run_pipeline.py            # 全流程 CLI 演示脚本
└── risk_engine/
    ├── config.yaml            # 建模参数配置（中心化管理）
    ├── simulator.py           # 债项模拟样本生成器
    ├── feature_engineering.py # 特征工程（分箱/WOE/IV/VIF）
    ├── logistic_model.py      # Logistic 回归训练
    ├── model_evaluation.py    # 模型评估（AUC/KS/PSI/混淆矩阵）
    ├── risk_scorer.py         # 风险评分卡与阈值优化
    ├── shap_analyzer.py       # SHAP 特征归因分析
    ├── visualizer.py          # 风控可视化图表
    └── llm_analysis.py        # 大模型智能分析（未配置回退规则建议）
```

## 快速开始

```bash
cd community/finance/scenario/debt-risk-logistic-model
pip install -r requirements.txt

# 安装与启动
python agent/run_pipeline.py

# 验收
# 检查 output/ 下生成的评估指标、报告 CSV 与图表产物
```

## 配置与安全

- 全部建模参数集中在 `risk_engine/config.yaml`，不在代码中硬编码
- 禁止提交 API Key；大模型相关变量仅通过 `.env.example` 说明变量名
- 全部数据为模拟生成，不含任何真实债务或企业信息，模型不构成信贷决策依据
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
