"""
银行 FTP 客户转移定价 Web 演示 — Flask 后端
============================================

提供模拟存贷数据生成、FTP 定价（期限匹配 / 现金流拆分）、客户盈利与 EVA
聚合、利率场景模拟、报表与图表导出等 API。

完整闭环：
    模拟存贷数据 → 收益率曲线 → FTP 定价 → 客户利差/EVA → 利率场景 → 报表图表

⚠️ 重要声明：本服务全部数据为随机合成模拟数据，仅供教学演示，不可用于真实银行业务。
"""

import json
import logging
import math
import os
import re
import sys
import time
from datetime import (
    datetime,
    timezone,
)

# 确保可导入 agent/ftp_engine（兼容直接 python app.py 与 start 脚本两种启动方式）
AGENT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "agent"))
if AGENT_DIR not in sys.path:
    sys.path.extend([AGENT_DIR])

import pandas as pd
from config import (
    DEFAULT_N_CUSTOMERS,
    DEFAULT_N_DEPOSITS,
    DEFAULT_N_LOANS,
    DEFAULT_RATE_DOWN_BPS,
    DEFAULT_RATE_UP_BPS,
    DEFAULT_SEED,
    FLASK_DEBUG,
    FLASK_HOST,
    FLASK_PORT,
    LOG_LEVEL,
    OUTPUT_DIR,
)
from flask import (
    Flask,
    request,
    send_file,
    send_from_directory,
)
from flask_cors import CORS
from flask_wtf import CSRFProtect
from ftp_engine import (
    CustomerProfitConfig,
    FtpParams,
    FtpSimulationConfig,
    ReportContext,
    ReportData,
    ScenarioConfig,
    ScenarioData,
    aggregate_customer_profit,
    build_base_curve,
    build_report_sections,
    export_markdown_report,
    generate_all_charts,
    generate_ftp_data,
    run_batch_scenarios,
    run_ftp_pricing,
    run_rate_scenarios,
)

# ────────────────────────────────────────────────────────────────────────────
# 日志
# ────────────────────────────────────────────────────────────────────────────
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


# ────────────────────────────────────────────────────────────────────────────
# JSON 序列化安全：递归替换 NaN/Inf → None
# ────────────────────────────────────────────────────────────────────────────
def _sanitize(obj):
    """递归替换 NaN/Inf 为 None，确保 JSON 序列化合法。"""
    if isinstance(obj, dict):
        return {k: _sanitize(v) for k, v in obj.items()}
    if isinstance(obj, list):
        return [_sanitize(v) for v in obj]
    if isinstance(obj, float):
        if math.isnan(obj) or math.isinf(obj):
            return None
    return obj


def _jsonify_safe(data):
    """Flask jsonify 包装器：清理 NaN/Inf 后序列化。"""
    return app.response_class(
        json.dumps(_sanitize(data), ensure_ascii=False, default=str, allow_nan=False),
        mimetype="application/json",
    )


jsonify = _jsonify_safe


@app.after_request
def _ensure_valid_json(response):
    """兜底：拦截 JSON 响应，修复残留的 NaN/Infinity。"""
    ct = response.content_type or ""
    if "application/json" not in ct:
        return response
    body = response.get_data(as_text=True)
    if "NaN" in body or "Infinity" in body:
        logger.warning("[sanitize] NaN/Infinity in final response: %s", request.path)
        body = re.sub(r"\bNaN\b", "null", body)
        body = body.replace("Infinity", "null").replace("-Infinity", "null")
        response.set_data(body)
    return response


@app.before_request
def _log_request():
    logger.info("[req] %s %s", request.method, request.path)


@app.errorhandler(404)
def _handle_404(e):
    return jsonify({"error": "Not found", "path": request.path}), 404


@app.errorhandler(500)
def _handle_500(e):
    logger.error("[500] %s: %s", request.path, e, exc_info=True)
    return jsonify({"error": "Internal server error"}), 500


@app.errorhandler(Exception)
def _handle_exception(e):
    logger.error("[exception] %s: %s", request.path, e, exc_info=True)
    return jsonify({"error": "服务器内部错误，请查看日志"}), 500


# ────────────────────────────────────────────────────────────────────────────
# 全局会话状态
# ────────────────────────────────────────────────────────────────────────────
_current_session = {
    "sim": None,  # FtpSimulationResult
    "dep_ftp": None,  # 负债端定价结果（期限匹配）
    "loan_ftp": None,  # 资产端定价结果（期限匹配）
    "profit": None,  # CustomerProfitResult
    "scenarios": None,  # {up/down: ScenarioResult}
    "chart_paths": None,  # {name: file_path}
    "report_md": None,  # Markdown 报告文本
    "report_sections": None,  # 结构化表格报告（list[dict]）
    # ── 中间计算量（供 /api/debug/trace 追溯）──
    "base_curve": None,  # 基准收益率曲线 YieldCurve
    "ftp_params": None,  # FtpParams
    "profit_config": None,  # CustomerProfitConfig
    "dep_cf": None,  # 负债端现金流拆分法定价结果
    "loan_cf": None,  # 资产端现金流拆分法定价结果
    "method_diff_bps": None,  # 现金流拆分 vs 期限匹配 FTP 价差
    "amortizing_count": 0,  # 分期还本贷款笔数
    "batch_scenarios": None,  # 批量情景仿真结果 list[BatchScenarioResult]
    "config": {},  # 当前会话配置
    "created_at": None,
}


def reset_session():
    for key in list(_current_session.keys()):
        if key in ("created_at",):
            continue
        _current_session[key] = None
    _current_session["amortizing_count"] = 0
    _current_session["config"] = {}
    _current_session["created_at"] = datetime.now(timezone.utc).isoformat()


# ────────────────────────────────────────────────────────────────────────────
# 工具函数
# ────────────────────────────────────────────────────────────────────────────
def _df_records(df, n=None):
    """DataFrame → list[dict]（经 to_json 保证 NaN→null、类型干净）。"""
    if df is None or df.empty:
        return []
    view = df.head(n) if n is not None else df
    return json.loads(view.to_json(orient="records", force_ascii=False))


def _pricing_summary(dep_ftp, loan_ftp):
    """负债/资产两端的 FTP 定价摘要。"""

    def _avg(series):
        return round(float(series.mean()), 6) if len(series) else 0.0

    return {
        "deposit": {
            "count": int(len(dep_ftp)),
            "principal_sum": round(float(dep_ftp["principal"].sum()), 2),
            "avg_ftp_rate": _avg(dep_ftp["ftp_rate"]),
            "avg_contract_rate": _avg(dep_ftp["contract_rate"]),
            "avg_margin": _avg(dep_ftp["margin"]),
        },
        "loan": {
            "count": int(len(loan_ftp)),
            "principal_sum": round(float(loan_ftp["principal"].sum()), 2),
            "avg_ftp_rate": _avg(loan_ftp["ftp_rate"]),
            "avg_contract_rate": _avg(loan_ftp["contract_rate"]),
            "avg_margin": _avg(loan_ftp["margin"]),
        },
    }


def _collect_metrics():
    """汇总当前会话的 FTP 定价与客户盈利指标，供大模型智能分析使用。

    从 _current_session 读取分析闭环的中间结果（存贷两端定价、客户盈利、
    利率场景、批量情景），组装为扁平化的指标字典，字段与
    ftp_engine.llm_analysis.build_analysis_prompt 的输入契约一致。
    """
    dep_ftp = _current_session["dep_ftp"]
    loan_ftp = _current_session["loan_ftp"]
    profit_result = _current_session["profit"]
    profit_df = profit_result.customer_profit
    scenarios = _current_session["scenarios"] or {}
    batch_results = _current_session["batch_scenarios"] or []
    profit_config = _current_session["profit_config"] or CustomerProfitConfig()

    pricing = _pricing_summary(dep_ftp, loan_ftp)

    # 客户价值集中度：Top10 高价值客户 EVA 占盈利客户 EVA 之比
    positive_eva = float(profit_df.loc[profit_df["eva"] > 0, "eva"].sum())
    top10_eva = float(profit_df.head(10)["eva"].sum())
    concentration = (top10_eva / positive_eva) if positive_eva > 0 else 0.0

    def _scen_summary(res):
        trans = res.transitions
        n_pl = int((trans["direction"] == "盈利→亏损").sum()) if not trans.empty else 0
        n_lp = int((trans["direction"] == "亏损→盈利").sum()) if not trans.empty else 0
        return {
            "bps": float(res.bps),
            "transition_count": int(len(trans)),
            "profit_to_loss": n_pl,
            "loss_to_profit": n_lp,
        }

    scenarios_metrics = {name: _scen_summary(res) for name, res in scenarios.items()}

    batch_metrics = None
    if batch_results:
        rate_bps_list = sorted({int(r.rate_bps) for r in batch_results})
        risk_delta_list = sorted({int(r.risk_delta) for r in batch_results})
        worst = min(batch_results, key=lambda r: r.eva_change)
        best = max(batch_results, key=lambda r: r.eva_change)
        batch_metrics = {
            "n_scenarios": len(batch_results),
            "rate_bps_min": rate_bps_list[0],
            "rate_bps_max": rate_bps_list[-1],
            "risk_delta_min": risk_delta_list[0],
            "risk_delta_max": risk_delta_list[-1],
            "worst_name": worst.name,
            "worst_eva_change": float(worst.eva_change),
            "best_name": best.name,
            "best_eva_change": float(best.eva_change),
        }

    return {
        "n_customers": int(len(profit_df)),
        "n_deposits": int(len(dep_ftp)),
        "n_loans": int(len(loan_ftp)),
        "deposit_principal": pricing["deposit"]["principal_sum"],
        "loan_principal": pricing["loan"]["principal_sum"],
        "deposit_avg_ftp_rate": pricing["deposit"]["avg_ftp_rate"],
        "deposit_avg_contract_rate": pricing["deposit"]["avg_contract_rate"],
        "deposit_avg_margin": pricing["deposit"]["avg_margin"],
        "loan_avg_ftp_rate": pricing["loan"]["avg_ftp_rate"],
        "loan_avg_contract_rate": pricing["loan"]["avg_contract_rate"],
        "loan_avg_margin": pricing["loan"]["avg_margin"],
        "amortizing_count": _current_session["amortizing_count"],
        "method_diff_bps": _current_session["method_diff_bps"],
        "capital_ratio": profit_config.capital_ratio,
        "capital_cost_rate": profit_config.capital_cost_rate,
        "n_high_value": int(len(profit_result.high_value_customers)),
        "n_loss": int(len(profit_result.loss_customers)),
        "total_net_income": round(float(profit_df["net_income"].sum()), 2),
        "total_eva": round(float(profit_df["eva"].sum()), 2),
        "concentration": round(concentration, 4),
        "scenarios": scenarios_metrics,
        "batch": batch_metrics,
    }


# ────────────────────────────────────────────────────────────────────────────
# 页面路由
# ────────────────────────────────────────────────────────────────────────────
_FRONTEND_DIR = os.path.join(os.path.dirname(__file__), "..", "frontend")


@app.route("/")
def index():
    return send_from_directory(_FRONTEND_DIR, "index.html")


@app.route("/wiki")
def wiki():
    """GET /wiki — 业务逻辑说明页（FTP 方法论科普）。"""
    return send_from_directory(_FRONTEND_DIR, "wiki.html")


@app.route("/app.js")
def serve_app_js():
    return send_from_directory(_FRONTEND_DIR, "app.js")


@app.route("/core.css")
def serve_core_css():
    return send_from_directory(_FRONTEND_DIR, "core.css")


# ────────────────────────────────────────────────────────────────────────────
# API 路由
# ────────────────────────────────────────────────────────────────────────────
@app.route("/api/health")
def health():
    """GET /api/health — 健康检查。"""
    return jsonify(
        {
            "status": "ok",
            "service": "bank-ftp-transfer-pricing",
            "version": "1.0.0",
            "session_active": _current_session["sim"] is not None,
        }
    )


@app.route("/api/session")
def session_info():
    """GET /api/session — 当前会话状态。"""
    return jsonify(
        {
            "has_data": _current_session["sim"] is not None,
            "has_result": _current_session["profit"] is not None,
            "config": _current_session["config"],
            "created_at": _current_session["created_at"],
        }
    )


@app.route("/api/simulate", methods=["POST"])
def simulate():
    """POST /api/simulate — 生成模拟存贷数据。

    请求 JSON:
        n_customers (int, 默认 200) — 客户数量
        n_deposits (int, 默认 300) — 存款业务笔数
        n_loans (int, 默认 250) — 贷款业务笔数
        seed (int, 默认 42) — 随机种子

    响应:
        success / summary / curve / deposit_preview / loan_preview
    """
    body = request.get_json(silent=True) or {}
    t0 = time.time()

    n_customers = int(body.get("n_customers", DEFAULT_N_CUSTOMERS))
    n_deposits = int(body.get("n_deposits", DEFAULT_N_DEPOSITS))
    n_loans = int(body.get("n_loans", DEFAULT_N_LOANS))
    seed = int(body.get("seed", DEFAULT_SEED))

    logger.info(
        "[simulate] n_customers=%s n_deposits=%s n_loans=%s seed=%s",
        n_customers,
        n_deposits,
        n_loans,
        seed,
    )

    reset_session()
    try:
        sim = generate_ftp_data(
            FtpSimulationConfig(
                n_customers=n_customers,
                n_deposits=n_deposits,
                n_loans=n_loans,
                seed=seed,
            )
        )
    except Exception as exc:
        logger.error("[simulate] failed: %s", exc, exc_info=True)
        return jsonify({"success": False, "error": "数据生成失败，请检查参数后重试"}), 500

    _current_session["sim"] = sim
    _current_session["config"].update(
        {
            "n_customers": n_customers,
            "n_deposits": n_deposits,
            "n_loans": n_loans,
            "seed": seed,
        }
    )

    logger.info("[simulate] done in %.2fs: %s", time.time() - t0, sim.summary())

    return jsonify(
        {
            "success": True,
            "summary": sim.summary(),
            "curve": sim.curve.to_records(),
            "deposit_preview": _df_records(sim.deposits, 10),
            "loan_preview": _df_records(sim.loans, 10),
        }
    )


@app.route("/api/analyze", methods=["POST"])
def analyze():
    """POST /api/analyze — 运行完整 FTP 分析闭环。

    前置条件：先调用 POST /api/simulate。

    请求 JSON:
        capital_ratio (float, 默认 0.10) — 资本占用系数
        capital_cost_rate (float, 默认 0.10) — 资本成本率
        rate_up_bps (float, 默认 50) — 升息基点
        rate_down_bps (float, 默认 -50) — 降息基点

    响应: success / pricing / method_comparison / customer_profit / scenarios / charts / report
    """
    sim = _current_session["sim"]
    if sim is None:
        return jsonify({"success": False, "error": "请先生成模拟数据 POST /api/simulate"}), 400

    body = request.get_json(silent=True) or {}
    t0 = time.time()

    capital_ratio = float(body.get("capital_ratio", 0.10))
    capital_cost_rate = float(body.get("capital_cost_rate", 0.10))
    rate_up_bps = float(body.get("rate_up_bps", DEFAULT_RATE_UP_BPS))
    rate_down_bps = float(body.get("rate_down_bps", DEFAULT_RATE_DOWN_BPS))

    try:
        base = build_base_curve()
        params = FtpParams()

        # 1. FTP 定价：期限匹配法（主）+ 现金流拆分法（对比）
        dep_ftp, loan_ftp = run_ftp_pricing(
            sim.deposits,
            sim.loans,
            base,
            params,
            method="match_maturity",
        )
        dep_cf, loan_cf = run_ftp_pricing(
            sim.deposits,
            sim.loans,
            base,
            params,
            method="cashflow",
        )

        # 现金流拆分法 vs 期限匹配法（仅对分期还本贷款有差异）
        # 原因：一次性还本贷款的现金流只有期末一笔，两种方法的加权期限一致，FTP 相同
        amortizing = loan_cf[loan_cf["repayment_type"] == "分期还本"]
        amortizing_count = int(len(amortizing))
        method_diff_bps = None
        if len(amortizing):
            # 对同一笔分期贷款取两种方法的 FTP 之差，再求均值；×10000 换算为基点（bps）
            diff = amortizing["ftp_rate"] - loan_ftp.loc[amortizing.index, "ftp_rate"]
            method_diff_bps = round(float(diff.mean()) * 10000, 2)

        # 2. 客户维度盈利聚合 & EVA
        profit_config = CustomerProfitConfig(
            capital_ratio=capital_ratio,
            capital_cost_rate=capital_cost_rate,
        )
        profit_result = aggregate_customer_profit(dep_ftp, loan_ftp, profit_config)
        profit_df = profit_result.customer_profit

        # 3. 利率场景模拟
        scenarios = run_rate_scenarios(
            ScenarioData(sim.deposits, sim.loans, base, profit_df),
            ftp_params=params,
            profit_config=profit_config,
            config=ScenarioConfig(rate_up_bps=rate_up_bps, rate_down_bps=rate_down_bps),
        )

        # 3.5 批量情景仿真：利率升降 × 客户风险等级变动，批量测算组合盈利变化
        batch_results = run_batch_scenarios(
            ScenarioData(sim.deposits, sim.loans, base, profit_df),
            ftp_params=params,
            profit_config=profit_config,
        )

        # 4. 图表：基准 + 升息 + 降息三条曲线同框，展示平行移动效果
        # （scenario.curve 已由 build_scenario_curve 在基准曲线基础上按 bps 平移得到）
        curves = [base, scenarios["up"].curve, scenarios["down"].curve]
        chart_paths = generate_all_charts(curves, profit_df, OUTPUT_DIR)

        # 5. Markdown 报告
        report_path = export_markdown_report(
            ReportData(base.rate_table(), dep_ftp, loan_ftp, profit_df),
            scenarios,
            output_path=os.path.join(OUTPUT_DIR, "ftp_report.md"),
        )
        with open(report_path, encoding="utf-8") as f:
            report_md = f.read()

    except Exception as exc:
        logger.error("[analyze] failed: %s", exc, exc_info=True)
        return jsonify({"success": False, "error": "分析失败，请检查参数后重试"}), 500

    # 保存会话
    _current_session["dep_ftp"] = dep_ftp
    _current_session["loan_ftp"] = loan_ftp
    _current_session["profit"] = profit_result
    _current_session["scenarios"] = scenarios
    _current_session["chart_paths"] = chart_paths
    _current_session["report_md"] = report_md
    # ── 中间计算量（供 /api/debug/trace 追溯）──
    _current_session["base_curve"] = base
    _current_session["ftp_params"] = params
    _current_session["profit_config"] = profit_config
    _current_session["dep_cf"] = dep_cf
    _current_session["loan_cf"] = loan_cf
    _current_session["method_diff_bps"] = method_diff_bps
    _current_session["amortizing_count"] = amortizing_count
    _current_session["batch_scenarios"] = batch_results

    # 结构化表格报告（前端直接渲染为 HTML 表格）
    report_sections = build_report_sections(
        ReportData(base.rate_table(), dep_ftp, loan_ftp, profit_df),
        ReportContext(
            profit_result=profit_result,
            scenarios=scenarios,
            method_diff_bps=method_diff_bps,
            amortizing_count=amortizing_count,
            profit_config=profit_config,
            batch_results=batch_results,
        ),
    )
    _current_session["report_sections"] = report_sections

    # 组装场景响应
    scenarios_resp = {}
    for name, res in scenarios.items():
        scenarios_resp[name] = {
            "scenario": res.scenario,
            "bps": float(res.bps),
            "transition_count": int(len(res.transitions)),
            "transitions": _df_records(res.transitions, 50),
        }

    # 组装批量情景响应（组合级指标 + 敏感客户 Top 10）
    batch_resp = [
        {
            "name": r.name,
            "rate_bps": float(r.rate_bps),
            "risk_delta": int(r.risk_delta),
            "total_net_income": r.total_net_income,
            "total_eva": r.total_eva,
            "net_income_change": r.net_income_change,
            "eva_change": r.eva_change,
            "n_high": r.n_high,
            "n_loss": r.n_loss,
            "n_flip_loss": r.n_flip_loss,
            "n_flip_profit": r.n_flip_profit,
            "top_movers": _df_records(r.top_movers, 10),
        }
        for r in batch_results
    ]

    resp = {
        "success": True,
        "pricing": _pricing_summary(dep_ftp, loan_ftp),
        "method_comparison": {
            "amortizing_count": int(len(amortizing)),
            "cashflow_vs_match_ftp_bps": method_diff_bps,
        },
        "customer_profit": {
            "n_customers": int(len(profit_df)),
            "n_high_value": int(len(profit_result.high_value_customers)),
            "n_loss": int(len(profit_result.loss_customers)),
            "total_net_income": round(float(profit_df["net_income"].sum()), 2),
            "total_eva": round(float(profit_df["eva"].sum()), 2),
            "top_customers": _df_records(profit_df.head(10)),
            "loss_customers": _df_records(profit_result.loss_customers.head(10)),
        },
        "scenarios": scenarios_resp,
        "batch_scenarios": batch_resp,
        "charts": {name: name for name in chart_paths},
        "report": report_md,
        "report_sections": report_sections,
    }

    logger.info(
        "[analyze] done in %.2fs: 客户 %d, 高价值 %d, 亏损 %d, 翻转 up=%d down=%d",
        time.time() - t0,
        len(profit_df),
        len(profit_result.high_value_customers),
        len(profit_result.loss_customers),
        len(scenarios["up"].transitions),
        len(scenarios["down"].transitions),
    )
    return jsonify(resp)


@app.route("/api/charts/<name>")
def serve_chart(name):
    """GET /api/charts/<name> — 提供生成的图表 PNG（白名单校验）。"""
    if name not in ("yield_curve", "profit_distribution", "top_customers"):
        return jsonify({"error": "Invalid chart name"}), 400
    paths = _current_session.get("chart_paths") or {}
    path = paths.get(name)
    if not path or not os.path.exists(path):
        return jsonify({"error": "Chart not found"}), 404
    return send_file(path, mimetype="image/png")


@app.route("/api/data/download")
def download_data():
    """GET /api/data/download — 下载全量模拟存贷数据（CSV）。"""
    sim = _current_session["sim"]
    if sim is None:
        return jsonify({"success": False, "error": "请先生成模拟数据 POST /api/simulate"}), 400

    dep = sim.deposits.copy()
    dep["side"] = "存款"
    loan = sim.loans.copy()
    loan["side"] = "贷款"
    combined = pd.concat([dep, loan], ignore_index=True, sort=False)

    path = os.path.join(OUTPUT_DIR, "ftp_simulated_data.csv")
    combined.to_csv(path, index=False, encoding="utf-8-sig")
    logger.info("[data] exported %d rows to ftp_simulated_data.csv", len(combined))
    return send_file(path, as_attachment=True, download_name="ftp_simulated_data.csv")


@app.route("/api/report/download")
def download_report():
    """GET /api/report/download — 下载 Markdown 分析报告。"""
    report_md = _current_session.get("report_md")
    if not report_md:
        return jsonify({"success": False, "error": "请先运行分析 POST /api/analyze"}), 400
    path = os.path.join(OUTPUT_DIR, "ftp_report.md")
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o644)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(report_md)
    return send_file(path, as_attachment=True, download_name="ftp_report.md")


@app.route("/api/report/llm-analysis")
def llm_analysis():
    """GET /api/report/llm-analysis — 大模型智能分析建议。

    前置条件：先运行分析 POST /api/analyze。
    调用大模型对 FTP 定价与客户盈利结果深度解读；未配置 MAAS_API_KEY
    或调用失败时，自动回退内置规则建议。
    """
    if _current_session["profit"] is None:
        return jsonify({"success": False, "error": "请先运行分析 POST /api/analyze"}), 400

    try:
        from ftp_engine import generate_analysis_suggestions

        result = generate_analysis_suggestions(_collect_metrics())
        result["success"] = True
        result["word_count"] = len(result["analysis"])
        return jsonify(result)
    except Exception as exc:
        logger.error("[llm-analysis] failed: %s", exc, exc_info=True)
        return jsonify({"success": False, "error": f"智能分析生成失败: {exc}"}), 500


# ────────────────────────────────────────────────────────────────────────────
# 计算过程追溯
# ────────────────────────────────────────────────────────────────────────────
# 以结构化表格形式返回 FTP 分析全流程的中间计算结果，便于教学演示和结果验证。


def _fmt_money(v) -> str:
    """金额格式化（千分位 + 元），None → 占位符「—」。"""
    if v is None:
        return "—"
    return f"{v:,.0f} 元"


def _fmt_pct(v) -> str:
    """利率格式化（小数 → 百分比，4 位小数），None → 占位符「—」。"""
    if v is None:
        return "—"
    return f"{v:.4%}"


@app.route("/api/debug/trace")
def debug_trace():
    """GET /api/debug/trace — 返回 FTP 分析全流程的中间计算结果。

    返回 7 个 Section 的明细数据：
        Step 1 — 模拟数据生成：客户/存贷款笔数、本金合计、曲线期限点
        Step 2 — 收益率曲线：各期限点基准利率
        Step 3 — FTP 定价（期限匹配法）：点差参数、两端摘要、逐笔验算示例
        Step 4 — 现金流拆分法对比：分期还本笔数与 FTP 价差
        Step 5 — 客户盈利聚合 & EVA：资本参数、汇总、Top1 客户验算
        Step 6 — 利率场景模拟：升息/降息盈亏翻转统计
        Step 7 — 报表与图表：生成的报表与图表清单
    """
    sim = _current_session["sim"]
    if sim is None:
        return jsonify({"success": False, "error": "请先生成模拟数据 POST /api/simulate"}), 400
    if _current_session["profit"] is None:
        return jsonify({"success": False, "error": "请先运行分析 POST /api/analyze"}), 400

    base = _current_session["base_curve"]
    params = _current_session["ftp_params"]
    profit_config = _current_session["profit_config"]
    dep_ftp = _current_session["dep_ftp"]
    loan_ftp = _current_session["loan_ftp"]
    dep_cf = _current_session["dep_cf"]
    loan_cf = _current_session["loan_cf"]
    profit_result = _current_session["profit"]
    scenarios = _current_session["scenarios"] or {}
    method_diff_bps = _current_session["method_diff_bps"]
    amortizing_count = _current_session["amortizing_count"]
    batch_results = _current_session["batch_scenarios"] or []

    trace = {"success": True, "sections": []}

    def _add(title, rows):
        trace["sections"].append({"title": title, "rows": rows})

    # ---- Step 1: 模拟数据生成 ----
    dep_sum = float(sim.deposits["principal"].sum())
    loan_sum = float(sim.loans["principal"].sum())
    _add(
        "Step 1 — 模拟数据生成",
        [
            ["客户数量", f"{int(sim.customers['cust_id'].nunique())} 户"],
            ["存款业务", f"{len(sim.deposits)} 笔，本金合计 {_fmt_money(dep_sum)}"],
            ["贷款业务", f"{len(sim.loans)} 笔，本金合计 {_fmt_money(loan_sum)}"],
            ["曲线期限点", ", ".join(sim.curve.labels)],
        ],
    )

    # ---- Step 2: 收益率曲线 ----
    _add(
        "Step 2 — 收益率曲线（基准）",
        [[str(r["tenor"]), f"期限 {r['years']:.4f} 年", _fmt_pct(r["rate"])] for r in base.to_records()],
    )

    # ---- Step 3: FTP 定价（期限匹配法）----
    pricing_rows = [
        ["定价方法", "期限匹配法 match_maturity"],
        ["负债端流动性溢价", f"+{params.liquidity_premium_liability * 10000:.0f} bps"],
        ["资产端流动性溢价", f"+{params.liquidity_premium_asset * 10000:.0f} bps"],
        ["风险点差（1~5 级）", " / ".join(f"L{lvl}={params.risk_spread(lvl) * 10000:.0f}bps" for lvl in range(1, 6))],
        [
            "抵质押调整",
            f"有 -{params.collateral_discount * 10000:.0f}bps / 无 +{params.no_collateral_penalty * 10000:.0f}bps",
        ],
    ]
    for label, df in (("负债端（存款）", dep_ftp), ("资产端（贷款）", loan_ftp)):
        pricing_rows.append(
            [
                f"{label} 定价摘要",
                f"{len(df)} 笔 | 平均曲线利率 {_fmt_pct(df['curve_rate'].mean())} | "
                f"平均点差 {_fmt_pct(df['spread'].mean())} | 平均 FTP {_fmt_pct(df['ftp_rate'].mean())} | "
                f"平均利差 {_fmt_pct(df['margin'].mean())}",
            ]
        )
    # 逐笔验算示例
    if len(dep_ftp):
        r = dep_ftp.iloc[0]
        pricing_rows.append(
            [
                "存款验算示例 " + str(r["biz_id"]),
                f"curve({r['term_years']:.3f}年)={_fmt_pct(r['curve_rate'])} + "
                f"点差{_fmt_pct(r['spread'])} = FTP {_fmt_pct(r['ftp_rate'])}；"
                f"利差 = FTP - 合同利率{_fmt_pct(r['contract_rate'])} = {_fmt_pct(r['margin'])}",
            ]
        )
    if len(loan_ftp):
        r = loan_ftp.iloc[0]
        pricing_rows.append(
            [
                "贷款验算示例 " + str(r["biz_id"]),
                f"curve({r['term_years']:.3f}年)={_fmt_pct(r['curve_rate'])} + "
                f"点差{_fmt_pct(r['spread'])} = FTP {_fmt_pct(r['ftp_rate'])}；"
                f"利差 = 合同利率{_fmt_pct(r['contract_rate'])} - FTP = {_fmt_pct(r['margin'])}",
            ]
        )
    _add("Step 3 — FTP 定价（期限匹配法）", pricing_rows)

    # ---- Step 4: 现金流拆分法对比 ----
    _add(
        "Step 4 — 现金流拆分法对比",
        [
            ["分期还本贷款笔数", f"{amortizing_count} 笔"],
            [
                "现金流拆分 vs 期限匹配 FTP 价差均值",
                f"{method_diff_bps:+.2f} bps" if method_diff_bps is not None else "—（无分期还本，两法等价）",
            ],
        ],
    )

    # ---- Step 5: 客户盈利聚合 & EVA ----
    profit_df = profit_result.customer_profit
    eva_rows = [
        ["资本占用系数", f"{profit_config.capital_ratio:.0%}（贷款本金 × 系数 = 资本占用）"],
        ["资本成本率", f"{profit_config.capital_cost_rate:.0%}（资本占用 × 成本率 = 资本成本）"],
        ["客户总数", f"{len(profit_df)} 户"],
        ["高价值 / 亏损客户", f"{len(profit_result.high_value_customers)} / {len(profit_result.loss_customers)} 户"],
        ["客户合计净收益", _fmt_money(float(profit_df["net_income"].sum()))],
        ["客户合计 EVA", _fmt_money(float(profit_df["eva"].sum()))],
    ]
    if len(profit_df):
        r = profit_df.iloc[0]
        eva_rows.append(
            [
                f"Top1 客户验算示例 {r['cust_id']}",
                f"净收益 = 存款{r['deposit_net_income']:,.0f} + 贷款{r['loan_net_income']:,.0f} "
                f"= {r['net_income']:,.0f}；资本占用 = 贷款本金{r['loan_principal']:,.0f} × "
                f"{profit_config.capital_ratio:.0%} = {r['capital_occupied']:,.0f}；"
                f"资本成本 = {r['capital_occupied']:,.0f} × {profit_config.capital_cost_rate:.0%} "
                f"= {r['capital_cost']:,.0f}；EVA = {r['net_income']:,.0f} - {r['capital_cost']:,.0f} "
                f"= {r['eva']:,.0f}",
            ]
        )
    _add("Step 5 — 客户盈利聚合 & EVA", eva_rows)

    # ---- Step 6: 利率场景模拟 ----
    scen_rows = []
    for name, res in scenarios.items():
        label = "升息" if res.bps > 0 else "降息"
        trans = res.transitions
        n_pl = int((trans["direction"] == "盈利→亏损").sum()) if not trans.empty else 0
        n_lp = int((trans["direction"] == "亏损→盈利").sum()) if not trans.empty else 0
        scen_rows.append(
            [
                f"{label}场景（{int(res.bps):+d} bps）",
                f"盈亏翻转 {len(trans)} 户（盈利→亏损 {n_pl} 户 / 亏损→盈利 {n_lp} 户）",
            ]
        )
    _add("Step 6 — 利率场景模拟", scen_rows)

    # ---- Step 7: 报表与图表 ----
    charts = _current_session["chart_paths"] or {}
    _add(
        "Step 7 — 报表与图表",
        [
            ["结构化表格报告", "已生成（report_sections，前端表格渲染）"],
            ["Markdown 报告", "output/ftp_report.md"],
            ["Excel 报表", "output/ftp_report.xlsx"],
            ["图表清单", " / ".join(charts.keys()) or "—"],
        ],
    )

    # ---- Step 8: 批量情景仿真 ----
    batch_rows = []
    for r in batch_results:
        batch_rows.append(
            [
                r.name,
                f"组合EVA {_fmt_money(r.total_eva)}（Δ {_fmt_money(r.eva_change)}）｜"
                f"盈利→亏损 {r.n_flip_loss} 户 / 亏损→盈利 {r.n_flip_profit} 户",
            ]
        )
    _add("Step 8 — 批量情景仿真（利率 × 风险等级）", batch_rows or [["批量情景", "未执行"]])

    return jsonify(trace)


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

# ────────────────────────────────────────────────────────────────────────────
# 启动
# ────────────────────────────────────────────────────────────────────────────
if __name__ == "__main__":
    logger.info(
        "\n"
        "╔══════════════════════════════════════════════════════╗\n"
        "║   Bank FTP Transfer Pricing — Web Demo             ║\n"
        "║   银行 FTP 客户转移定价 Web 演示                     ║\n"
        "║   http://%s:%s                             ║\n"
        "╚══════════════════════════════════════════════════════╝",
        FLASK_HOST,
        FLASK_PORT,
    )
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)
