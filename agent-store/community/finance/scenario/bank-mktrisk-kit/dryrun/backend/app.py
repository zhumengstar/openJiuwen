"""市场风险计量 Web 演示 — FastAPI 后端（模拟 / 校验 / 敞口 / IRRBB / VaR / 标准法 / 压力 / 回测 / 限额 / What-If）"""

import json
import logging
import math
import os
import sys
import time
import zipfile
from datetime import datetime, timezone
from typing import Any

# 确保可导入 dryrun/config.py 与 agent/mktrisk_engine
# （兼容直接 `python backend/app.py` 与 start 脚本两种启动方式）
# 追加到 sys.path 尾部，避免覆盖同名模块（G.PSL.03）
_DRYRUN_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
_AGENT_DIR = os.path.abspath(os.path.join(_DRYRUN_DIR, "..", "agent"))
for _p in (_DRYRUN_DIR, _AGENT_DIR):
    if _p not in sys.path:
        sys.path.append(_p)

from config import (
    API_HOST,
    API_PORT,
    DEFAULT_BANKING_SCALE,
    DEFAULT_N_BANKING,
    DEFAULT_N_TRADING,
    DEFAULT_SEED,
    DEFAULT_TRADING_SCALE,
    LOG_LEVEL,
    OUTPUT_DIR,
)
from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response
from mktrisk_engine import (
    ENGINE_VERSION,
    MktriskSimulationConfig,
    ReportData,
    build_report_sections,
    compute_exposures,
    compute_irrbb,
    compute_standard_capital,
    compute_var,
    export_excel,
    export_markdown_report,
    export_metrics_json,
    export_results_csv,
    generate_all_charts,
    generate_analysis_suggestions,
    generate_mktrisk_data,
    load_history,
    load_params,
    monitor_limits,
    run_backtest,
    run_stress_test,
    run_whatif,
    save_metrics,
    save_to_csv,
    validate_data,
)
from mktrisk_engine.call_inputs import ChartGenInput, StressTestInput

# ────────────────────────────────────────────────────────────────────────────
# 日志（具名 logger + 显式 handler，避免 basicConfig 的全局副作用）
# ────────────────────────────────────────────────────────────────────────────
logger = logging.getLogger("app")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s"))
    logger.addHandler(_handler)
logger.setLevel(getattr(logging, LOG_LEVEL.upper(), logging.INFO))
logger.propagate = False

app = FastAPI(
    title="市场风险计量 Web 演示 API",
    description=(
        "bank-mktrisk-kit 市场风险计量（净敞口 / IRRBB / VaR / sVaR / 标准法资本 / "
        "压力测试 / 回测 / 限额 / What-If 仿真）FastAPI 后端。全部数据为模拟合成，仅供教学演示。"
    ),
    version="1.0.0",
)

# 允许本地 Streamlit 看板跨域调用
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


# ────────────────────────────────────────────────────────────────────────────
# JSON 序列化安全：递归替换 NaN/Inf → None、numpy 标量转原生类型
# ────────────────────────────────────────────────────────────────────────────
def _sanitize(obj: Any) -> Any:
    """递归替换 NaN/Inf 为 None、numpy 标量转原生类型，确保 JSON 序列化合法。"""
    if isinstance(obj, dict):
        return {k: _sanitize(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [_sanitize(v) for v in obj]
    if obj is None or isinstance(obj, (str, bool, int)):
        return obj
    if isinstance(obj, float):
        return None if math.isnan(obj) or math.isinf(obj) else obj
    # numpy.int64 / numpy.float32 / numpy.bool_ 等
    if hasattr(obj, "item"):
        try:
            return _sanitize(obj.item())
        except Exception:  # noqa: BLE001
            pass
    return str(obj)


def _json(data: Any) -> Response:
    """统一 JSON 响应：清理 NaN/Inf 后序列化（allow_nan=False 兜底校验）。"""
    body = json.dumps(_sanitize(data), ensure_ascii=False, default=str, allow_nan=False)
    return Response(content=body, media_type="application/json")


def _df_records(df, n: int | None = None, reset_index: bool = False, index_name: str = "index") -> list[dict]:
    """DataFrame → list[dict]（经 to_json 保证 NaN/Inf→null、类型干净）。"""
    if df is None or df.empty:
        return []
    view = df.head(n) if n is not None else df
    if reset_index:
        view = view.reset_index().rename(columns={"index": index_name})
    return json.loads(view.to_json(orient="records", force_ascii=False))


def _series_tail(s, n: int = 120) -> list[dict]:
    """Series → list[{date, value}]，截断尾部并跳过 NaN。"""
    if s is None or len(s) == 0:
        return []
    tail = s.dropna().tail(n)
    return [{"date": str(idx), "value": float(v)} for idx, v in tail.items()]


async def _read_json(request: Request) -> dict:
    """读取请求 JSON body（空 body → {}，非法对象 → 400）。"""
    try:
        body = await request.json()
    except Exception:  # noqa: BLE001
        body = {}
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="请求体必须为 JSON 对象")
    return body


# ────────────────────────────────────────────────────────────────────────────
# 全局会话状态（单会话教学演示，存服务端内存 dict）
# ────────────────────────────────────────────────────────────────────────────
_session: dict[str, Any] = {
    "sim": None,  # MktriskSimulationResult
    "validate_issues": None,  # List[str]
    "params": None,  # ParamSet
    "exposure": None,  # ExposureResult
    "irrbb": None,  # IrrbbResult
    "var_result": None,  # VarResult
    "standard": None,  # StandardCapitalResult
    "stress": None,  # StressTestResult
    "backtest": None,  # BacktestResult
    "limits": None,  # LimitsResult
    "whatif": None,  # WhatIfResult（最近一次仿真）
    "report_data": None,  # ReportData
    "report_md": None,  # Markdown 报告文本
    "report_sections": None,  # 结构化表格章节 list[dict]
    "chart_paths": None,  # {name: file_path}
    "file_paths": None,  # {name: file_path} md/xlsx/json/csv/db
    "config": {},  # 当前会话配置
    "created_at": None,
}


def reset_session():
    """重置除 created_at 外的全部会话状态。"""
    for key in list(_session.keys()):
        if key in ("created_at",):
            continue
        _session[key] = None
    _session["config"] = {}
    _session["created_at"] = datetime.now(timezone.utc).isoformat()


def _require_sim():
    """要求先生成模拟数据。"""
    if _session["sim"] is None:
        raise HTTPException(status_code=400, detail="请先生成模拟数据 POST /api/simulate")


def _require_result():
    """要求先运行完整计量分析。"""
    if _session["var_result"] is None:
        raise HTTPException(status_code=400, detail="请先运行计量分析 POST /api/analyze")


def _limit_breach_names(limits) -> list[str]:
    """返回超限的限额名称列表。"""
    if limits is None or limits.alerts is None or limits.alerts.empty:
        return []
    return [str(x) for x in limits.alerts["limit"].tolist()]


def _build_cards(var_result, standard, stress, backtest, limits) -> list[dict]:
    """构建看板顶部指标卡片（value 为 None 时前端用 text 展示）。"""
    breached = set(_limit_breach_names(limits))
    cards = [
        {
            "name": "10d-VaR（监管口径）",
            "value": var_result.var_today,
            "text": None,
            "status": "超限" if "VaR 限额" in breached else "正常",
        },
        {
            "name": "sVaR（压力风险价值）",
            "value": var_result.svar_today,
            "text": None,
            "status": "超限" if "sVaR 限额" in breached else "正常",
        },
        {"name": "市场风险资本（内部模型法）", "value": var_result.capital, "text": None, "status": "—"},
        {"name": "标准法资本合计", "value": standard.total, "text": None, "status": "—"},
        {
            "name": "VaR 回测",
            "value": None,
            "text": f"{backtest.zone} · 突破 {backtest.n_exceptions} 次",
            "status": "模型不被接受" if backtest.model_rejected else "可接受",
        },
        {
            "name": "最不利压力情景",
            "value": None,
            "text": str(stress.worst_scenario or "—"),
            "status": f"最大损失 {stress.worst_loss:,.0f} 元",
        },
    ]
    return cards


def _collect_metrics() -> dict:
    """汇总当前会话计量指标，供大模型智能分析使用（字段与 llm_analysis 输入契约一致）。"""
    exp = _session["exposure"].summary()
    v = _session["var_result"].summary()
    st = _session["standard"].summary()
    ir = _session["irrbb"].summary()
    bt = _session["backtest"].summary()
    lm = _session["limits"].summary()
    ss = _session["stress"].summary()
    return {
        "parametric_var_10d": v["parametric_var_10d"],
        "historical_var_10d": v["historical_var_10d"],
        "montecarlo_var_10d": v["montecarlo_var_10d"],
        "var_today": v["var_today"],
        "var_avg": v["var_avg"],
        "svar_today": v["svar_today"],
        "svar_avg": v["svar_avg"],
        "capital": v["capital"],
        "standard_total": st["total"],
        "standard_ir": st["interest_rate"],
        "standard_fx": st["fx"],
        "standard_eq": st["equity"],
        "standard_cmd": st["commodity"],
        "exposure_ir": exp["interest_rate"],
        "exposure_fx": exp["fx"],
        "exposure_eq": exp["equity"],
        "exposure_cmd": exp["commodity"],
        "nii_impact": ir["nii_impact"],
        "eve_impact": ir["eve_impact"],
        "n_exceptions": bt["n_exceptions"],
        "zone": bt["zone"],
        "n_warnings": lm["n_warnings"],
        "n_breaches": lm["n_breaches"],
        "worst_scenario": ss["worst_scenario"],
        "worst_loss": ss["worst_loss"],
        "stress_breached": ss["n_breached"],
    }


# ────────────────────────────────────────────────────────────────────────────
# 根路由与健康检查
# ────────────────────────────────────────────────────────────────────────────
@app.get("/")
def root():
    """GET / — 服务信息。"""
    return _json(
        {
            "service": "bank-mktrisk-kit",
            "title": "市场风险计量 Web 演示 — FastAPI 后端",
            "version": app.version,
            "engine_version": ENGINE_VERSION,
            "docs": "/docs",
            "wiki": "/wiki",
            "dashboard": "Streamlit 前端：frontend/dashboard.py",
            "disclaimer": "全部数据为随机合成模拟数据，仅供教学演示",
        }
    )


@app.get("/wiki")
def wiki():
    """GET /wiki — 业务逻辑方法论 Wiki 页。"""
    wiki_path = os.path.join(
        os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
        "frontend",
        "wiki.html",
    )
    if not os.path.exists(wiki_path):
        raise HTTPException(status_code=404, detail="wiki.html 未找到")
    return FileResponse(wiki_path, media_type="text/html")


@app.get("/api/health")
def health():
    """GET /api/health — 健康检查。"""
    return _json(
        {
            "status": "ok",
            "service": "bank-mktrisk-kit",
            "version": app.version,
            "engine_version": ENGINE_VERSION,
            "session_active": _session["sim"] is not None,
            "result_ready": _session["var_result"] is not None,
        }
    )


@app.get("/api/session")
def session_info():
    """GET /api/session — 当前会话状态。"""
    return _json(
        {
            "has_data": _session["sim"] is not None,
            "has_result": _session["var_result"] is not None,
            "has_whatif": _session["whatif"] is not None,
            "config": _session["config"],
            "created_at": _session["created_at"],
            "summary": _session["sim"].summary() if _session["sim"] else None,
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 模拟数据生成
# ────────────────────────────────────────────────────────────────────────────
@app.post("/api/simulate")
async def simulate(request: Request):
    """POST /api/simulate — 生成市场风险模拟台账与因子时序数据。

    请求 JSON:
        n_trading (int, 默认 90) — 交易账户头寸笔数
        n_banking (int, 默认 80) — 银行账户头寸笔数
        seed (int, 默认 42) — 随机种子
        trading_scale (float, 默认 5.0e9) — 交易账户总市值量级（元）
        banking_scale (float, 默认 8.0e10) — 银行账户总余额量级（元）

    响应: success / summary / fx_rates / preview / market_data
    """
    body = await _read_json(request)

    n_trading = int(body.get("n_trading", DEFAULT_N_TRADING))
    n_banking = int(body.get("n_banking", DEFAULT_N_BANKING))
    seed = int(body.get("seed", DEFAULT_SEED))
    trading_scale = float(body.get("trading_scale", DEFAULT_TRADING_SCALE))
    banking_scale = float(body.get("banking_scale", DEFAULT_BANKING_SCALE))

    logger.info(
        "[simulate] n_trading=%s n_banking=%s seed=%s trading_scale=%s banking_scale=%s",
        n_trading,
        n_banking,
        seed,
        trading_scale,
        banking_scale,
    )

    try:
        config = MktriskSimulationConfig(
            n_trading=n_trading,
            n_banking=n_banking,
            seed=seed,
            trading_scale=trading_scale,
            banking_scale=banking_scale,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=f"模拟参数非法：{exc}") from exc

    t0 = time.time()
    reset_session()
    try:
        sim = generate_mktrisk_data(config)
    except Exception as exc:  # noqa: BLE001
        logger.error("[simulate] failed: %s", exc, exc_info=True)
        raise HTTPException(status_code=500, detail="模拟数据生成失败，请检查参数后重试") from exc

    _session["sim"] = sim
    _session["config"].update(
        {
            "n_trading": n_trading,
            "n_banking": n_banking,
            "seed": seed,
            "trading_scale": trading_scale,
            "banking_scale": banking_scale,
        }
    )

    # 因子收益时序尾部预览（行=日期，列=因子）
    fr_tail = sim.factor_returns.tail(5).reset_index()
    fr_tail = fr_tail.rename(columns={fr_tail.columns[0]: "date"})

    logger.info("[simulate] done in %.2fs", time.time() - t0)
    return _json(
        {
            "success": True,
            "summary": sim.summary(),
            "fx_rates": sim.fx_rates,
            "preview": {
                "trading_positions": _df_records(sim.trading_positions, 10),
                "banking_positions": _df_records(sim.banking_positions, 10),
                "factor_returns": _df_records(fr_tail),
            },
            "market_data": _df_records(sim.market_data),
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 全量计量分析（完整闭环）
# ────────────────────────────────────────────────────────────────────────────
@app.post("/api/analyze")
async def analyze(request: Request):
    """POST /api/analyze — 运行完整市场风险计量闭环。

    前置条件：先调用 POST /api/simulate。

    完整闭环：
        校验 → 敞口 → IRRBB → VaR/sVaR → 内部模型法资本 → 标准法资本 →
        压力测试 → 回测 → 限额 → What-If 空间留待单独调用 → 报表/图表/SQLite

    响应: validate / exposure / irrbb / var / standard / stress / backtest /
          limits / cards / alerts / charts / report_sections 等。
    """
    sim = _session["sim"]
    if sim is None:
        raise HTTPException(status_code=400, detail="请先生成模拟数据 POST /api/simulate")

    await _read_json(request)
    t0 = time.time()
    fx = sim.fx_rates
    try:
        # Step 1 — 数据校验与参数加载
        issues = validate_data(sim)
        params = load_params()

        # Step 2 — 交易账户净敞口
        exposure = compute_exposures(sim.trading_positions, fx, params)

        # Step 3 — 银行账户利率风险 IRRBB
        irrbb = compute_irrbb(sim.banking_positions, fx, params)

        # Step 4 — VaR / sVaR 与内部模型法资本
        var_result = compute_var(sim.trading_positions, sim.factor_returns, fx, params)

        # Step 5 — 标准法资本
        standard = compute_standard_capital(sim.trading_positions, fx, params)

        # Step 6 — 压力测试（历史情景 + 假设情景）
        stress = run_stress_test(
            StressTestInput(sim.trading_positions, fx, params, var_result, exposure, irrbb, sim.factor_returns)
        )

        # Step 7 — VaR 回测
        backtest = run_backtest(var_result, params)

        # Step 8 — 限额监测
        limits = monitor_limits(var_result, exposure, params)

        # Step 9 — 图表（pnl_dist / var_series / gap_bars / stress_mv / rate_curve）
        rate_factors = ["RATE_3M", "RATE_1Y", "RATE_5Y"]
        base_levels = sim.factor_levels[rate_factors].iloc[-1]
        stress_levels = base_levels.copy()
        for suffix in ["3M", "1Y", "5Y"]:
            stress_levels[f"RATE_{suffix}"] = base_levels[f"RATE_{suffix}"] * 1.02  # 示意压力曲线上移
        chart_paths = generate_all_charts(
            ChartGenInput(
                pnl=var_result.pnl,
                var_1d=var_result.historical["var_1d"],
                var_series=var_result.var_series,
                gap_table=irrbb.gap_table,
                stress_df=stress.scenarios,
                rate_curve_base=base_levels.rename(lambda f: str(f).replace("RATE_", "")),
                rate_curve_stress=stress_levels.rename(lambda f: str(f).replace("RATE_", "")),
                output_dir=OUTPUT_DIR,
            )
        )

        # Step 10 — 报表 / 指标时序 / 数据 CSV 导出
        report_data = ReportData(
            exposure=exposure,
            irrbb=irrbb,
            var=var_result,
            standard=standard,
            stress=stress,
            backtest=backtest,
            limits=limits,
            whatif=None,
            data_summary=sim.summary(),
            validate_issues=issues,
        )
        md_path = export_markdown_report(report_data, os.path.join(OUTPUT_DIR, "mktrisk_report.md"))
        xlsx_path = export_excel(report_data, os.path.join(OUTPUT_DIR, "mktrisk_report.xlsx"))
        json_path = export_metrics_json(report_data, os.path.join(OUTPUT_DIR, "metrics.json"))
        csv_paths = export_results_csv(report_data, OUTPUT_DIR)
        data_paths = save_to_csv(sim, OUTPUT_DIR)
        db_path = os.path.join(OUTPUT_DIR, "mktrisk_history.db")
        save_metrics(
            db_path,
            metrics=[
                (
                    "VaR_10d",
                    var_result.var_today,
                    float(params.limits["var_limit"]),
                    var_result.var_today > float(params.limits["var_limit"]),
                ),
                (
                    "sVaR",
                    var_result.svar_today,
                    float(params.limits["svar_limit"]),
                    var_result.svar_today > float(params.limits["svar_limit"]),
                ),
                ("内部模型法资本", var_result.capital, 0.0, False),
                ("标准法资本合计", standard.total, 0.0, False),
                ("NII冲击", irrbb.nii_impact, 0.0, False),
                ("EVE冲击", irrbb.eve_impact, 0.0, False),
            ],
            scenario="baseline",
            param_version=params.param_version,
        )
        with open(md_path, encoding="utf-8") as f:
            report_md = f.read()
        report_sections = build_report_sections(report_data)

    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001
        logger.error("[analyze] failed: %s", exc, exc_info=True)
        raise HTTPException(status_code=500, detail="计量分析失败，请检查日志") from exc

    # 告警汇总
    breached = _limit_breach_names(limits)
    alerts = []
    if breached:
        alerts.append("限额超限：" + "、".join(breached))
    if backtest.model_rejected:
        alerts.append("VaR 回测进入红区，模型不被接受")
    if stress.n_breached:
        alerts.append(f"{stress.n_breached} 个压力情景击穿 VaR 限额")

    # 保存会话
    _session.update(
        {
            "validate_issues": issues,
            "params": params,
            "exposure": exposure,
            "irrbb": irrbb,
            "var_result": var_result,
            "standard": standard,
            "stress": stress,
            "backtest": backtest,
            "limits": limits,
            "whatif": None,
            "report_data": report_data,
            "report_md": report_md,
            "report_sections": report_sections,
            "chart_paths": chart_paths,
            "file_paths": {
                "markdown": md_path,
                "excel": xlsx_path,
                "metrics_json": json_path,
                "sqlite": db_path,
                **csv_paths,
                **data_paths,
            },
        }
    )

    logger.info(
        "[analyze] done in %.2fs: VaR=%.2f sVaR=%.2f 资本=%.2f 回测=%s 超限=%d",
        time.time() - t0,
        var_result.var_today,
        var_result.svar_today,
        var_result.capital,
        backtest.zone,
        len(breached),
    )

    return _json(
        {
            "success": True,
            "param_version": params.param_version,
            "engine_version": ENGINE_VERSION,
            "regulation_ref": params.regulation_ref,
            "data_summary": sim.summary(),
            "validate": {"passed": not issues, "issues": issues[:20]},
            "cards": _build_cards(var_result, standard, stress, backtest, limits),
            "alerts": alerts,
            "exposure": exposure.summary(),
            "irrbb": irrbb.summary(),
            "var": var_result.summary(),
            "standard": standard.summary(),
            "stress": stress.summary(),
            "backtest": backtest.summary(),
            "limits": limits.summary(),
            "charts": list(chart_paths.keys()),
            "report_sections": report_sections,
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 结果查询
# ────────────────────────────────────────────────────────────────────────────
@app.get("/api/exposures")
def exposures_info():
    """GET /api/exposures — 交易账户净敞口（分风险类别 / 因子 / 多空）。"""
    _require_result()
    exp = _session["exposure"]
    return _json(
        {
            "success": True,
            "param_version": exp.param_version,
            "summary": exp.summary(),
            "by_category": _df_records(exp.by_category),
            "by_factor": _df_records(exp.by_factor),
            "long_short": _df_records(exp.long_short),
        }
    )


@app.get("/api/irrbb")
def irrbb_info():
    """GET /api/irrbb — 银行账户利率风险 IRRBB（重定价缺口 / NII / EVE）。"""
    _require_result()
    irrbb = _session["irrbb"]
    return _json(
        {
            "success": True,
            "param_version": irrbb.param_version,
            "summary": irrbb.summary(),
            "gap_table": _df_records(irrbb.gap_table.reset_index().rename(columns={"index": "bucket"})),
        }
    )


@app.get("/api/var")
def var_info():
    """GET /api/var — VaR/sVaR 三方法结果、压力窗口与 VaR 时序。"""
    _require_result()
    v = _session["var_result"]

    # weights（Series）→ 因子敞口明细，按绝对值降序
    wdf = v.weights.reset_index()
    wdf.columns = ["factor", "exposure"]
    wdf = wdf.reindex(wdf["exposure"].abs().sort_values(ascending=False).index).reset_index(drop=True)

    return _json(
        {
            "success": True,
            "param_version": v.param_version,
            "summary": v.summary(),
            "confidence": v.confidence,
            "holding_days": int(v.holding_days),
            "parametric": v.parametric,
            "historical": v.historical,
            "montecarlo": v.montecarlo,
            "stress_window": list(v.stress_window),
            "weights": _df_records(wdf.head(10)),
            "var_series": _series_tail(v.var_series, 120),
        }
    )


@app.get("/api/standard")
def standard_info():
    """GET /api/standard — 标准法市场风险资本与分项明细。"""
    _require_result()
    standard = _session["standard"]
    return _json(
        {
            "success": True,
            "param_version": standard.param_version,
            "summary": standard.summary(),
            "detail": _df_records(standard.detail),
            "ir_breakdown": standard.ir_breakdown,
        }
    )


@app.get("/api/stress")
def stress_info():
    """GET /api/stress — 压力测试结果（历史 + 假设情景）。"""
    _require_result()
    stress = _session["stress"]
    return _json(
        {
            "success": True,
            "param_version": stress.param_version,
            "summary": stress.summary(),
            "scenarios": _df_records(stress.scenarios),
        }
    )


@app.get("/api/backtest")
def backtest_info():
    """GET /api/backtest — VaR 回测结果与逐日突破明细（尾部截断）。"""
    _require_result()
    bt = _session["backtest"]
    return _json(
        {
            "success": True,
            "param_version": bt.param_version,
            "summary": bt.summary(),
            "exceptions_tail": _df_records(bt.exceptions_detail.tail(60)),
        }
    )


@app.get("/api/limits")
def limits_info():
    """GET /api/limits — 限额监测明细与超限告警。"""
    _require_result()
    lm = _session["limits"]
    return _json(
        {
            "success": True,
            "param_version": lm.param_version,
            "summary": lm.summary(),
            "table": _df_records(lm.table),
            "alerts": _df_records(lm.alerts),
        }
    )


@app.get("/api/history")
def history_info(indicator: str | None = None):
    """GET /api/history — 指标时序历史（SQLite），可选 ?indicator=指标名。"""
    db_path = os.path.join(OUTPUT_DIR, "mktrisk_history.db")
    df = load_history(db_path, indicator)
    return _json(
        {
            "success": True,
            "count": int(len(df)),
            "rows": _df_records(df, 500),
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# What-If 仿真
# ────────────────────────────────────────────────────────────────────────────
@app.post("/api/whatif")
async def whatif(request: Request):
    """POST /api/whatif — What-If 仿真（事前分析）。

    请求 JSON:
        actions (list[dict]) — 动作列表，每项含：
            type: add_position（新增头寸）/ reduce_position（调减头寸）
            amount: 金额（元，正数）
            add_position 可选: risk_category（利率/汇率/股票/商品，默认利率）、
                direction（1=多头 / -1=空头，默认 1）、duration、delta、factor
            reduce_position 可选: risk_category 或 position_id（二选一）

    响应: actions / before / after / delta / limits_before / limits_after
    """
    sim = _session["sim"]
    if sim is None:
        raise HTTPException(status_code=400, detail="请先生成模拟数据 POST /api/simulate")
    params = _session["params"] or load_params()

    body = await _read_json(request)
    actions = body.get("actions")
    if not isinstance(actions, list) or not actions:
        raise HTTPException(status_code=400, detail="actions 必须为非空列表")

    t0 = time.time()
    try:
        result = run_whatif(sim.trading_positions, sim.factor_returns, sim.fx_rates, params, actions)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=f"What-If 动作非法：{exc}") from exc
    except Exception as exc:  # noqa: BLE001
        logger.error("[whatif] failed: %s", exc, exc_info=True)
        raise HTTPException(status_code=500, detail="What-If 仿真失败") from exc

    _session["whatif"] = result
    logger.info("[whatif] done in %.2fs: %d 个动作", time.time() - t0, len(actions))
    return _json(
        {
            "success": True,
            "actions": result.action_descriptions,
            "before": result.before,
            "after": result.after,
            "delta": result.delta,
            "limits_before": result.limits_before.summary(),
            "limits_after": result.limits_after.summary(),
            "breached_after": _limit_breach_names(result.limits_after),
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 图表与报表
# ────────────────────────────────────────────────────────────────────────────
_ALLOWED_CHARTS = ("pnl_dist", "var_series", "gap_bars", "stress_mv", "rate_curve")


@app.get("/api/charts/{name}")
def serve_chart(name: str):
    """GET /api/charts/<name> — 获取生成的图表 PNG（白名单校验）。"""
    if name not in _ALLOWED_CHARTS:
        raise HTTPException(status_code=400, detail=f"非法图表名，可选：{'/'.join(_ALLOWED_CHARTS)}")
    paths = _session.get("chart_paths") or {}
    path = paths.get(name)
    if not path or not os.path.exists(path):
        raise HTTPException(status_code=404, detail="图表不存在，请先运行计量分析 POST /api/analyze")
    return FileResponse(path, media_type="image/png")


@app.get("/api/report")
def report_info():
    """GET /api/report — Markdown 报告文本与结构化章节。"""
    _require_result()
    return _json(
        {
            "success": True,
            "markdown": _session["report_md"],
            "sections": _session["report_sections"],
        }
    )


@app.get("/api/report/llm-analysis")
def llm_analysis():
    """GET /api/report/llm-analysis — 大模型智能分析建议。

    前置条件：先运行分析 POST /api/analyze。
    调用大模型对市场风险计量结果深度解读；未配置 MAAS_API_KEY
    或调用失败时，自动回退内置规则建议。
    """
    _require_result()
    try:
        result = generate_analysis_suggestions(_collect_metrics())
        result["success"] = True
        result["word_count"] = len(result["analysis"])
        return _json(result)
    except Exception as exc:  # noqa: BLE001
        logger.error("[llm-analysis] failed: %s", exc, exc_info=True)
        raise HTTPException(status_code=500, detail="智能分析生成失败") from exc


@app.get("/api/data/download")
def download_data(table: str = "trading_positions"):
    """GET /api/data/download?table=trading_positions|banking_positions|factor_returns|market_data|all

    下载模拟台账/因子数据（单表 CSV；table=all 返回四表 ZIP 打包）。
    """
    sim = _session["sim"]
    if sim is None:
        raise HTTPException(status_code=400, detail="请先生成模拟数据 POST /api/simulate")
    paths = save_to_csv(sim, OUTPUT_DIR)

    if table == "all":
        zip_path = os.path.join(OUTPUT_DIR, "mktrisk_simulated_data.zip")
        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
            for path in paths.values():
                zf.write(path, os.path.basename(path))
        return FileResponse(zip_path, media_type="application/zip", filename="mktrisk_simulated_data.zip")
    if table not in paths:
        raise HTTPException(status_code=400, detail=f"table 取值：{'/'.join(list(paths) + ['all'])}")
    return FileResponse(paths[table], media_type="text/csv", filename=os.path.basename(paths[table]))


@app.get("/api/report/download")
def download_report():
    """GET /api/report/download — 下载 Markdown 分析报告。"""
    report_md = _session.get("report_md")
    if not report_md:
        raise HTTPException(status_code=400, detail="请先运行计量分析 POST /api/analyze")
    path = os.path.join(OUTPUT_DIR, "mktrisk_report.md")
    with open(path, "w", encoding="utf-8") as f:
        f.write(report_md)
    return FileResponse(path, media_type="text/markdown", filename="mktrisk_report.md")


@app.get("/api/excel/download")
def download_excel():
    """GET /api/excel/download — 下载 Excel 多 sheet 计量报表。"""
    report_data = _session.get("report_data")
    if report_data is None:
        raise HTTPException(status_code=400, detail="请先运行计量分析 POST /api/analyze")
    path = os.path.join(OUTPUT_DIR, "mktrisk_report.xlsx")
    if not os.path.exists(path):
        export_excel(report_data, path)
    return FileResponse(
        path,
        media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        filename="mktrisk_report.xlsx",
    )


# ────────────────────────────────────────────────────────────────────────────
# 启动
# ────────────────────────────────────────────────────────────────────────────
if __name__ == "__main__":
    import uvicorn

    _banner_proto = "http"  # 本地教学演示；对外部署经 https 网关
    logger.info(
        "\n"
        "╔══════════════════════════════════════════════════════╗\n"
        "║   Open Market Risk Kit — Web Demo                  ║\n"
        "║   市场风险计量 FastAPI 后端                          ║\n"
        f"║   API docs: {_banner_proto}://%s:%s/docs          ║\n"
        "╚══════════════════════════════════════════════════════╝",
        API_HOST,
        API_PORT,
    )
    uvicorn.run(app, host=API_HOST, port=API_PORT, log_level=LOG_LEVEL.lower())
