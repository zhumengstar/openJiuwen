# 主体违约风险评估模型 (Entity Risk Logistic Model)


| 中文名称 | 主体违约风险评估引擎                 |
| ---- | -------------------------- |
| 英文名称 | entity-risk-logistic-model |

## 基本功能

- **模拟样本生成**：10 维主体特征 + 因果标签，可控样本量与风险比例，合规无真实隐私依赖
- **标准风控流水线**：缺失值处理 → WOE/IV 筛选 → VIF 共线性剔除 → Logistic 回归拟合
- **概率校准与评分**：Platt Scaling / Isotonic 校准，违约概率映射为标准评分卡与 1–5 级风险分层
- **模型评估**：AUC、KS、PSI、Gini、混淆矩阵、ROC 等全套指标与可视化
- **阈值寻优**：最优 KS / 代价敏感 / F1 最大化等多种阈值策略
- **模块化引擎**：`agent/risk_engine/` 纯 Python 计算，可替换自有数据集或拓展 XGB/LightGBM

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 风控建模工程师、资管/量化风控分析师 |
| 典型触发 | 需对企业主体、交易对手或客户池建立违约概率基线模型 |
| 金融子域 | 信贷风控 / 主体风险 / 资管风控 |
| 输入 | 模拟或替换的主体特征表（财务、债务、经营舆情等） |
| 输出 | 违约概率、风险评分、风险等级、评估报告与 CSV 导出 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 主体违约风险建模引擎 `risk_engine/` + 全流程 CLI，须有 `agent/README.md` |
| `dryrun/` | 有内容 | Flask 后端 + Web 前端可运行样板，须有 `dryrun/README.md` |
| `skills/` | 空 | 未封装 skill |
| `mcp/` | 空 | 未对接 MCP 协议 |
| `tools/` | 空 | 核心逻辑集成在 `agent/risk_engine/` 中 |
| `dataset/` | 空 | 输入为运行时生成的模拟数据 |
| `model/` | 空 | 无模型训练/微调产物 |
| `doc/` | 有内容 | 业务介绍 / 算法规格 |
| `testcase/` | 有内容 | 单元测试 + 端到端测试 |

## workshop 引用

- skill: 无
- mcp: 无
- tool: 无

本场景的建模引擎、模拟数据生成与报表输出均为目录内自实现（`agent/risk_engine/`），未引用 `workshop/` 下的 skill / mcp / tool 资产。

## 如何运行

- 命令行全流程：`python agent/run_pipeline.py`，详见 [快速开始](#快速开始)
- Web 演示（Flask 前后端）：见 [dryrun/README.md](dryrun/README.md)
- 引擎模块说明：见 [agent/README.md](agent/README.md)

## 项目概述

基于 Logistic 回归构建主体违约风险评估模型，全程采用仿真模拟主体数据集，完整复现风控建模标准流水线：模拟样本生成→特征预处理→特征筛选→分层训练/验证→逻辑回归拟合→概率校准→风险打分→KS/AUC 评估→阈值寻优→风险分层。

**项目目标：** 提供一套标准化、可复用的主体风险基线建模模板，无真实隐私数据依赖，支持快速替换自有数据集，可作为风控建模入门基线，也可拓展接入机器学习模型（XGB、LightGBM）对比。

**适用场景：** 企业主体违约风险、交易对手风险、客户信用风险、标的暴雷概率评估（完美适配资管 / 量化风控场景）

## 开源亮点

- ✅ **全部模拟数据，合规无版权问题，开箱运行**
- ✅ **严格遵循信贷 / 主体风控建模工业流程（拒绝玩具 demo）**
- ✅ **输出主体违约概率、风险评分、风险等级划分（1-5级）**
- ✅ **全套模型评估指标：AUC、KS、PSI、Gini、混淆矩阵、ROC 曲线**
- ✅ **完整概率校准：Platt Scaling + Brier Score + ECE**
- ✅ **模块化代码，便于社区贡献：新增特征、样本模拟器、评分卡 (Scorecard)、特征 IV 计算**
- ✅ **预留接口，未来可对接股票池项目（上市公司主体风险联动组合风险）**

## 与 stock-risk-assessment 的关系

| 项目 | 关注点 | 风险类型 | 核心模型 |
|------|--------|---------|---------|
| **stock-risk-assessment** | 市场组合风险 | 连续收益风险 | CAPM (OLS + Newey-West) |
| **entity-risk-logistic-model** | 主体违约风险 | 二分类风险 | Logistic Regression |

两者互补：市场组合风险 + 主体违约风险 = 完整资管风险画像。

## 建模业务逻辑

### 目标变量 Y（二分类）

| 值 | 含义 |
|----|------|
| y=1 | 主体发生风险事件（违约、债务逾期、经营暴雷、重大诉讼） |
| y=0 | 主体经营正常，无风险事件 |

### 模拟特征体系

```mermaid
graph LR
    A[财务类特征] --> A1[资产负债率]
    A --> A2[流动比率]
    A --> A3[净利润增速]
    A --> A4[现金流覆盖率]
    B[债务特征] --> B1[短期债务规模]
    B --> B2[有息负债占比]
    B --> B3[对外担保余额]
    C[经营&舆情特征] --> C1[营收波动率]
    C --> C2[负面公告数量]
    C --> C3[股权质押比例]
```

`simulator.py` 内部通过因果方式生成标签：差财务指标更高概率触发 y=1，保证数据具备可预测性，模型 AUC 具备区分度。

## 核心能力

| 能力模块 | 说明 |
|---------|------|
| **模拟数据生成** | 10维主体特征 + 因果标签，可控样本量、风险比例、随机种子 |
| **特征工程** | 缺失值处理 → 分箱 → WOE编码 → IV筛选 → VIF共线性剔除 |
| **Logistic 回归** | sklearn（工程预测）+ statsmodels（统计推断 & p值显著性检验） |
| **概率校准** | Platt Scaling / Isotonic，输出 Brier Score + ECE |
| **模型评估** | AUC、KS曲线、Gini、PSI群体稳定性、混淆矩阵、Precision/Recall/F1 |
| **风险评分** | 标准评分卡刻度（600/50/PDO），违约概率→评分→5级风险等级 |
| **阈值优化** | 最优KS / 代价敏感 / F1最大化 三种方法 |
| **可视化** | ROC、KS曲线、风险分布、风险等级饼图、评分分布、WOE分箱图、特征系数图 |
| **风险报告** | 每个主体：违约概率、风险评分、风险等级，导出 CSV |

## 目录结构

```
entity-risk-logistic-model/
├── README.md
├── requirements.txt
├── .gitignore
├── agent/                              # 核心计算引擎（纯 Python，无 web 依赖）
│   └── risk_engine/
│       ├── __init__.py                 # 包入口，统一 API 导出
│       ├── config.yaml                 # 建模参数配置（所有模块参数中心化管理）
│       ├── simulator.py                # 模拟数据集生成器（因果机制）
│       ├── feature_engineering.py      # 特征工程（缺失值/分箱/WOE/IV/VIF）
│       ├── logistic_model.py           # Logistic 回归（sklearn + statsmodels）
│       ├── model_evaluation.py         # 模型评估（AUC/KS/PSI/混淆矩阵）
│       ├── risk_scorer.py              # 风险评分 & 阈值优化（评分卡）
│       ├── visualizer.py               # 可视化（8种风控图表）
│       └── run_pipeline.py             # 完整流水线演示脚本
├── dataset/                            # [预留] 数据集目录
├── doc/                                # [预留] 文档目录
├── model/                              # [预留] 模型文件目录
├── output/                             # 输出目录（图表、报告、CSV）
├── testcase/
│   ├── README.md
│   ├── ut/                             # 单元测试（5个模块）
│   │   ├── conftest.py
│   │   ├── test_simulator.py
│   │   ├── test_feature_engineering.py
│   │   ├── test_logistic_model.py
│   │   ├── test_evaluation.py
│   │   └── test_risk_scorer.py
│   └── e2e/                            # 端到端测试
│       ├── conftest.py
│       └── test_full_pipeline.py
├── mcp/                                # [预留] MCP 服务目录
├── skills/                             # [预留] Skill 引用目录
└── tools/                              # [预留] 工具引用目录
```

## 快速开始

### 环境要求

- Python ≥ 3.10
- pip

### 安装

```bash
cd entity-risk-logistic-model
pip install -r requirements.txt
```

### 运行完整流水线

```bash
python agent/run_pipeline.py
```

运行后将在 `output/` 目录下生成：
- `roc_curve.png` — ROC 曲线图
- `ks_curve.png` — KS 曲线图
- `risk_distribution.png` — 风险概率分布图
- `risk_level_pie.png` — 风险等级饼图
- `score_distribution.png` — 评分分布图
- `confusion_matrix.png` — 混淆矩阵热力图
- `woe_bins.png` — WOE 分箱分析图
- `coefficients.png` — 特征系数图

### 最小示例

```python
from risk_engine import (
    generate_entity_data,
    run_full_feature_engineering,
    LogisticConfig,
    train_logistic_sklearn,
    run_full_evaluation,
    run_full_scoring,
    generate_risk_report,
)

# 1. 生成模拟数据
sim = generate_entity_data()
data, features, target = sim.data, sim.feature_names, sim.target_name

# 2. 特征工程 (WOE/IV/VIF)
fe = run_full_feature_engineering(data, features, target, max_bins=10)

# 3. Logistic 回归训练
model = train_logistic_sklearn(
    fe.woe_data.values, data[target].values,
    feature_names=fe.selected_features,
    config=LogisticConfig(penalty="l1", class_weight="balanced"),
)

# 4. 预测 & 评估
probs = model.model.predict_proba(fe.woe_data.values)[:, 1]
eval_result = run_full_evaluation(data[target].values, probs)

# 5. 风险评分
score_result = run_full_scoring(
    list(data["entity_id"]), probs, data[target].values,
)

# 6. 导出报告
report = generate_risk_report(score_result, [], {})
report.to_csv("risk_report.csv", index=False)

print(f"AUC={eval_result.auc:.4f}, KS={eval_result.ks:.4f}")
```

## 完整建模流水线（工业标准流程）

```
Step 1: 仿真数据集生成  →  simulator.py
Step 2: 数据集划分      →  时序划分（train/val/test）
Step 3: 特征工程        →  缺失值处理 → 分箱 → WOE编码 → IV筛选 → VIF剔除
Step 4: Logistic 回归   →  sklearn (L1/L2) + statsmodels (p值)
Step 5: 概率校准        →  Platt Scaling / Isotonic
Step 6: 模型评估        →  AUC + KS + PSI + Gini + 混淆矩阵
Step 7: 阈值优化        →  最优KS / 代价敏感 / F1最大化
Step 8: 风险评分        →  标准评分卡刻度 (600/50/PDO)
Step 9: 风险分层        →  5级风险等级 (极低→极高)
Step 10: 输出报告       → CSV报告 + 8张可视化图表
```

## 核心算法

### Logistic 回归

$$P(y=1|X) = \frac{1}{1 + e^{-(\beta_0 + \beta_1 X_1 + ... + \beta_k X_k)}}$$

### WOE 编码

$$WOE_i = \ln\left(\frac{\text{Good}_i / \text{Good}_{\text{total}}}{\text{Bad}_i / \text{Bad}_{\text{total}}}\right)$$

### IV 值

$$IV = \sum_i \left(\frac{\text{Good}_i}{\text{Good}_{\text{total}}} - \frac{\text{Bad}_i}{\text{Bad}_{\text{total}}}\right) \times WOE_i$$

| IV 值 | 预测能力 |
|-------|---------|
| < 0.02 | 无预测能力 |
| 0.02 - 0.1 | 弱 |
| 0.1 - 0.3 | 中等 |
| 0.3 - 0.5 | 强 |
| > 0.5 | 极强 |

### 标准评分卡刻度

$$Score = BaseScore - Factor \times \ln(odds)$$

$$Factor = PDO / \ln(2)$$

### KS 统计量（风控核心指标）

$$KS = \max|TPR - FPR|$$

| KS 值 | 区分能力 |
|-------|---------|
| > 0.5 | 优秀 |
| 0.4 - 0.5 | 良好 |
| 0.3 - 0.4 | 一般 |
| 0.2 - 0.3 | 较弱 |
| < 0.2 | 差 |

### PSI 群体稳定性

$$PSI = \sum_i (\text{Actual}_i - \text{Expected}_i) \times \ln(\text{Actual}_i / \text{Expected}_i)$$

| PSI 值 | 判定 |
|--------|------|
| < 0.1 | 稳定 |
| 0.1 - 0.25 | 轻微变化 |
| > 0.25 | 显著变化 |

## 风险等级划分

| 等级 | 评分区间 | 标签 | 描述 |
|------|---------|------|------|
| L1 | 750 - 900 | 🟢 极低风险 | 主体信用质量极优，违约概率极低 |
| L2 | 650 - 749 | 🟡 低风险 | 经营稳健、财务健康，违约概率低 |
| L3 | 550 - 649 | 🟠 中风险 | 存在一定风险因素，需关注 |
| L4 | 450 - 549 | 🔴 高风险 | 多项指标预警，违约概率较高 |
| L5 | 300 - 449 | 🔴 极高风险 | 严重财务困境，大概率发生违约 |

## 模型评估指标说明

| 指标 | 含义 | 风控意义 |
|------|------|---------|
| **AUC** | ROC 曲线下面积 | 整体区分能力，>0.7 可用，>0.8 良好 |
| **KS** | Kolmogorov-Smirnov 统计量 | **风控最重要指标**，区分好坏样本能力 |
| **Gini** | 2×AUC - 1 | 与 AUC 等价的不纯度度量 |
| **PSI** | 群体稳定性指数 | 模型稳定性监控，<0.1 稳定 |
| **Precision** | TP/(TP+FP) | 预测为风险的样本中真正有风险的比例 |
| **Recall** | TP/(TP+FN) | 真正有风险的样本中被识别出来的比例 |

## 技术栈

| 组件 | 技术 |
|------|------|
| 科学计算 | numpy, pandas, scipy |
| 机器学习 | scikit-learn (LogisticRegression + CalibratedClassifierCV) |
| 统计推断 | statsmodels (Logit + p值显著性检验) |
| 可视化 | matplotlib, seaborn |
| 配置管理 | pyyaml |
| 测试 | pytest |

## 配置说明

所有建模参数集中在 `agent/risk_engine/config.yaml`：

```yaml
simulator:
  n_samples: 5000        # 样本量
  risk_ratio: 0.15       # 违约比例（不平衡样本）

feature_engineering:
  max_bins: 10           # 最大分箱数
  iv_threshold: 0.02     # IV筛选阈值
  vif_threshold: 10.0    # VIF共线性阈值

logistic_regression:
  penalty: l1            # L1 稀疏化
  class_weight: balanced # 处理不平衡样本

scoring:
  base_score: 600        # 评分卡基准分
  base_odds: 50          # 基准 odds
  pdo: 50                # odds翻倍时分数的变化量
```

## 后续迭代路线

### V1.0（当前版本）
- [x] 模拟数据集生成器（10维特征 + 因果标签）
- [x] 完整 Logistic 回归建模流水线
- [x] WOE/IV 特征工程 + VIF 共线性剔除
- [x] 全套评估指标 + 可视化（8张图表）
- [x] 标准评分卡转换 + 5级风险分层
- [x] Platt 概率校准 + Brier/ECE
- [x] sklearn + statsmodels 双实现

### V2.0（社区贡献方向）
- [ ] 接入真实数据集（专业行情与财报数据）
- [ ] XGBoost / LightGBM 对比模型
- [ ] 多期滚动建模（12/24/36个月窗口）
- [ ] 特征 SHAP 归因分析
- [ ] 蒙特卡洛压力测试
- [ ] Web 可视化仪表盘
- [ ] API 服务化部署（FastAPI）
- [ ] 对接 stock-risk-assessment（上市公司主体风险→组合风险联动）

## 运行测试

```bash
# 安装测试依赖
pip install -r testcase/ut/requirements-dev.txt

# 运行单元测试
python -m pytest testcase/ut/ -v

# 运行端到端测试
python -m pytest testcase/e2e/ -v

# 运行全部测试
python -m pytest testcase/ -v
```

## 开源协议

Apache License 2.0

---

**作者注：** 本仓库所有数据均为模拟生成，不包含任何真实企业信息。simulator 仅用于演示风控建模标准流水线，用户可替换为自有脱敏数据集。
