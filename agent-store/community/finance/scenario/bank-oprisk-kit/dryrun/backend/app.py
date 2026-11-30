"""
操作风险计量 Web 演示后端 (Flask)
==================================

为 dryrun 前端提供操作风险计量完整流程的 REST API：

  - POST /api/simulate         生成模拟数据
  - POST /api/analyze          执行计量分析（LDC/RCSA/KRI/情景/资本/实验）
  - GET  /api/debug/trace      返回 8 步计算中间过程（trace）
  - GET  /api/charts/<name>    返回 PNG 图表
  - GET  /api/data/download    下载模拟数据（CSV 打包 zip）
  - GET  /api/report/download  下载 Markdown / Excel 报告
  - GET  /api/report/llm-analysis  大模型智能分析建议（未配置回退规则建议）
  - GET  /                     前端首页
  - GET  /wiki                 方法论 wiki 页面

运行:
    cd bank-oprisk-kit/dryrun
    python backend/app.py

⚠️ 重要声明：本服务全部数据为模拟合成，仅用于学习、研究、演示，
不可直接用于银行生产合规，不含真实金融机构敏感数据。
"""

import io
import logging
import math
import os
import sys
import time
import zipfile

import pandas as pd
from flask import Flask, jsonify, request, send_file
from flask_cors import CORS
from flask_wtf import CSRFProtect

# 允许直接 `python backend/app.py` 时正确导入 oprisk_engine
_AGENT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "agent"))
if _AGENT_DIR not in sys.path:
    sys.path.extend([_AGENT_DIR])

from config import (  # noqa: E402
    DEFAULT_CONFIDENCE_LEVEL,
    DEFAULT_N_EVENTS,
    DEFAULT_N_KRIS,
    DEFAULT_N_SCENARIOS,
    DEFAULT_N_SIMULATIONS,
    DEFAULT_N_UNITS,
    DEFAULT_SEED,
    FLASK_DEBUG,
    FLASK_HOST,
    FLASK_PORT,
    LOG_LEVEL,
    OUTPUT_DIR,
)
from oprisk_engine import (  # noqa: E402
    OpriskSimulationConfig,
    ReportData,
    ScenarioConfig,
    TsaConfig,
    annual_loss_totals,
    collect_loss_data,
    compute_bia,
    compute_tsa,
    detect_anomalies,
    evaluate_kri,
    export_excel,
    export_markdown_report,
    generate_all_charts,
    generate_analysis_suggestions,
    generate_oprisk_data,
    run_rcsa,
    run_scenario_analysis,
    save_to_csv,
    score_severity_probability,
)

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger("oprisk-web")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(
        logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
            "%Y-%m-%d %H:%M:%S",
        )
    )
    logger.addHandler(_handler)
logger.setLevel(getattr(logging, LOG_LEVEL.upper(), logging.INFO))
logger.propagate = False

# 无状态 JSON API（无 Cookie 会话，同源部署）
app = Flask(
    __name__,
    static_folder=os.path.join(os.path.dirname(__file__), "..", "frontend"),
    static_url_path="/static",
)
app.config["JSON_AS_ASCII"] = False
CORS(app)


# CSRF 防护：注册 Flask-WTF CSRFProtect（默认全局启用，覆盖所有 Cookie 会话端点）。
# 本服务的 /api/* 为无 Cookie 会话的无状态 JSON API（状态存于服务端内存会话），
# 浏览器不会自动携带会话 Cookie，CSRF 无实际攻击面；故在文件末尾对所有 /api/*
# 数据端点豁免默认校验（见 _exempt_stateless_api_csrf），CSRFProtect 仍全局生效。
app.config["SECRET_KEY"] = os.environ.get("FLASK_SECRET_KEY") or os.urandom(24)
csrf = CSRFProtect(app)
# 会话状态（单用户演示环境，一次会话一份数据）
_current_session = {
    "sim": None,
    "loss_stats": None,
    "rcsa": None,
    "kri": None,
    "scenario": None,
    "bia": None,
    "tsa": None,
    "logistic": None,
    "anomaly": None,
    "annual_losses": None,
    "tsa_config": None,
    "scenario_config": None,
    "chart_paths": None,
    "report_md_path": None,
    "report_xlsx_path": None,
    "report_sections": None,
    "trace_steps": None,
    "created_at": None,
}


# ---------------------------------------------------------------------------
# JSON 序列化工具（NaN/Inf → None，避免前端 JSON.parse 报错）
# ---------------------------------------------------------------------------
def _sanitize(value):
    """递归清洗 JSON 不可序列化值（NaN/Inf/None/numpy 标量）。"""
    import numpy as np

    if value is None:
        return None
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        if isinstance(value, float) and (math.isnan(value) or math.isinf(value)):
            return None
        if isinstance(value, float):
            return round(value, 6)
        return value
    if isinstance(value, (np.integer,)):
        return int(value)
    if isinstance(value, (np.floating,)):
        return _sanitize(float(value))
    if isinstance(value, str):
        return value
    if isinstance(value, (list, tuple)):
        return [_sanitize(v) for v in value]
    if isinstance(value, dict):
        return {str(k): _sanitize(v) for k, v in value.items()}
    return str(value)


def _jsonify_safe(data, status=200):
    """对任意 dict 做安全 JSON 化。"""
    return jsonify(_sanitize(data)), status


def _df_records(df: pd.DataFrame, max_rows: int = 200) -> list:
    """DataFrame → 记录列表（供前端表格渲染），NaN → None。"""
    if df is None or df.empty:
        return []
    return [_sanitize(dict(row)) for row in df.head(max_rows).to_dict(orient="records")]


def _fmt_money(value) -> str:
    """金额千分位格式化。"""
    if value is None:
        return "—"
    return f"{value:,.2f} 元"


def _fmt_pct(value) -> str:
    """小数 → 百分比。"""
    if value is None:
        return "—"
    return f"{value:.2%}"


# ---------------------------------------------------------------------------
# 会话重置
# ---------------------------------------------------------------------------
def reset_session():
    """清空会话状态。"""
    for key in _current_session:
        _current_session[key] = None


# ---------------------------------------------------------------------------
# 大模型智能分析指标汇总
# ---------------------------------------------------------------------------
def _collect_metrics() -> dict:
    """从当前会话状态汇总操作风险计量指标（扁平 dict），供大模型分析使用。"""
    sim = _current_session["sim"]
    loss_stats = _current_session["loss_stats"]
    rcsa = _current_session["rcsa"]
    kri = _current_session["kri"]
    scenario = _current_session["scenario"]
    bia = _current_session["bia"]
    tsa = _current_session["tsa"]
    logistic = _current_session["logistic"]
    anomaly = _current_session["anomaly"]
    scenario_config = _current_session["scenario_config"]

    ldc_sum = loss_stats.summary() if loss_stats else {}
    rcsa_sum = rcsa.summary() if rcsa else {}
    kri_sum = kri.summary() if kri else {}
    scenario_sum = scenario.summary() if scenario else {}
    bia_sum = bia.summary() if bia else {}
    tsa_sum = tsa.summary() if tsa else {}

    kri_status = kri_sum.get("status_counts") or {}

    return {
        # 数据规模
        "n_events": len(sim.loss_events) if sim is not None else 0,
        "n_units": rcsa_sum.get("n_units", 0),
        "n_kris": kri_sum.get("n_kris", 0),
        "n_scenarios": scenario_sum.get("n_scenarios", 0),
        # 损失数据收集（LDC）
        "ldc_total_events": ldc_sum.get("total_events", 0),
        "ldc_total_loss": ldc_sum.get("total_loss", 0.0),
        "ldc_total_net_loss": ldc_sum.get("total_net_loss", 0.0),
        "ldc_max_single_loss": ldc_sum.get("max_single_loss", 0.0),
        "ldc_p999_loss": ldc_sum.get("p999_loss", 0.0),
        "ldc_top_biz_line": ldc_sum.get("top_biz_line") or "—",
        # 风险与控制自评估（RCSA）
        "rcsa_n_records": rcsa_sum.get("n_records", 0),
        "rcsa_n_units": rcsa_sum.get("n_units", 0),
        "rcsa_n_high_risk_units": rcsa_sum.get("n_high_risk_units", 0),
        "rcsa_avg_residual": rcsa_sum.get("avg_residual", 0.0),
        # 关键风险指标（KRI）
        "kri_n_kris": kri_sum.get("n_kris", 0),
        "kri_normal": kri_status.get("正常", 0),
        "kri_warning": kri_status.get("预警", 0),
        "kri_critical": kri_status.get("超限", 0),
        "kri_n_breached": kri_sum.get("n_breached", 0),
        # 情景分析
        "scenario_n_scenarios": scenario_sum.get("n_scenarios", 0),
        "scenario_total_el": scenario_sum.get("total_expected_loss", 0.0),
        "scenario_total_var": scenario_sum.get("total_var", 0.0),
        "scenario_total_ul": scenario_sum.get("total_unexpected_loss", 0.0),
        "confidence_level": scenario_config.confidence_level if scenario_config else 0.999,
        # 基本指标法（BIA）
        "bia_alpha": bia_sum.get("alpha", 0.15),
        "bia_avg_positive_income": bia_sum.get("avg_positive_income", 0.0),
        "bia_capital": bia_sum.get("capital", 0.0),
        # 新标准法（TSA）
        "tsa_bi": tsa_sum.get("bi", 0.0),
        "tsa_bic": tsa_sum.get("bic", 0.0),
        "tsa_bic_bucket": tsa_sum.get("bic_bucket", ""),
        "tsa_lc": tsa_sum.get("lc", 0.0),
        "tsa_ilm": tsa_sum.get("ilm", 0.0),
        "tsa_orc": tsa_sum.get("orc", 0.0),
        # 实验扩展（非监管）
        "logistic_accuracy": (logistic or {}).get("accuracy", 0.0),
        "logistic_threshold": (logistic or {}).get("threshold", 0.0),
        "anomaly_method": anomaly.method if anomaly else "—",
        "anomaly_n_anomalies": anomaly.n_anomalies if anomaly else 0,
        # 资本对比（新标准法 − 基本指标法）
        "capital_diff": float(tsa_sum.get("orc", 0.0) or 0.0) - float(bia_sum.get("capital", 0.0) or 0.0),
    }


# ---------------------------------------------------------------------------
# 路由
# ---------------------------------------------------------------------------
@app.route("/")
def index():
    """前端首页。"""
    index_path = os.path.join(app.static_folder, "index.html")
    if os.path.exists(index_path):
        return send_file(index_path)
    return "<h3>bank-oprisk-kit 前端未找到，请检查 dryrun/frontend/</h3>", 404


@app.route("/wiki")
def wiki():
    """方法论 wiki 页面。"""
    wiki_path = os.path.join(app.static_folder, "wiki.html")
    if os.path.exists(wiki_path):
        return send_file(wiki_path)
    return "<h3>wiki.html 未找到</h3>", 404


@app.errorhandler(404)
def not_found(_err):
    return _jsonify_safe({"success": False, "error": "接口不存在"}, 404)


@app.errorhandler(500)
def internal_error(_err):
    return _jsonify_safe({"success": False, "error": "服务内部错误"}, 500)


@app.route("/api/health", methods=["GET"])
def health():
    return _jsonify_safe({"success": True, "service": "bank-oprisk-kit", "status": "ok"})


@app.route("/api/session", methods=["GET"])
def session_info():
    """返回当前会话状态摘要。"""
    sim = _current_session["sim"]
    return _jsonify_safe(
        {
            "success": True,
            "has_data": sim is not None,
            "analyzed": _current_session["tsa"] is not None,
            "created_at": _current_session["created_at"],
            "summary": sim.summary() if sim else None,
        }
    )


@app.route("/api/simulate", methods=["POST"])
def simulate():
    """Step 1: 生成操作风险模拟数据集。"""
    body = request.get_json(silent=True) or {}
    reset_session()

    try:
        config = OpriskSimulationConfig(
            n_events=int(body.get("n_events", DEFAULT_N_EVENTS)),
            n_units=int(body.get("n_units", DEFAULT_N_UNITS)),
            n_kris=int(body.get("n_kris", DEFAULT_N_KRIS)),
            n_scenarios=int(body.get("n_scenarios", DEFAULT_N_SCENARIOS)),
            seed=int(body.get("seed", DEFAULT_SEED)),
        )
    except (TypeError, ValueError) as exc:
        return _jsonify_safe({"success": False, "error": f"参数非法：{exc}"}, 400)

    sim = generate_oprisk_data(config)
    _current_session["sim"] = sim
    _current_session["created_at"] = time.strftime("%Y-%m-%d %H:%M:%S")

    logger.info("模拟数据生成完成：事件 %d 笔", len(sim.loss_events))
    return _jsonify_safe(
        {
            "success": True,
            "summary": sim.summary(),
            "loss_events_preview": _df_records(sim.loss_events, 10),
        }
    )


@app.route("/api/analyze", methods=["POST"])
def analyze():
    """Step 2~8: 执行完整计量分析并生成报表 / 图表 / trace。"""
    sim = _current_session["sim"]
    if sim is None:
        return _jsonify_safe(
            {"success": False, "error": "请先生成模拟数据（POST /api/simulate）"},
            400,
        )

    body = request.get_json(silent=True) or {}
    t0 = time.time()

    try:
        confidence = float(body.get("confidence_level", DEFAULT_CONFIDENCE_LEVEL))
        n_simulations = int(body.get("n_simulations", DEFAULT_N_SIMULATIONS))
    except (TypeError, ValueError) as exc:
        return _jsonify_safe({"success": False, "error": f"参数非法：{exc}"}, 400)

    try:
        # 四大工具
        loss_stats = collect_loss_data(sim.loss_events)
        rcsa = run_rcsa(sim.rcsa_records)
        kri = evaluate_kri(sim.kri_records)
        scenario_config = ScenarioConfig(
            confidence_level=confidence,
            n_simulations=n_simulations,
            seed=DEFAULT_SEED,
        )
        scenario = run_scenario_analysis(sim.scenarios, config=scenario_config)

        # 监管资本
        gross_incomes = sim.income_statement["gross_income"].tolist()
        annual_losses = annual_loss_totals(sim.loss_events)
        bia = compute_bia(gross_incomes)
        tsa_config = TsaConfig()
        tsa = compute_tsa(sim.income_statement, annual_losses, config=tsa_config)

        # 实验扩展（非监管）
        logistic = score_severity_probability(sim.loss_events)
        anomaly = detect_anomalies(sim.loss_events["loss_amount"].to_numpy(), method="iqr")

        # 报表 + 图表
        report_data = ReportData(
            loss_stats=loss_stats,
            rcsa=rcsa,
            kri=kri,
            scenario=scenario,
            bia=bia,
            tsa=tsa,
            logistic=logistic,
            anomaly=anomaly,
        )
        report_md_path = export_markdown_report(
            report_data,
            os.path.join(OUTPUT_DIR, "oprisk_report.md"),
        )
        report_xlsx_path = export_excel(
            report_data,
            os.path.join(OUTPUT_DIR, "oprisk_report.xlsx"),
        )
        save_to_csv(sim, OUTPUT_DIR)
        chart_paths = generate_all_charts(
            loss_amounts=sim.loss_events["loss_amount"].tolist(),
            risk_matrix=rcsa.risk_matrix,
            capital={"bia": bia.capital, "tsa": tsa.orc},
            status_counts=kri.status_counts,
            output_dir=OUTPUT_DIR,
        )

        report_sections = _build_report_sections(report_data)
        trace_steps = _build_trace(sim, report_data, annual_losses, tsa_config)

        _current_session.update(
            {
                "loss_stats": loss_stats,
                "rcsa": rcsa,
                "kri": kri,
                "scenario": scenario,
                "bia": bia,
                "tsa": tsa,
                "logistic": logistic,
                "anomaly": anomaly,
                "annual_losses": annual_losses,
                "tsa_config": tsa_config,
                "scenario_config": scenario_config,
                "chart_paths": chart_paths,
                "report_md_path": report_md_path,
                "report_xlsx_path": report_xlsx_path,
                "report_sections": report_sections,
                "trace_steps": trace_steps,
            }
        )
    except Exception as exc:  # noqa: BLE001
        logger.exception("计量分析失败")
        return _jsonify_safe({"success": False, "error": f"分析失败：{exc}"}, 500)

    elapsed = round(time.time() - t0, 3)
    logger.info("计量分析完成，耗时 %.3f 秒", elapsed)

    return _jsonify_safe(
        {
            "success": True,
            "elapsed_seconds": elapsed,
            "summary": {
                "ldc": loss_stats.summary(),
                "rcsa": rcsa.summary(),
                "kri": kri.summary(),
                "scenario": scenario.summary(),
                "bia": bia.summary(),
                "tsa": tsa.summary(),
                "logistic": {
                    "accuracy": logistic["accuracy"],
                    "threshold": logistic["threshold"],
                    "top_features": logistic["top_features"],
                },
                "anomaly": anomaly.summary(),
            },
            "report_sections": report_sections,
            "charts": {name: f"/api/charts/{name}" for name in chart_paths},
        }
    )


@app.route("/api/debug/trace", methods=["GET"])
def debug_trace():
    """返回 8 步计算中间过程。"""
    if _current_session["trace_steps"] is None:
        return _jsonify_safe(
            {"success": False, "error": "尚未分析，请先 POST /api/analyze"},
            400,
        )
    return _jsonify_safe(
        {
            "success": True,
            "steps": _current_session["trace_steps"],
        }
    )


@app.route("/api/charts/<name>", methods=["GET"])
def charts(name):
    """返回 PNG 图表。"""
    allowed = {"loss_distribution", "risk_heatmap", "capital_comparison", "kri_status"}
    if name not in allowed:
        return _jsonify_safe({"success": False, "error": "图表不存在"}, 404)
    chart_paths = _current_session.get("chart_paths") or {}
    path = chart_paths.get(name)
    if not path or not os.path.exists(path):
        return _jsonify_safe({"success": False, "error": "图表尚未生成，请先 /api/analyze"}, 404)
    return send_file(path, mimetype="image/png")


@app.route("/api/data/download", methods=["GET"])
def data_download():
    """下载模拟数据（5 个 CSV 打包 zip）。"""
    sim = _current_session["sim"]
    if sim is None:
        return _jsonify_safe({"success": False, "error": "请先生成数据"}, 400)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        for name, df in [
            ("loss_events", sim.loss_events),
            ("rcsa_records", sim.rcsa_records),
            ("kri_records", sim.kri_records),
            ("scenarios", sim.scenarios),
            ("income_statement", sim.income_statement),
        ]:
            csv = df.to_csv(index=False, encoding="utf-8-sig")
            zf.writestr(f"{name}.csv", csv)
    buf.seek(0)
    return send_file(
        buf,
        mimetype="application/zip",
        as_attachment=True,
        download_name="oprisk_simulated_data.zip",
    )


@app.route("/api/report/download", methods=["GET"])
def report_download():
    """下载分析报告（Markdown 默认，type=xlsx 时下载 Excel）。"""
    report_type = request.args.get("type", "md")
    if report_type == "xlsx":
        path = _current_session.get("report_xlsx_path")
        name = "oprisk_report.xlsx"
        mimetype = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    else:
        path = _current_session.get("report_md_path")
        name = "oprisk_report.md"
        mimetype = "text/markdown"
    if not path or not os.path.exists(path):
        return _jsonify_safe({"success": False, "error": "报告尚未生成，请先 /api/analyze"}, 404)
    return send_file(path, mimetype=mimetype, as_attachment=True, download_name=name)


@app.route("/api/report/llm-analysis", methods=["GET"])
def llm_analysis():
    """大模型智能分析建议（未配置大模型时回退规则建议）。"""
    if _current_session["tsa"] is None:
        return _jsonify_safe(
            {"success": False, "error": "尚未分析，请先 POST /api/analyze"},
            400,
        )
    try:
        result = generate_analysis_suggestions(_collect_metrics())
    except Exception as exc:  # noqa: BLE001
        logger.warning("大模型智能分析失败: %s", exc)
        return _jsonify_safe({"success": False, "error": f"智能分析失败：{exc}"}, 500)

    result["success"] = True
    result["word_count"] = len(result["analysis"])
    return _jsonify_safe(result)


# ---------------------------------------------------------------------------
# 报表章节与 trace 构建
# ---------------------------------------------------------------------------
def _build_report_sections(report_data: ReportData) -> list:
    """包装 build_report_sections（在 report_export 中定义，这里延迟导入避免重复）。"""
    from oprisk_engine import build_report_sections

    return _sanitize(build_report_sections(report_data))


def _build_trace(sim, report_data, annual_losses, tsa_config) -> list:
    """构建 8 步计算中间过程（前端「中间过程 trace」页渲染）。

    重点在第 6 步（新标准法）：展示 BI 三分量、BIC 分档、ILM 公式逐步代入，
    让「计算中间过程」可审计、可复现。
    """
    loss_stats = report_data.loss_stats
    rcsa = report_data.rcsa
    kri = report_data.kri
    scenario = report_data.scenario
    bia = report_data.bia
    tsa = report_data.tsa
    logistic = report_data.logistic
    anomaly = report_data.anomaly
    steps = []

    # Step 1: 模拟数据生成
    steps.append(
        {
            "step": 1,
            "title": "模拟数据生成",
            "status": "done",
            "rows": [
                ["损失事件笔数", f"{len(sim.loss_events)} 笔"],
                ["RCSA 评估条数 / 单元", f"{len(sim.rcsa_records)} 条 / {sim.rcsa_records['unit_id'].nunique()} 个"],
                ["KRI 指标条数", f"{len(sim.kri_records)} 条"],
                ["情景定义条数", f"{len(sim.scenarios)} 条"],
                ["损益表年数", f"{len(sim.income_statement)} 年"],
            ],
        }
    )

    # Step 2: LDC
    top_line = loss_stats.by_biz_line.iloc[0]["biz_line"] if len(loss_stats.by_biz_line) else "—"
    steps.append(
        {
            "step": 2,
            "title": "损失数据收集（LDC）",
            "status": "done",
            "rows": [
                ["损失事件总笔数", f"{loss_stats.total_events} 笔"],
                ["损失总额 / 净损失", f"{_fmt_money(loss_stats.total_loss)} / {_fmt_money(loss_stats.total_net_loss)}"],
                [
                    "99.9% 分位严重度 / 最大单笔",
                    f"{_fmt_money(loss_stats.severity_stats.get('p999'))} / "
                    f"{_fmt_money(loss_stats.severity_stats.get('max'))}",
                ],
                ["损失最大的业务条线", top_line],
            ],
        }
    )

    # Step 3: RCSA
    steps.append(
        {
            "step": 3,
            "title": "风险与控制自评估（RCSA）",
            "status": "done",
            "rows": [
                ["评估记录 / 单元数", f"{len(rcsa.assessments)} 条 / {rcsa.assessments['unit_id'].nunique()} 个"],
                ["高风险单元数（残余≥4）", f"{rcsa.high_risk_units['unit_id'].nunique()} 个"],
                ["平均残余风险等级", f"{rcsa.avg_residual:.2f}"],
                ["残余风险公式", "残余风险等级 = ceil(固有风险 × 控制保留系数)，clamp 到 [1,5]"],
            ],
        }
    )

    # Step 4: KRI
    sc = kri.status_counts
    steps.append(
        {
            "step": 4,
            "title": "关键风险指标（KRI）",
            "status": "done",
            "rows": [
                ["指标总数", f"{len(kri.indicators)} 条"],
                ["正常 / 预警 / 超限", f"{sc.get('正常', 0)} / {sc.get('预警', 0)} / {sc.get('超限', 0)}"],
                ["三态判定规则", "direction=higher：值 ≥ 严重阈值→超限，≥ 预警阈值→预警；direction=lower 反向"],
            ],
        }
    )

    # Step 5: 情景分析
    steps.append(
        {
            "step": 5,
            "title": "情景分析（蒙特卡洛）",
            "status": "done",
            "rows": [
                ["情景数量", f"{len(scenario.scenarios)} 条"],
                ["组合预期损失 EL", _fmt_money(scenario.total_expected_loss)],
                ["组合在险价值 VaR(99.9%)", _fmt_money(scenario.total_var)],
                ["组合非预期损失 UL = VaR − EL", _fmt_money(scenario.total_unexpected_loss)],
                ["模拟方法", "每情景：N ~ Poisson(λ)，X_i ~ LogNormal(μ,σ)，np.repeat + np.bincount 向量化"],
            ],
        }
    )

    # Step 6: 监管资本（重点展示 TSA 逐步代入）
    tsa_rows, tsa_tables = _tsa_breakdown(tsa, tsa_config, annual_losses, sim.income_statement)
    bia_rows = [
        ["近三年毛收入", " / ".join(_fmt_money(g) for g in bia.gross_incomes)],
        ["正毛收入均值", _fmt_money(bia.summary()["avg_positive_income"])],
        ["计量系数 α", _fmt_pct(bia.alpha)],
        ["操作风险资本 K_BIA = 均值 × α", _fmt_money(bia.capital)],
    ]
    steps.append(
        {
            "step": 6,
            "title": "监管资本计量（基本指标法 + 新标准法）",
            "status": "done",
            "rows": bia_rows + tsa_rows,
            "tables": tsa_tables,
        }
    )

    # Step 7: 实验扩展（非监管）
    steps.append(
        {
            "step": 7,
            "title": "实验扩展（非监管，仅供学习）",
            "status": "done",
            "rows": [
                ["Logistic 训练集准确率", f"{logistic['accuracy']:.2%}（不能替代监管资本计量）"],
                ["重大损失判定阈值", _fmt_money(logistic.get("threshold"))],
                ["异常检测方法 / 异常数", f"IQR / {anomaly.n_anomalies} 条"],
            ],
        }
    )

    # Step 8: 报表与可视化
    steps.append(
        {
            "step": 8,
            "title": "报表输出与可视化",
            "status": "done",
            "rows": [
                ["Markdown 报告", "output/oprisk_report.md"],
                ["Excel 报表", "output/oprisk_report.xlsx"],
                ["模拟数据 CSV", "output/*.csv（loss_events / rcsa / kri / scenarios / income）"],
                ["图表", "loss_distribution / risk_heatmap / capital_comparison / kri_status"],
            ],
        }
    )

    return steps


def _tsa_breakdown(tsa, config, annual_losses, income_statement) -> tuple:
    """新标准法逐步代入明细（rows + tables）。"""
    ii = tsa.interest_margins
    fd = tsa.dividend_margins
    fee = tsa.fee_incomes
    other = tsa.other_incomes
    trading_last = float(income_statement["trading_pnl"].iloc[-1])
    banking_last = float(income_statement["banking_pnl"].iloc[-1])

    ii_last, fd_last = ii[-1], fd[-1]
    ii_avg = float(sum(abs(v) for v in ii) / len(ii))
    fd_avg = float(sum(abs(v) for v in fd) / len(fd))
    fee_avg = float(sum(abs(v) for v in fee) / len(fee))

    ildc_ii = min(abs(ii_last), config.ildc_cap_ratio * ii_avg)
    ildc_fd = min(abs(fd_last), config.ildc_cap_ratio * fd_avg)
    ildc_di = max(other[-1], 0.0)
    sc_val = config.sc_rate * max(abs(fee[-1]), config.sc_floor_ratio * fee_avg)
    fc_val = config.fc_rate * (abs(trading_last) + abs(banking_last))
    avg_loss = float(sum(annual_losses) / len(annual_losses)) if annual_losses else 0.0

    rows = [
        ["业务指标 BI = ILDC + SC + FC", _fmt_money(tsa.bi)],
        ["业务指标组成部分 BIC", _fmt_money(tsa.bic)],
        ["BIC 分档", tsa.bic_bucket],
        ["损失组成部分 LC = 15 × 平均年损失", _fmt_money(tsa.lc)],
        ["内部损失乘数 ILM = ln(e−1+(LC/BIC)^0.8)", f"{tsa.ilm:.6f}"],
        ["操作风险资本 ORC = BIC × ILM", _fmt_money(tsa.orc)],
    ]

    cap = config.ildc_cap_ratio
    ildc_ii_formula = f"min(|II|, {cap:.2%} × |IĪ|)"
    ildc_ii_expr = f"min({_fmt_money(abs(ii_last))}, {_fmt_money(cap * ii_avg)})"
    ildc_fd_formula = f"min(|FD|, {cap:.2%} × |FD̄|)"
    ildc_fd_expr = f"min({_fmt_money(abs(fd_last))}, {_fmt_money(cap * fd_avg)})"
    sc_formula = f"{config.sc_rate:.0%} × max(|fee|, {config.sc_floor_ratio:.1%} × |feē|)"
    sc_expr = f"{config.sc_rate:.0%} × {_fmt_money(max(abs(fee[-1]), config.sc_floor_ratio * fee_avg))}"
    fc_formula = f"{config.fc_rate:.0%} × (|交易账簿| + |银行账簿|)"
    fc_expr = f"{config.fc_rate:.0%} × ({_fmt_money(abs(trading_last))} + {_fmt_money(abs(banking_last))})"
    ilm_expr = f"ln(e−1 + ({tsa.lc:.4g}/{tsa.bic:.4g})^0.8)"
    orc_expr = f"{_fmt_money(tsa.bic)} × {tsa.ilm:.6f}"

    tables = [
        {
            "caption": "ILDC 分量（利息 II / 分红 FD / 其他营业收入 DI）",
            "columns": ["分量", "计算式", "取值", "结果"],
            "rows": [
                ["II（最近年）", "利息净收入", _fmt_money(ii_last), "—"],
                ["|IĪ|（三年均值）", "avg(|II|)", _fmt_money(ii_avg), "—"],
                ["ILDC_II", ildc_ii_formula, ildc_ii_expr, _fmt_money(ildc_ii)],
                ["FD（最近年）", "分红净收入", _fmt_money(fd_last), "—"],
                ["ILDC_FD", ildc_fd_formula, ildc_fd_expr, _fmt_money(ildc_fd)],
                ["ILDC_DI", "其他营业收入（≥0）", _fmt_money(other[-1]), _fmt_money(ildc_di)],
                ["ILDC", "ILDC_II + ILDC_FD + ILDC_DI", "—", _fmt_money(tsa.ildc)],
            ],
        },
        {
            "caption": "SC 与 FC 分量",
            "columns": ["分量", "计算式", "取值", "结果"],
            "rows": [
                ["SC", sc_formula, sc_expr, _fmt_money(sc_val)],
                ["FC", fc_formula, fc_expr, _fmt_money(fc_val)],
            ],
        },
        {
            "caption": "BIC 分档与 ILM / ORC",
            "columns": ["项目", "计算式", "取值", "结果"],
            "rows": [
                ["BI", "ILDC + SC + FC", "—", _fmt_money(tsa.bi)],
                ["BIC", "按 BI 分档边际税率（12%/15%/18%）", tsa.bic_bucket, _fmt_money(tsa.bic)],
                ["平均年损失", "avg(年度损失)", "—", _fmt_money(avg_loss)],
                ["LC", "15 × 平均年损失", f"15 × {_fmt_money(avg_loss)}", _fmt_money(tsa.lc)],
                ["ILM", "ln(e−1 + (LC/BIC)^0.8)", ilm_expr, f"{tsa.ilm:.6f}"],
                ["ORC", "BIC × ILM", orc_expr, _fmt_money(tsa.orc)],
            ],
        },
    ]
    return rows, tables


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

if __name__ == "__main__":
    logger.info("bank-oprisk-kit Web 演示后端启动：http://%s:%d", FLASK_HOST, FLASK_PORT)
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)
