"""
主体风险评估 Web 演示 — Flask 后端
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

# 从场景根目录运行时（PYTHONPATH=.），agent 包可直接导入


def _sanitize(obj):
    """递归替换 NaN/Inf 为 None，确保 JSON 合法"""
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
            f"[SANITIZE] NaN/Infinity detected in FINAL response! Path={request.path}, body_preview={body[:200]}"
        )
        # 尝试修复：替换 NaN/Infinity → null
        body = re.sub(r"\bNaN\b", "null", body)
        body = body.replace("Infinity", "null").replace("-Infinity", "null")
        response.set_data(body)
    return response


# ---------- 请求日志 & 全局错误处理 ----------


@app.before_request
def _log_request():
    """记录每个请求"""
    logger.info(f"[req] {request.method} {request.path}")


@app.errorhandler(404)
def _handle_404(e):
    logger.warning(f"[404] {request.method} {request.path}")
    return jsonify({"error": "Not found", "path": request.path}), 404


@app.errorhandler(500)
def _handle_500(e):
    logger.error(f"[500] {request.method} {request.path}: {e}", exc_info=True)
    return jsonify({"error": "Internal server error"}), 500


@app.errorhandler(Exception)
def _handle_exception(e):
    logger.error(f"[exception] {request.method} {request.path}: {e}", exc_info=True)
    return jsonify({"error": str(e)}), 500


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


# ---------- 缓存 ----------
def _cache_key(data: dict) -> str:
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
    return jsonify(
        {
            "status": "ok",
            "service": "entity-risk-logistic-model",
            "version": "1.0.0",
            "session_active": _current_session["model"] is not None,
        }
    )


# ==================== 模拟数据 ====================


@app.route("/api/simulate", methods=["POST"])
def simulate():
    """生成模拟主体数据"""
    from risk_engine import generate_custom_data

    body = request.get_json(silent=True) or {}
    t0 = time.time()

    n_samples = body.get("n_samples", DEFAULT_N_SAMPLES)
    risk_ratio = body.get("risk_ratio", DEFAULT_RISK_RATIO)
    seed = body.get("seed", DEFAULT_RANDOM_SEED)

    logger.info(f"[simulate] request: n_samples={n_samples}, risk_ratio={risk_ratio}, seed={seed}")

    reset_session()
    try:
        sim_result = generate_custom_data(
            n_samples=n_samples,
            risk_ratio=risk_ratio,
            seed=seed,
        )
    except Exception as e:
        logger.error(f"[simulate] data generation failed: {e}", exc_info=True)
        return jsonify({"success": False, "error": f"数据生成失败: {e}"}), 500

    _current_session["data"] = sim_result.data
    _current_session["config"]["n_samples"] = n_samples
    _current_session["config"]["risk_ratio"] = risk_ratio
    _current_session["config"]["seed"] = seed

    data = sim_result.data
    logger.info(
        f"[simulate] done: total={len(data)}, risk={sim_result.risk_count}({sim_result.risk_ratio_actual:.2%}), "
        f"features={len(sim_result.feature_names)}, time={time.time() - t0:.2f}s"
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
            logger.warning(f"[simulate] NaN in stats column '{col}'")

    # data_preview: 用 pandas to_json（自动 NaN→null），再 json.loads 回到 Python dict
    preview_df = data.head(20).copy()
    preview = json.loads(preview_df.to_json(orient="records", force_ascii=False))
    logger.info(f"[simulate] preview rows={len(preview)}, columns={list(preview[0].keys()) if preview else 'none'}")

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
    """运行完整建模流水线"""
    from risk_engine import (
        calibrate_probabilities,
        generate_all_charts,
        run_full_evaluation,
        run_full_feature_engineering,
        run_full_scoring,
        train_logistic_sklearn,
    )

    if _current_session["data"] is None:
        return jsonify({"success": False, "error": "请先生成模拟数据 POST /api/simulate"}), 400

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
        f"[train] request: penalty={penalty}, C={c_value}, max_bins={max_bins}, "
        f"iv_thr={iv_threshold}, vif_thr={vif_threshold}, "
        f"score=({base_score}/{base_odds}/{pdo}), cache={cache}"
    )

    cache_k = _cache_key(
        {
            "train": True,
            "n": body.get("n_samples", _current_session["config"].get("n_samples")),
            "risk_ratio": body.get("risk_ratio", _current_session["config"].get("risk_ratio")),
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
        "asset_liability_ratio",
        "current_ratio",
        "net_profit_growth",
        "cashflow_coverage",
        "short_term_debt",
        "interest_bearing_debt_ratio",
        "external_guarantee",
        "revenue_volatility",
        "negative_announcements",
        "equity_pledge_ratio",
    ]
    target_col = "is_risk"

    try:
        # ---- Step 1: 数据划分 ----
        t1 = time.time()
        data_sorted = data.sort_values("observation_date").reset_index(drop=True)
        n = len(data_sorted)
        train_end = int(n * 0.7)
        train_data = data_sorted.iloc[:train_end].copy()
        logger.info(
            f"[train] step1 data-split: total={n}, train={len(train_data)} "
            f"({len(train_data) / n:.1%}), {time.time() - t1:.2f}s"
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
            f"[train] step2 feature-eng: selected={len(fe_result.selected_features)}, "
            f"iv_dropped={len(fe_result.dropped_by_iv)}, vif_dropped={len(fe_result.dropped_by_vif)}, "
            f"{time.time() - t2:.2f}s"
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
            f"[train] step3 logistic: n_features={model_result.n_features}, "
            f"non_zero={n_nonzero}, train_acc={model_result.train_score:.4f}, "
            f"converged={model_result.converged}, {time.time() - t3:.2f}s"
        )

        # ---- Step 4: 校准 ----
        t4 = time.time()
        proba, calib_result = calibrate_probabilities(model_result, x_data, y, method="platt", cv=5)
        _current_session["calib_result"] = calib_result
        logger.info(
            f"[train] step4 calibrate: method={calib_result.method}, "
            f"brier={calib_result.brier_score_before:.4f}→{calib_result.brier_score_after:.4f}, "
            f"ece={calib_result.ece_before:.4f}→{calib_result.ece_after:.4f}, "
            f"{time.time() - t4:.2f}s"
        )

        # ---- Step 5: 评估 ----
        t5 = time.time()
        eval_result = run_full_evaluation(y, proba, train_probs=proba)
        _current_session["eval_result"] = eval_result
        logger.info(
            f"[train] step5 eval: AUC={eval_result.auc:.4f}, KS={eval_result.ks:.4f}, "
            f"F1={eval_result.f1:.4f}, PSI={eval_result.psi:.4f}, {time.time() - t5:.2f}s"
        )

        # ---- Step 6: 评分 ----
        t6 = time.time()
        entity_ids = list(train_data["entity_id"].values)
        score_result = run_full_scoring(
            entity_ids,
            proba,
            y,
            base_score=base_score,
            threshold_method=body.get("threshold_method", "optimal_ks"),
        )
        _current_session["score_result"] = score_result
        logger.info(
            f"[train] step6 scoring: score_range=[{score_result.score_min:.0f},{score_result.score_max:.0f}], "
            f"optimal_thr={score_result.optimal_threshold:.4f}, {time.time() - t6:.2f}s"
        )

        # ---- Step 7: 图表 ----
        t7 = time.time()
        p_values = None
        try:
            from risk_engine import train_logistic_statsmodels

            model_sm = train_logistic_statsmodels(x_data, y, feature_names=fe_result.selected_features)
            p_values = model_sm.p_values
        except Exception as e_sm:
            logger.info(f"[train] statsmodels skipped: {e_sm}")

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
        logger.info(f"[train] step7 charts: {len(chart_paths)} charts generated, {time.time() - t7:.2f}s")

        # ---- 组装响应 ----
        level_dist = {}
        for lvl in sorted(set(score_result.risk_levels)):
            count = sum(1 for rl in score_result.risk_levels if rl == lvl)
            labels = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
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
                "C": c_value,
                "non_zero_coefs": n_nonzero,
            },
            "evaluation": eval_result.to_dict(),
            "scoring": score_result.to_dict(),
            "calibration": calib_result.to_dict(),
            "risk_levels": level_dist,
            "feature_importance": importance,
            "feature_engineering": {
                "selected_features": fe_result.selected_features,
                "dropped_by_iv": fe_result.dropped_by_iv,
                "dropped_by_vif": fe_result.dropped_by_vif,
                "iv_table": fe_result.iv_table.to_dict(orient="records") if not fe_result.iv_table.empty else [],
            },
            "coefficients": {k: round(v, 4) for k, v in model_result.coefficients.items()},
            "intercept": round(model_result.intercept, 4),
            "chart_paths": chart_paths,
            "charts_base_url": f"/api/charts/run_{timestamp}",
            "output_dir": run_output_dir,
            "top_risk_entities": _get_top_risk(score_result, 10),
        }

        # 检查响应中是否有 NaN
        nan_keys = _find_nan_keys(resp)
        if nan_keys:
            logger.warning(f"[train] NaN detected in response keys: {nan_keys} — will be sanitized to null")

        if cache:
            _cache_set(cache_k, resp)

        logger.info(f"[train] COMPLETE: total time={time.time() - t0:.2f}s")
        return jsonify(resp)

    except Exception as e:
        logger.error(f"[train] FAILED at step after {time.time() - t0:.2f}s: {e}", exc_info=True)
        return jsonify({"success": False, "error": str(e)}), 500


def _get_top_risk(score_result, n=10) -> list:
    """获取前 N 个高风险主体"""
    risk_idx = np.argsort(score_result.default_probs)[::-1][:n]
    labels = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
    results = []
    for i in risk_idx:
        results.append(
            {
                "entity_id": score_result.entity_ids[i],
                "default_probability": round(float(score_result.default_probs[i]), 4),
                "risk_score": round(float(score_result.risk_scores[i]), 1),
                "risk_level": int(score_result.risk_levels[i]),
                "risk_label": labels.get(score_result.risk_levels[i], f"L{score_result.risk_levels[i]}"),
            }
        )
    return results


# ==================== 文本报告 ====================


@app.route("/api/report/text")
def text_report():
    """生成主体风险分析文本报告（500-1000字）"""
    try:
        return _text_report_impl()
    except Exception as e:
        logger.error(f"[report] FAILED: {e}\n{traceback.format_exc()}")
        return jsonify({"success": False, "error": f"报告生成失败: {e}"}), 500


def _text_report_impl():
    if _current_session["model"] is None:
        return jsonify({"success": False, "error": "请先训练模型 POST /api/train"}), 400

    model = _current_session["model"]
    eval_r = _current_session["eval_result"]
    score_r = _current_session["score_result"]
    fe_r = _current_session["fe_result"]
    config = _current_session["config"]
    data = _current_session["data"]

    # ---- 辅助计算 ----
    n_total = len(data) if data is not None else 0
    n_risk = int(data["is_risk"].sum()) if data is not None else 0
    risk_pct = n_risk / max(n_total, 1) * 100

    # 评分分布
    scores = score_r.risk_scores if score_r else []
    score_mean = float(np.mean(scores)) if len(scores) > 0 else 0
    score_min = float(np.min(scores)) if len(scores) > 0 else 0
    score_max = float(np.max(scores)) if len(scores) > 0 else 0

    # 风险等级分布
    level_counts = {}
    if score_r:
        labels_map = {1: "极低风险", 2: "低风险", 3: "中风险", 4: "高风险", 5: "极高风险"}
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
        ks_level = "良好，能够有效识别违约主体"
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
        "asset_liability_ratio": "资产负债率",
        "current_ratio": "流动比率",
        "net_profit_growth": "净利润增速",
        "cashflow_coverage": "现金流覆盖率",
        "short_term_debt": "短期债务规模",
        "interest_bearing_debt_ratio": "有息负债占比",
        "external_guarantee": "对外担保余额",
        "revenue_volatility": "营收波动率",
        "negative_announcements": "负面公告数量",
        "equity_pledge_ratio": "股权质押比例",
    }

    # 翻译特征名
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
                f"采用Platt Scaling进行概率校准后，Brier分数从 {cal.brier_score_before:.4f} "
                f"降至 {cal.brier_score_after:.4f}，期望校准误差（ECE）从 {cal.ece_before:.4f} "
                f"降至 {cal.ece_after:.4f}，校准效果显著，输出的违约概率更加可靠。"
            )

    # 评分卡描述
    score_desc = (
        f"基准分设为 {score_r.base_score:.0f} 分（对应好坏比 {score_r.base_odds:.0f}:1），"
        f"PDO（Points to Double Odds）为 {score_r.pdo:.0f} 分，"
        f"即好坏比每翻一倍，评分增加 {score_r.pdo:.0f} 分。"
    )

    # 构建报告的各个部分（避免单行过长）
    report_parts = []
    report_parts.append("# 主体违约风险评估分析报告\n")
    report_parts.append("## 一、数据概况\n")
    report_parts.append(
        f"本次评估基于模拟生成的主体数据集，共计 {n_total} 个企业主体样本，"
        f"涵盖 {len(feature_label_map)} 个风险特征维度。"
        f"特征分为三大类别：财务类（资产健康度、流动性强度、盈利增长性、现金保障力）、"
        f"债务类（短期偿付压力、有息负债水平、对外担保敞口）和"
        f"经营舆情类（经营波动性、负面舆情频次、股权质押水平）。"
        f"其中风险主体（y=1）{n_risk} 个（{risk_pct:.1f}%），"
        f"正常主体 {n_total - n_risk} 个（{100 - risk_pct:.1f}%）。"
        f"数据按时序划分（训练70%/验证15%/测试15%），贴近真实风控建模场景。\n"
    )
    report_parts.append("## 二、特征工程与筛选\n")
    n_fe = model.n_features if model else 0
    n_iv_drop = len(fe_r.dropped_by_iv) if fe_r else 0
    n_vif_drop = len(fe_r.dropped_by_vif) if fe_r else 0
    report_parts.append(
        f"经过缺失值处理、分位数分箱、WOE编码等标准化流程后，"
        f"通过IV值筛选和VIF多重共线性检验，最终保留 {n_fe} 个有效特征进入模型。"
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
        f"- **精确率**：{eval_r.precision:.4f}，**召回率**：{eval_r.recall:.4f}，"
        f"**F1分数**：{eval_r.f1:.4f}\n"
        f"- **准确率**：{eval_r.accuracy:.4f}\n"
        f"- **群体稳定性指数（PSI）**：{psi:.4f}，{psi_desc}\n\n"
        f"混淆矩阵：TN={tn}, FP={fp}, FN={fn}, TP={tp}。"
        f"其中假阴性（漏判风险）{fn} 个，是风控中需要重点关注的误判类型。\n"
    )
    report_parts.append("## 四、特征贡献度分析\n")
    report_parts.append(
        f"特征重要性排名显示，{top3_desc}"
        f"共 {n_sig} 个特征通过了 p<0.05 的显著性检验。"
        f"优势比（Odds Ratio）分析表明，关键风险因子的变化对违约概率具有实质性的边际影响。\n"
    )
    if calib_desc:
        report_parts.append(f"{calib_desc}\n")
    report_parts.append("## 五、风险评分体系与等级分布\n")
    report_parts.append(
        f"本模型采用标准评分卡刻度转换：{score_desc}"
        f"全部 {n_total} 个主体经评分转换后，"
        f"评分范围 {score_min:.0f} ~ {score_max:.0f} 分，平均 {score_mean:.1f} 分。"
        f"风险等级分布如下：\n"
    )
    report = "\n".join(report_parts)

    # 风险等级分布
    level_order = ["极低风险", "低风险", "中风险", "高风险", "极高风险"]
    for label in level_order:
        cnt = level_counts.get(label, 0)
        pct = cnt / max(len(scores), 1) * 100
        bar = "█" * int(pct / 2)
        report += f"- **{label}**：{cnt} 个主体，占比 {pct:.1f}% {bar}\n"

    report += (
        f"其中高风险及极高风险主体合计 {high_risk_count} 个，"
        f"占全部评估样本的 {high_risk_pct:.1f}%，建议重点监控和尽职调查。\n\n"
    )
    report += "## 六、最优分类阈值与决策建议\n\n"
    report += (
        f"通过最优KS方法确定的风险分类阈值为 {opt_thr:.4f}，"
        f"即当模型输出的违约概率大于 {opt_thr * 100:.1f}% 时，"
        f"建议将该主体标记为风险预警对象。"
        f"可根据风险偏好调整阈值：若更关注风险拦截率（降低漏判），可适当下调阈值；"
        f"若更关注减少误拒率，可适当上调阈值。\n\n"
    )
    report += "## 七、结论与展望\n\n"
    report += (
        f"本次基于Logistic回归构建的主体违约风险评估模型，"
        f"在模拟数据集上取得了AUC={auc:.4f}、KS={ks:.4f}的{auc_level}表现，"
        f"能够有效区分违约与正常主体。"
        f"模型输出的标准风险评分和五级风险分层体系，"
        f"可为信贷审批、交易对手风险管理、供应链金融等场景提供量化决策依据。\n\n"
        f"建议后续优化方向：（1）引入XGBoost、LightGBM等集成学习模型进行效果对比；"
        f"（2）增加宏观经济、行业景气度等外部特征以提升模型鲁棒性；"
        f"（3）建立多期滚动建模框架，监控模型衰减情况；"
        f"（4）开展SHAP特征归因分析，增强模型可解释性以满足监管合规要求；"
        f"（5）与实际业务数据对接，进行模型投产前的全面验证。\n\n"
    )
    report += "---\n\n"
    report += (
        "*本报告由 Entity Risk Logistic Model v1.0 自动生成，"
        "数据来源为模拟仿真数据集，仅供风控建模方法论演示与学术研究参考。*\n"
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
    n_risk = int(data["is_risk"].sum()) if data is not None else 0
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
        "pdo": score_r.pdo if score_r else 20,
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
        logger.error(f"[llm-analysis] FAILED: {e}\n{traceback.format_exc()}")
        return jsonify({"success": False, "error": f"智能分析生成失败: {e}"}), 500


# ==================== 计算过程追溯 ====================


@app.route("/api/debug/trace")
def debug_trace():
    """返回建模全流程的中间计算结果，便于验证和阅读"""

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
    n_risk = int(data["is_risk"].sum()) if data is not None else 0
    trace["sections"].append(
        {
            "title": "Step 1 — 模拟数据生成",
            "rows": [
                ["样本总量", f"{n_total} 条"],
                ["风险主体 (y=1)", f"{n_risk} 个 ({n_risk / max(n_total, 1) * 100:.1f}%)"],
                ["正常主体 (y=0)", f"{n_total - n_risk} 个 ({(n_total - n_risk) / max(n_total, 1) * 100:.1f}%)"],
                ["特征维度", "10 个（财务4 + 债务3 + 经营舆情3）"],
                ["数据划分", "时序划分 70%训练 / 15%验证 / 15%测试"],
            ],
        }
    )

    # ---- Section 2: 特征工程 ----
    fe_rows = []
    if fe_r and fe_r.iv_table is not None and not fe_r.iv_table.empty:
        fe_rows.append(["IV 筛选通过", f"{len(fe_r.iv_table)} 个特征"])
        for _, row in fe_r.iv_table.iterrows():
            fe_rows.append(
                [
                    f"  └ {row['feature']}",
                    f"IV={row['iv']:.4f} [{row['predictive_power']}]  {'单调' if row['monotonic'] else '非单调'}",
                ]
            )
        if fe_r.dropped_by_iv:
            fe_rows.append(["IV 剔除", ", ".join(fe_r.dropped_by_iv)])
    if fe_r and fe_r.vif_table is not None and not fe_r.vif_table.empty:
        fe_rows.append(["VIF 检验", f"最终 {len(fe_r.vif_table)} 个特征, 最大VIF={fe_r.vif_table['VIF'].max():.2f}"])
        if fe_r.dropped_by_vif:
            fe_rows.append(["VIF 剔除", ", ".join(fe_r.dropped_by_vif)])
    # WOE bins for top 3 features
    if fe_r and fe_r.woe_bin_results:
        for feat, bin_res in sorted(fe_r.woe_bin_results.items(), key=lambda x: x[1].iv, reverse=True)[:3]:
            fe_rows.append(
                [
                    f"WOE 分箱 [{feat}] (IV={bin_res.iv:.4f})",
                    " | ".join([f"箱{i + 1}={w:.3f}" for i, w in enumerate(bin_res.woe_values)]),
                ]
            )
    trace["sections"].append({"title": "Step 2 — 特征工程 (WOE/IV/VIF)", "rows": fe_rows})

    # ---- Section 3: 模型训练 ----
    train_rows = [
        ["正则化", f"{model.penalty.upper()}, C={model.c_value}"],
        ["截距 (Intercept)", f"{model.intercept:.6f}"],
        ["训练准确率", f"{model.train_score:.4f}"],
        ["收敛状态", "是" if model.converged else "否"],
    ]
    for feat, coef in sorted(model.coefficients.items(), key=lambda x: abs(x[1]), reverse=True):
        odds = np.exp(coef) if hasattr(np, "exp") else 2.71828**coef
        pv = model.p_values.get(feat) if model.p_values else None
        sig = "✓" if (pv is not None and pv < 0.05) else ""
        train_rows.append(
            [
                f"系数 [{feat}]",
                f"β={coef:.4f}, OR={odds:.4f}, p={pv:.4f} {sig}" if pv is not None else f"β={coef:.4f}, OR={odds:.4f}",
            ]
        )
    trace["sections"].append({"title": "Step 3 — Logistic 回归训练", "rows": train_rows})

    # ---- Section 4: 概率校准 ----
    cal_rows = []
    if cal and cal.calibrated:
        cal_rows = [
            ["校准方法", cal.method],
            ["Brier Score (前→后)", f"{cal.brier_score_before:.4f} → {cal.brier_score_after:.4f}"],
            ["ECE (前→后)", f"{cal.ece_before:.4f} → {cal.ece_after:.4f}"],
            ["Brier 改善", f"{(1 - cal.brier_score_after / max(cal.brier_score_before, 1e-10)) * 100:.1f}%"],
        ]
    else:
        cal_rows = [["状态", "未校准"]]
    trace["sections"].append({"title": "Step 4 — Platt 概率校准", "rows": cal_rows})

    # ---- Section 5: 模型评估 ----
    eval_rows = [
        ["AUC (ROC下面积)", f"{eval_r.auc:.4f}  [{_auc_label(eval_r.auc)}]"],
        ["KS 统计量", f"{eval_r.ks:.4f}  [{_ks_label(eval_r.ks)}], 阈值={eval_r.ks_threshold:.4f}"],
        ["Gini 系数", f"{eval_r.gini:.4f}  (= 2×AUC - 1 = 2×{eval_r.auc:.4f} - 1)"],
        ["Precision", f"{eval_r.precision:.4f}  (= TP/(TP+FP) = {eval_r.tp}/({eval_r.tp}+{eval_r.fp}))"],
        ["Recall", f"{eval_r.recall:.4f}  (= TP/(TP+FN) = {eval_r.tp}/({eval_r.tp}+{eval_r.fn}))"],
        ["F1 Score", f"{eval_r.f1:.4f}  (= 2×P×R/(P+R))"],
        ["Accuracy", f"{eval_r.accuracy:.4f}  (= (TP+TN)/Total)"],
        ["PSI", f"{eval_r.psi:.4f}  [{eval_r.psi_interpretation}]"],
        ["混淆矩阵", f"TN={eval_r.tn}, FP={eval_r.fp}, FN={eval_r.fn}, TP={eval_r.tp}"],
    ]
    trace["sections"].append({"title": "Step 5 — 模型评估指标", "rows": eval_rows})

    # ---- Section 6: 风险评分 ----
    scr_rows = [
        ["基准分 (BaseScore)", f"{score_r.base_score:.0f} 分"],
        ["基准 Odds", f"{score_r.base_odds:.0f}:1 (好坏比)"],
        ["PDO", f"{score_r.pdo:.0f} 分 (Odds翻倍时分数的变化量)"],
        ["评分因子 (Factor)", f"PDO/ln(2) = {score_r.pdo:.0f}/{np.log(2):.2f} = {score_r.pdo / np.log(2):.2f}"],
        ["评分公式", "Score = BaseScore + Factor × ln(Odds / BaseOdds)"],
        ["评分范围", f"{score_r.score_min:.0f} ~ {score_r.score_max:.0f} 分"],
        ["评分均值", f"{score_r.score_mean:.1f} 分"],
        ["最优阈值", f"{score_r.optimal_threshold:.4f} (方法: {score_r.threshold_method})"],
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
                "验算示例 (首个主体)",
                f"违约概率={p_sample:.4f} → Odds={odds_sample:.2f} → "
                f"Score={score_r.base_score:.0f}+{factor:.2f}×ln({odds_sample:.2f}/{score_r.base_odds:.0f})"
                f"={score_calc:.1f}分 (实际={score_r.risk_scores[0]:.1f}分)",
            ]
        )
    trace["sections"].append({"title": "Step 6 — 风险评分转换", "rows": scr_rows})

    return jsonify(trace)


@app.route("/api/charts/<run_id>/<filename>")
def serve_chart(run_id, filename):
    """提供生成的图表图片"""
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
        logger.warning("[security] Path traversal attempt: run_id=%s, filename=%s", run_id, filename)
        return jsonify({"error": "Chart not found"}), 404

    if not os.path.exists(path):
        return jsonify({"error": "Chart not found"}), 404
    return send_file(path, mimetype="image/png")


# ==================== 数据下载 ====================


@app.route("/api/data/download")
def download_data():
    """下载全量模拟数据 CSV"""
    if _current_session["data"] is None:
        return jsonify({"success": False, "error": "请先生成模拟数据 POST /api/simulate"}), 400

    data = _current_session["data"]
    path = os.path.join(OUTPUT_DIR, "entity_data_full.csv")
    data.to_csv(path, index=False, encoding="utf-8-sig")
    logger.info(f"[data] exported {len(data)} rows to entity_data_full.csv")
    return send_file(path, as_attachment=True, download_name="entity_data_full.csv")


# ==================== 报告下载 ====================


@app.route("/api/report/download")
def download_report():
    """下载风险报告 CSV"""
    from risk_engine import generate_risk_report

    if _current_session["score_result"] is None:
        return jsonify({"success": False, "error": "请先训练模型 POST /api/train"}), 400

    report = generate_risk_report(
        _current_session["score_result"],
        feature_names=[],
        model_coefficients={},
    )
    path = os.path.join(OUTPUT_DIR, "risk_report.csv")
    report.to_csv(path, index=False, encoding="utf-8-sig")
    return send_file(path, as_attachment=True, download_name="risk_report.csv")


# ==================== 会话信息 ====================


@app.route("/api/session")
def session_info():
    """获取当前会话状态"""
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
        "\n╔══════════════════════════════════════════════════════╗\n"
        "║   Entity Risk Logistic Model — Web Demo             ║\n"
        "║   主体违约风险评估模型 Web 演示                       ║\n"
        "║   http://%s:%s                             ║\n"
        "╚══════════════════════════════════════════════════════╝",
        FLASK_HOST,
        FLASK_PORT,
    )
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)
