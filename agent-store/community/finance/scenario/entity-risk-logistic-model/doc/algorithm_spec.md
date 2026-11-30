# 企业主体违约风险模型 — 算法规格（公式 ↔ 代码映射）

> 全部系数与分档为**教学示意值**；正式口径以监管文件与银行内部规范为准。

## 0. 代码入口（agent/risk_engine/）

| 环节 | 函数/类 | 说明 |
|------|---------|------|
| 模拟数据 | `generate_entity_data / generate_custom_data(n_samples, risk_ratio, seed)` | 生成企业主体台账 `data` + `feature_names` + `target_name=is_risk` |
| 特征工程 | `run_full_feature_engineering(df, feature_cols, target_col)` | WOE/IV + VIF |
| 训练 | `train_logistic_sklearn(x,y,feature_names)` | sklearn Logistic（可选验证集） |
| 校准 | `calibrate_probabilities(model,x,y,method="platt")` | Platt 缩放 |
| 评估 | `run_full_evaluation(y_true,y_prob)` | AUC/KS/Gini/混淆矩阵/PSI |
| 评分 | `run_full_scoring(entity_ids,y_prob,threshold_method="optimal_ks")` | 主体评分卡 L1~L5 |
| 报告 | `generate_risk_report(score_result,…)` / `get_model_summary(model)` | 主体风险名单 / 模型摘要 |

## 1. 特征工程

- WOE：`WOEᵢ = ln(风险组占比ᵢ / 正常组占比ᵢ)`；连续特征分箱后计算；
- IV：`IV = Σ(风险组占比ᵢ − 正常组占比ᵢ)·WOEᵢ`；IV<0.02 剔除；
- VIF：`1/(1−R²)`，>10 剔除共线特征；
- 输出 WOE 矩阵供建模与评分（与债项流水线同一套实现）。

## 2. Logistic 模型

```
P(主体风险) = σ(z)，z = β₀ + Σⱼ βⱼ·xⱼ
```
默认 `class_weight="balanced"`；输出系数（含优势比 OR=e^β）与 p 值
（statsmodels 校准信息）。

## 3. 概率校准

Platt：`p_cal = 1/(1+exp(A·z+B))`；返回校准概率与 CalibrationResult
（Brier/ECE 前后对比）。教学演示用法。

## 4. 模型评估

- AUC / KS / Gini；混淆矩阵、精确率/召回率/F1；
- PSI 监控主体评分漂移（分档示意 <0.1 稳定）。

## 5. 主体评分卡

```
odds = P/(1−P)；评分 = base − (pdo/ln2)·ln(odds)，默认 base=600、pdo=50
风险等级 L1~L5（极低→极高）；阈值 optimal_ks 等
```

## 6. 免责

系数/阈值/评分为教学示意；不可用于真实授信与监管报送。
