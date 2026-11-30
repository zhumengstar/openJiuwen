"""
流动性风险计量 Web 演示 — FastAPI 后端
======================================

提供流动性风险模拟数据生成、数据校验、现金流分桶、LCR / NSFR / 辅助监管指标、
压力测试、What-If 仿真、大模型智能分析与报表图表导出等 API。

完整闭环：
    模拟台账数据 → 数据校验 → 现金流分桶 → LCR → NSFR → 辅助指标与告警
    → 压力测试 → What-If 仿真 → 报表图表 + 指标时序存储

前端 Streamlit 看板（frontend/dashboard.py）调用本服务。

⚠️ 重要声明：本服务全部数据为随机合成模拟数据，监管系数为教学示意值，
仅供学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import json
import logging
import math
import os
import sys
import time
import zipfile
from datetime import datetime, timezone
from typing import Any

from liqrisk_engine.ledger_input import ChartGenInput, LedgerMetricInput, StressTestInput, WhatIfInput

# 确保可导入 dryrun/config.py 与 agent/liqrisk_engine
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
    DEFAULT_ASSET_SCALE,
    DEFAULT_N_ASSETS,
    DEFAULT_N_LIABS,
    DEFAULT_N_OB,
    DEFAULT_SEED,
    LOG_LEVEL,
    OUTPUT_DIR,
)
from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response
from liqrisk_engine import (
    ENGINE_VERSION,
    LiqriskSimulationConfig,
    ReportData,
    build_report_sections,
    compute_all_metrics,
    compute_cashflows,
    compute_lcr,
    compute_nsfr,
    export_excel,
    export_markdown_report,
    export_metrics_json,
    export_results_csv,
    fx_weighted_sum,
    generate_all_charts,
    generate_analysis_suggestions,
    generate_liqrisk_data,
    load_history,
    load_params,
    run_stress_test,
    run_whatif,
    save_metrics,
    save_to_csv,
    validate_data,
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

app = FastAPI(
    title="流动性风险计量 Web 演示 API",
    description=(
        "bank-liqrisk-kit 流动性风险计量（LCR / NSFR / 辅助监管指标 / 压力测试 / "
        "What-If 仿真）FastAPI 后端。全部数据为模拟合成，仅供教学演示。"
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
# JSON 序列化安全：递归替换 NaN/Inf → None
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


def _ratio_value(v) -> float | None:
    """比例值：inf → None（表示分母为零，指标无穷大）。"""
    if v is None or v == float("inf"):
        return None
    return float(v)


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
# 全局会话状态（单会话教学演示）
# ────────────────────────────────────────────────────────────────────────────
_session: dict[str, Any] = {
    "sim": None,  # LiqriskSimulationResult
    "validate_issues": None,  # List[str]
    "params": None,  # ParamSet
    "cashflow": None,  # CashflowResult
    "lcr": None,  # LcrResult
    "nsfr": None,  # NsfrResult
    "metrics": None,  # MetricsResult
    "stress": None,  # StressTestResult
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
    for key in list(_session.keys()):
        if key in ("created_at",):
            continue
        _session[key] = None
    _session["config"] = {}
    _session["created_at"] = datetime.now(timezone.utc).isoformat()


def _metric_rows(m) -> list[dict]:
    """五大监管指标 → 前端卡片/表格行（value 为 None 表示无穷大）。"""
    return [
        {
            "key": "lcr",
            "name": "流动性覆盖率 LCR",
            "value": _ratio_value(m.lcr.lcr),
            "threshold": m.lcr.threshold,
            "breached": m.lcr.breached,
            "numerator": m.lcr.hqla,
            "denominator": m.lcr.ncof,
        },
        {
            "key": "nsfr",
            "name": "净稳定资金比例 NSFR",
            "value": _ratio_value(m.nsfr.nsfr),
            "threshold": m.nsfr.threshold,
            "breached": m.nsfr.breached,
            "numerator": m.nsfr.asf,
            "denominator": m.nsfr.rsf,
        },
        {
            "key": "liquidity_ratio",
            "name": "流动性比例",
            "value": _ratio_value(m.liquidity_ratio.value),
            "threshold": m.liquidity_ratio.threshold,
            "breached": m.liquidity_ratio.breached,
            "numerator": m.liquidity_ratio.numerator,
            "denominator": m.liquidity_ratio.denominator,
        },
        {
            "key": "match_ratio",
            "name": "流动性匹配率",
            "value": _ratio_value(m.match_ratio.value),
            "threshold": m.match_ratio.threshold,
            "breached": m.match_ratio.breached,
            "numerator": m.match_ratio.numerator,
            "denominator": m.match_ratio.denominator,
        },
        {
            "key": "hqla_adequacy",
            "name": "优质流动性资产充足率",
            "value": _ratio_value(m.hqla_adequacy.value),
            "threshold": m.hqla_adequacy.threshold,
            "breached": m.hqla_adequacy.breached,
            "numerator": m.hqla_adequacy.numerator,
            "denominator": m.hqla_adequacy.denominator,
        },
    ]


def _collect_metrics() -> dict:
    """汇总当前会话计量指标，供大模型智能分析使用。

    字段与 liqrisk_engine.llm_analysis.build_analysis_prompt 的输入契约一致。
    """
    m = _session["metrics"]
    cf_summary = _session["cashflow"].summary()
    stress_summary = _session["stress"].summary() if _session["stress"] else {}
    return {
        "lcr": _ratio_value(m.lcr.lcr),
        "lcr_threshold": m.lcr.threshold,
        "hqla": float(m.lcr.hqla),
        "outflow": float(m.lcr.outflow),
        "inflow_capped": float(m.lcr.inflow_capped),
        "nsfr": _ratio_value(m.nsfr.nsfr),
        "nsfr_threshold": m.nsfr.threshold,
        "liquidity_ratio": _ratio_value(m.liquidity_ratio.value),
        "liquidity_ratio_threshold": m.liquidity_ratio.threshold,
        "match_ratio": _ratio_value(m.match_ratio.value),
        "match_ratio_threshold": m.match_ratio.threshold,
        "hqla_adequacy": _ratio_value(m.hqla_adequacy.value),
        "n_alerts": int(len(m.alerts)),
        "first_negative_bucket": cf_summary["first_negative_bucket"],
        "worst_scenario": stress_summary.get("worst_scenario"),
        "worst_stressed_lcr": stress_summary.get("worst_stressed_lcr"),
        "worst_survival_days": stress_summary.get("worst_survival_days"),
    }


# ────────────────────────────────────────────────────────────────────────────
# 根路由与健康检查
# ────────────────────────────────────────────────────────────────────────────
@app.get("/")
def root():
    """GET / — 服务信息。"""
    return _json(
        {
            "service": "bank-liqrisk-kit",
            "title": "流动性风险计量 Web 演示 — FastAPI 后端",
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
    """GET /wiki — 业务逻辑方法论 Wiki（计算过程与结果展示）。"""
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
            "service": "bank-liqrisk-kit",
            "version": app.version,
            "engine_version": ENGINE_VERSION,
            "session_active": _session["sim"] is not None,
            "result_ready": _session["metrics"] is not None,
        }
    )


@app.get("/api/session")
def session_info():
    """GET /api/session — 当前会话状态。"""
    return _json(
        {
            "has_data": _session["sim"] is not None,
            "has_result": _session["metrics"] is not None,
            "has_stress": _session["stress"] is not None,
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
    """POST /api/simulate — 生成流动性风险模拟台账数据。

    请求 JSON:
        n_assets (int, 默认 150) — 资产台账笔数
        n_liabs (int, 默认 120) — 负债台账笔数（含权益）
        n_ob (int, 默认 30) — 表外业务笔数
        seed (int, 默认 42) — 随机种子
        asset_scale (float, 默认 5.0e10) — 资产总额量级（元）

    响应: success / summary / fx_rates / preview / market_data
    """
    body = await _read_json(request)

    n_assets = int(body.get("n_assets", DEFAULT_N_ASSETS))
    n_liabs = int(body.get("n_liabs", DEFAULT_N_LIABS))
    n_ob = int(body.get("n_ob", DEFAULT_N_OB))
    seed = int(body.get("seed", DEFAULT_SEED))
    asset_scale = float(body.get("asset_scale", DEFAULT_ASSET_SCALE))

    logger.info(
        "[simulate] n_assets=%s n_liabs=%s n_ob=%s seed=%s asset_scale=%s",
        n_assets,
        n_liabs,
        n_ob,
        seed,
        asset_scale,
    )

    try:
        config = LiqriskSimulationConfig(
            n_assets=n_assets,
            n_liabs=n_liabs,
            n_ob=n_ob,
            seed=seed,
            asset_scale=asset_scale,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=f"模拟参数非法：{exc}") from exc

    t0 = time.time()
    reset_session()
    try:
        sim = generate_liqrisk_data(config)
    except Exception as exc:  # noqa: BLE001
        logger.error("[simulate] failed: %s", exc, exc_info=True)
        raise HTTPException(status_code=500, detail="模拟数据生成失败，请检查参数后重试") from exc

    _session["sim"] = sim
    _session["config"].update(
        {
            "n_assets": n_assets,
            "n_liabs": n_liabs,
            "n_ob": n_ob,
            "seed": seed,
            "asset_scale": asset_scale,
        }
    )

    logger.info("[simulate] done in %.2fs", time.time() - t0)
    return _json(
        {
            "success": True,
            "summary": sim.summary(),
            "fx_rates": sim.fx_rates,
            "preview": {
                "assets": _df_records(sim.assets, 10),
                "liabilities": _df_records(sim.liabilities, 10),
                "off_balance": _df_records(sim.off_balance, 10),
            },
            "market_data": _df_records(sim.market_data),
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 全指标计量分析
# ────────────────────────────────────────────────────────────────────────────
@app.post("/api/analyze")
async def analyze(request: Request):
    """POST /api/analyze — 运行完整流动性风险计量闭环。

    前置条件：先调用 POST /api/simulate。

    请求 JSON:
        currency_scope (str, 默认 "all") — 币种口径（all=本外币合并折 CNY）

    响应: validate / cashflow / metrics / alerts / stress / charts /
          report_sections 等。
    """
    sim = _session["sim"]
    if sim is None:
        raise HTTPException(status_code=400, detail="请先生成模拟数据 POST /api/simulate")

    body = await _read_json(request)
    currency_scope = str(body.get("currency_scope", "all"))

    t0 = time.time()
    fx = sim.fx_rates
    try:
        # Step 2 — 数据校验与参数加载
        issues = validate_data(sim)
        params = load_params()

        # Step 3 — 现金流分桶（行为模型 + 多币种）
        cashflow = compute_cashflows(sim.assets, sim.liabilities, sim.off_balance, fx, params)

        # Step 4/5 — LCR / NSFR
        lcr = compute_lcr(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, currency_scope))
        nsfr = compute_nsfr(LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, currency_scope))

        # Step 6 — 全指标 + 告警
        metrics = compute_all_metrics(
            LedgerMetricInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, currency_scope)
        )

        # Step 7 — 压力测试（三类情景 × 三档压力 + 生存周期）
        stress = run_stress_test(
            StressTestInput(sim.assets, sim.liabilities, sim.off_balance, fx, params, cashflow=cashflow, lcr_result=lcr)
        )

        # Step 8 — 图表 / 报表 / 指标时序存储
        cash_rows = sim.assets[sim.assets["product_type"] == "现金"]
        # 与改动前口径保持一致：现金一律折 CNY 后与 HQLA 相减（本 PR 只消除空集崩溃，不改口径语义）
        cash_cny = fx_weighted_sum(cash_rows["book_amount"], cash_rows["currency"], fx, "all")
        chart_paths = generate_all_charts(
            ChartGenInput(
                cashflow=cashflow,
                metrics_list=[
                    {"name": "LCR", "value": _ratio_value(lcr.lcr), "threshold": lcr.threshold},
                    {"name": "NSFR", "value": _ratio_value(nsfr.nsfr), "threshold": nsfr.threshold},
                    {
                        "name": "流动性比例",
                        "value": _ratio_value(metrics.liquidity_ratio.value),
                        "threshold": metrics.liquidity_ratio.threshold,
                    },
                    {
                        "name": "流动性匹配率",
                        "value": _ratio_value(metrics.match_ratio.value),
                        "threshold": metrics.match_ratio.threshold,
                    },
                    {
                        "name": "HQLA充足率",
                        "value": _ratio_value(metrics.hqla_adequacy.value),
                        "threshold": metrics.hqla_adequacy.threshold,
                    },
                ],
                stress_df=stress.scenarios,
                baseline_lcr=lcr.lcr,
                buffer=max(lcr.hqla - cash_cny, 0.0),
                output_dir=OUTPUT_DIR,
            )
        )

        report_data = ReportData(
            cashflow=cashflow,
            metrics=metrics,
            stress=stress,
            whatif=None,
            data_summary=sim.summary(),
            validate_issues=issues,
        )
        md_path = export_markdown_report(report_data, os.path.join(OUTPUT_DIR, "liqrisk_report.md"))
        xlsx_path = export_excel(report_data, os.path.join(OUTPUT_DIR, "liqrisk_report.xlsx"))
        json_path = export_metrics_json(report_data, os.path.join(OUTPUT_DIR, "metrics.json"))
        csv_paths = export_results_csv(report_data, OUTPUT_DIR)
        data_paths = save_to_csv(sim, OUTPUT_DIR)
        db_path = os.path.join(OUTPUT_DIR, "liqrisk_history.db")
        save_metrics(db_path, metrics, scenario="baseline")

        with open(md_path, encoding="utf-8") as f:
            report_md = f.read()
        report_sections = build_report_sections(report_data)

    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001
        logger.error("[analyze] failed: %s", exc, exc_info=True)
        raise HTTPException(status_code=500, detail="计量分析失败，请检查日志") from exc

    # 保存会话
    _session.update(
        {
            "validate_issues": issues,
            "params": params,
            "cashflow": cashflow,
            "lcr": lcr,
            "nsfr": nsfr,
            "metrics": metrics,
            "stress": stress,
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
    _session["config"]["currency_scope"] = currency_scope

    logger.info(
        "[analyze] done in %.2fs: LCR=%s NSFR=%s 告警=%d 压力情景=%d",
        time.time() - t0,
        f"{lcr.lcr:.2%}" if lcr.lcr != float("inf") else "inf",
        f"{nsfr.nsfr:.2%}" if nsfr.nsfr != float("inf") else "inf",
        len(metrics.alerts),
        len(stress.details),
    )

    return _json(
        {
            "success": True,
            "param_version": params.param_version,
            "engine_version": ENGINE_VERSION,
            "regulation_ref": params.regulation_ref,
            "currency_scope": currency_scope,
            "buckets": params.bucket_names,
            "validate": {"passed": not issues, "issues": issues[:20]},
            "data_summary": sim.summary(),
            "cashflow": cashflow.summary(),
            "metrics": _metric_rows(metrics),
            "alerts": _df_records(metrics.alerts),
            "stress": stress.summary(),
            "charts": list(chart_paths.keys()),
            "report_sections": report_sections,
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 结果查询
# ────────────────────────────────────────────────────────────────────────────
def _require_result():
    if _session["metrics"] is None:
        raise HTTPException(status_code=400, detail="请先运行计量分析 POST /api/analyze")


@app.get("/api/metrics")
def metrics_info():
    """GET /api/metrics — 五大监管指标与告警。"""
    _require_result()
    m = _session["metrics"]
    return _json(
        {
            "success": True,
            "currency_scope": m.currency_scope,
            "param_version": m.lcr.param_version,
            "metrics": _metric_rows(m),
            "alerts": _df_records(m.alerts),
        }
    )


@app.get("/api/cashflows")
def cashflows_info():
    """GET /api/cashflows — 现金流分桶缺口表（合并 / 本币 / 外币 / 分币种）。"""
    _require_result()
    cf = _session["cashflow"]
    return _json(
        {
            "success": True,
            "param_version": cf.param_version,
            "summary": cf.summary(),
            "overall": _df_records(cf.overall, reset_index=True, index_name="bucket"),
            "domestic": _df_records(cf.domestic, reset_index=True, index_name="bucket"),
            "foreign": _df_records(cf.foreign, reset_index=True, index_name="bucket"),
            "by_currency": {
                ccy: _df_records(df, reset_index=True, index_name="bucket") for ccy, df in cf.by_currency.items()
            },
            "asset_profile": _df_records(cf.asset_profile, reset_index=True, index_name="bucket"),
            "liab_profile": _df_records(cf.liab_profile, reset_index=True, index_name="bucket"),
        }
    )


@app.get("/api/lcr")
def lcr_info():
    """GET /api/lcr — LCR 指标与分子分母明细。"""
    _require_result()
    lcr = _session["lcr"]
    return _json(
        {
            "success": True,
            "summary": lcr.summary(),
            "inflow_cap_applied": lcr.inflow_cap_applied,
            "hqla_detail": _df_records(lcr.hqla_detail),
            "outflow_detail": _df_records(lcr.outflow_detail),
            "inflow_detail": _df_records(lcr.inflow_detail),
            "currency_scope": lcr.currency_scope,
            "param_version": lcr.param_version,
        }
    )


@app.get("/api/nsfr")
def nsfr_info():
    """GET /api/nsfr — NSFR 指标与 ASF/RSF 明细。"""
    _require_result()
    nsfr = _session["nsfr"]
    return _json(
        {
            "success": True,
            "summary": nsfr.summary(),
            "asf_detail": _df_records(nsfr.asf_detail),
            "rsf_detail": _df_records(nsfr.rsf_detail),
            "currency_scope": nsfr.currency_scope,
            "param_version": nsfr.param_version,
        }
    )


@app.get("/api/stress")
def stress_info():
    """GET /api/stress — 压力测试结果（全情景 + 生存周期）。"""
    _require_result()
    st = _session["stress"]
    return _json(
        {
            "success": True,
            "summary": st.summary(),
            "baseline_lcr": _ratio_value(st.baseline_lcr),
            "baseline_survival_days": st.baseline_survival_days,
            "scenarios": _df_records(st.scenarios),
            "details": [d.summary() for d in st.details],
            "param_version": st.param_version,
        }
    )


@app.get("/api/history")
def history_info(indicator: str | None = None):
    """GET /api/history — 指标时序历史（SQLite），可选 ?indicator=指标名。"""
    db_path = os.path.join(OUTPUT_DIR, "liqrisk_history.db")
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
            type: add_bond / deposit_outflow / interbank_asset_maturity /
                  new_loan / pledge_bond
            amount: 金额（元）
            其余可选字段见 liqrisk_engine.whatif（hqla_level / deposit_type /
            remaining_days / counterparty 等）

    响应: actions / before / after / delta / alerts_after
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
        result = run_whatif(WhatIfInput(sim.assets, sim.liabilities, sim.off_balance, sim.fx_rates, params, actions))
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
            "alerts_after": _df_records(result.metrics_after.alerts),
        }
    )


# ────────────────────────────────────────────────────────────────────────────
# 图表与报表
# ────────────────────────────────────────────────────────────────────────────
_ALLOWED_CHARTS = ("gap_stacked", "metrics_bar", "stress_lcr", "survival_curve")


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
    调用大模型对流动性风险计量结果深度解读；未配置 MAAS_API_KEY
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
def download_data(table: str = "assets"):
    """GET /api/data/download?table=assets|liabilities|off_balance|market_data|all

    下载模拟台账数据（单表 CSV；table=all 返回四表 ZIP 打包）。
    """
    sim = _session["sim"]
    if sim is None:
        raise HTTPException(status_code=400, detail="请先生成模拟数据 POST /api/simulate")
    paths = save_to_csv(sim, OUTPUT_DIR)

    if table == "all":
        zip_path = os.path.join(OUTPUT_DIR, "liqrisk_simulated_data.zip")
        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zf:
            for path in paths.values():
                zf.write(path, os.path.basename(path))
        return FileResponse(zip_path, media_type="application/zip", filename="liqrisk_simulated_data.zip")
    if table not in paths:
        raise HTTPException(status_code=400, detail=f"table 取值：{'/'.join(list(paths) + ['all'])}")
    return FileResponse(paths[table], media_type="text/csv", filename=os.path.basename(paths[table]))


@app.get("/api/report/download")
def download_report():
    """GET /api/report/download — 下载 Markdown 分析报告。"""
    report_md = _session.get("report_md")
    if not report_md:
        raise HTTPException(status_code=400, detail="请先运行计量分析 POST /api/analyze")
    path = os.path.join(OUTPUT_DIR, "liqrisk_report.md")
    with open(path, "w", encoding="utf-8") as f:
        f.write(report_md)
    return FileResponse(path, media_type="text/markdown", filename="liqrisk_report.md")


@app.get("/api/excel/download")
def download_excel():
    """GET /api/excel/download — 下载 Excel 多 sheet 监管报表。"""
    report_data = _session.get("report_data")
    if report_data is None:
        raise HTTPException(status_code=400, detail="请先运行计量分析 POST /api/analyze")
    path = os.path.join(OUTPUT_DIR, "liqrisk_report.xlsx")
    if not os.path.exists(path):
        export_excel(report_data, path)
    return FileResponse(
        path,
        media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        filename="liqrisk_report.xlsx",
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
        "║   Open Liquidity Risk Kit — Web Demo               ║\n"
        "║   流动性风险计量 FastAPI 后端                        ║\n"
        f"║   API docs: {_banner_proto}://%s:%s/docs          ║\n"
        "╚══════════════════════════════════════════════════════╝",
        API_HOST,
        API_PORT,
    )
    uvicorn.run(app, host=API_HOST, port=API_PORT, log_level=LOG_LEVEL.lower())
