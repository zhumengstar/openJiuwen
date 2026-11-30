"""数据驱动贷款信用风险评估模型（Logistic 评分卡）。

本模块将 debt-risk-logistic-model 的「数据驱动违约概率建模」过程与方法，
以纯 numpy 自研实现落地到对公信贷场景，构成三层决策体系中「领域小模型层」
的可训练量化模型，替代原先的经验 PD 映射。

完整建模流水线（与债务风险评分卡标准流程对齐）：

    1. 模拟样本生成   —— 生成带违约标签的对公授信样本（debt-risk: simulator.py）
    2. 特征工程        —— 缺失值处理 → 连续特征分箱 → WOE 编码 → IV 值筛选
                          （debt-risk: feature_engineering.py）
    3. Logistic 回归   —— 全批量梯度下降 + L2 正则（debt-risk: logistic_model.py）
    4. 概率校准        —— Platt Scaling，修正原输出概率的偏差（debt-risk: calibrate）
    5. 模型评估        —— AUC / KS / Gini / 准确率 / 精确率 / 召回率 / F1
                          （debt-risk: model_evaluation.py）
    6. 评分卡转换      —— 违约概率 → 300~900 风险评分 → 五级风险等级 L1~L5
                          （debt-risk: risk_scorer.py）

依赖：仅 ``numpy``（无 sklearn / statsmodels），保证 Demo 轻量可运行。
所有随机性均由固定种子控制，模型训练结果可复现、可审计。
"""

import logging

import numpy as np

logger = logging.getLogger(__name__)

EPS = 1e-8
SIGMOID_CLIP = 30.0  # sigmoid 输入截断，防止溢出

# ---------------------------------------------------------------------------
# 特征域（对公授信违约风险特征，与 tools.calculate_financial_metrics 对齐）
# ---------------------------------------------------------------------------
FEATURE_ORDER = [
    "debt_ratio",        # 资产负债率             （风险因子：越高越危险）
    "current_ratio",     # 流动比率               （保护因子：越高越安全）
    "net_margin",        # 净利润率               （保护因子）
    "revenue_growth",    # 营收增长率             （保护因子）
    "roe",               # 净资产收益率           （保护因子）
    "cashflow_ratio",    # 经营现金流 / 总资产     （保护因子）
    "company_age",       # 成立年限               （保护因子）
    "employees",         # 在册员工数（规模）       （保护因子）
    "controller_ratio",  # 实际控制人持股比例       （保护因子：股权越清晰越稳）
    "guarantee_ratio",   # 对外担保 / 净资产       （风险因子）
    "dishonest",         # 失信被执行人（0/1）      （强风险因子）
    "litigation",        # 涉诉（0/1）             （风险因子）
]

FEATURE_LABELS = {
    "debt_ratio": "资产负债率",
    "current_ratio": "流动比率",
    "net_margin": "净利润率",
    "revenue_growth": "营收增长率",
    "roe": "净资产收益率",
    "cashflow_ratio": "现金流覆盖率",
    "company_age": "成立年限",
    "employees": "员工规模",
    "controller_ratio": "实控人持股",
    "guarantee_ratio": "对外担保率",
    "dishonest": "失信记录",
    "litigation": "涉诉记录",
}

# 评分卡刻度（与 debt-risk risk_scorer.py 对齐）
BASE_SCORE = 600.0
BASE_ODDS = 50.0
PDO = 50.0
SCORE_MIN, SCORE_MAX = 300.0, 900.0

IV_THRESHOLD = 0.02  # IV < 0.02 认为无预测力，剔除


# ---------------------------------------------------------------------------
# 数值工具
# ---------------------------------------------------------------------------
def _sigmoid(z):
    """数值稳定的 sigmoid。"""
    z = np.clip(z, -SIGMOID_CLIP, SIGMOID_CLIP)
    return 1.0 / (1.0 + np.exp(-z))


def _logit(p):
    p = np.clip(p, EPS, 1.0 - EPS)
    return np.log(p / (1.0 - p))


# ---------------------------------------------------------------------------
# Step 1: 模拟样本生成（对应 debt-risk simulator.py）
# ---------------------------------------------------------------------------
def generate_loan_samples(n_samples=4000, seed=42):
    """生成带违约标签的对公授信模拟样本。

    违约标签由一组隐含的「真实」风险驱动因子 + 高斯噪声经 logit 采样得到，
    使样本存在可学习的违约规律，而非纯随机噪声：

        z = b0 + Σ w_j * z_j     （z_j 为各特征 z-score 标准化值）
        P(default) = sigmoid(z + noise)

    Returns:
        dict[str, np.ndarray]：特征矩阵（key 与 FEATURE_ORDER 对齐）与
        ``default`` 标签（0=正常，1=违约）。
    """
    rng = np.random.default_rng(seed)

    n = n_samples
    data = {}

    # 各特征分布口径与 tools.calculate_financial_metrics 保持一致
    data["debt_ratio"] = rng.uniform(0.25, 0.95, n)
    data["current_ratio"] = np.clip(rng.lognormal(0.05, 0.5, n), 0.2, 8.0)
    data["net_margin"] = np.clip(rng.normal(0.06, 0.10, n), -0.4, 0.45)
    data["revenue_growth"] = np.clip(rng.normal(0.05, 0.16, n), -0.5, 0.8)
    data["roe"] = np.clip(rng.normal(0.08, 0.15, n), -0.5, 0.6)
    data["cashflow_ratio"] = np.clip(rng.normal(0.05, 0.08, n), -0.3, 0.35)
    data["company_age"] = rng.integers(1, 31, n).astype(float)
    data["employees"] = np.clip(rng.lognormal(5.0, 1.3, n), 5, 20000).astype(float)
    data["controller_ratio"] = rng.uniform(0.1, 0.9, n)
    data["guarantee_ratio"] = np.clip(rng.exponential(0.2, n), 0.0, 1.5)
    data["dishonest"] = rng.binomial(1, 0.07, n).astype(float)
    data["litigation"] = rng.binomial(1, 0.30, n).astype(float)

    # 隐含违约规律权重（z-score 空间，正号 = 提高违约风险）
    weights = {
        "debt_ratio": 0.9,
        "current_ratio": -0.5,
        "net_margin": -0.7,
        "revenue_growth": -0.3,
        "roe": -0.5,
        "cashflow_ratio": -0.5,
        "company_age": -0.25,
        "employees": -0.25,
        "controller_ratio": -0.2,
        "guarantee_ratio": 0.5,
        "dishonest": 0.8,
        "litigation": 0.4,
    }

    # 计算 z-score 线性组合（对数化偏斜特征，使权重语义更稳）
    z = np.zeros(n)
    for feat in FEATURE_ORDER:
        x = data.get(feat)
        if feat in ("employees", "guarantee_ratio"):
            x = np.log(x + EPS)
        mu, sigma = x.mean(), x.std() + EPS
        z += weights.get(feat) * ((x - mu) / sigma)

    # 目标整体违约率约 15%（sigmoid(b0)≈0.15 → b0≈logit(0.15)）
    b0 = _logit(0.15)
    noise = rng.normal(0.0, 0.6, n)
    prob = _sigmoid(z + b0 + noise)
    data["default"] = (rng.random(n) < prob).astype(int)

    logger.info(
        "模拟样本生成完成：n=%d，违约样本 %d（%.1f%%）",
        n, int(data["default"].sum()), data["default"].mean() * 100,
    )
    return data


# ---------------------------------------------------------------------------
# Step 2: 特征工程 —— 分箱 / WOE 编码 / IV 筛选
# ---------------------------------------------------------------------------
def _quantile_edges(values, max_bins=8, min_bin_pct=0.05):
    """分位数分箱边界（等频），逐级下调箱数直至每箱样本量满足最低要求。"""
    values = np.asarray(values, dtype=float)
    for n_bins in range(max_bins, 2, -1):
        edges = np.unique(np.quantile(values, np.linspace(0, 1, n_bins + 1)))
        if len(edges) < 3:
            continue
        count, _ = np.histogram(values, bins=edges)
        if count.min() >= max(int(len(values) * min_bin_pct), 20):
            return edges
    return np.array([values.min(), values.max() + EPS])


def _fit_woe(x, y):
    """对单个特征拟合 WOE 编码，返回 (spec, iv)。

    spec 为两种形态之一：
      - {"kind": "continuous", "edges": np.array, "woe": np.array}
      - {"kind": "binary", "values": np.array, "woe": np.array}
    """
    x = np.asarray(x, dtype=float)
    y = np.asarray(y, dtype=int)
    n = len(x)
    total_good = float((1 - y).sum())
    total_bad = float(y.sum())

    # 二值特征（如 dishonest/litigation）直接按 0/1 分组
    if len(np.unique(x)) <= 2:
        values = np.unique(x)
        woe = np.zeros(len(values))
        for i, v in enumerate(values):
            mask = x == v
            good = float((mask & (y == 0)).sum())
            bad = float((mask & (y == 1)).sum())
            woe[i] = np.log(((good + 0.5) / (total_good + 1.0)) / ((bad + 0.5) / (total_bad + 1.0)))
        iv = _iv_from_woe(x, y, values, woe, total_good, total_bad, binary=True)
        return {"kind": "binary", "values": values, "woe": woe}, iv

    edges = _quantile_edges(x)
    woe = np.zeros(len(edges) - 1)
    for i in range(len(edges) - 1):
        mask = (x >= edges[i]) & (x < edges[i + 1])
        if i == len(edges) - 2:  # 末箱包含右边界
            mask |= x == edges[i + 1]
        good = float((mask & (y == 0)).sum())
        bad = float((mask & (y == 1)).sum())
        woe[i] = np.log(((good + 0.5) / (total_good + 1.0)) / ((bad + 0.5) / (total_bad + 1.0)))
    iv = _iv_from_woe(x, y, edges, woe, total_good, total_bad, binary=False)
    return {"kind": "continuous", "edges": edges, "woe": woe}, iv


def _iv_from_woe(x, y, bins, woe, total_good, total_bad, binary):
    """由分箱结果计算 IV（Information Value）。"""
    iv = 0.0
    if binary:
        for i, v in enumerate(bins):
            mask = x == v
            good = float((mask & (y == 0)).sum())
            bad = float((mask & (y == 1)).sum())
            iv += ((good / total_good) - (bad / total_bad)) * woe[i]
        return iv
    edges = bins
    for i in range(len(edges) - 1):
        mask = (x >= edges[i]) & (x < edges[i + 1])
        if i == len(edges) - 2:
            mask |= x == edges[i + 1]
        good = float((mask & (y == 0)).sum())
        bad = float((mask & (y == 1)).sum())
        iv += ((good / total_good) - (bad / total_bad)) * woe[i]
    return iv


def _encode(spec, x):
    """按 spec 将新样本特征值编码为 WOE 值。"""
    x = np.asarray(x, dtype=float)
    if spec["kind"] == "binary":
        woe = np.zeros(len(x))
        values, woe_vals = spec["values"], spec["woe"]
        for i, xi in enumerate(x):
            idx = int(round(float(xi)))
            if idx in values:
                woe[i] = woe_vals[int(np.where(values == idx)[0][0])]
            else:
                woe[i] = 0.0  # 未见值 → 中性
        return woe

    edges = spec["edges"]
    woe_vals = spec["woe"]
    xc = np.clip(x, edges[0], edges[-1])
    idx = np.searchsorted(edges, xc, side="right") - 1
    idx = np.clip(idx, 0, len(woe_vals) - 1)
    return woe_vals[idx]


# ---------------------------------------------------------------------------
# Step 3: Logistic 回归（全批量梯度下降 + L2）
# ---------------------------------------------------------------------------
def _train_logistic(x_matrix, y, l2=1.0, lr=0.5, max_iter=3000, tol=1e-6):
    """全批量梯度下降拟合二分类 Logistic 回归，返回 (w, b)。"""
    n, d = x_matrix.shape
    w = np.zeros(d)
    b = 0.0
    for _ in range(max_iter):
        z = x_matrix @ w + b
        p = _sigmoid(z)
        err = p - y
        grad_w = (x_matrix.T @ err) / n + (l2 / n) * w
        grad_b = err.mean()
        new_w = w - lr * grad_w
        new_b = b - lr * grad_b
        if np.abs(new_w - w).max() < tol and np.abs(new_b - b) < tol:
            w, b = new_w, new_b
            break
        w, b = new_w, new_b
    return w, b


# ---------------------------------------------------------------------------
# Step 4: Platt 概率校准
# ---------------------------------------------------------------------------
def _platt_calibrate(z, y, lr=0.1, max_iter=2000, tol=1e-6):
    """拟合 Platt Scaling：calibrated_p = sigmoid(a*z + b)。"""
    a, b = 1.0, 0.0
    z = np.asarray(z, dtype=float)
    y = np.asarray(y, dtype=float)
    for _ in range(max_iter):
        p = _sigmoid(a * z + b)
        err = p - y
        grad_a = (err * z).mean()
        grad_b = err.mean()
        new_a = a - lr * grad_a
        new_b = b - lr * grad_b
        if abs(new_a - a) < tol and abs(new_b - b) < tol:
            a, b = new_a, new_b
            break
        a, b = new_a, new_b
    return a, b


# ---------------------------------------------------------------------------
# Step 5: 模型评估
# ---------------------------------------------------------------------------
def _roc_metrics(y_true, y_prob):
    """计算 AUC / KS / Gini。

    AUC 采用 Mann-Whitney U 秩统计（对连续概率无意义于并列），
    KS 为 ROC 曲线上 |TPR - FPR| 的最大值。
    """
    y_true = np.asarray(y_true, dtype=int)
    y_prob = np.asarray(y_prob, dtype=float)
    n_pos = int(y_true.sum())
    n_neg = len(y_true) - n_pos
    if n_pos == 0 or n_neg == 0:
        return {"auc": 0.5, "ks": 0.0, "gini": 0.0}

    # AUC = (Σ rank(正样本) - n_pos(n_pos+1)/2) / (n_pos · n_neg)
    order = np.argsort(y_prob, kind="mergesort")
    ranks = np.empty(len(y_prob), dtype=float)
    ranks[order] = np.arange(1, len(y_prob) + 1)
    pos_ranks = ranks[y_true == 1]
    auc = float((pos_ranks.sum() - n_pos * (n_pos + 1) / 2.0) / (n_pos * n_neg))

    # KS = max |TPR - FPR|
    y = y_true[order]
    tpr = np.concatenate([[0.0], np.cumsum(y) / n_pos])
    fpr = np.concatenate([[0.0], np.cumsum(1 - y) / n_neg])
    ks = float(np.max(np.abs(tpr - fpr)))
    gini = 2.0 * auc - 1.0
    return {"auc": auc, "ks": ks, "gini": gini}


def _optimal_ks_threshold(y_true, y_prob):
    """在概率区间遍历，返回 max|TPR-FPR| 对应的阈值。"""
    y_true = np.asarray(y_true, dtype=int)
    y_prob = np.asarray(y_prob, dtype=float)
    n_pos = max(int(y_true.sum()), 1)
    n_neg = max(len(y_true) - int(y_true.sum()), 1)
    best_thresh, best_ks = 0.5, -1.0
    for thresh in np.unique(y_prob):
        pred = (y_prob >= thresh).astype(int)
        tpr = ((pred == 1) & (y_true == 1)).sum() / n_pos
        fpr = ((pred == 1) & (y_true == 0)).sum() / n_neg
        ks = abs(tpr - fpr)
        if ks > best_ks:
            best_ks, best_thresh = ks, thresh
    return best_thresh


def _evaluate(y_true, y_prob):
    """计算整套评估指标。"""
    y_true = np.asarray(y_true, dtype=int)
    y_prob = np.asarray(y_prob, dtype=float)
    roc = _roc_metrics(y_true, y_prob)
    threshold = _optimal_ks_threshold(y_true, y_prob)
    pred = (y_prob >= threshold).astype(int)

    tp = int(((pred == 1) & (y_true == 1)).sum())
    fp = int(((pred == 1) & (y_true == 0)).sum())
    tn = int(((pred == 0) & (y_true == 0)).sum())
    fn = int(((pred == 0) & (y_true == 1)).sum())

    accuracy = (tp + tn) / max(len(y_true), 1)
    precision = tp / max(tp + fp, 1)
    recall = tp / max(tp + fn, 1)
    f1 = 2 * precision * recall / max(precision + recall, 1e-8)

    return {
        "auc": round(roc["auc"], 4),
        "ks": round(roc["ks"], 4),
        "gini": round(roc["gini"], 4),
        "accuracy": round(accuracy, 4),
        "precision": round(precision, 4),
        "recall": round(recall, 4),
        "f1": round(f1, 4),
        "optimal_threshold": round(float(threshold), 4),
    }


# ---------------------------------------------------------------------------
# Step 6: 评分卡转换
# ---------------------------------------------------------------------------
def probability_to_score(probs, base_score=BASE_SCORE, base_odds=BASE_ODDS, pdo=PDO):
    """违约概率 → 标准风险评分（300~900），评分越高 = 违约概率越低。

        Score = base_score + factor × ln(odds / base_odds)
        factor = pdo / ln(2)，odds = (1-p)/p
    """
    probs = np.asarray(probs, dtype=float)
    factor = pdo / np.log(2.0)
    safe = np.clip(probs, EPS, 1.0 - EPS)
    odds = (1.0 - safe) / safe
    scores = base_score + factor * np.log(odds / base_odds)
    return np.clip(scores, SCORE_MIN, SCORE_MAX)


def score_to_risk_level(score):
    """评分 → 五级风险等级（L1 极低 ~ L5 极高）。"""
    if score >= 750:
        return 1, "极低风险"
    if score >= 650:
        return 2, "低风险"
    if score >= 550:
        return 3, "中风险"
    if score >= 450:
        return 4, "高风险"
    return 5, "极高风险"


# ---------------------------------------------------------------------------
# 评分卡模型（串联整条流水线）
# ---------------------------------------------------------------------------
class LoanScorecard:
    """对公授信 Logistic 评分卡模型。

    通过 ``fit`` 训练（模拟样本 → 特征工程 → Logistic → 校准 → 评估 → 评分卡），
    通过 ``score_features`` 对单户企业输出违约概率 / 风险评分 / 风险等级。
    """

    def __init__(self):
        self.fitted = False
        self.selected_features = []
        self.specs = {}          # {feature: bin spec}
        self.iv_scores = {}      # {feature: IV}
        self.dropped_by_iv = []
        self.medians = {}        # {feature: median}（缺失值填充用）

        self.intercept = 0.0
        self.coefficients = {}   # {feature: beta}
        self._w = None           # 系数向量（与 selected_features 对齐）

        self._cal_a = 1.0
        self._cal_b = 0.0

        self.evaluation = {}     # 测试集评估指标
        self.n_samples = 0

    def fit(self, n_samples=4000, seed=42):
        """训练评分卡模型，返回 self。"""
        data = generate_loan_samples(n_samples, seed)
        self.n_samples = n_samples
        y = data["default"].astype(int)

        # 特征矩阵（按 FEATURE_ORDER）
        x_raw = np.column_stack([data[f] for f in FEATURE_ORDER])

        # 3-way split：train / calibrate / test
        idx = np.arange(len(y))
        rng = np.random.default_rng(seed)
        rng.shuffle(idx)
        n_cal = int(len(y) * 0.15)
        n_test = int(len(y) * 0.15)
        cal_idx, test_idx = idx[:n_cal], idx[-n_test:]
        train_idx = idx[n_cal:len(y) - n_test]

        # ---- 特征工程（仅在训练集拟合，避免信息泄漏）----
        for j, feat in enumerate(FEATURE_ORDER):
            x_feat = x_raw[train_idx, j]
            self.medians[feat] = float(np.median(x_feat))
            spec, iv = _fit_woe(x_feat, y[train_idx])
            self.specs[feat] = spec
            self.iv_scores[feat] = round(float(iv), 4)
            if iv < IV_THRESHOLD:
                self.dropped_by_iv.append(feat)
            else:
                self.selected_features.append(feat)

        # WOE 编码三组数据（仅保留 IV 筛选后的特征，被剔除特征不进入模型）
        feature_index = {feat: j for j, feat in enumerate(FEATURE_ORDER)}

        def _encode_matrix(rows):
            cols = [self._encode_feature(feat, x_raw[rows, feature_index[feat]])
                    for feat in self.selected_features]
            return np.column_stack(cols)

        x_train = _encode_matrix(train_idx)
        x_cal = _encode_matrix(cal_idx)
        x_test = _encode_matrix(test_idx)

        # ---- Logistic 回归 ----
        self._w, self.intercept = _train_logistic(x_train, y[train_idx])
        for j, feat in enumerate(self.selected_features):
            self.coefficients[feat] = round(float(self._w[j]), 6)

        # ---- Platt 概率校准（在原始 logit 上拟合）----
        z_cal = x_cal @ self._w + self.intercept
        self._cal_a, self._cal_b = _platt_calibrate(z_cal, y[cal_idx])

        # ---- 测试集评估 ----
        z_test = x_test @ self._w + self.intercept
        prob_test = _sigmoid(self._cal_a * z_test + self._cal_b)
        self.evaluation = _evaluate(y[test_idx], prob_test)

        self.fitted = True
        logger.info(
            "评分卡拟合完成：特征 %d → 保留 %d（剔除 %d）｜AUC=%.4f KS=%.4f",
            len(FEATURE_ORDER), len(self.selected_features),
            len(self.dropped_by_iv),
            self.evaluation["auc"], self.evaluation["ks"],
        )
        return self

    def _encode_feature(self, feat, x):
        """单特征 WOE 编码（缺失值以中位数填充）。"""
        x = np.asarray(x, dtype=float)
        x = np.where(np.isnan(x), self.medians.get(feat, 0.0), x)
        return _encode(self.specs[feat], x)

    def score_features(self, features):
        """对单户企业计算违约概率、风险评分与风险等级。

        Args:
            features: 特征字典（key 与 FEATURE_ORDER 对齐）。

        Returns:
            dict：pd（违约概率）、score（300~900 评分卡）、risk_level、
            risk_level_no（1~5）、logit（原始线性分）。
        """
        if not self.fitted:
            raise RuntimeError("模型未训练，请先调用 fit()")

        # 仅使用 IV 筛选后保留的特征，与 fit 的训练口径保持一致
        cols = [
            self._encode_feature(feat, np.array([features.get(feat, self.medians.get(feat, 0.0))], dtype=float))
            for feat in self.selected_features
        ]
        x_matrix = np.column_stack(cols)
        z = float(np.asarray(x_matrix @ self._w + self.intercept).ravel()[0])
        pd = float(_sigmoid(self._cal_a * z + self._cal_b))
        score = float(probability_to_score(np.array([pd]))[0])
        level_no, level_label = score_to_risk_level(score)

        return {
            "pd": pd,
            "score": score,
            "risk_level": level_label,
            "risk_level_no": level_no,
            "logit": z,
        }

    def summary(self):
        """模型摘要（供报告与审计展示）。"""
        return {
            "n_samples": self.n_samples,
            "n_features": len(FEATURE_ORDER),
            "selected_features": self.selected_features,
            "dropped_by_iv": self.dropped_by_iv,
            "iv_scores": self.iv_scores,
            "coefficients": self.coefficients,
            "intercept": round(float(self.intercept), 6),
            "calibration": {"a": round(float(self._cal_a), 6), "b": round(float(self._cal_b), 6)},
            "scorecard": {"base_score": BASE_SCORE, "base_odds": BASE_ODDS, "pdo": PDO},
            "evaluation": self.evaluation,
        }


# ---------------------------------------------------------------------------
# 模型单例（固定种子，训练一次，多次复用，保证可复现）
# ---------------------------------------------------------------------------
_model = None


def get_scorecard():
    """获取（或惰性训练）全局评分卡模型单例。"""
    global _model
    if _model is None:
        _model = LoanScorecard().fit()
    return _model


def score_company(features):
    """便捷入口：对单户企业输出违约概率 / 评分 / 风险等级。"""
    return get_scorecard().score_features(features)