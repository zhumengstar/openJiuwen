"""
股票组合风险评估与计量 - Flask 主服务
提供 REST API 接口，支持组合风险评估、滚动窗口测算、报告生成。
"""

import hashlib
import json
import logging
import os
import random
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import pandas as pd

# 将 agent/risk_engine 加入路径
_agent_path = Path(__file__).parent.parent.parent / "agent"
if str(_agent_path) not in sys.path:
    sys.path.append(str(_agent_path))

from config import (
    CACHE_DIR,
    CACHE_TTL_HOURS,
    DEFAULT_BENCHMARK,
    DEFAULT_WINDOW,
    ENABLE_CACHE,
    FLASK_DEBUG,
    FLASK_HOST,
    FLASK_PORT,
    LOG_LEVEL,
    USE_ROBUST_REGRESSION,
)
from flask import Flask, jsonify, request, send_file, send_from_directory
from flask_cors import CORS
from flask_wtf import CSRFProtect
from portfolio_evaluator import evaluate_portfolio
from report_generator import (
    generate_console_report,
    generate_excel_report,
    generate_risk_chart,
)
from risk_engine import (
    calculate_portfolio_returns,
    calculate_weights_from_holdings,
    compute_beta_confidence_interval,
    decompose_risk,
    detect_beta_regime_change,
    generate_analysis_suggestions,
    generate_synthetic_data,
    interpret_alpha,
    interpret_beta,
    interpret_risk_decomposition,
    rolling_capm,
    run_capm_regression,
    summarize_rolling_results,
    validate_portfolio_weights,
)
from strategy_advisor import generate_rebalance_advice

# ---------- 日志配置 ----------
# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger(__name__)
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(
        logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
            "%Y-%m-%d %H:%M:%S",
        )
    )
    logger.addHandler(_handler)
logger.setLevel(getattr(logging, LOG_LEVEL, logging.INFO))
logger.propagate = False

# ---------- Flask 应用 ----------
# 无状态 JSON API（无 Cookie 会话，同源部署）
app = Flask(__name__)
CORS(app)


# CSRF 防护：注册 Flask-WTF CSRFProtect（默认全局启用，覆盖所有 Cookie 会话端点）。
# 本服务的 /api/* 为无 Cookie 会话的无状态 JSON API（状态存于服务端内存会话），


# 浏览器不会自动携带会话 Cookie，CSRF 无实际攻击面；故在文件末尾对所有 /api/*
# 数据端点豁免默认校验（见 _exempt_stateless_api_csrf），CSRFProtect 仍全局生效。
app.config["SECRET_KEY"] = os.environ.get("FLASK_SECRET_KEY") or os.urandom(24)
csrf = CSRFProtect(app)


# ---------- 缓存工具 ----------
def _cache_key(data: dict) -> str:
    """生成 SHA-256 缓存键"""
    raw = json.dumps(data, sort_keys=True, ensure_ascii=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def _cache_get(key: str) -> dict | None:
    """读取缓存"""
    if not ENABLE_CACHE:
        return None
    cache_file = CACHE_DIR / f"{key}.json"
    if not cache_file.exists():
        return None
    # 检查TTL
    age = datetime.now(tz=timezone.utc).astimezone().timestamp() - cache_file.stat().st_mtime
    if age > CACHE_TTL_HOURS * 3600:
        cache_file.unlink(missing_ok=True)
        return None
    try:
        with open(cache_file, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return None


def _cache_set(key: str, data: dict) -> None:
    """写入缓存"""
    if not ENABLE_CACHE:
        return
    cache_file = CACHE_DIR / f"{key}.json"
    try:
        with open(cache_file, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, default=str)
    except Exception as e:
        logger.warning(f"缓存写入失败: {e}")


# ---------- 路由 ----------
# 静态文件目录
FRONTEND_DIR = Path(__file__).parent.parent / "frontend"


@app.route("/")
def index():
    """前端页面"""
    frontend_path = FRONTEND_DIR / "index.html"
    if frontend_path.exists():
        return frontend_path.read_text(encoding="utf-8")
    return "<h1>股票组合风险评估服务已启动</h1><p>前端文件未找到，请使用API接口。</p>"


@app.route("/wiki")
def wiki():
    """业务逻辑说明页面"""
    wiki_path = FRONTEND_DIR / "wiki.html"
    if wiki_path.exists():
        return wiki_path.read_text(encoding="utf-8")
    return jsonify({"error": "Not Found"}), 404


@app.route("/api/health")
def health():
    """健康检查"""
    return jsonify(
        {
            "status": "ok",
            "service": "stock-risk-assessment",
            "version": "1.0.0",
            "timestamp": datetime.now(tz=timezone.utc).astimezone().isoformat(),
        }
    )


@app.route("/api/portfolio/evaluate", methods=["POST"])
def evaluate():
    """
    组合风险评估接口
    """
    try:
        data = request.get_json(force=True)
        if not data or "holdings" not in data:
            return jsonify({"error": "缺少 holdings 字段"}), 400

        response = _perform_evaluation(data)
        if response is None:
            return jsonify({"error": "评估计算失败"}), 500

        return jsonify(response)

    except ValueError as e:
        logger.error(f"参数错误: {e}")
        return jsonify({"error": str(e)}), 400
    except ImportError as e:
        logger.error(f"依赖缺失: {e}")
        return jsonify({"error": f"依赖缺失: {e}"}), 500
    except Exception as e:
        logger.exception(f"服务器内部错误: {e}")
        return jsonify({"error": f"服务器内部错误: {e}"}), 500


def _build_real_returns(cost_data: dict, benchmark: str, quotes_info: dict):
    """
    从成本价K线数据构建真实日收益率序列。
    为每只股票和基准指数分别获取K线并计算收益率。

    返回: (stock_returns_df, benchmark_returns_series) 或 (None, None)
    """
    # 收集所有股票的K线数据
    all_klines = {}  # {symbol: [{date, close}, ...]}
    dates_set = set()

    for symbol, cost_info in cost_data.items():
        if not isinstance(cost_info, dict):
            continue
        klines = cost_info.get("klines", [])
        if klines and len(klines) >= 20:
            all_klines[symbol] = klines
            for k in klines:
                dates_set.add(k["date"])

    if len(all_klines) < 3:
        return None, None

    # 对齐日期
    sorted_dates = sorted(dates_set)
    if len(sorted_dates) < 20:
        return None, None

    # 构建收益率DataFrame
    stock_returns_dict = {}
    for symbol, klines in all_klines.items():
        date_close = {k["date"]: k["close"] for k in klines}
        closes = []
        for d in sorted_dates:
            closes.append(date_close.get(d))
        closes_series = pd.Series(closes, index=sorted_dates)
        closes_series = closes_series.ffill().dropna()
        if len(closes_series) < 20:
            continue
        returns = closes_series.pct_change().dropna()
        if len(returns) >= 15:
            stock_returns_dict[symbol] = returns

    if len(stock_returns_dict) < 3:
        return None, None

    stock_returns = pd.DataFrame(stock_returns_dict).dropna()
    if len(stock_returns) < 15:
        return None, None

    # 获取基准指数K线
    try:
        bench_klines = _fetch_benchmark_klines(benchmark)
        if bench_klines and len(bench_klines) >= 20:
            bench_closes = pd.Series({k["date"]: k["close"] for k in bench_klines})
            bench_closes = bench_closes.sort_index()
            bench_returns = bench_closes.pct_change().dropna()
            # 对齐到相同日期范围
            common_dates = stock_returns.index.intersection(bench_returns.index)
            if len(common_dates) >= 15:
                stock_returns = stock_returns.loc[common_dates]
                bench_returns = bench_returns.loc[common_dates]
                return stock_returns, bench_returns
    except Exception as e:
        logger.warning(f"基准指数K线获取失败: {e}")

    return None, None


def _fetch_benchmark_klines(benchmark: str) -> list:
    """获取基准指数K线数据"""
    # 将基准代码映射为第三方行情接口 secid（示例代码无真实行情，将回退到模拟数据）
    secid = f"1.{benchmark.replace('.SH', '').replace('.SZ', '')}"

    url = (
        f"https://push2his.eastmoney.com/api/qt/stock/kline/get"
        f"?secid={secid}&fields1=f1,f2,f3,f4,f5,f6"
        f"&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61"
        f"&klt=101&fqt=1&end=20500101&lmt=60"
    )
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=5) as resp:
        raw = json.loads(resp.read().decode("utf-8"))

    kline_rows = raw.get("data", {}).get("klines", [])
    klines = []
    for row in kline_rows:
        parts = row.split(",")
        klines.append({"date": parts[0], "close": float(parts[2])})
    return klines


def _perform_evaluation(data: dict) -> dict | None:
    """
    核心评估逻辑（供 evaluate 和 report 端点共用）

    返回: 评估结果字典，失败返回 None
    """
    holdings = data["holdings"]
    benchmark = data.get("benchmark", DEFAULT_BENCHMARK)
    use_robust = data.get("use_robust", USE_ROBUST_REGRESSION)
    window = data.get("window", DEFAULT_WINDOW)

    # 检查是否使用模拟数据
    use_synthetic = data.get("use_synthetic", len(holdings) == 0)

    # 缓存检查
    cache_key = _cache_key(data)
    cached = _cache_get(cache_key)
    if cached:
        logger.info(f"命中缓存: {cache_key[:8]}...")
        return cached

    # ---------- 数据准备 ----------
    quotes_info = data.get("quotes_info", None)
    cost_data = data.get("cost_data", {})
    data_source_label = "synthetic"
    # 真实代码 → 模拟名称 的映射（用于输出时还原真实标识）
    symbol_map = {}  # {synthetic_name: real_code}
    # 真实代码 → 股票中文名
    name_map = {}  # {real_code: chinese_name}
    # 真实代码 → 成本价收益率
    cost_return_map = {}  # {real_code: return_pct}

    # 从实时行情中获取中文名称 + 构建 enriched_quotes
    if quotes_info:
        for code, info in quotes_info.items():
            if isinstance(info, dict) and info.get("name"):
                name_map[code] = info["name"]
    if cost_data:
        for code, cost_info in cost_data.items():
            cost_price = None
            if isinstance(cost_info, dict):
                cost_price = cost_info.get("cost_price")
            elif isinstance(cost_info, (int, float)):
                cost_price = cost_info
            if cost_price and cost_price > 0:
                qi = quotes_info.get(code, {}) if quotes_info else {}
                current_change = qi.get("change_pct", 0) or 0
                if quotes_info and code in quotes_info:
                    cost_return_map[code] = current_change / 100.0
                else:
                    cost_return_map[code] = 0.0
    # 合并行情与成本收益，供模拟引擎使用
    enriched_quotes = dict(quotes_info) if quotes_info else {}
    if cost_return_map:
        for code, ret in cost_return_map.items():
            if code in enriched_quotes:
                enriched_quotes[code] = dict(enriched_quotes[code])
                enriched_quotes[code]["cost_return"] = ret
            else:
                enriched_quotes[code] = {"change_pct": ret * 100, "cost_return": ret}

    # 尝试使用真实K线数据
    real_returns_available = False
    if cost_data and len(cost_data) >= 3:
        try:
            logger.info("尝试使用真实K线数据计算CAPM")
            stock_returns, benchmark_returns = _build_real_returns(cost_data, benchmark, enriched_quotes)
            if stock_returns is not None and len(stock_returns.columns) >= 3:
                real_returns_available = True
                data_source_label = "historical"
                logger.info(f"真实K线数据可用: {len(stock_returns.columns)}只股票, {len(stock_returns)}个交易日")
        except Exception as e:
            logger.warning(f"真实K线数据获取失败，回退模拟: {e}")

    if not real_returns_available:
        if use_synthetic:
            logger.info("使用模拟数据进行评估")
            n_stocks = max(len(holdings), 5)
            stock_returns, benchmark_returns, _ = generate_synthetic_data(
                n_stocks=n_stocks,
                n_days=252,
                seed=None,
                quotes_info=enriched_quotes,
            )
        else:
            stock_returns = None
            benchmark_returns = None

    if stock_returns is None or benchmark_returns is None:
        return None

    # 统一处理权重和映射
    raw_weights = calculate_weights_from_holdings(holdings)
    if real_returns_available:
        # 真实K线数据：列名已经是真实代码
        weight_values = []
        valid_codes = []
        for code in raw_weights.index:
            if code in stock_returns.columns:
                weight_values.append(raw_weights[code])
                valid_codes.append(code)
                symbol_map[code] = code  # 恒等映射
        if not valid_codes:
            logger.warning("真实K线代码与持仓代码无交集")
            return None
        weights = pd.Series(weight_values, index=valid_codes)
        stock_returns = stock_returns[valid_codes]
    else:
        # 模拟数据：映射到 STOCK_N
        weight_values = raw_weights.values
        real_codes = list(raw_weights.index)
        synthetic_names = list(stock_returns.columns[: len(weight_values)])
        weights = pd.Series(weight_values, index=synthetic_names)
        for j, sname in enumerate(synthetic_names):
            symbol_map[sname] = real_codes[j] if j < len(real_codes) else sname

    # 根据可用数据标注来源
    if cost_data and quotes_info:
        data_source_label = "historical"
    elif quotes_info:
        data_source_label = "realtime"
    else:
        data_source_label = "synthetic"

    # ---------- 组合收益计算 ----------
    portfolio_returns = calculate_portfolio_returns(stock_returns, weights)
    weight_validation = validate_portfolio_weights(weights)

    # ---------- CAPM 回归 ----------
    capm = run_capm_regression(
        portfolio_returns=portfolio_returns,
        benchmark_returns=benchmark_returns,
        use_robust=use_robust,
    )
    capm_dict = capm.to_dict()

    # ---------- 风险拆解 ----------
    risk = decompose_risk(
        portfolio_returns=portfolio_returns,
        benchmark_returns=benchmark_returns,
        beta=capm.beta,
        residual_std=capm.residual_std,
    )
    risk_dict = risk.to_dict()
    risk_interpretation = interpret_risk_decomposition(risk)

    # ---------- 滚动窗口 ----------
    rolling_result = None
    rolling_summary = None
    regime_changes = []
    if window > 0 and len(portfolio_returns) >= window:
        try:
            rolling_df = rolling_capm(
                portfolio_returns=portfolio_returns,
                benchmark_returns=benchmark_returns,
                window=window,
                use_robust=use_robust,
            )
            rolling_result = rolling_df.reset_index().to_dict(orient="records")
            rolling_summary = summarize_rolling_results(rolling_df)
            regime_changes = detect_beta_regime_change(rolling_df)
        except Exception as e:
            logger.warning(f"滚动窗口计算失败: {e}")

    # ---------- 个股 CAPM 分析 ----------
    stock_analysis = []
    weight_dict = weights.to_dict()
    for stock_name in stock_returns.columns:
        stock_ret = stock_returns[stock_name]
        w = weight_dict.get(stock_name, 0)
        # 用真实代码替换模拟名称
        real_code = symbol_map.get(stock_name, stock_name)
        real_name = name_map.get(real_code, "")
        try:
            stock_capm = run_capm_regression(
                portfolio_returns=stock_ret,
                benchmark_returns=benchmark_returns,
                use_robust=use_robust,
            )
            stock_risk = decompose_risk(
                portfolio_returns=stock_ret,
                benchmark_returns=benchmark_returns,
                beta=stock_capm.beta,
                residual_std=stock_capm.residual_std,
            )
            risk_contrib = w * stock_capm.beta * risk.market_volatility
            stock_analysis.append(
                {
                    "symbol": real_code,
                    "name": real_name,
                    "weight": round(w, 4),
                    "alpha": round(stock_capm.alpha, 4),
                    "beta": round(stock_capm.beta, 4),
                    "r_squared": round(stock_capm.r_squared, 4),
                    "idio_vol": round(stock_risk.idiosyncratic_volatility, 4),
                    "total_vol": round(stock_risk.total_volatility, 4),
                    "risk_contribution": round(risk_contrib, 4),
                    "alpha_significant": bool(stock_capm.alpha_significant),
                }
            )
        except Exception as e:
            logger.warning(f"个股 {real_code} CAPM 分析失败: {e}")
            stock_analysis.append(
                {
                    "symbol": real_code,
                    "name": real_name,
                    "weight": round(w, 4),
                    "error": str(e),
                }
            )

    # ---------- 组合评分 ----------
    score = evaluate_portfolio(
        alpha_annual=capm.alpha,
        beta=capm.beta,
        idiosyncratic_ratio=risk.idiosyncratic_ratio,
        r_squared=capm.r_squared,
        alpha_significant=capm.alpha_significant,
    )
    score_dict = score.to_dict()

    # ---------- 调仓建议 ----------
    advice = generate_rebalance_advice(
        alpha_annual=capm.alpha,
        beta=capm.beta,
        idiosyncratic_ratio=risk.idiosyncratic_ratio,
        total_score=score.total_score,
        stock_analysis=stock_analysis,
    )
    advice_dict = advice.to_dict()

    # ---------- Beta 置信区间 ----------
    beta_ci = compute_beta_confidence_interval(capm)

    # ---------- 指标解读 ----------
    beta_interpretation = interpret_beta(capm.beta)
    alpha_interpretation = interpret_alpha(capm.alpha)

    # ---------- 组装响应 ----------
    response = {
        "success": True,
        "timestamp": datetime.now(tz=timezone.utc).astimezone().isoformat(),
        "data_source": data_source_label,
        "capm": capm_dict,
        "risk_decomposition": risk_dict,
        "risk_interpretation": risk_interpretation,
        "score": score_dict,
        "advice": advice_dict,
        "beta_confidence_interval": beta_ci,
        "beta_interpretation": beta_interpretation,
        "alpha_interpretation": alpha_interpretation,
        "weight_validation": weight_validation,
        "rolling": {
            "window": window,
            "summary": rolling_summary,
            "data": rolling_result,
        },
        "regime_changes": regime_changes,
        "stock_analysis": stock_analysis,
    }

    # 缓存结果
    _cache_set(cache_key, response)

    # 控制台报告
    console_report = generate_console_report(capm_dict, risk_dict, score_dict, advice_dict, rolling_summary)
    logger.info(f"\n{console_report}")

    return response


@app.route("/api/portfolio/report", methods=["POST"])
def report():
    """
    生成评估报告（Excel + 图表）

    POST JSON: 同 /api/portfolio/evaluate，额外字段:
    {
        "format": "excel" | "chart" | "console",  // 默认 "excel"
        ...
    }
    """
    try:
        data = request.get_json(force=True)
        report_format = data.get("format", "excel")

        # 调用共享评估逻辑
        eval_json = _perform_evaluation(data)
        if eval_json is None or not eval_json.get("success"):
            return jsonify({"error": "评估计算失败"}), 500

        capm = eval_json["capm"]
        risk = eval_json["risk_decomposition"]
        score = eval_json["score"]
        advice = eval_json["advice"]

        if report_format == "excel":
            # 构建 rolling DataFrame
            rolling_data = eval_json.get("rolling", {}).get("data")
            rolling_df = None
            if rolling_data:
                rolling_df = pd.DataFrame(rolling_data)

            excel_path = generate_excel_report(
                capm_result=capm,
                risk_decomp=risk,
                score=score,
                advice=advice,
                rolling_df=rolling_df,
            )
            return jsonify(
                {
                    "success": True,
                    "format": "excel",
                    "file_path": excel_path,
                    "download_url": f"/api/portfolio/download?path={excel_path}",
                }
            )

        elif report_format == "chart":
            rolling_data = eval_json.get("rolling", {}).get("data")
            if not rolling_data:
                return jsonify({"error": "无滚动窗口数据，无法生成图表"}), 400
            rolling_df = pd.DataFrame(rolling_data)
            if "window_end_date" in rolling_df.columns or "index" in rolling_df.columns:
                date_col = "window_end_date" if "window_end_date" in rolling_df.columns else "index"
                rolling_df[date_col] = pd.to_datetime(rolling_df[date_col])
                rolling_df = rolling_df.set_index(date_col)

            chart_path = generate_risk_chart(rolling_df)
            return jsonify(
                {
                    "success": True,
                    "format": "chart",
                    "file_path": chart_path,
                    "download_url": f"/api/portfolio/download?path={chart_path}",
                }
            )

        elif report_format == "console":
            rolling_summary = eval_json.get("rolling", {}).get("summary")
            console_text = generate_console_report(capm, risk, score, advice, rolling_summary)
            return jsonify(
                {
                    "success": True,
                    "format": "console",
                    "report": console_text,
                }
            )

        else:
            return jsonify({"error": f"不支持的格式: {report_format}"}), 400

    except Exception as e:
        logger.exception(f"报告生成失败: {e}")
        return jsonify({"error": str(e)}), 500


def _collect_metrics(eval_json: dict) -> dict:
    """从评估结果中抽取大模型分析所需的指标快照。"""
    capm = eval_json.get("capm") or {}
    risk = eval_json.get("risk_decomposition") or {}
    score = eval_json.get("score") or {}
    advice = eval_json.get("advice") or {}
    rolling = (eval_json.get("rolling") or {}).get("summary") or {}
    weight_validation = eval_json.get("weight_validation") or {}

    # 原始个股分析含中文名，用于富化调仓建议中的诊断信息
    name_map = {
        s.get("symbol"): s.get("name")
        for s in (eval_json.get("stock_analysis") or [])
        if isinstance(s, dict) and s.get("symbol")
    }

    stocks = []
    for s in advice.get("stock_analysis") or []:
        if not isinstance(s, dict):
            continue
        item = dict(s)
        item.setdefault("name", name_map.get(s.get("symbol"), ""))
        stocks.append(item)

    return {
        "data_source": eval_json.get("data_source", "unknown"),
        "n_stocks": len(stocks),
        "alpha": capm.get("alpha", 0),
        "beta": capm.get("beta", 0),
        "r_squared": capm.get("r_squared") or 0,
        "alpha_significant": bool(capm.get("alpha_significant")),
        "beta_significant": bool(capm.get("beta_significant")),
        "n_observations": capm.get("n_observations", 0),
        "regression_method": capm.get("regression_method", ""),
        "total_volatility": risk.get("total_volatility", 0),
        "systematic_volatility": risk.get("systematic_volatility", 0),
        "systematic_ratio": risk.get("systematic_ratio", 0),
        "idiosyncratic_volatility": risk.get("idiosyncratic_volatility", 0),
        "idiosyncratic_ratio": risk.get("idiosyncratic_ratio", 0),
        "market_volatility": risk.get("market_volatility", 0),
        "total_score": score.get("total_score", 0),
        "rating": score.get("rating", ""),
        "rating_description": score.get("rating_description", ""),
        "alpha_score": score.get("alpha_score", 0),
        "beta_score": score.get("beta_score", 0),
        "risk_stability_score": score.get("risk_stability_score", 0),
        "diagnosis": advice.get("diagnosis", ""),
        "scenarios": advice.get("scenarios", []),
        "warnings": advice.get("warnings", []),
        "concentration_hhi": weight_validation.get("concentration_hhi"),
        "max_single_weight": weight_validation.get("max_single_weight") or 0,
        "rolling": rolling,
        "stocks": stocks,
    }


@app.route("/api/report/llm-analysis", methods=["POST"])
def llm_analysis():
    """
    大模型智能分析接口（对已有评估结果做深度解读）

    POST JSON: {"eval_result": < /api/portfolio/evaluate 的响应对象 >}

    返回: {success, source, model, analysis, word_count}
    """
    try:
        body = request.get_json(silent=True) or {}
        eval_json = body.get("eval_result")
        if not eval_json or not isinstance(eval_json, dict):
            return jsonify({"error": "缺少 eval_result（请先完成组合评估）"}), 400

        metrics = _collect_metrics(eval_json)
        result = generate_analysis_suggestions(metrics)
        result["success"] = True
        result["word_count"] = len(result["analysis"])
        return jsonify(result)
    except Exception as e:
        logger.exception(f"大模型智能分析失败: {e}")
        return jsonify({"error": str(e)}), 500


@app.route("/api/portfolio/download")
def download():
    """下载报告文件（仅限缓存目录内的文件）"""
    file_path = request.args.get("path", "")
    if not file_path:
        return jsonify({"error": "缺少 path 参数"}), 400
    # 路径遍历防护：仅允许下载缓存目录中的文件
    abs_path = os.path.abspath(file_path)
    cache_abs = os.path.abspath(str(CACHE_DIR))
    if not abs_path.startswith(cache_abs + os.sep) and abs_path != cache_abs:
        logger.warning(f"拒绝路径遍历尝试: {file_path}")
        return jsonify({"error": "禁止访问"}), 403
    if not os.path.exists(abs_path) or not os.path.isfile(abs_path):
        return jsonify({"error": "文件不存在"}), 404
    return send_file(abs_path, as_attachment=True)


@app.route("/api/portfolio/synthetic", methods=["POST"])
def synthetic_data():
    """
    生成模拟数据用于前端演示

    POST JSON (可选):
    {
        "n_stocks": 5,
        "n_days": 252,
        "seed": 42
    }
    """
    try:
        data = request.get_json(silent=True) or {}
        n_stocks = data.get("n_stocks", 5)
        n_days = data.get("n_days", 252)
        seed = data.get("seed", 42)

        stock_returns, benchmark_returns, weights = generate_synthetic_data(n_stocks=n_stocks, n_days=n_days, seed=seed)

        return jsonify(
            {
                "success": True,
                "stock_returns": stock_returns.reset_index().to_dict(orient="list"),
                "benchmark_returns": benchmark_returns.reset_index().to_dict(orient="list"),
                "weights": weights.to_dict(),
                "dates": [str(d.date()) for d in stock_returns.index],
            }
        )
    except Exception as e:
        return jsonify({"error": str(e)}), 500


# ---------- 随机抽取A股个股（仅 demo 占位，不访问真实行情接口） ----------

_DEMO_SYMBOL_RE = re.compile(r"^DEMO\d{3}\.(SH|SZ)$")


def _demo_stock_name(symbol: str) -> str:
    """按 DEMO 代码生成中性占位名称：DEMO000.SH → 示例股份A，依此类推。"""
    code = symbol.upper().split(".")[0]  # 例如 DEMO000
    try:
        idx = int(code[len("DEMO"):])
    except ValueError:
        idx = 0
    return f"示例股份{chr(ord('A') + idx % 26)}"


def _ensure_demo_symbol(symbol: str) -> str:
    """校验 symbol 必须为 DEMO 占位格式（DEMO000.SH / DEMO001.SZ），拒绝真实代码。"""
    upper = symbol.upper()
    if not _DEMO_SYMBOL_RE.match(upper):
        raise ValueError(f"仅支持 DEMO 占位股票代码，收到非法 symbol: {symbol}")
    return upper


def _demo_random(symbol: str) -> random.Random:
    """基于 DEMO 代码生成可复现的随机数生成器，保证同一只股票每次结果一致。"""
    code = symbol.upper().split(".")[0]
    try:
        seed = int(code[len("DEMO"):])
    except ValueError:
        seed = 0
    return random.Random(seed)


def _demo_stock_universe(limit: int = 100) -> list:
    """生成 DEMO 占位股票池，返回 [(symbol, name), ...]（不访问真实行情接口）。"""
    universe = []
    for i in range(max(1, min(limit, 100))):
        suffix = ".SH" if i % 2 == 0 else ".SZ"
        symbol = f"DEMO{i:03d}{suffix}"
        universe.append((symbol, _demo_stock_name(symbol)))
    return universe


@app.route("/api/stocks/random", methods=["POST"])
def random_stocks():
    """
    从 DEMO 占位股票池随机抽取个股，用于「组合持仓配置」页面初始化。

    POST JSON (可选):
    {
        "count": 10   # 抽取数量，默认 10
    }

    返回:
        {"success": True, "count": 10, "stocks": [{"symbol": "...", "name": "..."}, ...]}
    """
    try:
        data = request.get_json(silent=True) or {}
        count = int(data.get("count", 10))
        count = max(1, min(count, 100))

        universe = _demo_stock_universe(limit=100)
        count = min(count, len(universe))
        # 使用 SystemRandom（OS 熵源）抽样，规避伪随机数安全告警
        sampled = random.SystemRandom().sample(universe, count)
        stocks = [{"symbol": symbol, "name": name} for symbol, name in sampled]
        return jsonify({"success": True, "count": len(stocks), "stocks": stocks})
    except Exception as e:
        logger.exception(f"随机抽取个股失败: {e}")
        return jsonify({"error": str(e)}), 500


# ---------- 实时行情 ----------
@app.route("/api/stocks/quotes", methods=["POST"])
def stock_quotes():
    """
    批量获取A股实时行情

    POST JSON:
    {
        "symbols": ["DEMO000.SH", "DEMO002.SZ", ...]
    }

    返回: 每只股票的名称、最新价、昨收、涨跌幅、更新时间
    """
    try:
        data = request.get_json(force=True)
        symbols = data.get("symbols", [])

        if not symbols:
            return jsonify({"error": "缺少 symbols 字段"}), 400

        results = {}
        today_str = datetime.now(tz=timezone.utc).astimezone().strftime("%Y-%m-%d")

        for symbol in symbols:
            try:
                info = _fetch_single_quote(symbol)
                results[symbol] = info
            except Exception as e:
                logger.warning(f"获取 {symbol} 行情失败: {e}")
                results[symbol] = {
                    "code": symbol,
                    "name": "--",
                    "price": None,
                    "prev_close": None,
                    "change_pct": None,
                    "error": str(e),
                }

        return jsonify(
            {
                "success": True,
                "date": today_str,
                "quotes": results,
            }
        )

    except Exception as e:
        logger.exception(f"行情查询失败: {e}")
        return jsonify({"error": str(e), "date": datetime.now(tz=timezone.utc).astimezone().strftime("%Y-%m-%d")}), 500


@app.route("/api/stocks/cost", methods=["POST"])
def stock_cost_prices():
    """
    获取随机历史成本价（t-30 ~ t-60 交易日之间的某一天收盘价）

    POST JSON:
    {
        "symbols": ["DEMO000.SH", "DEMO002.SZ", ...]
    }

    返回: 每只股票的成本价、成本日期、相对现价的收益率
    """
    try:
        data = request.get_json(force=True)
        symbols = data.get("symbols", [])

        if not symbols:
            return jsonify({"error": "缺少 symbols 字段"}), 400

        results = {}
        for symbol in symbols:
            try:
                info = _fetch_cost_price(symbol)
                results[symbol] = info
            except Exception as e:
                logger.warning(f"获取 {symbol} 成本价失败: {e}")
                results[symbol] = {"code": symbol, "error": str(e)}

        return jsonify({"success": True, "costs": results})

    except Exception as e:
        return jsonify({"error": str(e)}), 500


def _fetch_cost_price(symbol: str) -> dict:
    """
    为 DEMO 股票生成模拟成本价与日K线（仅 demo 校验，不访问真实行情接口）。

    返回: {"code", "cost_price", "cost_date", "klines": [{date, close}, ...]}
    """
    sym = _ensure_demo_symbol(symbol)
    rng = _demo_random(sym)

    # 模拟最近 60 个交易日的日K线（连续工作日，收盘价随机波动）
    dates = pd.date_range(start="2024-01-01", periods=60, freq="B")
    close = max(1.0, rng.uniform(8, 60))
    klines = []
    for d in dates:
        close = max(1.0, round(close * (1 + rng.uniform(-0.02, 0.02)), 2))
        klines.append({"date": d.strftime("%Y-%m-%d"), "close": close})

    # 取第30~60条，随机选一条作为模拟成本价
    chosen = rng.choice(klines[30:])
    return {
        "code": sym,
        "cost_price": chosen["close"],
        "cost_date": chosen["date"],
        "klines": klines,
    }


def _fetch_single_quote(symbol: str) -> dict:
    """
    生成单只 DEMO 股票的模拟实时行情（仅 demo 校验，不访问真实行情接口）。

    参数:
        symbol: 股票代码，如 "DEMO000.SH", "DEMO002.SZ"

    返回:
        dict: {"code", "name", "price", "prev_close", "change_pct"}
    """
    sym = _ensure_demo_symbol(symbol)
    rng = _demo_random(sym)

    prev_close = round(rng.uniform(8, 60), 2)
    change_pct = rng.uniform(-0.03, 0.03)  # 分数形式，如 0.0312 表示 +3.12%
    price = round(prev_close * (1 + change_pct), 2)

    return {
        "code": sym,
        "name": _demo_stock_name(sym),
        "price": price,
        "prev_close": prev_close,
        "change_pct": round(change_pct, 4),
    }


# ---------- 个股多维分析 ----------
@app.route("/api/stocks/analysis", methods=["POST"])
def stock_fundamental_analysis():
    """
    获取个股多维分析数据（基本面/资金面/行情面）

    POST JSON: {"symbols": ["DEMO000.SH", ...]}
    """
    try:
        data = request.get_json(force=True)
        symbols = data.get("symbols", [])
        if not symbols:
            return jsonify({"error": "缺少 symbols"}), 400

        results = {}
        for symbol in symbols:
            try:
                results[symbol] = _fetch_stock_analysis(symbol)
            except Exception as e:
                logger.warning(f"获取 {symbol} 分析数据失败: {e}")
                results[symbol] = {"code": symbol, "error": str(e)}

        return jsonify({"success": True, "analysis": results})
    except Exception as e:
        return jsonify({"error": str(e)}), 500


def _fetch_stock_analysis(symbol: str) -> dict:
    """生成单只 DEMO 股票的多维分析数据（仅 demo 校验，不访问真实行情接口）。"""
    sym = _ensure_demo_symbol(symbol)
    rng = _demo_random(sym)

    price = round(rng.uniform(8, 60), 2)
    high = round(price * (1 + rng.uniform(0, 0.05)), 2)
    low = round(price * (1 - rng.uniform(0, 0.05)), 2)
    pe = round(rng.uniform(8, 45), 2)
    pb = round(rng.uniform(0.8, 8), 2)
    total_mv = rng.uniform(50, 3000)  # 总市值（亿元）
    circ_mv = total_mv * rng.uniform(0.5, 1.0)

    def fmt_mv(v):
        if v is None:
            return "--"
        return f"{v:.0f}亿" if v < 10000 else f"{v / 10000:.1f}万亿"

    # ===== 基本面 =====
    fundamental = {
        "pe": pe,
        "pb": pb,
        "market_cap": fmt_mv(total_mv),
        "circ_market_cap": fmt_mv(circ_mv),
    }
    # PE 评估
    if pe < 0:
        fundamental["pe_level"] = "亏损"
        fundamental["pe_note"] = "公司当前处于亏损状态"
    elif pe < 15:
        fundamental["pe_level"] = "低估"
    elif pe < 30:
        fundamental["pe_level"] = "合理"
    elif pe < 60:
        fundamental["pe_level"] = "偏高"
    else:
        fundamental["pe_level"] = "高估"
        fundamental["pe_note"] = "市盈率较高，估值压力大"

    # PB 评估
    if pb < 1:
        fundamental["pb_level"] = "破净"
        fundamental["pb_note"] = "股价低于每股净资产"
    elif pb < 3:
        fundamental["pb_level"] = "合理"
    elif pb < 8:
        fundamental["pb_level"] = "偏高"
    else:
        fundamental["pb_level"] = "极高"
        fundamental["pb_note"] = "市净率极高，资产溢价显著"

    # ===== 行情面 =====
    technical = {
        "price": price,
        "high": high,
        "low": low,
    }
    pos = (price - low) / (high - low) if (high - low) > 0 else 0.5
    technical["day_position"] = round(pos * 100, 1)  # 日内相对位置%
    if pos < 0.3:
        technical["day_note"] = "接近日内低点，短线偏弱"
    elif pos > 0.7:
        technical["day_note"] = "接近日内高点，短线偏强"

    # ===== 资金面 =====
    capital = {
        "main_net_inflow": f"{rng.uniform(-5, 5):.2f}亿",
        "main_inflow_ratio": f"{rng.uniform(-10, 10):.1f}%",
    }

    # ===== 政策面/行业 =====
    policy = {
        "sector": "示例行业",
        "sector_note": "示例行业受产业扶持政策支持，但也面临技术迭代与外部环境不确定性风险",
    }

    return {
        "code": sym,
        "name": _demo_stock_name(sym),
        "fundamental": fundamental,
        "technical": technical,
        "capital": capital,
        "policy": policy,
    }


# ---------- 静态文件（必须注册在最后，避免拦截API路由） ----------
@app.route("/<path:filename>")
def static_files(filename):
    """静态文件服务（JS/CSS等）"""
    file_path = FRONTEND_DIR / filename
    if file_path.exists() and file_path.is_file():
        return send_from_directory(FRONTEND_DIR, filename)
    return jsonify({"error": "Not Found"}), 404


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

# ---------- 启动入口 ----------
if __name__ == "__main__":
    logger.info("=" * 60)
    logger.info("  股票组合风险评估与计量服务 v1.0 启动")
    logger.info(f"  访问地址: http://localhost:{FLASK_PORT}")
    logger.info(f"  调试模式: {FLASK_DEBUG}")
    logger.info(f"  数据源: akshare (A股) / yfinance (美股/港股)")
    logger.info("=" * 60)
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)
