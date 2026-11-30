"""
流动性风险计量看板 (Streamlit Dashboard)
========================================

调用 FastAPI 后端（backend/app.py）展示流动性风险计量全流程：
    模拟数据 → 现金流分桶 → LCR / NSFR / 辅助指标 → 压力测试
    → What-If 仿真 → 智能分析 → 报表下载

启动方式（自动由 start.ps1 / start.sh 执行）：
    python -m streamlit run frontend/dashboard.py

⚠️ 全部数据为随机合成模拟数据，监管系数为教学示意值，仅供学习演示。
"""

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
    DEFAULT_ASSET_SCALE,
    DEFAULT_N_ASSETS,
    DEFAULT_N_LIABS,
    DEFAULT_N_OB,
    DEFAULT_SEED,
)

st.set_page_config(
    page_title="流动性风险计量看板",
    page_icon="🏦",
    layout="wide",
)

API = API_BASE_URL.rstrip("/")
TIMEOUT = 300

# What-If 动作类型（与 liqrisk_engine.whatif.ACTION_LABELS 保持一致）
ACTION_LABELS = {
    "add_bond": "新增债券投资",
    "deposit_outflow": "存款流失",
    "interbank_asset_maturity": "同业资产到期",
    "new_loan": "新增贷款投放",
    "pledge_bond": "债券质押",
}

METRIC_KEYS = {
    "lcr": "流动性覆盖率",
    "nsfr": "净稳定资金比例",
    "liquidity_ratio": "流动性比例",
    "match_ratio": "流动性匹配率",
    "hqla_adequacy": "优质流动性资产充足率",
}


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
def fmt_pct(v):
    """比例 → 百分比文本；None 表示无穷大。"""
    if v is None:
        return "∞"
    return f"{v * 100:.2f}%"


def fmt_yi(v):
    """金额（元）→ 亿元文本。"""
    if v is None:
        return "—"
    return f"{v / 1e8:,.2f} 亿元"


def df_from_records(records):
    return pd.DataFrame(records) if records else pd.DataFrame()


# ────────────────────────────────────────────────────────────────────────────
# 会话状态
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
    get_cashflows.clear()
    get_lcr.clear()
    get_nsfr.clear()
    get_stress.clear()
    get_metrics.clear()


@st.cache_data(ttl=600, show_spinner=False)
def get_cashflows():
    return api_get("/api/cashflows")


@st.cache_data(ttl=600, show_spinner=False)
def get_lcr():
    return api_get("/api/lcr")


@st.cache_data(ttl=600, show_spinner=False)
def get_nsfr():
    return api_get("/api/nsfr")


@st.cache_data(ttl=600, show_spinner=False)
def get_stress():
    return api_get("/api/stress")


@st.cache_data(ttl=600, show_spinner=False)
def get_metrics():
    return api_get("/api/metrics")


# ────────────────────────────────────────────────────────────────────────────
# 侧边栏：参数与操作
# ────────────────────────────────────────────────────────────────────────────
with st.sidebar:
    st.title("⚙️ 参数与操作")

    health = try_call(api_get, "/api/health")
    if health:
        st.success(f"后端 API 在线 · 引擎 {health.get('engine_version', '-')}")
        st.markdown(f"[📖 业务逻辑 Wiki（计算过程与结果）]({API_BASE_URL}/wiki)")
    elif st.session_state.simulate is None and st.session_state.analysis is None:
        st.stop()

    st.subheader("① 模拟数据参数")
    n_assets = st.number_input("资产台账笔数", min_value=10, max_value=5000, value=DEFAULT_N_ASSETS, step=10)
    n_liabs = st.number_input("负债台账笔数（含权益）", min_value=10, max_value=5000, value=DEFAULT_N_LIABS, step=10)
    n_ob = st.number_input("表外业务笔数", min_value=0, max_value=1000, value=DEFAULT_N_OB, step=5)
    seed = st.number_input("随机种子", min_value=0, max_value=10_000, value=DEFAULT_SEED, step=1)
    asset_scale = st.number_input(
        "资产总额量级（亿元）", min_value=10.0, max_value=100_000.0, value=DEFAULT_ASSET_SCALE / 1e8, step=50.0
    )

    if st.button("🎲 生成模拟数据", use_container_width=True, type="primary"):
        with st.spinner("生成模拟台账数据…"):
            r = try_call(
                api_post,
                "/api/simulate",
                {
                    "n_assets": int(n_assets),
                    "n_liabs": int(n_liabs),
                    "n_ob": int(n_ob),
                    "seed": int(seed),
                    "asset_scale": float(asset_scale) * 1e8,
                },
            )
        if r and r.get("success"):
            st.session_state.simulate = r
            clear_result_cache()
            st.rerun()

    st.divider()
    st.subheader("② 计量分析")
    if st.button("📊 运行计量分析", use_container_width=True, disabled=st.session_state.simulate is None):
        with st.spinner("运行现金流分桶 / LCR / NSFR / 压力测试…"):
            r = try_call(api_post, "/api/analyze", {})
        if r and r.get("success"):
            st.session_state.analysis = r
            st.session_state.whatif_result = None
            get_cashflows.clear()
            get_lcr.clear()
            get_nsfr.clear()
            get_stress.clear()
            get_metrics.clear()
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
st.title("🏦 流动性风险计量看板")
st.caption(
    "对标《商业银行流动性风险管理办法》框架：LCR / NSFR / 流动性比例 / "
    "流动性匹配率 / 优质流动性资产充足率 · 压力测试 · What-If 仿真"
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
    c1.metric("资产", f"{s['n_assets']} 笔", fmt_yi(s["total_assets_cny"]))
    c2.metric("负债+权益", f"{s['n_liabilities']} 笔", fmt_yi(s["total_liabilities_cny"]))
    c3.metric("表外业务", f"{s['n_off_balance']} 笔", fmt_yi(s["off_balance_notional_cny"]))
    c4.metric("计量基准日", s["as_of_date"])
    c5.metric("币种", "/".join(s["currencies"]))

if not analysis:
    st.info("👈 请在左侧面板依次点击「生成模拟数据」→「运行计量分析」。")
    if sim:
        preview = sim.get("preview") or {}
        tab_a, tab_l, tab_o = st.tabs(["资产台账（预览）", "负债台账（预览）", "表外业务（预览）"])
        with tab_a:
            st.dataframe(df_from_records(preview.get("assets")), use_container_width=True, hide_index=True)
        with tab_l:
            st.dataframe(df_from_records(preview.get("liabilities")), use_container_width=True, hide_index=True)
        with tab_o:
            st.dataframe(df_from_records(preview.get("off_balance")), use_container_width=True, hide_index=True)
    st.stop()

# ---- 监管指标卡片 ----
st.subheader("🎯 监管指标总览")
metric_rows = analysis.get("metrics") or []
cols = st.columns(len(metric_rows)) if metric_rows else []
for col, m in zip(cols, metric_rows):
    status = "告警" if m["breached"] else "正常"
    col.metric(
        m["name"],
        fmt_pct(m["value"]),
        delta=f"{'🚨' if m['breached'] else '✅'} {status}",
        delta_color="inverse" if m["breached"] else "normal",
    )
    col.caption(f"监管阈值 ≥ {fmt_pct(m['threshold'])}")

alerts = analysis.get("alerts") or []
if alerts:
    st.error(f"🚨 共 {len(alerts)} 项指标低于监管阈值：" + "、".join(a["indicator"] for a in alerts))
else:
    st.success("✅ 全部指标达标，无告警。")

# ---- 明细页签 ----
tab_cf, tab_lcr, tab_nsfr, tab_aux, tab_stress, tab_whatif, tab_llm, tab_rpt = st.tabs(
    ["💧 现金流缺口", "🛡️ LCR", "🏗️ NSFR", "📐 辅助指标", "⛈️ 压力测试", "🧪 What-If 仿真", "🤖 智能分析", "📄 报表与下载"]
)

# ==== 现金流分桶 ====
with tab_cf:
    cf = try_call(get_cashflows)
    if cf:
        cs = cf["summary"]
        c1, c2, c3, c4 = st.columns(4)
        c1.metric("现金流入合计", fmt_yi(cs["total_inflow"]))
        c2.metric("现金流出合计", fmt_yi(cs["total_outflow"]))
        c3.metric("最低累计缺口", fmt_yi(cs["min_cumulative_gap"]))
        c4.metric("累计缺口首次转负", cs["first_negative_bucket"] or "无")

        scope = st.radio("口径", ["本外币合并", "本币（CNY）", "外币（折 CNY）"], horizontal=True)
        scope_key = {"本外币合并": "overall", "本币（CNY）": "domestic", "外币（折 CNY）": "foreign"}[scope]
        st.dataframe(df_from_records(cf[scope_key]).set_index("bucket"), use_container_width=True)

        img_col1, img_col2 = st.columns(2)
        with img_col1:
            try:
                st.image(
                    io.BytesIO(api_bytes("/api/charts/gap_stacked")),
                    caption="资产负债到期缺口堆叠图",
                    use_container_width=True,
                )
            except (ApiError, requests.RequestException) as exc:
                st.info(f"缺口图暂不可用：{exc}")
        with img_col2:
            try:
                st.image(
                    io.BytesIO(api_bytes("/api/charts/survival_curve")),
                    caption="生存曲线（流动性缓冲 + 累计缺口）",
                    use_container_width=True,
                )
            except (ApiError, requests.RequestException) as exc:
                st.info(f"生存曲线暂不可用：{exc}")

        with st.expander("分币种缺口表"):
            for ccy, rows in (cf.get("by_currency") or {}).items():
                st.markdown(f"**{ccy}**")
                st.dataframe(df_from_records(rows).set_index("bucket"), use_container_width=True)

# ==== LCR ====
with tab_lcr:
    lcr = try_call(get_lcr)
    if lcr:
        s = lcr["summary"]
        c1, c2, c3, c4 = st.columns(4)
        c1.metric(
            "LCR",
            fmt_pct(s["lcr"]),
            delta="告警" if s["breached"] else "正常",
            delta_color="inverse" if s["breached"] else "normal",
        )
        c2.metric("HQLA（分子）", fmt_yi(s["hqla"]))
        c3.metric("NCOF（分母）", fmt_yi(s["ncof"]))
        c4.metric("75% 流入封顶", "已触发" if lcr["inflow_cap_applied"] else "未触发")
        st.caption(
            f"监管阈值 ≥ {fmt_pct(s['threshold'])} · "
            f"30 天流出 {fmt_yi(s['outflow'])}，"
            f"流入（封顶后）{fmt_yi(s['inflow_capped'])}"
        )

        st.markdown("**HQLA 分层明细（剔除已质押，执行上限扣减）**")
        st.dataframe(df_from_records(lcr["hqla_detail"]), use_container_width=True, hide_index=True)
        d1, d2 = st.columns(2)
        with d1:
            st.markdown("**现金流出明细**")
            st.dataframe(df_from_records(lcr["outflow_detail"]), use_container_width=True, hide_index=True)
        with d2:
            st.markdown("**现金流入明细**")
            st.dataframe(df_from_records(lcr["inflow_detail"]), use_container_width=True, hide_index=True)

# ==== NSFR ====
with tab_nsfr:
    nsfr = try_call(get_nsfr)
    if nsfr:
        s = nsfr["summary"]
        c1, c2, c3 = st.columns(3)
        c1.metric(
            "NSFR",
            fmt_pct(s["nsfr"]),
            delta="告警" if s["breached"] else "正常",
            delta_color="inverse" if s["breached"] else "normal",
        )
        c2.metric("可用稳定资金 ASF（分子）", fmt_yi(s["asf"]))
        c3.metric("所需稳定资金 RSF（分母）", fmt_yi(s["rsf"]))
        st.caption(f"监管阈值 ≥ {fmt_pct(s['threshold'])}")

        d1, d2 = st.columns(2)
        with d1:
            st.markdown("**ASF 明细（负债 + 权益）**")
            st.dataframe(df_from_records(nsfr["asf_detail"]), use_container_width=True, hide_index=True)
        with d2:
            st.markdown("**RSF 明细（资产 + 表外）**")
            st.dataframe(df_from_records(nsfr["rsf_detail"]), use_container_width=True, hide_index=True)

# ==== 辅助指标与告警 ====
with tab_aux:
    m = try_call(get_metrics)
    if m:
        aux_df = df_from_records(m["metrics"])
        if not aux_df.empty:
            aux_df["状态"] = aux_df["breached"].map({True: "🚨 告警", False: "✅ 正常"})
            aux_df["值"] = aux_df["value"].map(fmt_pct)
            aux_df["监管阈值"] = aux_df["threshold"].map(fmt_pct)
            aux_df["分子（元）"] = aux_df["numerator"].map(lambda v: f"{v:,.0f}" if v is not None else "—")
            aux_df["分母（元）"] = aux_df["denominator"].map(lambda v: f"{v:,.0f}" if v is not None else "—")
            st.dataframe(
                aux_df[["name", "值", "监管阈值", "状态", "分子（元）", "分母（元）"]].rename(columns={"name": "指标"}),
                use_container_width=True,
                hide_index=True,
            )
        st.markdown("**告警明细**")
        if m["alerts"]:
            st.dataframe(df_from_records(m["alerts"]), use_container_width=True, hide_index=True)
        else:
            st.success("无告警。")
        try:
            st.image(
                io.BytesIO(api_bytes("/api/charts/metrics_bar")),
                caption="监管指标 vs 监管阈值",
                use_container_width=True,
            )
        except (ApiError, requests.RequestException) as exc:
            st.info(f"指标图暂不可用：{exc}")

# ==== 压力测试 ====
with tab_stress:
    stress = try_call(get_stress)
    if stress:
        s = stress["summary"]
        c1, c2, c3, c4 = st.columns(4)
        c1.metric("基期 LCR", fmt_pct(s["baseline_lcr"]))
        c2.metric(
            "基期生存周期",
            f"{s['baseline_survival_days']} 天" if s["baseline_survival_days"] is not None else "全桶存活",
        )
        c3.metric(
            "最不利情景", s["worst_scenario"] or "—", delta=fmt_pct(s["worst_stressed_lcr"]), delta_color="inverse"
        )
        c4.metric(
            "最不利生存周期", f"{s['worst_survival_days']} 天" if s["worst_survival_days"] is not None else "全桶存活"
        )

        scen_df = df_from_records(stress["scenarios"])
        if not scen_df.empty:
            scen_df["stressed_lcr"] = scen_df["stressed_lcr"].map(fmt_pct)
            scen_df["baseline_lcr"] = scen_df["baseline_lcr"].map(fmt_pct)
            scen_df["survival_days"] = scen_df["survival_days"].map(
                lambda v: "全桶存活" if v is None else f"{v:.0f} 天"
            )
            st.dataframe(
                scen_df.rename(
                    columns={
                        "severity": "压力等级",
                        "scenario_type": "情景类型",
                        "baseline_lcr": "基期 LCR",
                        "stressed_hqla": "压力后 HQLA（元）",
                        "stressed_outflow": "压力后流出（元）",
                        "stressed_ncof": "压力后 NCOF（元）",
                        "stressed_lcr": "压力后 LCR",
                        "lcr_change": "LCR 变化",
                        "survival_days": "生存周期",
                        "breached": "是否告警",
                    }
                ),
                use_container_width=True,
                hide_index=True,
            )
        try:
            st.image(
                io.BytesIO(api_bytes("/api/charts/stress_lcr")),
                caption="各情景压力后 LCR vs 基期",
                use_container_width=True,
            )
        except (ApiError, requests.RequestException) as exc:
            st.info(f"压力图暂不可用：{exc}")

# ==== What-If 仿真 ====
with tab_whatif:
    st.markdown("模拟业务变动对监管指标的即时影响（事前分析）。金额单位：亿元。")

    fc1, fc2 = st.columns([1, 1])
    with fc1:
        action_type = st.selectbox("动作类型", list(ACTION_LABELS), format_func=lambda k: ACTION_LABELS[k])
        amount_yi = st.number_input("金额（亿元）", min_value=0.1, max_value=10_000.0, value=5.0, step=0.5)
    with fc2:
        extra = {}
        if action_type == "add_bond":
            extra["hqla_level"] = st.selectbox("HQLA 分级", ["一级", "2A", "2B"])
            extra["remaining_days"] = int(st.number_input("剩余期限（天）", 1, 3650, 730, step=30))
        elif action_type == "deposit_outflow":
            extra["deposit_type"] = st.radio(
                "存款类型",
                ["retail", "corporate"],
                format_func=lambda k: {"retail": "零售存款", "corporate": "对公存款"}[k],
                horizontal=True,
            )
        elif action_type == "new_loan":
            extra["remaining_days"] = int(st.number_input("贷款期限（天）", 1, 3650, 365, step=30))
            extra["counterparty"] = st.selectbox("交易对手", ["对公", "零售"])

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
        with st.spinner("执行 What-If 仿真…"):
            r = try_call(api_post, "/api/whatif", {"actions": st.session_state.whatif_actions})
        if r and r.get("success"):
            st.session_state.whatif_result = r
            st.session_state.whatif_actions = []
            st.rerun()

    wf = st.session_state.whatif_result
    if wf:
        st.markdown("**仿真动作**：" + "；".join(wf["actions"]))
        compare_rows = []
        for key, label in METRIC_KEYS.items():
            before, after = wf["before"].get(key), wf["after"].get(key)
            delta = wf["delta"].get(key)
            compare_rows.append(
                {
                    "指标": label,
                    "动作前": fmt_pct(before),
                    "动作后": fmt_pct(after),
                    "变化": ("—" if delta is None else f"{delta * 100:+.2f} pp"),
                }
            )
        st.dataframe(pd.DataFrame(compare_rows), use_container_width=True, hide_index=True)
        if wf.get("alerts_after"):
            st.warning("🚨 动作后新增告警：" + "、".join(a["indicator"] for a in wf["alerts_after"]))
        else:
            st.success("✅ 动作后无告警指标。")

# ==== 智能分析 ====
with tab_llm:
    st.markdown("调用大模型对计量结果进行深度解读；未配置 `MAAS_API_KEY` 时自动回退内置规则建议。")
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
                file_name="liqrisk_report.md",
                mime="text/markdown",
                use_container_width=True,
            )
    with d2:
        data = try_call(api_bytes, "/api/excel/download")
        if data:
            st.download_button(
                "📊 下载 Excel 监管报表",
                data,
                file_name="liqrisk_report.xlsx",
                mime="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                use_container_width=True,
            )
    with d3:
        data = try_call(api_bytes, "/api/data/download", params={"table": "all"})
        if data:
            st.download_button(
                "🗂️ 下载模拟数据（CSV 打包）",
                data,
                file_name="liqrisk_simulated_data.zip",
                mime="application/zip",
                use_container_width=True,
            )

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
