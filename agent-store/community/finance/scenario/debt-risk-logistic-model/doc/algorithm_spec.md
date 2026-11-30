# 债项违约风险模型 — 算法规格（公式 ↔ 代码映射）

> 全部系数与分档为**教学示意值**；正式口径以监管文件与银行内部规范为准。

## 0. 代码入口（agent/risk_engine/）

| 环节 | 函数/类 | 说明 |
|------|---------|------|
| 模拟数据 | `generate_debt_data / generate_custom_debt_data(n_samples, risk_ratio, seed)` | 生成债项台账 `data` + `feature_names` + `target_name=is_default` |
| 特征工程 | `run_full_feature_engineering(df, feature_cols, target_col)` | WOE/IV + VIF，返回 `woe_data / iv_table / vif_table / selected_features` |
| 训练 | `train_logistic_sklearn(x,y,feature_names, config)` | sklearn Logistic |
| 校准 | `calibrate_probabilities(model,x,y,method="platt")` | Platt 缩放 |
| 评估 | `run_full_evaluation(y_true,y_prob)` | AUC/KS/Gini/混淆矩阵/PSI |
| 评分 | `run_full_scoring(instrument_ids,y_prob,threshold_method="optimal_ks")` | 评分卡 L1~L5 |
| 报告 | `generate_risk_report(score_result,…)` / `get_model_summary(model)` | 风险名单 / 模型摘要 |

## 1. 特征工程（`run_full_feature_engineering`）

- WOE 分箱：连续特征等频/卡方分箱后计算
  `WOEᵢ = ln(坏分布ᵢ / 好分布ᵢ)`；
- IV：`IV = Σ(好分布ᵢ − 坏分布ᵢ) × WOEᵢ`；默认剔除 IV<0.02（弱区分）；
- VIF：方差膨胀因子 `VIFⱼ = 1/(1−R²ⱼ)`，剔除 >10 的共线特征；
- 输出 `woe_data.values` 直接供模型训练/评分。

## 2. Logistic 模型（`train_logistic_sklearn`）

```
P(违约) = σ(z)， z = β₀ + Σⱼ βⱼ·xⱼ
损失：带 L1/L2 惩罚的交叉熵；class_weight=balanced 缓解类不平衡
```

参数默认：`penalty="l1", C=1.0, solver="saga", class_weight="balanced"`。

## 3. 概率校准（`calibrate_probabilities`）

Platt：`p_cal = 1/(1+exp(A·z+B))`，用逻辑回归在训练输出上拟合计分；
返回校准后概率与 `CalibrationResult`（Brier/ECE 对比）。教学为演示用法，
同一数据集即训即校。

## 4. 模型评估（`run_full_evaluation`）

- AUC：ROC 下面积；KS：好/坏累计分布最大距离；Gini=2·AUC−1；
- 混淆矩阵/准确率/精确率/召回率/F1；PSI：评分分档分布漂移。
```
PSI = Σ(实际占比 − 预期占比) × ln(实际占比/预期占比)
```
分档示意：PSI<0.1 稳定；0.1~0.25 关注；>0.25 显著漂移。

## 5. 评分卡（`run_full_scoring`）

```
odds = P/(1−P)；评分 = base − (pdo/ln2)·ln(odds)
默认 base=600、pdo=50 → 违约概率每翻倍约降 50 分（示意刻度 300~900）
风险等级：L1 极低 / L2 低 / L3 中 / L4 高 / L5 极高
阈值选取：optimal_ks（KS 最大处）等
```

## 6. 可解释性（debt 额外）

`compute_shap_values(model, x, feature_names)` 基于 SHAP 输出特征重要性，
`explain_single_debt` 单笔解释，满足教学可解释演示。

## 7. 免责

系数/阈值/评分为教学示意；不可用于真实授信与监管报送。
