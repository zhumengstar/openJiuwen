"""市场风险计量看板 (Streamlit Dashboard) — 调用 FastAPI 后端展示市场风险计量全流程"""

import io
import os
import sys

# 确保可导入 dryrun/config.py（兼容从任意目录 `streamlit run` 启动）
# 追加到 sys.path 尾部，避免覆盖同名模块（G.PSL.03）
_DRYRUN_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if _DRYRUN_DIR not in sys.path:
    sys.path.append(_DRYRUN_DIR)

import pandas as pd
import requests
import streamlit as st
from config import (
    API_BASE_URL,
    DEFAULT_BANKING_SCALE,
    DEFAULT_N_BANKING,
    DEFAULT_N_TRADING,
    DEFAULT_SEED,
    DEFAULT_TRADING_SCALE,
)

st.set_page_config(
    page_title="市场风险计量看板",
    page_icon="📈",
    layout="wide",
)

API = API_BASE_URL.rstrip("/")
TIMEOUT = 300

# What-If 动作类型（与 mktrisk_engine.whatif.ACTION_LABELS 保持一致）
ACTION_LABELS = {
    "add_position": "新增头寸",
    "reduce_position": "调减头寸",
}

RISK_CATEGORY_FACTORS = {
    "利率": "RATE_5Y",
    "汇率": "FX_USD",
    "股票": "EQ_INDEX",
    "商品": "CMD_GOLD",
}

# What-If 前后对比指标
WF_METRICS = [
    ("var_10d", "10d-VaR"),
    ("svaR", "sVaR"),
    ("capital_im", "内部模型法资本"),
    ("exposure_interest_rate", "利率净敞口"),
    ("exposure_fx", "汇率净敞口"),
    ("exposure_equity", "股票净敞口"),
    ("exposure_commodity", "商品净敞口"),
]

EXPOSURE_CATEGORIES = [
    ("interest_rate", "利率"),
    ("fx", "汇率"),
    ("equity", "股票"),
    ("commodity", "商品"),
]


class ApiError(RuntimeError):
    """后端返回非 2xx 状态。"""


# ────────────────────────────────────────────────────────────────────────────
# API 客户端
# ────────────────────────────────────────────────────────────────────────────
def _raise_for(resp):
    try:
        detail = resp.json().get("detail")
    except Exception:  # noqa: BLE001
        detail = None
    raise ApiError(f"HTTP {resp.status_code}: {detail or resp.text[:300]}")


def api_get(path, params=None):
    resp = requests.get(API + path, params=params, timeout=TIMEOUT)
    if resp.status_code != 200:
        _raise_for(resp)
    return resp.json()


def api_post(path, payload=None):
    resp = requests.post(API + path, json=payload or {}, timeout=TIMEOUT)
    if resp.status_code != 200:
        _raise_for(resp)
    return resp.json()


def api_bytes(path, params=None):
    resp = requests.get(API + path, params=params, timeout=TIMEOUT)
    if resp.status_code != 200:
        _raise_for(resp)
    return resp.content


def try_call(fn, *args, **kwargs):
    """调用 API，失败时展示错误并返回 None。"""
    try:
        return fn(*args, **kwargs)
    except ApiError as call_exc:
        st.error(f"❌ 后端接口错误：{call_exc}")
    except requests.ConnectionError:
        st.error(
            f"❌ 无法连接后端 API（{API}）。请先启动 FastAPI 后端："
            "`python backend/app.py` 或运行 `start.ps1` / `start.sh`。"
        )
    except requests.Timeout:
        st.error("❌ 后端请求超时，请稍后重试。")
    except Exception as call_exc:  # noqa: BLE001
        st.error(f"❌ 请求失败：{call_exc}")
    return None


# ────────────────────────────────────────────────────────────────────────────
# 格式化工具
# ────────────────────────────────────────────────────────────────────────────
def fmt_yi(amount):
    """金额（元）→ 亿元文本。"""
    if amount is None:
        return "—"
    return f"{amount / 1e8:,.2f} 亿元"


def df_from_records(records):
    return pd.DataFrame(records) if records else pd.DataFrame()


def status_icon(status):
    """状态文本 → emoji。"""
    return {
        "超限": "🚨",
        "预警": "⚠️",
        "正常": "✅",
        "可接受": "✅",
        "模型不被接受": "🚨",
        "红区": "🚨",
        "—": "—",
    }.get(status, "ℹ️")


# ────────────────────────────────────────────────────────────────────────────
# 会话状态与缓存
# ────────────────────────────────────────────────────────────────────────────
if "simulate" not in st.session_state:
    st.session_state.simulate = None
if "analysis" not in st.session_state:
    st.session_state.analysis = None
if "whatif_result" not in st.session_state:
    st.session_state.whatif_result = None
if "whatif_actions" not in st.session_state:
    st.session_state.whatif_actions = []


def clear_result_cache():
    """模拟/分析后清除结果缓存，保证看板取到最新数据。"""
    st.session_state.analysis = None
    st.session_state.whatif_result = None
    for cache_getter in (get_exposures, get_irrbb, get_var, get_standard, get_stress, get_backtest, get_limits):
        cache_getter.clear()


@st.cache_data(ttl=600, show_spinner=False)
def get_exposures():
    return api_get("/api/exposures")


@st.cache_data(ttl=600, show_spinner=False)
def get_irrbb():
    return api_get("/api/irrbb")


@st.cache_data(ttl=600, show_spinner=False)
def get_var():
    return api_get("/api/var")


@st.cache_data(ttl=600, show_spinner=False)
def get_standard():
    return api_get("/api/standard")


@st.cache_data(ttl=600, show_spinner=False)
def get_stress():
    return api_get("/api/stress")


@st.cache_data(ttl=600, show_spinner=False)
def get_backtest():
    return api_get("/api/backtest")


@st.cache_data(ttl=600, show_spinner=False)
def get_limits():
    return api_get("/api/limits")


# ────────────────────────────────────────────────────────────────────────────
# 侧边栏：参数与操作
# ────────────────────────────────────────────────────────────────────────────
with st.sidebar:
    st.title("⚙️ 参数与操作")

    health = try_call(api_get, "/api/health")
    if health:
        st.success(f"后端 API 在线 · 引擎 {health.get('engine_version', '-')}")
        st.markdown(f"[📖 业务逻辑 Wiki（计算过程与结果）]({API}/wiki)")
    elif st.session_state.simulate is None and st.session_state.analysis is None:
        st.stop()

    st.subheader("① 模拟数据参数")
    n_trading = st.number_input("交易账户头寸笔数", min_value=10, max_value=5000, value=DEFAULT_N_TRADING, step=10)
    n_banking = st.number_input("银行账户头寸笔数", min_value=10, max_value=5000, value=DEFAULT_N_BANKING, step=10)
    seed = st.number_input("随机种子", min_value=0, max_value=100_000, value=DEFAULT_SEED, step=1)
    trading_scale_yi = st.number_input(
        "交易账户市值量级（亿元）", min_value=1.0, max_value=100_000.0, value=DEFAULT_TRADING_SCALE / 1e8, step=10.0
    )
    banking_scale_yi = st.number_input(
        "银行账户余额量级（亿元）", min_value=10.0, max_value=1_000_000.0, value=DEFAULT_BANKING_SCALE / 1e8, step=50.0
    )

    if st.button("🎲 生成模拟数据", use_container_width=True, type="primary"):
        with st.spinner("生成模拟台账与风险因子时序…"):
            r = try_call(
                api_post,
                "/api/simulate",
                {
                    "n_trading": int(n_trading),
                    "n_banking": int(n_banking),
                    "seed": int(seed),
                    "trading_scale": float(trading_scale_yi) * 1e8,
                    "banking_scale": float(banking_scale_yi) * 1e8,
                },
            )
        if r and r.get("success"):
            st.session_state.simulate = r
            clear_result_cache()
            st.rerun()

    st.divider()
    st.subheader("② 计量分析")
    if st.button("📊 运行计量分析", use_container_width=True, disabled=st.session_state.simulate is None):
        with st.spinner("运行敞口 / IRRBB / VaR / 标准法 / 压力 / 回测 / 限额…"):
            r = try_call(api_post, "/api/analyze", {})
        if r and r.get("success"):
            st.session_state.analysis = r
            st.session_state.whatif_result = None
            for getter in (get_exposures, get_irrbb, get_var, get_standard, get_stress, get_backtest, get_limits):
                getter.clear()
            st.rerun()

    if st.session_state.simulate:
        st.caption("✅ 模拟数据已生成")
    if st.session_state.analysis:
        st.caption("✅ 计量分析已完成")

    st.divider()
    st.caption("⚠️ 全部数据为模拟合成，监管系数为教学示意值，仅供学习演示。")


# ────────────────────────────────────────────────────────────────────────────
# 主区域
# ────────────────────────────────────────────────────────────────────────────
st.title("📈 市场风险计量看板")
st.caption(
    "对标市场风险资本计量框架：净敞口 / IRRBB / VaR / sVaR / 内部模型法资本 / "
    "标准法资本 / 压力测试 / VaR 回测 / 限额监测 / What-If 仿真"
)
st.warning(
    "⚠️ 本看板全部数据为随机合成模拟数据，监管系数为教学示意值，"
    "仅用于学习、研究、演示，不可直接用于银行生产合规与监管报送。"
)

sim = st.session_state.simulate
analysis = st.session_state.analysis

# ---- 数据概览 ----
if sim:
    s = sim["summary"]
    st.subheader("📋 模拟数据概览")
    c1, c2, c3, c4, c5 = st.columns(5)
    c1.metric("交易头寸", f"{s['n_trading']} 笔", fmt_yi(s["trading_mv_cny"]))
    c2.metric("银行头寸", f"{s['n_banking']} 笔", fmt_yi(s["banking_balance_cny"]))
    c3.metric("风险因子时序", f"{s['n_factor_days']} 天", f"{len(s['risk_factors'])} 个因子")
    c4.metric("计量基准日", s["as_of_date"])
    c5.metric("风险因子", " / ".join(f.replace("RATE_", "R-") for f in s["risk_factors"]))

if not analysis:
    st.info("👈 请在左侧面板依次点击「生成模拟数据」→「运行计量分析」。")
    if sim:
        preview = sim.get("preview") or {}
        tab_tr, tab_bk, tab_fr = st.tabs(["交易账户头寸（预览）", "银行账户头寸（预览）", "风险因子收益时序（尾部）"])
        with tab_tr:
            st.dataframe(df_from_records(preview.get("trading_positions")), use_container_width=True, hide_index=True)
        with tab_bk:
            st.dataframe(df_from_records(preview.get("banking_positions")), use_container_width=True, hide_index=True)
        with tab_fr:
            st.dataframe(df_from_records(preview.get("factor_returns")), use_container_width=True, hide_index=True)
        md = df_from_records(sim.get("market_data"))
        if not md.empty:
            st.markdown("**市场辅助数据（汇率）**")
            st.dataframe(md, use_container_width=True, hide_index=True)
    st.stop()

# ---- 指标卡片 ----
st.subheader("🎯 风险计量指标总览")
cards = analysis.get("cards") or []
row1 = st.columns(len(cards[:3]))
for col, card in zip(row1, cards[:3]):
    if card.get("value") is None:
        col.metric(card["name"], card.get("text") or "—")
    else:
        col.metric(card["name"], fmt_yi(card["value"]))
    col.caption(f"{status_icon(card.get('status', '—'))} {card.get('status', '—')}")
if len(cards) > 3:
    row2 = st.columns(len(cards[3:]))
    for col, card in zip(row2, cards[3:]):
        if card.get("value") is None:
            col.metric(card["name"], card.get("text") or "—")
        else:
            col.metric(card["name"], fmt_yi(card["value"]))
        col.caption(f"{status_icon(card.get('status', '—'))} {card.get('status', '—')}")

alerts = analysis.get("alerts") or []
if alerts:
    st.error("🚨 " + "；".join(alerts))
else:
    st.success("✅ VaR / 资本 / 限额 / 回测 / 压力均正常，无告警。")

# ---- 明细页签 ----
(tab_exp, tab_irrbb, tab_var, tab_std, tab_stress, tab_bt, tab_wi, tab_rpt) = st.tabs(
    [
        "📡 敞口",
        "🏦 IRRBB",
        "🎯 VaR 与资本",
        "🏛️ 标准法",
        "⛈️ 压力测试",
        "🛡️ 回测与限额",
        "🧪 What-If 仿真",
        "📄 报表与下载",
    ]
)

# ==== 敞口 ====
with tab_exp:
    exp = try_call(get_exposures)
    if exp:
        s = exp["summary"]
        cols = st.columns(4)
        for col, (key, label) in zip(cols, EXPOSURE_CATEGORIES):
            val = s.get(key, 0.0)
            col.metric(
                f"{label}净敞口",
                fmt_yi(val),
                delta="多头" if val > 0 else ("空头" if val < 0 else "轧平"),
                delta_color="normal",
            )
        d1, d2 = st.columns(2)
        with d1:
            st.markdown("**按风险类别的净敞口**")
            cat = df_from_records(exp["by_category"])
            if not cat.empty:
                st.dataframe(cat, use_container_width=True, hide_index=True)
            st.markdown("**多头 / 空头与净额**")
            st.dataframe(df_from_records(exp["long_short"]), use_container_width=True, hide_index=True)
        with d2:
            st.markdown("**按风险因子的净敞口明细**")
            st.dataframe(df_from_records(exp["by_factor"]), use_container_width=True, hide_index=True)

# ==== IRRBB ====
with tab_irrbb:
    irrbb = try_call(get_irrbb)
    if irrbb:
        s = irrbb["summary"]
        c1, c2, c3 = st.columns(3)
        c1.metric("NII 变动（净利息收益冲击）", fmt_yi(s["nii_impact"]))
        c2.metric("EVE 变动（经济价值冲击）", fmt_yi(s["eve_impact"]))
        c3.metric("NII / EVE 冲击幅度", f"{s['nii_shock_bp']:.0f} bp / {s['eve_shock_bp']:.0f} bp")
        st.caption(
            "教学简化口径：NII = Σ 桶缺口 × NII 冲击；"
            "EVE = Σ 桶缺口 × 折现权重 × EVE 冲击。"
            "资产（收息）为正、负债（付息）为负。"
        )
        gap = df_from_records(irrbb["gap_table"])
        if not gap.empty:
            st.dataframe(gap, use_container_width=True, hide_index=True)
        try:
            st.image(
                io.BytesIO(api_bytes("/api/charts/gap_bars")),
                caption="银行账户重定价缺口（IRRBB）",
                use_container_width=True,
            )
        except (ApiError, requests.RequestException) as exc:
            st.info(f"缺口图暂不可用：{exc}")

# ==== VaR 与资本 ====
with tab_var:
    v = try_call(get_var)
    if v:
        s = v["summary"]
        c1, c2, c3, c4, c5 = st.columns(5)
        c1.metric("监管口径 10d-VaR", fmt_yi(s["var_today"]))
        c2.metric("VaR 均值（60 日）", fmt_yi(s["var_avg"]))
        c3.metric("sVaR（压力风险价值）", fmt_yi(s["svar_today"]))
        c4.metric("sVaR 均值", fmt_yi(s["svar_avg"]))
        c5.metric("市场风险资本（内部模型法）", fmt_yi(s["capital"]))
        st.caption(
            f"置信水平 {s['confidence']:.0%} · 持有期 {s['holding_days']} 天 · "
            f"资本乘数 {s['multiplier']} × (max(VaR均值, 当日) + max(sVaR均值, 当日)) · "
            f"sVaR 压力窗口 {list(v['stress_window'])}"
        )

        st.markdown("**三方法 10d-VaR 对比**")
        rows = []
        for key, label in [
            ("parametric", "参数法（方差-协方差）"),
            ("historical", "历史模拟法"),
            ("montecarlo", "蒙特卡洛模拟"),
        ]:
            m = v[key]
            rows.append({"方法": label, "1d-VaR（元）": m["var_1d"], "10d-VaR（元）": m["var_10d"]})
        va_df = df_from_records(rows)
        va_df["1d-VaR（亿元）"] = va_df["1d-VaR（元）"] / 1e8
        va_df["10d-VaR（亿元）"] = va_df["10d-VaR（元）"] / 1e8
        st.dataframe(va_df[["方法", "1d-VaR（亿元）", "10d-VaR（亿元）"]], use_container_width=True, hide_index=True)

        im1, im2 = st.columns(2)
        with im1:
            try:
                st.image(
                    io.BytesIO(api_bytes("/api/charts/pnl_dist")),
                    caption="组合损益分布（标注 1d-VaR）",
                    use_container_width=True,
                )
            except (ApiError, requests.RequestException) as exc:
                st.info(f"损益分布图暂不可用：{exc}")
        with im2:
            try:
                st.image(
                    io.BytesIO(api_bytes("/api/charts/var_series")), caption="VaR 时序与损益", use_container_width=True
                )
            except (ApiError, requests.RequestException) as exc:
                st.info(f"VaR 时序图暂不可用：{exc}")

        st.markdown("**风险因子敞口权重（折 CNY，按 |敞口| 降序）**")
        wdf = df_from_records(v.get("weights"))
        if not wdf.empty:
            wdf["敞口（亿元）"] = wdf["exposure"] / 1e8
            st.dataframe(
                wdf[["factor", "敞口（亿元）"]].rename(columns={"factor": "风险因子"}),
                use_container_width=True,
                hide_index=True,
            )

# ==== 标准法 ====
with tab_std:
    std = try_call(get_standard)
    if std:
        s = std["summary"]
        c1, c2, c3, c4, c5 = st.columns(5)
        c1.metric("利率风险资本", fmt_yi(s["interest_rate"]))
        c2.metric("汇率风险资本", fmt_yi(s["fx"]))
        c3.metric("股票风险资本", fmt_yi(s["equity"]))
        c4.metric("商品风险资本", fmt_yi(s["commodity"]))
        c5.metric("标准法资本合计", fmt_yi(s["total"]))
        st.caption(
            "教学简化口径：利率=三区域期限加权+垂直/水平抵消；汇率=总净敞口×8%；"
            "股票=特定 4%×总额+一般 8%×净额；商品=15%×总额+3%×净额。"
        )
        det = df_from_records(std["detail"])
        if not det.empty:
            det["资本（亿元）"] = det["capital"] / 1e8
            st.dataframe(
                det[["risk_category", "资本（亿元）", "note"]].rename(
                    columns={"risk_category": "风险类别", "note": "口径说明"}
                ),
                use_container_width=True,
                hide_index=True,
            )
        irb = std.get("ir_breakdown") or {}
        if irb.get("zones"):
            st.markdown("**利率风险三区域明细**")
            zdf = df_from_records(irb["zones"])
            zdf["多头（亿元）"] = zdf["long"] / 1e8
            zdf["空头（亿元）"] = zdf["short"] / 1e8
            zdf["区域资本（亿元）"] = zdf["charge"] / 1e8
            st.dataframe(
                zdf[["zone", "多头（亿元）", "空头（亿元）", "residual", "weight", "区域资本（亿元）"]].rename(
                    columns={"zone": "区域", "residual": "剩余敞口（元）", "weight": "区域权重"}
                ),
                use_container_width=True,
                hide_index=True,
            )
            st.caption(
                f"垂直抵消保留 10% / 相邻区域水平抵消 40% / 跨区抵消 70%，"
                f"分散化扣减 {irb.get('diversification', 0):,.0f} 元。"
            )

# ==== 压力测试 ====
with tab_stress:
    stress = try_call(get_stress)
    if stress:
        s = stress["summary"]
        c1, c2, c3, c4 = st.columns(4)
        c1.metric("情景数", f"{s['n_scenarios']} 个")
        c2.metric("市值损失最大情景", s["worst_scenario"] or "—")
        c3.metric("最大市值损失", fmt_yi(s["worst_loss"]))
        c4.metric("击穿限额情景数", f"{s['n_breached']} 个")
        scen = df_from_records(stress["scenarios"])
        if not scen.empty:
            scen["ΔMV（亿元）"] = scen["delta_mv"] / 1e8
            scen["ΔNII（亿元）"] = scen["delta_nii"] / 1e8
            scen["ΔEVE（亿元）"] = scen["delta_eve"] / 1e8
            scen["资本增幅（亿元）"] = scen["capital_increase"] / 1e8
            scen["击穿限额"] = scen["limit_breached"].map({True: "🚨 是", False: "否"})
            st.dataframe(
                scen[
                    ["scenario", "type", "ΔMV（亿元）", "ΔNII（亿元）", "ΔEVE（亿元）", "资本增幅（亿元）", "击穿限额"]
                ].rename(columns={"scenario": "情景", "type": "类型"}),
                use_container_width=True,
                hide_index=True,
            )
        im1, im2 = st.columns(2)
        with im1:
            try:
                st.image(
                    io.BytesIO(api_bytes("/api/charts/stress_mv")),
                    caption="压力测试：组合市值变动",
                    use_container_width=True,
                )
            except (ApiError, requests.RequestException) as exc:
                st.info(f"压力图暂不可用：{exc}")
        with im2:
            try:
                st.image(
                    io.BytesIO(api_bytes("/api/charts/rate_curve")),
                    caption="收益率曲线：基期 vs 压力后（示意）",
                    use_container_width=True,
                )
            except (ApiError, requests.RequestException) as exc:
                st.info(f"曲线图暂不可用：{exc}")

# ==== 回测与限额 ====
with tab_bt:
    bt = try_call(get_backtest)
    lm = try_call(get_limits)
    if bt:
        s = bt["summary"]
        c1, c2, c3, c4 = st.columns(4)
        c1.metric("回测窗口", f"{s['horizon_days']} 日")
        c2.metric("突破次数", f"{s['n_exceptions']} 次", delta=f"频率 {s['exception_rate']:.2%}")
        c3.metric("监管分区", s["zone"], delta_color="inverse" if s["model_rejected"] else "normal")
        c4.metric(
            "附加资本乘数",
            f"+{s['plus_factor']:.2f}",
            delta="模型不被接受" if s["model_rejected"] else "可接受",
            delta_color="inverse" if s["model_rejected"] else "normal",
        )
        st.caption("回测口径：对比日实际损益与 1d-VaR 预测（前一日滚动历史模拟预测）。")
        with st.expander("逐日回测明细（尾部 60 行）"):
            det = df_from_records(bt.get("exceptions_tail"))
            if not det.empty:
                det["突破"] = det["exception"].map({True: "🚨 是", False: "否"})
                det["pnl（亿元）"] = det["pnl"] / 1e8
                det["var_1d（亿元）"] = det["var_1d"] / 1e8
                st.dataframe(
                    det[["date", "pnl（亿元）", "var_1d（亿元）", "突破"]].rename(columns={"date": "日期"}),
                    use_container_width=True,
                    hide_index=True,
                )
    if lm:
        s = lm["summary"]
        c1, c2, c3 = st.columns(3)
        c1.metric("限额项数", f"{s['n_limits']} 项")
        c2.metric("预警项数", f"{s['n_warnings']} 项")
        c3.metric("超限项数", f"{s['n_breaches']} 项")
        t = df_from_records(lm["table"])
        if not t.empty:
            t["当前值（亿元）"] = t["value"] / 1e8
            t["限额（亿元）"] = t["threshold"] / 1e8
            t["使用率"] = t["utilization"].map(lambda x: f"{x:.1%}")
            t["状态"] = t["status"].map(lambda x: f"{status_icon(x)} {x}")
            st.dataframe(
                t[["limit", "当前值（亿元）", "限额（亿元）", "使用率", "状态"]].rename(columns={"limit": "限额名称"}),
                use_container_width=True,
                hide_index=True,
            )
        if lm["alerts"]:
            st.error("🚨 超限告警：" + "、".join(a["limit"] for a in lm["alerts"]))
        else:
            st.success("✅ 无超限告警。")

# ==== What-If 仿真 ====
with tab_wi:
    st.markdown("模拟交易账户头寸变动对 VaR / sVaR / 资本 / 敞口的即时影响（事前分析）。金额单位：亿元。")
    fc1, fc2 = st.columns([1, 1])
    with fc1:
        action_type = st.selectbox("动作类型", list(ACTION_LABELS), format_func=lambda k: ACTION_LABELS[k])
        amount_yi = st.number_input("金额（亿元）", min_value=0.1, max_value=100_000.0, value=5.0, step=0.5)
    with fc2:
        extra = {}
        if action_type == "add_position":
            extra["risk_category"] = st.selectbox("风险类别", ["利率", "汇率", "股票", "商品"])
            extra["direction"] = 1 if st.radio("方向", ["多头", "空头"], horizontal=True) == "多头" else -1
            if extra["risk_category"] == "利率":
                extra["duration"] = float(st.number_input("久期（年）", 0.0, 20.0, 4.0, step=0.5))
        else:  # reduce_position
            basis = st.radio("调减方式", ["按风险类别", "按头寸 ID"], horizontal=True)
            if basis == "按风险类别":
                extra["risk_category"] = st.selectbox("风险类别", ["利率", "汇率", "股票", "商品"], key="rc_reduce")
            else:
                extra["position_id"] = st.text_input("头寸 ID（如 T_00000）", "T_00000")

    ac1, ac2 = st.columns(2)
    with ac1:
        if st.button("➕ 加入动作清单", use_container_width=True):
            action = {"type": action_type, "amount": float(amount_yi) * 1e8}
            action.update(extra)
            st.session_state.whatif_actions.append(action)
            st.rerun()
    with ac2:
        if st.button("🗑️ 清空动作清单", use_container_width=True, disabled=not st.session_state.whatif_actions):
            st.session_state.whatif_actions = []
            st.rerun()

    if st.session_state.whatif_actions:
        pending = df_from_records(
            [
                {
                    "动作": ACTION_LABELS.get(a["type"], a["type"]),
                    "金额（亿元）": a["amount"] / 1e8,
                    "参数": ", ".join(f"{k}={v}" for k, v in a.items() if k not in ("type", "amount")) or "—",
                }
                for a in st.session_state.whatif_actions
            ]
        )
        st.dataframe(pending, use_container_width=True, hide_index=True)

    if st.button("🚀 执行 What-If 仿真", type="primary", disabled=not st.session_state.whatif_actions):
        with st.spinner("执行 What-If 仿真（重算 VaR / 资本 / 限额）…"):
            r = try_call(api_post, "/api/whatif", {"actions": st.session_state.whatif_actions})
        if r and r.get("success"):
            st.session_state.whatif_result = r
            st.session_state.whatif_actions = []
            st.rerun()

    wf = st.session_state.whatif_result
    if wf:
        st.markdown("**仿真动作**：" + "；".join(wf["actions"]))
        compare_rows = []
        for key, label in WF_METRICS:
            before, after = wf["before"].get(key), wf["after"].get(key)
            delta = wf["delta"].get(key)
            compare_rows.append(
                {
                    "指标": label,
                    "动作前": fmt_yi(before),
                    "动作后": fmt_yi(after),
                    "变化": ("—" if delta is None else f"{delta / 1e8:+,.2f} 亿元"),
                }
            )
        st.dataframe(pd.DataFrame(compare_rows), use_container_width=True, hide_index=True)
        if wf.get("breached_after"):
            st.warning("🚨 动作后新增超限限额：" + "、".join(wf["breached_after"]))
        else:
            st.success("✅ 动作后各限额均正常。")

# ==== 报表与下载 ====
with tab_rpt:
    st.markdown("**报表文件下载**")
    d1, d2, d3 = st.columns(3)
    with d1:
        data = try_call(api_bytes, "/api/report/download")
        if data:
            st.download_button(
                "📄 下载 Markdown 报告",
                data,
                file_name="mktrisk_report.md",
                mime="text/markdown",
                use_container_width=True,
            )
    with d2:
        data = try_call(api_bytes, "/api/excel/download")
        if data:
            st.download_button(
                "📊 下载 Excel 计量报表",
                data,
                file_name="mktrisk_report.xlsx",
                mime="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                use_container_width=True,
            )
    with d3:
        data = try_call(api_bytes, "/api/data/download", params={"table": "all"})
        if data:
            st.download_button(
                "🗂️ 下载模拟数据（CSV 打包）",
                data,
                file_name="mktrisk_simulated_data.zip",
                mime="application/zip",
                use_container_width=True,
            )

    st.divider()
    st.markdown("**大模型智能分析**（未配置 `MAAS_API_KEY` 时自动回退内置规则建议）")
    if st.button("🤖 生成智能分析建议", type="primary"):
        with st.spinner("生成智能分析建议（调用大模型可能需要数十秒）…"):
            r = try_call(api_get, "/api/report/llm-analysis")
        if r and r.get("success"):
            st.session_state.llm_result = r
    if st.session_state.get("llm_result"):
        r = st.session_state.llm_result
        source = "大模型" if r.get("source") == "llm" else "内置规则建议"
        model = f"（{r['model']}）" if r.get("model") else ""
        st.caption(f"分析来源：{source}{model} · {r.get('word_count', 0)} 字")
        st.markdown(r["analysis"])

    st.divider()
    st.markdown("**结构化报表章节**")
    for sec in analysis.get("report_sections") or []:
        with st.expander(sec["title"]):
            if sec.get("rows"):
                st.dataframe(
                    df_from_records(
                        [{"项目": r[0], "值": r[1] if len(r) < 3 else " · ".join(map(str, r[1:]))} for r in sec["rows"]]
                    ),
                    use_container_width=True,
                    hide_index=True,
                )
            for table in sec.get("tables", []):
                st.markdown(f"*{table['caption']}*")
                tdf = df_from_records(table["rows"])
                if not tdf.empty and table.get("columns") and len(table["columns"]) == len(tdf.columns):
                    tdf.columns = table["columns"]
                st.dataframe(tdf, use_container_width=True, hide_index=True)
