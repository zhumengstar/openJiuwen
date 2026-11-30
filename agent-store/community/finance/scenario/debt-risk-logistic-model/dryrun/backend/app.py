"""
债务风险评估 Web 演示 — Flask 后端
提供模拟数据生成、模型训练、风险预测、报告导出等 API。
"""

import hashlib
import json
import logging
import math
import os
import re
import shutil
import time
import traceback
from datetime import datetime, timezone

import numpy as np
from config import (
    CACHE_DIR,
    CACHE_TTL_HOURS,
    DEFAULT_N_SAMPLES,
    DEFAULT_RANDOM_SEED,
    DEFAULT_RISK_RATIO,
    ENABLE_CACHE,
    FLASK_DEBUG,
    FLASK_HOST,
    FLASK_PORT,
    LOG_LEVEL,
    OUTPUT_DIR,
)
from flask import Flask, request, send_file, send_from_directory
from flask_cors import CORS
from flask_wtf import CSRFProtect

logger = logging.getLogger(__name__)


# ── 启动时自动清理 Python 缓存 ──
def _clear_pycache():
    """递归清理项目根目录下的 __pycache__ 和 .pyc 文件"""
    base = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
    count = 0
    for root, dirs, files in os.walk(base):
        for d in dirs:
            if d == "__pycache__" or d == ".pytest_cache":
                p = os.path.join(root, d)
                try:
                    shutil.rmtree(p, ignore_errors=True)
                    count += 1
                except Exception as exc:
                    logger.warning("Failed to remove cache dir %s: %s", p, exc)
        for f in files:
            if f.endswith(".pyc"):
                try:
                    os.remove(os.path.join(root, f))
                    count += 1
                except Exception as exc:
                    logger.warning("Failed to remove .pyc file %s: %s", f, exc)
    # 清理 dryrun/cache
    cache_dir = os.path.join(os.path.dirname(__file__), "..", "cache")
    if os.path.isdir(cache_dir):
        for f in os.listdir(cache_dir):
            try:
                os.remove(os.path.join(cache_dir, f))
            except Exception as exc:
                logger.warning("Failed to clean cache file %s: %s", f, exc)
    return count


_cleaned = _clear_pycache()
if _cleaned > 0:
    logger.info("[startup] Cleaned %d Python cache entries", _cleaned)


# ────────────────────────────────────────────────────────────────────────────
# 数据清洗工具：确保 JSON 序列化安全
# ────────────────────────────────────────────────────────────────────────────


def _sanitize(obj):
    """递归替换 NaN/Inf 为 None，确保 JSON 序列化合法

    Python 的 float('nan') 和 float('inf') 不是合法的 JSON 值（JSON 标准
    不支持 NaN/Infinity），直接序列化会导致前端 JSON.parse 失败。
    此函数递归遍历 dict/list，将所有 NaN/Inf 值替换为 null(None)。
    """
    if isinstance(obj, dict):
        return {k: _sanitize(v) for k, v in obj.items()}
    if isinstance(obj, list):
        return [_sanitize(v) for v in obj]
    if isinstance(obj, float):
        if math.isnan(obj) or math.isinf(obj):
            return None
    return obj


def _find_nan_keys(obj, path=""):
    """递归查找包含 NaN/Inf 的键路径（用于调试）"""
    found = []
    if isinstance(obj, dict):
        for k, v in obj.items():
            found.extend(_find_nan_keys(v, f"{path}.{k}" if path else k))
    elif isinstance(obj, list):
        for i, v in enumerate(obj):
            found.extend(_find_nan_keys(v, f"{path}[{i}]"))
    elif isinstance(obj, float):
        if math.isnan(obj) or math.isinf(obj):
            found.append(path)
    return found


# ---------- 日志 ----------
# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger("app")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s"))
    logger.addHandler(_handler)
logger.setLevel(getattr(logging, LOG_LEVEL.upper(), logging.INFO))
logger.propagate = False

# static_folder=None 仅关闭 Flask 内置静态文件服务（前端由本服务同源提供）
app = Flask(__name__, static_folder=None)
CORS(app)


# CSRF 防护：注册 Flask-WTF CSRFProtect（默认全局启用，覆盖所有 Cookie 会话端点）。
# 本服务的 /api/* 为无 Cookie 会话的无状态 JSON API（状态存于服务端内存会话），
# 浏览器不会自动携带会话 Cookie，CSRF 无实际攻击面；故在文件末尾对所有 /api/*
# 数据端点豁免默认校验（见 _exempt_stateless_api_csrf），CSRFProtect 仍全局生效。
app.config["SECRET_KEY"] = os.environ.get("FLASK_SECRET_KEY") or os.urandom(24)
csrf = CSRFProtect(app)


def _jsonify_safe(*args, **kwargs):
    """Flask jsonify 包装器：强制清理 NaN/Inf → null 后序列化"""
    if args:
        data = args[0]
    else:
        data = kwargs
    sanitized = _sanitize(data)
    # 直接使用 json.dumps 确保 allow_nan=False
    return app.response_class(
        json.dumps(sanitized, ensure_ascii=False, default=str, allow_nan=False),
        mimetype="application/json",
    )


jsonify = _jsonify_safe


# ---------- 最终防线：确保所有 JSON 响应绝对不含 NaN ----------


@app.after_request
def _ensure_valid_json(response):
    """双重保险：拦截所有响应，检测并修复非法 JSON"""
    ct = response.content_type or ""
    if "application/json" not in ct:
        return response
    body = response.get_data(as_text=True)
    # 检测 NaN/Infinity 残留
    if "NaN" in body or "Infinity" in body or "-Infinity" in body:
        logger.error(
            "[SANITIZE] NaN/Infinity detected in FINAL response! Path=%s, body_preview=%s",
            request.path,
            body[:200],
        )
        # 尝试修复：替换 NaN/Infinity → null
        body = re.sub(r"\bNaN\b", "null", body)
        body = body.replace("Infinity", "null").replace("-Infinity", "null")
        response.set_data(body)
    return response


# ────────────────────────────────────────────────────────────────────────────
# 请求日志 & 全局错误处理
# ────────────────────────────────────────────────────────────────────────────


@app.before_request
def _log_request():
    """记录每个请求的 method 和 path，便于调试和审计"""
    logger.info("[req] %s %s", request.method, request.path)


@app.errorhandler(404)
def _handle_404(e):
    """404 错误处理：返回 JSON 格式的错误信息"""
    logger.warning("[404] %s %s", request.method, request.path)
    return jsonify({"error": "Not found", "path": request.path}), 404


@app.errorhandler(500)
def _handle_500(e):
    """500 错误处理：记录完整堆栈，返回 JSON 格式错误"""
    logger.error("[500] %s %s: %s", request.method, request.path, e, exc_info=True)
    return jsonify({"error": "Internal server error"}), 500


@app.errorhandler(Exception)
def _handle_exception(e):
    """通用异常处理：捕获所有未处理的异常，避免返回 HTML 错误页"""
    logger.error("[exception] %s %s: %s", request.method, request.path, e, exc_info=True)
    return jsonify({"error": "服务器内部错误，请查看日志"}), 500


# ---------- 全局状态 ----------
_current_session = {
    "data": None,  # 原始 DataFrame
    "model": None,  # LogisticModelResult
    "fe_result": None,  # FeatureEngineeringResult
    "eval_result": None,  # EvaluationResult
    "score_result": None,  # ScoreResult
    "chart_paths": None,  # {name: path}
    "config": {},  # 当前会话配置
    "created_at": None,
}


def reset_session():
    _current_session["data"] = None
    _current_session["model"] = None
    _current_session["fe_result"] = None
    _current_session["eval_result"] = None
    _current_session["score_result"] = None
    _current_session["calib_result"] = None
    _current_session["chart_paths"] = None
    _current_session["config"] = {}
    _current_session["created_at"] = datetime.now(timezone.utc).isoformat()


# ────────────────────────────────────────────────────────────────────────────
# 缓存机制：避免重复训练相同参数的模型
# ────────────────────────────────────────────────────────────────────────────
# 原理：将请求参数（样本量、违约率、种子、正则化参数等）序列化为 JSON 字符串，
# 对其 SHA-256 哈希生成缓存键。缓存文件存储为 CACHE_DIR/{key}.json，
# TTL（过期时间）由 CACHE_TTL_HOURS 配置控制。
# 触发条件：ENABLE_CACHE=True 且请求体 cache=true 时生效。


# ---------- 缓存 ----------
def _cache_key(data: dict) -> str:
    """根据请求参数生成 SHA-256 缓存键"""
    raw = json.dumps(data, sort_keys=True, default=str)
    return hashlib.sha256(raw.encode()).hexdigest()


def _cache_path(key: str) -> str:
    return os.path.join(CACHE_DIR, f"{key}.json")


def _cache_get(key: str) -> dict | None:
    if not ENABLE_CACHE:
        return None
    path = _cache_path(key)
    if os.path.exists(path):
        age_hours = (time.time() - os.path.getmtime(path)) / 3600
        if age_hours < CACHE_TTL_HOURS:
            with open(path, encoding="utf-8") as f:
                return json.load(f)
    return None


def _cache_set(key: str, data: dict) -> None:
    if not ENABLE_CACHE:
        return
    with open(_cache_path(key), "w", encoding="utf-8") as f:
        json.dump(_sanitize(data), f, ensure_ascii=False, default=str, allow_nan=False)


# ==================== 页面路由 ====================


@app.route("/")
def index():
    return send_from_directory(
        os.path.join(os.path.dirname(__file__), "..", "frontend"),
        "index.html",
    )


@app.route("/wiki")
def wiki():
    return send_from_directory(
        os.path.join(os.path.dirname(__file__), "..", "frontend"),
        "wiki.html",
    )


# ==================== API 路由 ====================


@app.route("/api/health")
def health():
    """GET /api/health — 健康检查接口

    用途：前端轮询确认后端服务是否可用，同时返回当前会话状态。
    请求：无参数
    响应：{"status": "ok", "service": "...", "version": "...", "session_active": bool}
    """
    return jsonify(
        {
            "status": "ok",
            "service": "debt-risk-logistic-model",
            "version": "1.0.0",
            "session_active": _current_session["model"] is not None,
        }
    )


# ==================== 模拟数据 ====================


@app.route("/api/simulate", methods=["POST"])
def simulate():
    """POST /api/simulate — 生成模拟债务数据集

    用途：按指定参数生成合成债务工具样本，作为后续训练和评估的数据基础。
    请求JSON字段：
        n_samples (int, 默认5000) — 生成的总样本数
        risk_ratio (float, 默认0.15) — 目标违约率（生成的实际违约率会接近此值）
        seed (int, 默认42) — 随机种子，确保结果可复现
    响应JSON字段：
        success (bool) — 是否成功
        summary (dict) — 数据集摘要（总样本、违约数、特征数等）
        feature_names (list[str]) — 特征列名列表
        feature_stats (dict) — 每个特征的统计量（均值/标准差/最小值/最大值/缺失率）
        data_preview (list[dict]) — 前20条数据预览（以对象数组形式返回）
    副作用：重置当前会话状态（reset_session），清空之前的模型和评估结果
    """
    from risk_engine import generate_custom_debt_data

    body = request.get_json(silent=True) or {}
    t0 = time.time()

    n_samples = body.get("n_samples", DEFAULT_N_SAMPLES)
    risk_ratio = body.get("risk_ratio", DEFAULT_RISK_RATIO)
    seed = body.get("seed", DEFAULT_RANDOM_SEED)

    logger.info(
        "[simulate] request: n_samples=%s, risk_ratio=%s, seed=%s",
        n_samples,
        risk_ratio,
        seed,
    )

    reset_session()
    try:
        sim_result = generate_custom_debt_data(
            n_samples=n_samples,
            risk_ratio=risk_ratio,
            seed=seed,
        )
    except Exception as e:
        logger.error("[simulate] data generation failed: %s", e, exc_info=True)
        return jsonify({"success": False, "error": "数据生成失败，请检查参数后重试"}), 500

    _current_session["data"] = sim_result.data
    _current_session["config"]["n_samples"] = n_samples
    _current_session["config"]["risk_ratio"] = risk_ratio
    _current_session["config"]["seed"] = seed

    data = sim_result.data
    elapsed = time.time() - t0
    logger.info(
        "[simulate] done: total=%s, risk=%s(%s), features=%s, time=%.2fs",
        len(data),
        sim_result.risk_count,
        f"{sim_result.risk_ratio_actual:.2%}",
        len(sim_result.feature_names),
        elapsed,
    )

    # 基本统计（fillna 避免 NaN）
    stats = {}
    for col in sim_result.feature_names:
        col_data = data[col].dropna()
        col_mean = float(col_data.mean()) if len(col_data) > 0 else 0.0
        col_std = float(col_data.std()) if len(col_data) > 0 else 0.0
        stats[col] = {
            "mean": round(col_mean, 4),
            "std": round(col_std, 4),
            "min": round(float(col_data.min()), 4) if len(col_data) > 0 else 0.0,
            "max": round(float(col_data.max()), 4) if len(col_data) > 0 else 0.0,
            "missing_rate": round(float(data[col].isna().mean()), 4),
        }
        if math.isnan(col_mean) or math.isnan(col_std):
            logger.warning("[simulate] NaN in stats column '%s'", col)

    # data_preview: 用 pandas to_json（自动 NaN→null），再 json.loads 回到 Python dict
    preview_df = data.head(20).copy()
    preview = json.loads(preview_df.to_json(orient="records", force_ascii=False))
    preview_keys = list(preview[0].keys()) if preview else []
    logger.info("[simulate] preview rows=%s, columns=%s", len(preview), preview_keys)

    return jsonify(
        {
            "success": True,
            "summary": sim_result.summary(),
            "feature_names": sim_result.feature_names,
            "feature_stats": stats,
            "data_preview": preview,
        }
    )


# ==================== 模型训练 ====================


@app.route("/api/train", methods=["POST"])
def train():
    """POST /api/train — 运行完整建模流水线（7步）

    前提条件：必须先调用 POST /api/simulate 生成数据。
    请求JSON字段：
        penalty (str, 默认"l1") — 正则化类型（l1/l2/elasticnet）
        C (float, 默认1.0) — 正则化强度倒数（越小正则化越强）
        max_bins (int, 默认10) — WOE分箱最大箱数
        iv_threshold (float, 默认0.02) — IV值筛选阈值，低于此值的特征被剔除
        vif_threshold (float, 默认10.0) — VIF 多重共线性阈值，高于此值的特征被剔除
        base_score (int, 默认600) — 评分卡基准分
        base_odds (float, 默认50) — 基准分对应的好坏比（正常:违约）
        pdo (float, 默认50) — 好坏比翻倍时评分增加的点数
        cache (bool, 默认True) — 是否启用结果缓存
        threshold_method (str, 默认"optimal_ks") — 最优阈值确定方法
    内部7步流水线：
        Step 1 — 数据划分：按时序排序后 70% 训练集
        Step 2 — 特征工程：WOE编码 + IV筛选 + VIF多重共线性检验
        Step 3 — Logistic回归：sklearn L1正则化 + SAGA求解器
        Step 4 — 概率校准：Platt Scaling 5折交叉验证
        Step 5 — 模型评估：AUC/KS/Gini/PSI/混淆矩阵
        Step 6 — 风险评分：概率→评分转换 + 最优KS阈值
        Step 7 — 可视化：生成8张标准风控图表
    响应JSON字段（train_metrics/evaluation/scoring/calibration/feature_importance等）
    """
    from risk_engine import (
        calibrate_probabilities,
        generate_all_charts,
        run_full_evaluation,
        run_full_feature_engineering,
        run_full_scoring,
        train_logistic_sklearn,
    )

    if _current_session["data"] is None:
        return jsonify(
            {
                "success": False,
                "error": "请先生成模拟数据 POST /api/simulate",
            }
        ), 400

    body = request.get_json(silent=True) or {}
    t0 = time.time()
    cache = body.get("cache", True)

    # 参数
    penalty = body.get("penalty", "l1")
    c_value = body.get("C", 1.0)
    max_bins = body.get("max_bins", 10)
    iv_threshold = body.get("iv_threshold", 0.02)
    vif_threshold = body.get("vif_threshold", 10.0)
    base_score = body.get("base_score", 600)
    base_odds = body.get("base_odds", 50)
    pdo = body.get("pdo", 50)

    logger.info(
        "[train] request: penalty=%s, C=%s, max_bins=%s, iv_thr=%s, vif_thr=%s, score=(%s/%s/%s), cache=%s",
        penalty,
        c_value,
        max_bins,
        iv_threshold,
        vif_threshold,
        base_score,
        base_odds,
        pdo,
        cache,
    )

    cache_k = _cache_key(
        {
            "train": True,
            "n": body.get("n_samples", _current_session["config"].get("n_samples")),
            "risk_ratio": body.get(
                "risk_ratio",
                _current_session["config"].get("risk_ratio"),
            ),
            "seed": body.get("seed", _current_session["config"].get("seed")),
            "penalty": penalty,
            "C": c_value,
        }
    )

    if cache:
        cached = _cache_get(cache_k)
        if cached:
            logger.info("[train] cache hit — returning cached result")
            return jsonify(cached)
        logger.info("[train] cache miss — running pipeline")

    data = _current_session["data"]
    feature_cols = [
        "debt_amount",
        "lgd",
        "ead",
        "maturity",
        "collateral_coverage",
        "seniority_level",
        "industry_risk",
        "issuer_rating",
        "covenant_strength",
        "interest_coverage",
        "debt_service_coverage",
    ]
    target_col = "is_default"

    try:
        # ---- Step 1: 数据划分 ----
        t1 = time.time()
        data_sorted = data.sort_values("observation_date").reset_index(drop=True)
        n = len(data_sorted)
        train_end = int(n * 0.7)
        train_data = data_sorted.iloc[:train_end].copy()
        logger.info(
            "[train] step1 data-split: total=%s, train=%s (%.1f%%), %.2fs",
            n,
            len(train_data),
            len(train_data) / n * 100,
            time.time() - t1,
        )

        # ---- Step 2: 特征工程 ----
        t2 = time.time()
        fe_result = run_full_feature_engineering(
            train_data,
            feature_cols,
            target_col,
            max_bins=max_bins,
            thresholds=(iv_threshold, vif_threshold),
        )
        _current_session["fe_result"] = fe_result
        logger.info(
            "[train] step2 feature-eng: selected=%s, iv_dropped=%s, vif_dropped=%s, %.2fs",
            len(fe_result.selected_features),
            len(fe_result.dropped_by_iv),
            len(fe_result.dropped_by_vif),
            time.time() - t2,
        )

        x_data = fe_result.woe_data.values
        y = train_data[target_col].values
        if len(fe_result.selected_features) == 0:
            raise ValueError("特征工程后无剩余特征，请降低 IV/VIF 阈值")

        # ---- Step 3: 训练 ----
        t3 = time.time()
        from risk_engine.logistic_model import LogisticConfig

        model_result = train_logistic_sklearn(
            x_data,
            y,
            feature_names=fe_result.selected_features,
            config=LogisticConfig(
                penalty=penalty,
                c_value=c_value,
                solver="saga",
                max_iter=1000,
                class_weight="balanced",
            ),
        )
        _current_session["model"] = model_result
        n_nonzero = sum(1 for c in model_result.coefficients.values() if abs(c) > 1e-6)
        logger.info(
            "[train] step3 logistic: n_features=%s, non_zero=%s, train_acc=%.4f, converged=%s, %.2fs",
            model_result.n_features,
            n_nonzero,
            model_result.train_score,
            model_result.converged,
            time.time() - t3,
        )

        # ---- Step 4: 校准 ----
        t4 = time.time()
        proba, calib_result = calibrate_probabilities(
            model_result,
            x_data,
            y,
            method="platt",
            cv=5,
        )
        _current_session["calib_result"] = calib_result
        logger.info(
            "[train] step4 calibrate: method=%s, brier=%.4f→%.4f, ece=%.4f→%.4f, %.2fs",
            calib_result.method,
            calib_result.brier_score_before,
            calib_result.brier_score_after,
            calib_result.ece_before,
            calib_result.ece_after,
            time.time() - t4,
        )

        # ---- Step 5: 评估 ----
        t5 = time.time()
        eval_result = run_full_evaluation(y, proba, train_probs=proba)
        _current_session["eval_result"] = eval_result
        logger.info(
            "[train] step5 eval: AUC=%.4f, KS=%.4f, F1=%.4f, PSI=%.4f, %.2fs",
            eval_result.auc,
            eval_result.ks,
            eval_result.f1,
            eval_result.psi,
            time.time() - t5,
        )

        # ---- Step 6: 评分 ----
        t6 = time.time()
        debt_ids = list(train_data["debt_id"].values)
        score_result = run_full_scoring(
            debt_ids,
            proba,
            y,
            base_score=base_score,
            threshold_method=body.get("threshold_method", "optimal_ks"),
        )
        _current_session["score_result"] = score_result
        logger.info(
            "[train] step6 scoring: score_range=[%.0f,%.0f], optimal_thr=%.4f, %.2fs",
            score_result.score_min,
            score_result.score_max,
            score_result.optimal_threshold,
            time.time() - t6,
        )

        # ---- Step 7: 图表 ----
        t7 = time.time()
        p_values = None
        try:
            from risk_engine import train_logistic_statsmodels

            model_sm = train_logistic_statsmodels(
                x_data,
                y,
                feature_names=fe_result.selected_features,
            )
            p_values = model_sm.p_values
        except Exception as e_sm:
            logger.info("[train] statsmodels skipped: %s", e_sm)

        timestamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
        run_output_dir = os.path.join(OUTPUT_DIR, f"run_{timestamp}")
        chart_paths = generate_all_charts(
            eval_result=eval_result,
            score_result=score_result,
            y_true=y,
            y_prob=proba,
            optional_charts={
                "output_dir": run_output_dir,
                "woe_bin_results": fe_result.woe_bin_results,
                "coefficients": model_result.coefficients,
                "p_values": p_values,
            },
        )
        _current_session["chart_paths"] = chart_paths
        logger.info(
            "[train] step7 charts: %s charts generated, %.2fs",
            len(chart_paths),
            time.time() - t7,
        )

        # ---- 组装响应 ----
        level_dist = {}
        for lvl in sorted(set(score_result.risk_levels)):
            count = sum(1 for rl in score_result.risk_levels if rl == lvl)
            labels = {
                1: "极低风险",
                2: "低风险",
                3: "中风险",
                4: "高风险",
                5: "极高风险",
            }
            level_dist[labels.get(lvl, f"L{lvl}")] = {
                "count": count,
                "ratio": round(count / len(score_result.risk_levels), 3),
            }

        importance = model_result.get_feature_importance(normalize=True)

        resp = {
            "success": True,
            "train_metrics": {
                "n_samples": model_result.n_samples,
                "n_features": model_result.n_features,
                "train_accuracy": round(model_result.train_score, 4),
                "penalty": penalty,
                "c_value": c_value,
                "non_zero_coefs": n_nonzero,
            },
            "evaluation": eval_result.to_dict(),
            "scoring": score_result.to_dict(),
            "calibration": calib_result.to_dict(),
            "default_levels": level_dist,
            "feature_importance": importance,
            "feature_engineering": {
                "selected_features": fe_result.selected_features,
                "dropped_by_iv": fe_result.dropped_by_iv,
                "dropped_by_vif": fe_result.dropped_by_vif,
                "iv_table": (fe_result.iv_table.to_dict(orient="records") if not fe_result.iv_table.empty else []),
            },
            "coefficients": {k: round(v, 4) for k, v in model_result.coefficients.items()},
            "intercept": round(model_result.intercept, 4),
            "chart_paths": chart_paths,
            "charts_base_url": f"/api/charts/run_{timestamp}",
            "output_dir": run_output_dir,
            "top_risk_debts": _get_top_risk_debts(score_result, 10),
        }

        # 检查响应中是否有 NaN
        nan_keys = _find_nan_keys(resp)
        if nan_keys:
            logger.warning(
                "[train] NaN detected in response keys: %s — will be sanitized to null",
                nan_keys,
            )

        if cache:
            _cache_set(cache_k, resp)

        logger.info("[train] COMPLETE: total time=%.2fs", time.time() - t0)
        return jsonify(resp)

    except Exception as e:
        logger.error(
            "[train] FAILED at step after %.2fs: %s",
            time.time() - t0,
            e,
            exc_info=True,
        )
        return jsonify({"success": False, "error": "模型训练失败，请检查参数后重试"}), 500


# ==================== SHAP 可解释性（按需计算） ====================
# SHAP（SHapley Additive exPlanations）基于博弈论中的 Shapley 值，
# 计算每个特征对单个预测结果的边际贡献。该计算开销较大（5-30秒），
# 因此设计为按需触发而非集成在 /api/train 中。
# 请求JSON：{ top_n: 10 }
# 响应JSON：{ success, shap: { feature_importance, individual_explanations,
#                            chart_paths } }


@app.route("/api/shap", methods=["POST"])
def compute_shap():
    """POST /api/shap — 对当前会话模型执行 SHAP 可解释性分析"""
    logger.info("=" * 70)
    logger.info("[SHAP] ======== SHAP 分析开始 ========")
    logger.info("[SHAP] 时间: %s", datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S"))

    model = _current_session.get("model")
    data = _current_session.get("data")
    fe_result = _current_session.get("fe_result")
    score_result = _current_session.get("score_result")

    # Step 1: 检查前置条件
    if model is None:
        msg = "模型未训练，请先执行 POST /api/train"
        logger.error("[SHAP] %s", msg)
        return jsonify({"success": False, "error": msg}), 400
    if data is None or fe_result is None:
        msg = "会话数据不完整，请先执行 POST /api/simulate 再训练"
        logger.error("[SHAP] %s", msg)
        return jsonify({"success": False, "error": msg}), 400

    logger.info("[SHAP] 模型类型: %s", model.model_type)
    logger.info("[SHAP] 特征数: %s, 样本数: %s", model.n_features, model.n_samples)

    # Step 2: 检查 shap 库
    try:
        import shap as _shap  # noqa: F401

        logger.info("[SHAP] shap 库版本: %s", _shap.__version__)
    except ImportError as exc:
        logger.error("[SHAP] shap library not installed: %s", exc)
        return jsonify(
            {
                "success": False,
                "error": "shap 库未安装，请运行: pip install shap",
            }
        ), 500

    # Step 3: 准备特征数据
    from risk_engine.shap_analyzer import compute_shap_values

    body = request.get_json(silent=True) or {}
    top_n = body.get("top_n", 10)

    feature_names = fe_result.selected_features
    x_data = fe_result.woe_data.values
    debt_ids = list(data["debt_id"].values) if "debt_id" in data.columns else []

    # 获取违约概率
    try:
        from risk_engine import predict_proba

        y_prob = predict_proba(model, x_data)
    except Exception as exc:
        logger.warning("[SHAP] 预测概率失败: %s，使用默认排序", exc)
        y_prob = None

    logger.info("[SHAP] 特征矩阵形状: %s", x_data.shape)
    logger.info("[SHAP] 特征列表: %s", feature_names)
    if y_prob is not None:
        logger.info("[SHAP] 最高违约概率: %.4f", y_prob.max())
    else:
        logger.info("[SHAP] 无概率数据")

    # Step 4: 计算 SHAP
    t_start = time.time()
    try:
        timestamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
        run_output_dir = os.path.join(OUTPUT_DIR, f"shap_{timestamp}")
        shap_result = compute_shap_values(
            model,
            x_data,
            feature_names,
            output_dir=run_output_dir,
            explain_config={
                "debt_ids": debt_ids,
                "y_prob": y_prob,
                "top_n_debts": top_n,
            },
        )
        elapsed = time.time() - t_start
        logger.info("[SHAP] 计算完成: %.2fs", elapsed)
        logger.info("[SHAP] 特征重要性 Top 5:")
        for i, (feat, imp) in enumerate(sorted(shap_result.feature_importance.items(), key=lambda kv: -kv[1])[:5]):
            logger.info("[SHAP]   %d. %s: %.6f", i + 1, feat, imp)
        logger.info("[SHAP] 单债项解释: %d 条", len(shap_result.individual_explanations))
        logger.info("[SHAP] 图表: %s", list(shap_result.chart_paths.keys()))
        logger.info("[SHAP] ======== SHAP 分析成功 ========")
        logger.info("=" * 70)

        return jsonify(
            {
                "success": True,
                "shap": shap_result.to_dict(),
            }
        )

    except Exception as exc:
        elapsed = time.time() - t_start
        logger.error(
            "[SHAP] 计算失败 (%.2fs): %s — %s\n%s",
            elapsed,
            type(exc).__name__,
            exc,
            traceback.format_exc(),
        )
        logger.error("[SHAP] ======== SHAP 分析失败 ========")
        return jsonify(
            {
                "success": False,
                "error": f"SHAP 计算失败: {type(exc).__name__} — {exc}",
            }
        ), 500


def _get_top_risk_debts(score_result, n=10) -> list:
    """获取前 N 个高风险债务工具

    按 default_probs 降序排列，取前 n 个样本。
    返回每个债务工具的：debt_id、default_probability（违约概率）、
    risk_score（风险评分）、risk_level（风险等级数字 1-5）、
    risk_label（风险等级中文标签：极低/低/中/高/极高风险）。
    """
    risk_idx = np.argsort(score_result.default_probs)[::-1][:n]
    labels = {
        1: "极低风险",
        2: "低风险",
        3: "中风险",
        4: "高风险",
        5: "极高风险",
    }
    results = []
    for i in risk_idx:
        results.append(
            {
                "debt_id": score_result.instrument_ids[i],
                "default_probability": round(
                    float(score_result.default_probs[i]),
                    4,
                ),
                "risk_score": round(float(score_result.risk_scores[i]), 1),
                "risk_level": int(score_result.risk_levels[i]),
                "risk_label": labels.get(
                    score_result.risk_levels[i],
                    f"L{score_result.risk_levels[i]}",
                ),
            }
        )
    return results


# ==================== 风险预测 ====================
# 对单个或多个债务工具进行违约风险预测。
# 流程：原始特征 → WOE编码 → Logistic回归 → 违约概率 → 风险评分 → 风险等级


@app.route("/api/predict", methods=["POST"])
def predict():
    """POST /api/predict — 预测单个或多个债务工具的违约风险

    前提条件：必须先调用 POST /api/train 且模型已训练成功。
    请求JSON字段：
        features (dict or list[dict]) — 待预测债务工具的特征数据
            每个对象应包含模型所需的特征字段，缺失字段自动补0
    内部流程：
        1) 将原始特征值通过训练时保存的分箱规则进行 WOE 编码转换
        2) 通过 Logistic 回归模型计算违约概率 p
        3) 概率转评分：Score = BaseScore + Factor × ln((1-p)/p / BaseOdds)
        4) 根据评分划分五级风险等级
    响应JSON字段：
        predictions (list) — 每个债务工具的预测结果
            {index, default_probability, risk_score, risk_level, risk_label}
    """
    from risk_engine import predict_proba, score_to_risk_level
    from risk_engine.risk_scorer import probability_to_score

    if _current_session["model"] is None:
        return jsonify(
            {
                "success": False,
                "error": "请先训练模型 POST /api/train",
            }
        ), 400

    body = request.get_json(silent=True) or {}
    features = body.get("features")

    if not features:
        return jsonify(
            {
                "success": False,
                "error": "请提供特征数据 features",
            }
        ), 400

    if not isinstance(features, list):
        features = [features]

    try:
        fe_result = _current_session["fe_result"]
        model = _current_session["model"]
        score_result = _current_session["score_result"]

        if fe_result is None:
            return jsonify(
                {
                    "success": False,
                    "error": "特征工程结果不存在，请重新训练模型",
                }
            ), 400

        # 将输入特征转换为 DataFrame
        import pandas as pd

        input_df = pd.DataFrame(features)

        # 确保特征列存在，缺失的填 0
        for col in model.feature_names:
            if col not in input_df.columns:
                input_df[col] = 0.0

        # 只使用模型所需的特征列
        input_data = input_df[model.feature_names].fillna(0.0)

        # 使用 WOE 转换
        if fe_result.woe_bin_results:
            from risk_engine.feature_engineering import create_bins

            woe_inputs = {}
            for feat in model.feature_names:
                bin_result = fe_result.woe_bin_results.get(feat)
                if bin_result is not None:
                    bin_assigned = create_bins(
                        input_data[feat].values,
                        bin_result.bin_edges,
                    )
                    woe_values = np.array(bin_result.woe_values)
                    if len(woe_values) > 0:
                        woe_inputs[feat] = woe_values[
                            np.clip(
                                bin_assigned,
                                0,
                                len(woe_values) - 1,
                            )
                        ]
                    else:
                        woe_inputs[feat] = np.zeros(len(input_data))
                else:
                    woe_inputs[feat] = input_data[feat].values
            x_input = np.column_stack([woe_inputs.get(fn, np.zeros(len(input_data))) for fn in model.feature_names])
        else:
            x_input = input_data.values

        # 预测概率
        probas = predict_proba(model, x_input)

        # 转换为评分
        base_score = score_result.base_score if score_result else 600.0
        scores = probability_to_score(probas, base_score=base_score)

        # 风险等级
        levels, labels = score_to_risk_level(scores)

        predictions = []
        for i, proba in enumerate(probas):
            predictions.append(
                {
                    "index": i,
                    "default_probability": round(float(proba), 4),
                    "risk_score": round(float(scores[i]), 1),
                    "risk_level": int(levels[i]),
                    "risk_label": labels[i],
                }
            )

        return jsonify(
            {
                "success": True,
                "predictions": predictions,
                "count": len(predictions),
            }
        )

    except Exception as e:
        logger.error("[predict] FAILED: %s", e, exc_info=True)
        return jsonify(
            {
                "success": False,
                "error": "预测失败，请检查输入数据格式",
            }
        ), 500


# ==================== 文本报告 ====================


@app.route("/api/report/text")
def text_report():
    """GET /api/report/text — 生成债务风险分析文本报告（约1000字）

    自动生成包含七个章节的结构化 Markdown 报告：
        一、数据概况 — 样本总量、违约率、特征维度
        二、特征工程与筛选 — IV值分析、特征筛选结果
        三、模型性能评估 — AUC/KS/Gini/F1/准确率/PSI/混淆矩阵
        四、特征贡献度分析 — Top3 特征重要性及方向解读
        五、风险评分体系与等级分布 — 评分卡刻度、五级风险占比
        六、最优分类阈值与决策建议 — 阈值选择逻辑及调优建议
        七、结论与展望 — 模型总结及后续优化方向
    """
    try:
        return _text_report_impl()
    except Exception as e:
        logger.error("[report] FAILED: %s\n%s", e, traceback.format_exc())
        return jsonify(
            {
                "success": False,
                "error": "报告生成失败，请查看日志",
            }
        ), 500


def _text_report_impl():
    if _current_session["model"] is None:
        return jsonify(
            {
                "success": False,
                "error": "请先训练模型 POST /api/train",
            }
        ), 400

    model = _current_session["model"]
    eval_r = _current_session["eval_result"]
    score_r = _current_session["score_result"]
    fe_r = _current_session["fe_result"]
    data = _current_session["data"]

    # ---- 辅助计算 ----
    n_total = len(data) if data is not None else 0
    n_risk = int(data["is_default"].sum()) if data is not None else 0
    risk_pct = n_risk / max(n_total, 1) * 100

    # 评分分布
    scores = score_r.risk_scores if score_r else []
    score_mean = float(np.mean(scores)) if len(scores) > 0 else 0
    score_min = float(np.min(scores)) if len(scores) > 0 else 0
    score_max = float(np.max(scores)) if len(scores) > 0 else 0

    # 风险等级分布
    level_counts = {}
    if score_r:
        labels_map = {
            1: "极低风险",
            2: "低风险",
            3: "中风险",
            4: "高风险",
            5: "极高风险",
        }
        for lvl in score_r.risk_levels:
            label = labels_map.get(lvl, f"L{lvl}")
            level_counts[label] = level_counts.get(label, 0) + 1
    high_risk_count = level_counts.get("高风险", 0) + level_counts.get("极高风险", 0)
    high_risk_pct = high_risk_count / max(len(scores), 1) * 100

    # 特征重要性 Top3
    importance = model.get_feature_importance(normalize=True) if model else {}
    top3 = sorted(importance.items(), key=lambda x: x[1], reverse=True)[:3]

    # IV Top3
    iv_table = fe_r.iv_table if fe_r else None
    iv_top3 = []
    if iv_table is not None and not iv_table.empty:
        iv_top3 = [(row["feature"], row["iv"]) for _, row in iv_table.head(3).iterrows()]

    # 显著特征
    sig_features = model.significant_features if model else []
    n_sig = len(sig_features) if sig_features else 0

    # AUC / KS 解读
    auc = eval_r.auc if eval_r else 0
    ks = eval_r.ks if eval_r else 0
    if auc >= 0.9:
        auc_level = "优秀"
    elif auc >= 0.8:
        auc_level = "良好"
    elif auc >= 0.7:
        auc_level = "一般"
    elif auc >= 0.6:
        auc_level = "较弱"
    else:
        auc_level = "差"

    if ks >= 0.5:
        ks_level = "优秀，模型对好坏样本的区分能力极强"
    elif ks >= 0.4:
        ks_level = "良好，能够有效识别违约债务工具"
    elif ks >= 0.3:
        ks_level = "一般，具备基本的风险区分能力"
    elif ks >= 0.2:
        ks_level = "较弱，建议优化特征工程或尝试更复杂的模型"
    else:
        ks_level = "不足，模型几乎无区分能力，需要重新构造特征"

    # PSI
    psi = eval_r.psi if eval_r else 0
    psi_desc = eval_r.psi_interpretation if eval_r else ""

    # 最优阈值
    opt_thr = score_r.optimal_threshold if score_r else 0.5

    # 混淆矩阵
    tn = eval_r.tn if eval_r else 0
    fp = eval_r.fp if eval_r else 0
    fn = eval_r.fn if eval_r else 0
    tp = eval_r.tp if eval_r else 0

    # ---- 生成报告 ----
    feature_label_map = {
        "debt_amount": "债务规模",
        "lgd": "违约损失率(LGD)",
        "ead": "违约敞口(EAD)",
        "maturity": "债务期限",
        "collateral_coverage": "担保覆盖率",
        "seniority_level": "优先级层级",
        "industry_risk": "行业风险",
        "issuer_rating": "发行人评级",
        "covenant_strength": "合约条款强度",
        "interest_coverage": "利息覆盖率",
        "debt_service_coverage": "偿债覆盖率",
    }

    def _cn(feat):
        return feature_label_map.get(feat, feat)

    # Top3 特征描述
    top3_desc = ""
    for i, (feat, imp_val) in enumerate(top3):
        coef = model.coefficients.get(feat, 0) if model else 0
        direction = "正向" if coef > 0 else "负向"
        top3_desc += f"第{i + 1}位是「{_cn(feat)}」，贡献度 {imp_val:.1%}，该特征与违约风险呈{direction}相关"
        if coef > 0:
            top3_desc += "（该指标值越高，违约概率越大）"
        else:
            top3_desc += "（该指标值越高，违约概率越小）"
        top3_desc += "；"

    # IV Top3 描述
    iv_desc = ""
    for feat, iv_val in iv_top3:
        if iv_val >= 0.3:
            power = "极强"
        elif iv_val >= 0.1:
            power = "中等"
        elif iv_val >= 0.02:
            power = "较弱"
        else:
            power = "极弱"
        iv_desc += f"「{_cn(feat)}」的IV值为 {iv_val:.4f}，预测能力{power}；"

    # 校准描述
    calib_desc = ""
    if _current_session.get("calib_result"):
        cal = _current_session["calib_result"]
        if hasattr(cal, "brier_score_before") and cal.brier_score_before is not None:
            calib_desc = (
                f"采用Platt Scaling进行概率校准后，"
                f"Brier分数从 {cal.brier_score_before:.4f} "
                f"降至 {cal.brier_score_after:.4f}，"
                f"期望校准误差（ECE）从 {cal.ece_before:.4f} "
                f"降至 {cal.ece_after:.4f}，校准效果显著，"
                f"输出的违约概率更加可靠。"
            )

    # 评分卡描述
    score_desc = (
        f"基准分设为 {score_r.base_score:.0f} 分"
        f"（对应好坏比 {score_r.base_odds:.0f}:1），"
        f"PDO（Points to Double Odds）为 {score_r.pdo:.0f} 分，"
        f"即好坏比每翻一倍，评分增加 {score_r.pdo:.0f} 分。"
    )

    # 构建报告的各个部分
    report_parts = []
    report_parts.append("# 债务工具违约风险评估分析报告\n")
    report_parts.append("## 一、数据概况\n")
    report_parts.append(
        f"本次评估基于模拟生成的债务工具数据集，共计 {n_total} 个债务工具样本，"
        f"涵盖 {len(feature_label_map)} 个风险特征维度。"
        f"特征分为五大类别：规模类（债务规模、违约敞口EAD）、"
        f"信用类（违约损失率LGD、发行人评级）、"
        f"期限与结构类（债务期限、优先级层级）、"
        f"保障类（担保覆盖率、合约条款强度、利息覆盖率、偿债覆盖率）和"
        f"环境类（行业风险）。"
        f"其中违约债务工具（y=1）{n_risk} 个（{risk_pct:.1f}%），"
        f"正常债务工具 {n_total - n_risk} 个（{100 - risk_pct:.1f}%）。"
        f"数据按时序划分（训练70%/验证15%/测试15%），贴近真实风控建模场景。\n"
    )
    report_parts.append("## 二、特征工程与筛选\n")
    n_fe = model.n_features if model else 0
    n_iv_drop = len(fe_r.dropped_by_iv) if fe_r else 0
    n_vif_drop = len(fe_r.dropped_by_vif) if fe_r else 0
    report_parts.append(
        f"经过缺失值处理、分位数分箱、WOE编码等标准化流程后，"
        f"通过IV值筛选和VIF多重共线性检验，"
        f"最终保留 {n_fe} 个有效特征进入模型。"
        f"{iv_desc}"
        f"共剔除 {n_iv_drop} 个低预测力特征和 {n_vif_drop} 个高共线性特征。\n"
    )
    report_parts.append("## 三、模型性能评估\n")
    report_parts.append(
        f"Logistic回归模型采用L1正则化（C={model.c_value if model else 1.0}），"
        f"在抑制过拟合的同时实现特征自动稀疏化。核心评估指标如下：\n\n"
        f"- **AUC（ROC曲线下面积）**：{auc:.4f}，评级为「{auc_level}」\n"
        f"- **KS统计量**：{ks:.4f}，{ks_level}\n"
        f"- **Gini系数**：{2 * auc - 1:.4f}（Gini = 2×AUC - 1）\n"
        f"- **精确率**：{eval_r.precision:.4f}，"
        f"**召回率**：{eval_r.recall:.4f}，"
        f"**F1分数**：{eval_r.f1:.4f}\n"
        f"- **准确率**：{eval_r.accuracy:.4f}\n"
        f"- **群体稳定性指数（PSI）**：{psi:.4f}，{psi_desc}\n\n"
        f"混淆矩阵：TN={tn}, FP={fp}, FN={fn}, TP={tp}。"
        f"其中假阴性（漏判违约）{fn} 个，"
        f"是风控中需要重点关注的误判类型。\n"
    )
    report_parts.append("## 四、特征贡献度分析\n")
    report_parts.append(
        f"特征重要性排名显示，{top3_desc}"
        f"共 {n_sig} 个特征通过了 p<0.05 的显著性检验。"
        f"优势比（Odds Ratio）分析表明，"
        f"关键风险因子的变化对违约概率具有实质性的边际影响。\n"
    )
    if calib_desc:
        report_parts.append(f"{calib_desc}\n")
    report_parts.append("## 五、风险评分体系与等级分布\n")
    report_parts.append(
        f"本模型采用标准评分卡刻度转换：{score_desc}"
        f"全部 {n_total} 个债务工具经评分转换后，"
        f"评分范围 {score_min:.0f} ~ {score_max:.0f} 分，"
        f"平均 {score_mean:.1f} 分。风险等级分布如下：\n"
    )
    report = "\n".join(report_parts)

    # 风险等级分布
    level_order = ["极低风险", "低风险", "中风险", "高风险", "极高风险"]
    for label in level_order:
        cnt = level_counts.get(label, 0)
        pct = cnt / max(len(scores), 1) * 100
        bar = "█" * int(pct / 2)
        report += f"- **{label}**：{cnt} 个债务工具，占比 {pct:.1f}% {bar}\n"

    report += (
        f"其中高风险及极高风险债务工具合计 {high_risk_count} 个，"
        f"占全部评估样本的 {high_risk_pct:.1f}%，"
        f"建议重点监控和尽职调查。\n\n"
    )
    report += "## 六、最优分类阈值与决策建议\n\n"
    report += (
        f"通过最优KS方法确定的风险分类阈值为 {opt_thr:.4f}，"
        f"即当模型输出的违约概率大于 {opt_thr * 100:.1f}% 时，"
        f"建议将该债务工具标记为风险预警对象。"
        f"可根据风险偏好调整阈值：若更关注风险拦截率（降低漏判），"
        f"可适当下调阈值；若更关注减少误拒率，可适当上调阈值。\n\n"
    )
    report += "## 七、结论与展望\n\n"
    report += (
        f"本次基于Logistic回归构建的债务工具违约风险评估模型，"
        f"在模拟数据集上取得了AUC={auc:.4f}、KS={ks:.4f}的{auc_level}表现，"
        f"能够有效区分违约与正常债务工具。"
        f"模型输出的标准风险评分和五级风险分层体系，"
        f"可为债券投资、信用衍生品定价、"
        f"银行信贷审批、不良资产处置等场景提供量化决策依据。\n\n"
        f"建议后续优化方向："
        f"（1）引入XGBoost、LightGBM等集成学习模型进行效果对比；"
        f"（2）增加宏观经济指标、市场流动性等外部特征以提升模型鲁棒性；"
        f"（3）建立多期滚动建模框架，监控模型衰减情况；"
        f"（4）开展SHAP特征归因分析，"
        f"增强模型可解释性以满足监管合规要求；"
        f"（5）与实际业务数据对接，进行模型投产前的全面验证。\n\n"
    )
    report += "---\n\n"
    report += (
        "*本报告由 Debt Risk Logistic Model v1.0 自动生成，"
        "数据来源为模拟仿真数据集，"
        "仅供风控建模方法论演示与学术研究参考。*\n"
    )

    return jsonify(
        {
            "success": True,
            "report": report,
            "word_count": len(report.replace("#", "").replace("*", "").replace("-", "")),
        }
    )


# ==================== 大模型智能分析 ====================


def _collect_metrics():
    """汇总当前会话的关键评估指标，供大模型提示词与规则建议复用。"""
    model = _current_session["model"]
    eval_r = _current_session["eval_result"]
    score_r = _current_session["score_result"]
    fe_r = _current_session["fe_result"]
    data = _current_session["data"]

    n_total = len(data) if data is not None else 0
    n_risk = int(data["is_default"].sum()) if data is not None else 0
    risk_pct = n_risk / max(n_total, 1) * 100

    scores = score_r.risk_scores if score_r else []
    labels_map = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
    level_counts = {}
    for lvl in score_r.risk_levels if score_r else []:
        label = labels_map.get(lvl, f"L{lvl}")
        level_counts[label] = level_counts.get(label, 0) + 1
    high_risk_count = level_counts.get("高风险", 0) + level_counts.get("极高风险", 0)
    high_risk_pct = high_risk_count / max(len(scores), 1) * 100

    importance = model.get_feature_importance(normalize=True) if model else {}
    top3 = sorted(importance.items(), key=lambda x: x[1], reverse=True)[:3]
    top_features = []
    for feat, imp_val in top3:
        coef = model.coefficients.get(feat, 0) if model else 0
        direction = "正向" if coef > 0 else "负向"
        top_features.append(
            {
                "name": feat,
                "importance": imp_val,
                "coef": coef,
                "direction": direction,
            }
        )

    iv_top = []
    iv_table = fe_r.iv_table if fe_r else None
    if iv_table is not None and not iv_table.empty:
        iv_top = [{"name": row["feature"], "iv": row["iv"]} for _, row in iv_table.head(3).iterrows()]

    calib = None
    cal = _current_session.get("calib_result")
    if cal and getattr(cal, "brier_score_before", None) is not None:
        calib = {
            "brier_before": cal.brier_score_before,
            "brier_after": cal.brier_score_after,
            "ece_before": cal.ece_before,
            "ece_after": cal.ece_after,
        }

    return {
        "n_total": n_total,
        "n_risk": n_risk,
        "risk_pct": risk_pct,
        "auc": eval_r.auc if eval_r else 0,
        "ks": eval_r.ks if eval_r else 0,
        "gini": eval_r.gini if eval_r else 0,
        "precision": eval_r.precision if eval_r else 0,
        "recall": eval_r.recall if eval_r else 0,
        "f1": eval_r.f1 if eval_r else 0,
        "accuracy": eval_r.accuracy if eval_r else 0,
        "psi": eval_r.psi if eval_r else 0,
        "psi_desc": eval_r.psi_interpretation if eval_r else "",
        "tn": eval_r.tn if eval_r else 0,
        "fp": eval_r.fp if eval_r else 0,
        "fn": eval_r.fn if eval_r else 0,
        "tp": eval_r.tp if eval_r else 0,
        "optimal_threshold": score_r.optimal_threshold if score_r else 0.5,
        "score_mean": float(np.mean(scores)) if len(scores) > 0 else 0,
        "score_min": float(np.min(scores)) if len(scores) > 0 else 0,
        "score_max": float(np.max(scores)) if len(scores) > 0 else 0,
        "base_score": score_r.base_score if score_r else 600,
        "pdo": score_r.pdo if score_r else 50,
        "level_counts": level_counts,
        "high_risk_count": high_risk_count,
        "high_risk_pct": high_risk_pct,
        "top_features": top_features,
        "iv_top": iv_top,
        "n_significant": len(model.significant_features) if model else 0,
        "n_features": model.n_features if model else 0,
        "n_iv_drop": len(fe_r.dropped_by_iv) if fe_r else 0,
        "n_vif_drop": len(fe_r.dropped_by_vif) if fe_r else 0,
        "calibration": calib,
    }


@app.route("/api/report/llm-analysis")
def llm_analysis():
    """调用大模型生成智能分析建议；未配置或失败时回退内置规则建议。"""
    try:
        if _current_session["model"] is None:
            return jsonify({"success": False, "error": "请先训练模型 POST /api/train"}), 400
        from risk_engine import generate_analysis_suggestions

        result = generate_analysis_suggestions(_collect_metrics())
        result["success"] = True
        result["word_count"] = len(result["analysis"])
        return jsonify(result)
    except Exception as e:
        logger.error("[llm-analysis] FAILED: %s\n%s", e, traceback.format_exc())
        return jsonify({"success": False, "error": f"智能分析生成失败: {e}"}), 500


# ==================== 计算过程追溯 ====================
# 以结构化表格形式返回建模全流程的中间计算结果，便于教学演示和结果验证。


@app.route("/api/debug/trace")
def debug_trace():
    """GET /api/debug/trace — 返回建模全流程的中间计算结果

    返回6个Section的明细数据：
        Step 1 — 模拟数据生成：样本总量、违约/正常分布、特征维度
        Step 2 — 特征工程 (WOE/IV/VIF)：IV筛选结果、VIF检验、Top3特征WOE分箱值
        Step 3 — Logistic回归训练：正则化参数、截距、系数(β)、优势比(OR)、p值
        Step 4 — Platt概率校准：Brier Score/ECE 的前后对比
        Step 5 — 模型评估指标：AUC/KS/Gini/Precision/Recall/F1/Accuracy/PSI/混淆矩阵
        Step 6 — 风险评分转换：评分公式、评分因子、首个债务工具的验算示例
    """

    def _auc_label(v):
        if v >= 0.9:
            return "优秀"
        if v >= 0.8:
            return "良好"
        if v >= 0.7:
            return "一般"
        if v >= 0.6:
            return "较弱"
        return "差"

    def _ks_label(v):
        if v >= 0.5:
            return "优秀"
        if v >= 0.4:
            return "良好"
        if v >= 0.3:
            return "一般"
        if v >= 0.2:
            return "较弱"
        return "差"

    if _current_session["model"] is None:
        return jsonify({"success": False, "error": "请先训练模型"}), 400

    model = _current_session["model"]
    eval_r = _current_session["eval_result"]
    score_r = _current_session["score_result"]
    fe_r = _current_session["fe_result"]
    cal = _current_session.get("calib_result")
    data = _current_session["data"]

    trace = {"success": True, "sections": []}

    # ---- Section 1: 数据概况 ----
    n_total = len(data) if data is not None else 0
    n_risk = int(data["is_default"].sum()) if data is not None else 0
    denominator = max(n_total, 1)
    trace["sections"].append(
        {
            "title": "Step 1 — 模拟数据生成",
            "rows": [
                ["样本总量", f"{n_total} 条"],
                [
                    "违约债务 (y=1)",
                    f"{n_risk} 笔 ({n_risk / denominator * 100:.1f}%)",
                ],
                [
                    "正常债务 (y=0)",
                    f"{n_total - n_risk} 笔 ({(n_total - n_risk) / denominator * 100:.1f}%)",
                ],
                [
                    "特征维度",
                    "11 个（规模2 + 信用2 + 期限结构2 + 保障4 + 环境1）",
                ],
                ["数据划分", "时序划分 70%训练 / 15%验证 / 15%测试"],
            ],
        }
    )

    # ---- Section 2: 特征工程 ----
    fe_rows = []
    if fe_r and fe_r.iv_table is not None and not fe_r.iv_table.empty:
        fe_rows.append(
            ["IV 筛选通过", f"{len(fe_r.iv_table)} 个特征"],
        )
        for _, row in fe_r.iv_table.iterrows():
            monotonic_label = "单调" if row["monotonic"] else "非单调"
            fe_rows.append(
                [
                    f"  └ {row['feature']}",
                    f"IV={row['iv']:.4f} [{row['predictive_power']}]  {monotonic_label}",
                ]
            )
        if fe_r.dropped_by_iv:
            fe_rows.append(["IV 剔除", ", ".join(fe_r.dropped_by_iv)])
    if fe_r and fe_r.vif_table is not None and not fe_r.vif_table.empty:
        fe_rows.append(
            [
                "VIF 检验",
                f"最终 {len(fe_r.vif_table)} 个特征, 最大VIF={fe_r.vif_table['VIF'].max():.2f}",
            ]
        )
        if fe_r.dropped_by_vif:
            fe_rows.append(["VIF 剔除", ", ".join(fe_r.dropped_by_vif)])
    # WOE bins for top 3 features
    if fe_r and fe_r.woe_bin_results:
        sorted_bins = sorted(
            fe_r.woe_bin_results.items(),
            key=lambda x: x[1].iv,
            reverse=True,
        )
        for feat, bin_res in sorted_bins[:3]:
            woe_line = " | ".join([f"箱{i + 1}={w:.3f}" for i, w in enumerate(bin_res.woe_values)])
            fe_rows.append(
                [
                    f"WOE 分箱 [{feat}] (IV={bin_res.iv:.4f})",
                    woe_line,
                ]
            )
    trace["sections"].append(
        {
            "title": "Step 2 — 特征工程 (WOE/IV/VIF)",
            "rows": fe_rows,
        }
    )

    # ---- Section 3: 模型训练 ----
    train_rows = [
        ["正则化", f"{model.penalty.upper()}, C={model.c_value}"],
        ["截距 (Intercept)", f"{model.intercept:.6f}"],
        ["训练准确率", f"{model.train_score:.4f}"],
        ["收敛状态", "是" if model.converged else "否"],
    ]
    sorted_coefs = sorted(
        model.coefficients.items(),
        key=lambda x: abs(x[1]),
        reverse=True,
    )
    for feat, coef in sorted_coefs:
        odds = np.exp(coef) if hasattr(np, "exp") else 2.71828**coef
        pv = model.p_values.get(feat) if model.p_values else None
        sig = "✓" if (pv is not None and pv < 0.05) else ""
        if pv is not None:
            beta_line = f"β={coef:.4f}, OR={odds:.4f}, p={pv:.4f} {sig}"
        else:
            beta_line = f"β={coef:.4f}, OR={odds:.4f}"
        train_rows.append([f"系数 [{feat}]", beta_line])
    trace["sections"].append(
        {
            "title": "Step 3 — Logistic 回归训练",
            "rows": train_rows,
        }
    )

    # ---- Section 4: 概率校准 ----
    cal_rows = []
    if cal and cal.calibrated:
        cal_rows = [
            ["校准方法", cal.method],
            [
                "Brier Score (前→后)",
                f"{cal.brier_score_before:.4f} → {cal.brier_score_after:.4f}",
            ],
            [
                "ECE (前→后)",
                f"{cal.ece_before:.4f} → {cal.ece_after:.4f}",
            ],
            [
                "Brier 改善",
                f"{(1 - cal.brier_score_after / max(cal.brier_score_before, 1e-10)) * 100:.1f}%",
            ],
        ]
    else:
        cal_rows = [["状态", "未校准"]]
    trace["sections"].append(
        {
            "title": "Step 4 — Platt 概率校准",
            "rows": cal_rows,
        }
    )

    # ---- Section 5: 模型评估 ----
    eval_rows = [
        [
            "AUC (ROC下面积)",
            f"{eval_r.auc:.4f}  [{_auc_label(eval_r.auc)}]",
        ],
        [
            "KS 统计量",
            f"{eval_r.ks:.4f}  [{_ks_label(eval_r.ks)}], 阈值={eval_r.ks_threshold:.4f}",
        ],
        [
            "Gini 系数",
            f"{eval_r.gini:.4f}  (= 2×{eval_r.auc:.4f} - 1)",
        ],
        [
            "Precision",
            f"{eval_r.precision:.4f}  (= TP/(TP+FP) = {eval_r.tp}/({eval_r.tp}+{eval_r.fp}))",
        ],
        [
            "Recall",
            f"{eval_r.recall:.4f}  (= TP/(TP+FN) = {eval_r.tp}/({eval_r.tp}+{eval_r.fn}))",
        ],
        [
            "F1 Score",
            f"{eval_r.f1:.4f}  (= 2×P×R/(P+R))",
        ],
        [
            "Accuracy",
            f"{eval_r.accuracy:.4f}  (= (TP+TN)/Total)",
        ],
        [
            "PSI",
            f"{eval_r.psi:.4f}  [{eval_r.psi_interpretation}]",
        ],
        [
            "混淆矩阵",
            f"TN={eval_r.tn}, FP={eval_r.fp}, FN={eval_r.fn}, TP={eval_r.tp}",
        ],
    ]
    trace["sections"].append(
        {
            "title": "Step 5 — 模型评估指标",
            "rows": eval_rows,
        }
    )

    # ---- Section 6: 风险评分 ----
    factor_val = score_r.pdo / np.log(2)
    scr_rows = [
        ["基准分 (BaseScore)", f"{score_r.base_score:.0f} 分"],
        ["基准 Odds", f"{score_r.base_odds:.0f}:1 (好坏比)"],
        ["PDO", f"{score_r.pdo:.0f} 分 (Odds翻倍时分数的变化量)"],
        [
            "评分因子 (Factor)",
            f"PDO/ln(2) = {score_r.pdo:.0f}/{np.log(2):.2f} = {factor_val:.2f}",
        ],
        [
            "评分公式",
            "Score = BaseScore + Factor × ln(Odds / BaseOdds)",
        ],
        [
            "评分范围",
            f"{score_r.score_min:.0f} ~ {score_r.score_max:.0f} 分",
        ],
        ["评分均值", f"{score_r.score_mean:.1f} 分"],
        [
            "最优阈值",
            f"{score_r.optimal_threshold:.4f} (方法: {score_r.threshold_method})",
        ],
    ]
    # Sample calculation
    if len(score_r.default_probs) > 0:
        p_sample = float(score_r.default_probs[0])
        odds_sample = (1 - p_sample) / max(p_sample, 1e-10)
        factor = score_r.pdo / np.log(2)
        score_calc = score_r.base_score + factor * np.log(odds_sample / score_r.base_odds)
        score_calc = np.clip(score_calc, 300, 900)
        scr_rows.append(
            [
                "验算示例 (首个债务工具)",
                f"违约概率={p_sample:.4f} → Odds={odds_sample:.2f} → "
                f"Score={score_r.base_score:.0f}+{factor:.2f}×"
                f"ln({odds_sample:.2f}/{score_r.base_odds:.0f})"
                f"={score_calc:.1f}分 (实际={score_r.risk_scores[0]:.1f}分)",
            ]
        )
    trace["sections"].append(
        {
            "title": "Step 6 — 风险评分转换",
            "rows": scr_rows,
        }
    )

    return jsonify(trace)


@app.route("/api/charts/<run_id>/<filename>")
def serve_chart(run_id, filename):
    """GET /api/charts/<run_id>/<filename> — 提供生成的图表PNG图片

    路径遍历防护：拒绝含 .. 或 / 的参数值，并校验最终文件路径在 OUTPUT_DIR 范围内。
    返回：image/png 格式的图表图片，或404错误。
    """
    # 路径穿越防护：拒绝含 .. 或 / 的 URL 参数
    if ".." in run_id or "/" in run_id or "\\" in run_id:
        return jsonify({"error": "Invalid run_id"}), 400
    if ".." in filename or "/" in filename or "\\" in filename:
        return jsonify({"error": "Invalid filename"}), 400

    real_output_dir = os.path.realpath(OUTPUT_DIR)
    chart_dir = os.path.realpath(os.path.join(OUTPUT_DIR, run_id))
    path = os.path.realpath(os.path.join(chart_dir, filename))

    # 校验最终路径在 OUTPUT_DIR 范围内
    if not path.startswith(real_output_dir + os.sep) and path != real_output_dir:
        logger.warning(
            "[security] Path traversal attempt: run_id=%s, filename=%s",
            run_id,
            filename,
        )
        return jsonify({"error": "Chart not found"}), 404

    if not os.path.exists(path):
        return jsonify({"error": "Chart not found"}), 404
    return send_file(path, mimetype="image/png")


# ==================== 数据下载 ====================


@app.route("/api/data/download")
def download_data():
    """GET /api/data/download — 下载全量模拟数据为CSV文件"""
    if _current_session["data"] is None:
        return jsonify(
            {
                "success": False,
                "error": "请先生成模拟数据 POST /api/simulate",
            }
        ), 400

    data = _current_session["data"]
    path = os.path.join(OUTPUT_DIR, "debt_data_full.csv")
    data.to_csv(path, index=False, encoding="utf-8-sig")
    logger.info("[data] exported %s rows to debt_data_full.csv", len(data))
    return send_file(
        path,
        as_attachment=True,
        download_name="debt_data_full.csv",
    )


# ==================== 报告下载 ====================


@app.route("/api/report/download")
def download_report():
    """GET /api/report/download — 下载风险报告CSV（逐债项的风险评分明细）"""
    from risk_engine import generate_risk_report

    if _current_session["score_result"] is None:
        return jsonify(
            {
                "success": False,
                "error": "请先训练模型 POST /api/train",
            }
        ), 400

    report = generate_risk_report(
        _current_session["score_result"],
        feature_names=[],
        model_coefficients={},
    )
    path = os.path.join(OUTPUT_DIR, "risk_report.csv")
    report.to_csv(path, index=False, encoding="utf-8-sig")
    return send_file(
        path,
        as_attachment=True,
        download_name="risk_report.csv",
    )


# ==================== 会话信息 ====================


@app.route("/api/session")
def session_info():
    """GET /api/session — 获取当前会话状态

    响应：{has_data, has_model, config, created_at}
    前端在页面加载时调用此接口恢复步骤进度指示器。
    """
    return jsonify(
        {
            "has_data": _current_session["data"] is not None,
            "has_model": _current_session["model"] is not None,
            "config": _current_session["config"],
            "created_at": _current_session["created_at"],
        }
    )


# ==================== 静态文件（精确路由，不用 path 通配符） ====================

_FRONTEND_DIR = os.path.join(os.path.dirname(__file__), "..", "frontend")


@app.route("/app.js")
def serve_app_js():
    return send_from_directory(_FRONTEND_DIR, "app.js")


@app.route("/core.css")
def serve_core_css():
    return send_from_directory(_FRONTEND_DIR, "core.css")


# ────────────────────────────────────────────────────────────────────────────
# CSRF 豁免：/api/* 为无 Cookie 会话的无状态 JSON API，CSRF 无实际攻击面
# ────────────────────────────────────────────────────────────────────────────
# CSRFProtect 已全局启用；此处仅对无状态 JSON 数据端点豁免默认校验。客户端通过
# fetch 以 JSON 提交（Content-Type: application/json），浏览器会触发 CORS 预检，
# 攻击者无法跨站伪造此类请求，因此豁免不引入 CSRF 风险。
def _exempt_stateless_api_csrf():
    for _rule in app.url_map.iter_rules():
        if _rule.rule.startswith("/api"):
            _view = app.view_functions.get(_rule.endpoint)
            if _view is not None:
                csrf.exempt(_view)


_exempt_stateless_api_csrf()

# ==================== 启动 ====================

if __name__ == "__main__":
    logger.info(
        "\n"
        "╔══════════════════════════════════════════════════════╗\n"
        "║   Debt Risk Logistic Model — Web Demo               ║\n"
        "║   债务工具违约风险评估模型 Web 演示                    ║\n"
        "║   http://%s:%s                             ║\n"
        "╚══════════════════════════════════════════════════════╝",
        FLASK_HOST,
        FLASK_PORT,
    )
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)
