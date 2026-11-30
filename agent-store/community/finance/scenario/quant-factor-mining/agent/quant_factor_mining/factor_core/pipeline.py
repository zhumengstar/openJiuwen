"""
本地因子挖掘流水线：合成面板 + 因子 exec + 简化回测。

不依赖 MCP / 远端 HTTP。默认 demo 面板；完整行情可后续扩展。
"""

from __future__ import annotations

import builtins
import json
import re
from datetime import datetime, timedelta, timezone
from typing import Any

import numpy as np

try:
    import pandas as pd
except ImportError:
    pd = None

from quant_factor_mining.factor_core.validate import sanitize_factor_code, validate_factor_code

_FACTOR_SAFE_BUILTIN_NAMES = (
    "abs",
    "all",
    "any",
    "bin",
    "bool",
    "chr",
    "dict",
    "divmod",
    "enumerate",
    "filter",
    "float",
    "frozenset",
    "hex",
    "int",
    "isinstance",
    "issubclass",
    "len",
    "list",
    "map",
    "max",
    "min",
    "next",
    "oct",
    "ord",
    "pow",
    "range",
    "repr",
    "reversed",
    "round",
    "set",
    "slice",
    "sorted",
    "str",
    "sum",
    "tuple",
    "zip",
    "ArithmeticError",
    "AssertionError",
    "Exception",
    "FloatingPointError",
    "IndexError",
    "KeyError",
    "TypeError",
    "ValueError",
    "ZeroDivisionError",
)

DEMO_FACTOR_CODE = "df['factor'] = df['close'].pct_change(5)"
DEMO_EXPLANATION = "演示模式：5 日收盘价收益率动量因子。"
DEMO_RISK = "演示数据为合成 OHLCV，不代表真实市场；输出不构成投资建议。"


def _factor_exec_globals() -> dict:
    safe = {}
    for name in _FACTOR_SAFE_BUILTIN_NAMES:
        if hasattr(builtins, name):
            safe[name] = getattr(builtins, name)
    return {"__builtins__": safe}


def parse_llm_json(text: str) -> dict | None:
    if not text or not isinstance(text, str):
        return None
    t = text.strip()
    t = re.sub(r"^```(?:json)?\s*", "", t, flags=re.IGNORECASE)
    t = re.sub(r"\s*```\s*$", "", t)
    m = re.search(r"\{[\s\S]*\}", t)
    if not m:
        return None
    try:
        return json.loads(m.group(0))
    except json.JSONDecodeError:
        return None


def generate_demo_panel(n_stocks: int = 30, n_days: int = 60) -> Any:
    if pd is None:
        raise RuntimeError("未安装 pandas")
    rng = np.random.RandomState(42)
    n_stocks = max(10, min(int(n_stocks or 30), 80))
    n_days = max(40, int(n_days or 60))
    end_dt = datetime.now(timezone.utc)
    dates = [(end_dt - timedelta(days=i)).strftime("%Y%m%d") for i in range(n_days - 1, -1, -1)]
    rows = []
    for i in range(n_stocks):
        ts_code = "DEMO%03d.SH" % i
        price = float(rng.uniform(8, 80))
        for d in dates:
            ret = float(rng.normal(0, 0.02))
            open_p = price
            close_p = max(0.5, price * (1.0 + ret))
            high_p = max(open_p, close_p) * (1.0 + abs(float(rng.normal(0, 0.005))))
            low_p = min(open_p, close_p) * (1.0 - abs(float(rng.normal(0, 0.005))))
            vol = float(rng.uniform(1e5, 5e6))
            rows.append(
                {
                    "trade_date": d,
                    "ts_code": ts_code,
                    "open": open_p,
                    "high": high_p,
                    "low": low_p,
                    "close": close_p,
                    "vol": vol,
                }
            )
            price = close_p
    return pd.DataFrame(rows)


def compute_factor_per_stock(panel: Any, factor_code: str) -> tuple[Any | None, str | None]:
    if pd is None:
        return None, "未安装 pandas"
    err = validate_factor_code(factor_code)
    if err:
        return None, err
    code = sanitize_factor_code(factor_code)
    out_rows = []

    def one_group(g):
        g = g.sort_values("trade_date").reset_index(drop=True)
        df = g[["open", "high", "low", "close", "vol"]].copy()
        df.rename(columns={"vol": "volume"}, inplace=True)
        for col in ("open", "high", "low", "close", "volume"):
            df[col] = pd.to_numeric(df[col], errors="coerce")
        local_ns = {"df": df, "pd": pd, "np": np}
        try:
            exec(code, _factor_exec_globals(), local_ns)  # noqa: S102 — 受 validate 约束的沙箱 exec
        except Exception as e:
            raise ValueError("因子代码执行失败: %s" % str(e)[:200]) from e
        df_out = local_ns.get("df")
        if df_out is None or "factor" not in df_out.columns:
            raise ValueError('因子代码必须为 df 赋值列 df["factor"]')
        fac = pd.to_numeric(df_out["factor"], errors="coerce")
        out = g.copy()
        out["factor"] = fac.values
        return out

    for _, g in panel.groupby("ts_code"):
        try:
            out_rows.append(one_group(g))
        except ValueError as e:
            return None, str(e)
    return pd.concat(out_rows, ignore_index=True), None


def long_short_backtest(panel_with_factor: Any) -> tuple[dict | None, str | None]:
    if pd is None:
        return None, "未安装 pandas"
    df = panel_with_factor.dropna(subset=["factor", "close"]).copy()
    df = df.sort_values(["trade_date", "ts_code"])
    dates = sorted(df["trade_date"].unique())
    df["ret_fwd"] = df.groupby("ts_code")["close"].transform(lambda x: x.shift(-1) / x - 1)
    daily_rets = []
    for d in dates:
        day = df[df["trade_date"] == d].dropna(subset=["factor", "ret_fwd"])
        if len(day) < 10:
            continue
        day = day.sort_values("factor")
        k = max(1, len(day) // 5)
        r_l = day.head(k)["ret_fwd"].mean()
        r_h = day.tail(k)["ret_fwd"].mean()
        if pd.isna(r_l) or pd.isna(r_h):
            continue
        daily_rets.append({"trade_date": d, "ls_ret": float(r_h - r_l)})
    if len(daily_rets) < 5:
        return None, "有效回测交易日过少"
    dr = pd.DataFrame(daily_rets)
    dr["equity"] = (1 + dr["ls_ret"]).cumprod()
    total_ret = float(dr["equity"].iloc[-1] - 1)
    mu = dr["ls_ret"].mean()
    sig = dr["ls_ret"].std()
    sharpe = float((mu / sig) * np.sqrt(252)) if sig and sig > 1e-12 else 0.0
    cummax = dr["equity"].cummax()
    dd = (dr["equity"] / cummax - 1).min()
    max_dd = float(abs(dd)) if pd.notna(dd) else 0.0
    curve = [{"date": r["trade_date"], "equity": float(r["equity"])} for _, r in dr.iterrows()]
    return {
        "total_return": total_ret,
        "sharpe": sharpe,
        "max_drawdown": max_dd,
        "equity_curve": curve,
    }, None


def run_local_pipeline(
    *,
    factor_code: str,
    factor_explanation: str = "",
    risk_reminder: str = "",
    prompt: str = "",
    n_stocks: int = 30,
    n_days: int = 60,
) -> dict[str, Any]:
    """在本地合成面板上执行因子并做截面多空回测。"""
    if pd is None:
        return {"code": 500, "message": "未安装 pandas，无法运行因子挖掘"}
    err = validate_factor_code(factor_code)
    if err:
        return {"code": 400, "message": err}
    try:
        panel = generate_demo_panel(n_stocks=n_stocks, n_days=n_days)
    except Exception as e:
        return {"code": 500, "message": str(e)[:200]}
    panel_f, err = compute_factor_per_stock(panel, factor_code)
    if err:
        return {"code": 500, "message": err}
    bt, err = long_short_backtest(panel_f)
    if err:
        return {"code": 500, "message": err}
    return {
        "code": 200,
        "message": "ok",
        "data": {
            "prompt": prompt,
            "factor_code": factor_code,
            "factor_explanation": factor_explanation,
            "risk_reminder": risk_reminder,
            "universe": "演示合成面板（%d 只）" % n_stocks,
            "demo": True,
            "metrics": {
                "total_return": bt["total_return"],
                "sharpe": bt["sharpe"],
                "max_drawdown": bt["max_drawdown"],
            },
            "equity_curve": bt["equity_curve"],
            "backtest_mode": "long_short",
            "backtest_mode_label": "截面多空分层（Long-Short）",
        },
    }
