"""
因子挖掘主流程：结构化 Prompt → MaaS → 解析 JSON → 执行 factor_code → 回测 → 可选持久化任务。
"""

from __future__ import annotations

import ast
import builtins
import json
import logging
import re
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

import numpy as np

try:
    import pandas as pd
except ImportError:
    pd = None

try:
    from api import tushare_api
except ImportError:
    try:
        from backend.api import tushare_api
    except ImportError:
        import tushare_api  # type: ignore

try:
    from factor_mining import storage
    from factor_mining.maas_client import chat_completion
    from factor_mining.prompts import SYSTEM_PROMPT, build_user_message
except ImportError:
    try:
        from backend.factor_mining import storage
        from backend.factor_mining.maas_client import chat_completion
        from backend.factor_mining.prompts import SYSTEM_PROMPT, build_user_message
    except ImportError:
        from systems.factor_mining import storage
        from systems.factor_mining.maas_client import chat_completion
        from systems.factor_mining.prompts import SYSTEM_PROMPT, build_user_message

try:
    from config import FACTOR_DEMO_MODE as _CFG_DEMO_MODE
except ImportError:
    import os as _os

    _CFG_DEMO_MODE = (_os.getenv("FACTOR_DEMO_MODE") or "").strip() in ("1", "true", "yes")

_logger = logging.getLogger(__name__)


DEMO_FACTOR_CODE = "df['factor'] = df['close'].pct_change(5)"
DEMO_EXPLANATION = "演示模式：5日收盘价收益率动量因子，用于 CI/E2E 无 Token 回测。"
DEMO_RISK = "演示数据为随机生成的合成 OHLCV，不代表真实市场；仅供接口联调与回测链路验证。"

MAX_STOCKS = 48
MIN_TRADE_DAYS = 40
DEFAULT_LOOKBACK_DAYS = 220
STOCK_NAME_CACHE_TTL_SECONDS = 6 * 60 * 60
_STOCK_NAME_CACHE = {}
_STOCK_NAME_CACHE_TS = 0.0

# exec(..., {'__builtins__': {}}, ...) 会禁用所有内置函数；因子代码常用 abs/min/max 等，需白名单注入。
# 不含 type/hash，降低沙箱逃逸面。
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


def _factor_exec_globals():
    safe = {}
    for name in _FACTOR_SAFE_BUILTIN_NAMES:
        if hasattr(builtins, name):
            safe[name] = getattr(builtins, name)
    return {"__builtins__": safe}


def _pool_index_code(pool_id):
    pid = (pool_id or "").strip()
    ic = storage.get_pool_index_code(pid)
    return ic or "DEMO000.SH"


def _pool_display_name(pool_id):
    pid = (pool_id or "").strip()
    p = storage.get_pool(pid)
    if p:
        return (p.get("name") or "").strip() or pid
    return "未知标的池"


def _benchmark_name_for_pool(pool_id):
    """基准曲线图例名称。"""
    pid = (pool_id or "").strip()
    ic = _pool_index_code(pid)
    p = storage.get_pool(pid)
    if p:
        return "%s（%s）" % ((p.get("name") or pid), ic)
    return "沪深300（%s）" % ic


def _stock_name_map_for_codes(ts_codes):
    """按 ts_code 返回股票简称映射（带进程内缓存）。"""
    global _STOCK_NAME_CACHE, _STOCK_NAME_CACHE_TS
    targets = {str(c or "").strip() for c in (ts_codes or []) if str(c or "").strip()}
    if not targets:
        return {}

    now = time.time()
    if (not _STOCK_NAME_CACHE) or (now - float(_STOCK_NAME_CACHE_TS or 0.0) > STOCK_NAME_CACHE_TTL_SECONDS):
        rows = tushare_api.fetch_stock_list() or []
        name_map = {}
        for row in rows:
            code = str((row or {}).get("ts_code") or "").strip()
            nm = str((row or {}).get("name") or "").strip()
            if code and nm:
                name_map[code] = nm
        _STOCK_NAME_CACHE = name_map
        _STOCK_NAME_CACHE_TS = now

    out = {}
    for code in targets:
        out[code] = _STOCK_NAME_CACHE.get(code, "")
    return out


def _parse_llm_json(text):
    if not text or not isinstance(text, str):
        return None
    t = text.strip()
    # 去除可能的 markdown 代码块
    t = re.sub(r"^```(?:json)?\s*", "", t, flags=re.IGNORECASE)
    t = re.sub(r"\s*```\s*$", "", t)
    m = re.search(r"\{[\s\S]*\}", t)
    if not m:
        return None
    raw = m.group(0)
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        return None


def _sanitize_factor_code_for_exec(code):
    """
    修复大模型常见语法：反斜杠续行符后若带空格再换行，Python 会报
    SyntaxError: unexpected character after line continuation character。
    将「行末 \\ + 空白」规范为「行末单个 \\」。
    """
    if not code or not isinstance(code, str):
        return code
    c = code.replace("\r\n", "\n").replace("\r", "\n")

    def fix_line(line):
        # 仅处理「以反斜杠续行但反斜杠后还有空白」的行尾
        return re.sub(r"\\\s+$", r"\\", line)

    return "\n".join(fix_line(line) for line in c.split("\n"))


def _validate_code(code):
    c = (code or "").strip()
    if not c:
        return "因子代码为空"
    lower = c.lower()
    banned = ("__import__", "eval(", "exec(", "compile(", "open(", "input(")
    for b in banned:
        if b in lower:
            return "因子代码包含不允许的关键字: %s" % b
    if "factor" not in c:
        return "因子代码须对 df 赋值列 factor"
    try:
        tree = ast.parse(c, mode="exec")
    except SyntaxError as exc:
        return "因子代码语法错误: %s" % (exc.msg or "syntax error")
    banned_nodes = (
        ast.Import,
        ast.ImportFrom,
        ast.FunctionDef,
        ast.AsyncFunctionDef,
        ast.ClassDef,
        ast.Lambda,
        ast.With,
        ast.AsyncWith,
        ast.Raise,
        ast.Try,
        ast.Global,
        ast.Nonlocal,
        ast.Delete,
        ast.Await,
        ast.Yield,
        ast.YieldFrom,
        ast.AsyncFor,
    )
    banned_names = frozenset(
        {
            "__import__",
            "__builtins__",
            "__loader__",
            "__spec__",
            "eval",
            "exec",
            "compile",
            "open",
            "input",
            "globals",
            "locals",
            "vars",
            "getattr",
            "setattr",
            "delattr",
            "memoryview",
            "breakpoint",
            "help",
            "exit",
            "quit",
        }
    )
    for node in ast.walk(tree):
        if isinstance(node, banned_nodes):
            return "不允许的语法结构: %s" % type(node).__name__
        if isinstance(node, ast.Name) and node.id in banned_names:
            return "不允许使用标识符: %s" % node.id
        if isinstance(node, ast.Attribute) and str(node.attr).startswith("__"):
            return "不允许访问双下划线属性: %s" % node.attr
        if isinstance(node, ast.Call):
            func = node.func
            if isinstance(func, ast.Name) and func.id in banned_names:
                return "不允许调用: %s" % func.id
            if isinstance(func, ast.Attribute) and str(func.attr).startswith("__"):
                return "不允许调用双下划线方法: %s" % func.attr
    return None


def validate_factor_code(code):
    """公开校验接口：返回 {ok: bool, error: str|None}。"""
    err = _validate_code(code)
    return {"ok": err is None, "error": err}


def _is_demo_requested(demo=False):
    if demo:
        return True
    return bool(_CFG_DEMO_MODE)


def _generate_demo_panel(n_stocks=30, n_days=60, start_date=None, end_date=None):
    """合成 OHLCV 面板（30 股 × 60 日，seed=42）。"""
    if pd is None:
        return None, "服务器未安装 pandas"
    rng = np.random.RandomState(42)
    n_stocks = max(10, min(int(n_stocks or 30), 80))
    n_days = max(MIN_TRADE_DAYS, int(n_days or 60))
    end_dt = datetime.strptime((end_date or datetime.now(timezone.utc).strftime("%Y%m%d")).replace("-", ""), "%Y%m%d")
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
    out = pd.DataFrame(rows)
    if start_date:
        sd = str(start_date).replace("-", "")
        out = out[out["trade_date"] >= sd]
    if end_date:
        ed = str(end_date).replace("-", "")
        out = out[out["trade_date"] <= ed]
    return out, None


def _demo_benchmark_curve(strategy_curve):
    """演示基准：与策略日期对齐的缓慢上行净值。"""
    if not strategy_curve:
        return []
    rng = np.random.RandomState(7)
    nav = 1.0
    out = []
    for pt in strategy_curve:
        nav *= 1.0 + float(rng.normal(0.0003, 0.008))
        out.append({"date": pt["date"], "equity": float(nav)})
    return out


def _apply_demo_benchmark(backtests):
    for block in (backtests or {}).values():
        if not isinstance(block, dict) or block.get("error"):
            continue
        curve = block.get("equity_curve") or []
        block["benchmark_curve"] = _demo_benchmark_curve(curve)
        block["benchmark_label"] = block.get("benchmark_label") or "演示基准（合成）"


def _llm_generate_structured(user_prompt):
    messages = [
        {"role": "system", "content": SYSTEM_PROMPT},
        {"role": "user", "content": build_user_message(user_prompt)},
    ]
    full, err = chat_completion(messages, temperature=0.2)
    if err:
        return None, None, None, err
    data = _parse_llm_json(full or "")
    if not data:
        return None, None, None, "无法解析大模型返回的 JSON，请简化需求后重试"
    code = (data.get("factor_code") or "").strip()
    expl = (data.get("factor_explanation") or "").strip()
    risk = (data.get("risk_reminder") or "").strip()
    v_err = _validate_code(code)
    if v_err:
        return None, None, None, v_err
    return code, expl, risk, None


def _fetch_index_sample_codes(index_code, end_date_str, max_n=MAX_STOCKS):
    import random

    pro = tushare_api.get_tushare_pro()
    if not pro:
        return [], "Tushare 未初始化，请检查 TUSHARE_TOKEN 与网络"
    start = (datetime.strptime(end_date_str, "%Y%m%d") - timedelta(days=120)).strftime("%Y%m%d")
    try:
        df = pro.index_weight(index_code=index_code, start_date=start, end_date=end_date_str)
    except Exception as e:
        return [], "拉取指数成分失败: %s" % str(e)[:200]
    if df is None or df.empty:
        return [], "指数成分数据为空（请确认积分/权限与日期）"
    df = df.copy()
    df["trade_date"] = df["trade_date"].astype(str)
    last = df["trade_date"].max()
    sub = df[df["trade_date"] == last]
    codes = sub["con_code"].dropna().astype(str).unique().tolist()
    if not codes:
        return [], "未解析到成分股代码"
    codes = sorted(codes)
    if len(codes) > max_n:
        rng = random.Random(42)
        codes = rng.sample(codes, max_n)
    return codes, None


def _fetch_all_index_codes(index_code, end_date_str, max_total=5000):
    """拉取指数最新一期全部成分股代码（不抽样）。"""
    pro = tushare_api.get_tushare_pro()
    if not pro:
        return [], "Tushare 未初始化，请检查 TUSHARE_TOKEN 与网络"
    start = (datetime.strptime(end_date_str, "%Y%m%d") - timedelta(days=120)).strftime("%Y%m%d")
    try:
        df = pro.index_weight(index_code=index_code, start_date=start, end_date=end_date_str)
    except Exception as e:
        return [], "拉取指数成分失败: %s" % str(e)[:200]
    if df is None or df.empty:
        return [], "指数成分数据为空（请确认积分/权限与日期）"
    df = df.copy()
    df["trade_date"] = df["trade_date"].astype(str)
    last = df["trade_date"].max()
    sub = df[df["trade_date"] == last]
    codes = sub["con_code"].dropna().astype(str).unique().tolist()
    if not codes:
        return [], "未解析到成分股代码"
    codes = sorted(codes)
    if len(codes) > max_total:
        codes = codes[:max_total]
    return codes, None


def list_pool_constituents_snapshot(pool_id, limit=500):
    """
    标的池成分股 + 最近交易日日线快照（A 股 ts_code、名称、收盘、涨跌幅等）。
    返回 (data_dict, None) 或 (None, error_message)。
    """
    pid = (pool_id or "").strip()
    p = storage.get_pool(pid)
    if not p:
        return None, "标的池不存在"
    index_code = (p.get("index_code") or "").strip()
    if not index_code:
        return None, "标的池未配置指数代码"
    try:
        lim = int(limit) if limit else 500
    except (TypeError, ValueError):
        lim = 500
    lim = max(1, min(lim, 2000))
    end_date = tushare_api.get_latest_trade_date()
    codes, err = _fetch_all_index_codes(index_code, end_date, max_total=max(5000, lim))
    if err:
        return None, err
    if len(codes) > lim:
        codes = codes[:lim]
    pro = tushare_api.get_tushare_pro()
    if not pro:
        return None, "Tushare 未初始化"
    try:
        df = pro.daily(trade_date=end_date)
    except Exception as e:
        return None, "拉取全市场日线失败: %s" % str(e)[:200]
    pmap = {}
    if df is not None and not df.empty:
        for _, row in df.iterrows():
            tc = str(row.get("ts_code") or "").strip()
            if tc:
                pmap[tc] = row
    name_map = _stock_name_map_for_codes(codes)
    stocks = []
    for c in codes:
        row = pmap.get(c)
        nm = name_map.get(c, "")
        item = {
            "ts_code": c,
            "name": nm,
            "trade_date": end_date,
            "close": None,
            "pct_chg": None,
            "change": None,
            "open": None,
            "high": None,
            "low": None,
        }
        if row is not None:
            try:
                if row.get("close") is not None:
                    item["close"] = float(row["close"])
                if row.get("pct_chg") is not None:
                    item["pct_chg"] = float(row["pct_chg"])
                if row.get("change") is not None:
                    item["change"] = float(row["change"])
                if row.get("open") is not None:
                    item["open"] = float(row["open"])
                if row.get("high") is not None:
                    item["high"] = float(row["high"])
                if row.get("low") is not None:
                    item["low"] = float(row["low"])
            except (TypeError, ValueError):
                pass
        stocks.append(item)
    return {
        "pool_id": pid,
        "pool_name": p.get("name"),
        "index_code": index_code,
        "trade_date": end_date,
        "total_shown": len(stocks),
        "stocks": stocks,
    }, None


def _load_panel(ts_codes, start_date, end_date):
    pro = tushare_api.get_tushare_pro()
    if not pro:
        return None, "Tushare 未初始化"
    frames = []
    for ts_code in ts_codes:
        try:
            df = pro.daily(ts_code=ts_code, start_date=start_date, end_date=end_date)
        except Exception as exc:
            _logger.warning("daily fetch failed %s: %s", ts_code, exc)
            continue
        if df is None or df.empty:
            continue
        df = df.sort_values("trade_date")
        df["ts_code"] = ts_code
        frames.append(df[["trade_date", "ts_code", "open", "high", "low", "close", "vol"]])
    if not frames:
        return None, "未能拉取到任何股票日线数据"
    out = pd.concat(frames, ignore_index=True)
    out["trade_date"] = out["trade_date"].astype(str)
    for col in ("open", "high", "low", "close", "vol"):
        out[col] = pd.to_numeric(out[col], errors="coerce")
    # 严格限制在用户设定的结束日之前，避免日线接口返回区间外数据导致净值图与「区间说明」不一致
    out = out[out["trade_date"] <= str(end_date)]
    return out, None


def _compute_factor_per_stock(panel, factor_code):
    out_rows = []

    def one_group(g):
        g = g.sort_values("trade_date").reset_index(drop=True)
        df = g[["open", "high", "low", "close", "vol"]].copy()
        df.rename(columns={"vol": "volume"}, inplace=True)
        for col in ("open", "high", "low", "close", "volume"):
            df[col] = pd.to_numeric(df[col], errors="coerce")
        local_ns = {"df": df, "pd": pd, "np": np}
        glo = _factor_exec_globals()
        try:
            exec(_sanitize_factor_code_for_exec(factor_code), glo, local_ns)
        except Exception as e:
            raise ValueError("因子代码执行失败: %s" % str(e)[:200]) from e
        df_out = local_ns.get("df")
        if df_out is None:
            raise ValueError("因子代码未保留 df 变量")
        if "factor" not in df_out.columns:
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


BACKTEST_LONG_SHORT = "long_short"
BACKTEST_SIM_TRADE = "sim_trade"
BACKTEST_ACCOUNT_SIM = "account_sim"
DEFAULT_INITIAL_CAPITAL = 1_000_000.0
A_SHARE_LOT = 100


def _shares_floor_lot(shares, lot_size=A_SHARE_LOT):
    """A 股习惯整手，向下取整到 lot_size 股。"""
    s = float(shares)
    if s < lot_size:
        return 0.0
    return float((int(s) // int(lot_size)) * int(lot_size))


def _normalize_backtest_mode(mode):
    m = (mode or "").strip().lower().replace("-", "_")
    if m in ("account_sim", "account", "account_trade", "sim_account", "jq_account", "account_backtest"):
        return BACKTEST_ACCOUNT_SIM
    if m in ("sim_trade", "sim_portfolio", "sim"):
        return BACKTEST_SIM_TRADE
    return BACKTEST_LONG_SHORT


def _parse_initial_capital(raw):
    if raw is None or raw == "":
        return DEFAULT_INITIAL_CAPITAL
    try:
        v = float(raw)
    except (TypeError, ValueError):
        return DEFAULT_INITIAL_CAPITAL
    return max(10_000.0, min(v, 1e12))


def _long_short_backtest(panel_with_factor):
    df = panel_with_factor.dropna(subset=["factor", "close"]).copy()
    df = df.sort_values(["trade_date", "ts_code"])
    dates = sorted(df["trade_date"].unique())
    df["ret_fwd"] = df.groupby("ts_code")["close"].transform(lambda x: x.shift(-1) / x - 1)

    daily_rets = []
    for d in dates:
        day = df[df["trade_date"] == d]
        day = day.dropna(subset=["factor", "ret_fwd"])
        if len(day) < 10:
            continue
        day = day.sort_values("factor")
        n = len(day)
        k = max(1, n // 5)
        low = day.head(k)
        high = day.tail(k)
        r_l = low["ret_fwd"].mean()
        r_h = high["ret_fwd"].mean()
        if pd.isna(r_l) or pd.isna(r_h):
            continue
        daily_rets.append({"trade_date": d, "ls_ret": float(r_h - r_l)})

    if len(daily_rets) < 5:
        return None, "有效回测交易日过少，请扩大日期范围或更换因子描述"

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
        "daily_ls": daily_rets,
        "equity_curve": curve,
    }, None


def _simulated_trade_backtest(panel_with_factor, one_way_cost_bp=1.5):
    """
    模拟交易（简化）：每日按因子截面排序，等权持有「高因子」约 1/5 只股票（仅做多、满仓轮换），
    组合当日毛收益 = 该组次日收益均值；按与前一日持仓的重叠度估算换仓成本（双边 × 单边费率）。
    非交易所撮合、无涨跌停与滑点细节，用于与 long-short 研究口径对照。
    """
    df = panel_with_factor.dropna(subset=["factor", "close"]).copy()
    df = df.sort_values(["trade_date", "ts_code"])
    dates = sorted(df["trade_date"].unique())
    df["ret_fwd"] = df.groupby("ts_code")["close"].transform(lambda x: x.shift(-1) / x - 1)

    daily_rets = []
    prev_hold = None
    cp = one_way_cost_bp / 10000.0

    for d in dates:
        day = df[df["trade_date"] == d]
        day = day.dropna(subset=["factor", "ret_fwd"])
        if len(day) < 10:
            continue
        day = day.sort_values("factor")
        n = len(day)
        k = max(1, n // 5)
        high = day.tail(k)
        r_gross = high["ret_fwd"].mean()
        if pd.isna(r_gross):
            continue
        new_hold = set(high["ts_code"].astype(str).tolist())
        cost = 0.0
        if prev_hold is not None and prev_hold and new_hold:
            overlap = len(prev_hold & new_hold)
            k0 = max(len(prev_hold), len(new_hold))
            turnover = 1.0 - (float(overlap) / float(k0))
            cost = turnover * cp * 2.0
        prev_hold = new_hold
        net_r = float(r_gross) - cost
        daily_rets.append({"trade_date": d, "ls_ret": net_r})

    if len(daily_rets) < 5:
        return None, "有效回测交易日过少，请扩大日期范围或更换因子描述"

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
        "daily_ls": daily_rets,
        "equity_curve": curve,
    }, None


def _account_sim_backtest(panel_with_factor, initial_cash=None, one_way_cost_bp=1.5):
    """
    模拟账户（增量调仓）：
    - **T 日收盘**：用当日截面因子取高因子约 1/5 → 目标池。
    - **T+1 开盘**：首次仅有现金时，按目标池 **等权、整手** 建仓；之后各日不再全盘清仓。
    - **T+1 日收盘**（及以后每个交易日收盘）：再次因子选股得到新目标池。
    - **T+2 开盘**（及以后对应执行日）：目标池中 **已持仓** 的不动；**不在目标池的持仓** 卖出；
      **在目标池但未持仓** 的用当前可用现金 **等权、整手** 买入。
    - 信号日截面不足 10 只可交易股票时，**本执行日不调仓**，仅做收盘估值。
    - 日末用当日 **收盘价** 估值计入净值。非真实撮合。
    """
    initial_cash = float(initial_cash) if initial_cash is not None else DEFAULT_INITIAL_CAPITAL
    initial_cash = max(10_000.0, min(initial_cash, 1e12))

    df = panel_with_factor.dropna(subset=["factor", "close"]).copy()
    for col in ("open", "close"):
        if col in df.columns:
            df[col] = pd.to_numeric(df[col], errors="coerce")
    df = df.sort_values(["trade_date", "ts_code"])
    dates_all = sorted(df["trade_date"].unique())
    cp = one_way_cost_bp / 10000.0
    lot = float(A_SHARE_LOT)

    if len(dates_all) < 2:
        return None, "交易日过少：模拟账户需至少两日（T 日信号、T+1 日开盘成交）"

    cash = float(initial_cash)
    positions = {}
    # 当前持仓成本（含买入佣金），用于卖出时计算已实现收益额
    pos_cost = {}

    daily_nav = []
    fills = []

    daily_nav.append({"trade_date": dates_all[0], "nav": float(cash), "cash": float(cash)})

    for i in range(1, len(dates_all)):
        signal_d = dates_all[i - 1]
        exec_d = dates_all[i]
        is_initial = i == 1

        day_sig = df[df["trade_date"] == signal_d].dropna(subset=["factor"])
        day_ex = df[df["trade_date"] == exec_d]

        open_map = {}
        close_map = {}
        for _, r in day_ex.iterrows():
            c = str(r["ts_code"])
            open_px = pd.to_numeric(r["open"], errors="coerce")
            cl = pd.to_numeric(r["close"], errors="coerce")
            if pd.notna(open_px) and float(open_px) > 0:
                open_map[c] = float(open_px)
            if pd.notna(cl) and float(cl) > 0:
                close_map[c] = float(cl)

        if len(day_sig) < 10:
            stock_val = 0.0
            for code, sh in positions.items():
                if float(sh) < lot:
                    continue
                cl = close_map.get(code)
                if cl is not None:
                    stock_val += float(sh) * float(cl)
            nav = float(cash + stock_val)
            daily_nav.append({"trade_date": exec_d, "nav": nav, "cash": float(cash)})
            continue

        day_sig = day_sig.sort_values("factor")
        n = len(day_sig)
        k = max(1, n // 5)
        high = day_sig.tail(k)
        target_codes = [str(x) for x in high["ts_code"].tolist()]
        target_set = set(target_codes)
        valid = [c for c in target_codes if c in open_map]

        if not is_initial:
            for code in list(positions.keys()):
                sh = float(positions.get(code, 0.0) or 0.0)
                if sh < lot:
                    continue
                if code in target_set:
                    continue
                opx = open_map.get(code)
                if opx is None or opx <= 0:
                    continue
                amt = sh * opx
                fee = amt * cp
                cash += amt - fee
                basis = float(pos_cost.get(code, 0.0) or 0.0)
                net_in = float(amt - fee)
                realized_pnl = float(net_in - basis)
                fills.append(
                    {
                        "trade_date": exec_d,
                        "ts_code": code,
                        "side": "sell",
                        "qty": float(sh),
                        "price": float(opx),
                        "amount": float(amt),
                        "fee": float(fee),
                        "realized_pnl": realized_pnl,
                    }
                )
                positions[code] = 0.0
                pos_cost.pop(code, None)
            positions = {kk: vv for kk, vv in positions.items() if float(vv) >= lot}

        new_codes = []
        for code in valid:
            cur = float(positions.get(code, 0.0) or 0.0)
            if cur >= lot:
                continue
            new_codes.append(code)

        if new_codes:
            buy_cash0 = float(cash)
            per_stock = buy_cash0 / float(len(new_codes))
            for code in new_codes:
                opx = open_map.get(code)
                if opx is None or opx <= 0:
                    continue
                budget = min(per_stock, cash)
                min_need = opx * lot * (1.0 + cp) * 1.001
                if budget < min_need:
                    continue
                raw_sh = budget / (opx * (1.0 + cp))
                shares = _shares_floor_lot(raw_sh, A_SHARE_LOT)
                if shares < lot:
                    continue
                brut = shares * opx
                fee = brut * cp
                tot = brut + fee
                if tot > cash + 1e-2:
                    continue
                cash -= tot
                positions[code] = float(positions.get(code, 0.0) or 0.0) + shares
                pos_cost[code] = float(pos_cost.get(code, 0.0) or 0.0) + float(tot)
                fills.append(
                    {
                        "trade_date": exec_d,
                        "ts_code": code,
                        "side": "buy",
                        "qty": float(shares),
                        "price": float(opx),
                        "amount": float(brut),
                        "fee": float(fee),
                    }
                )

        stock_val = 0.0
        for code, sh in positions.items():
            if float(sh) < lot:
                continue
            cl = close_map.get(code)
            if cl is not None:
                stock_val += float(sh) * float(cl)
        nav = float(cash + stock_val)
        daily_nav.append({"trade_date": exec_d, "nav": nav, "cash": float(cash)})

    if len(daily_nav) < 5:
        return None, "有效回测交易日过少，请扩大日期范围或更换因子描述"

    nav0 = float(initial_cash)
    curve = [{"date": x["trade_date"], "equity": float(x["nav"] / nav0)} for x in daily_nav]

    navs = [x["nav"] for x in daily_nav]
    rets = []
    for i in range(1, len(navs)):
        if navs[i - 1] > 1e-9:
            rets.append(navs[i] / navs[i - 1] - 1.0)

    if len(rets) < 4:
        return None, "有效收益样本过少"

    rets_arr = np.asarray(rets, dtype=float)
    total_ret = float(daily_nav[-1]["nav"] / nav0 - 1.0)
    mu = float(np.mean(rets_arr))
    sig = float(np.std(rets_arr, ddof=0))
    sharpe = float((mu / sig) * np.sqrt(252)) if sig > 1e-12 else 0.0
    eq = np.cumprod(np.concatenate([[1.0], 1.0 + rets_arr]))
    cummax = np.maximum.accumulate(eq)
    dd = float(np.min(eq / cummax - 1.0))
    max_dd = abs(dd) if pd.notna(dd) else 0.0

    name_map = _stock_name_map_for_codes([x.get("ts_code") for x in fills])
    for x in fills:
        code = str((x or {}).get("ts_code") or "").strip()
        x["stock_name"] = name_map.get(code, "")

    return {
        "total_return": total_ret,
        "sharpe": sharpe,
        "max_drawdown": max_dd,
        "daily_ls": daily_nav,
        "equity_curve": curve,
        "initial_capital": float(initial_cash),
        "account_fills": fills,
        "fills_total": len(fills),
    }, None


def _index_benchmark_curve(index_code, start_date, end_date):
    """拉取指数日线，归一化净值（首日=1），用于与多空策略曲线对比。"""
    pro = tushare_api.get_tushare_pro()
    if not pro:
        return [], "Tushare 未初始化"
    try:
        df = pro.index_daily(ts_code=index_code, start_date=start_date, end_date=end_date)
    except Exception as e:
        return [], str(e)[:200]
    if df is None or df.empty:
        return [], "指数日线为空"
    df = df.sort_values("trade_date").copy()
    df["trade_date"] = df["trade_date"].astype(str)
    df = df[df["trade_date"] <= str(end_date)]
    if df.empty:
        return [], "指数日线在区间内为空"
    close = pd.to_numeric(df["close"], errors="coerce")
    first = float(close.iloc[0])
    if first <= 0 or pd.isna(first):
        return [], "指数首价无效"
    nav = close / first
    curve = []
    for i, td in enumerate(df["trade_date"].tolist()):
        curve.append({"date": td, "equity": float(nav.iloc[i])})
    return curve, None


def _align_benchmark(strategy_curve, bench_curve):
    """按策略净值曲线的日期对齐基准（向前填充最近交易日指数净值）。"""
    if not strategy_curve or not bench_curve:
        return []
    bm = {x["date"]: x["equity"] for x in bench_curve}
    dates_b = sorted(bm.keys())
    out = []
    last = None
    for sc in strategy_curve:
        d = sc["date"]
        if d in bm:
            last = bm[d]
        else:
            cand = [x for x in dates_b if x <= d]
            if cand:
                last = bm[cand[-1]]
        out.append({"date": d, "equity": float(last) if last is not None else 1.0})
    return out


def _mode_label(mode):
    if mode == BACKTEST_ACCOUNT_SIM:
        return "模拟账户交易（示例平台式·日调仓·现金与持仓）"
    if mode == BACKTEST_SIM_TRADE:
        return "组合模拟（等权多头·Top约20%·日调仓·简化费用）"
    return "截面多空分层（Long-Short）"


@dataclass
class BacktestPackParams:
    bt: dict
    mode: str
    pool_id: str
    start_date: str
    end_date: str
    index_code: str
    initial_cash: float | None = None


def _pack_backtest_block(params: BacktestPackParams):
    """将单次回测结果打包为前端可用结构（含对齐后的基准曲线）。"""
    bt = params.bt
    mode = params.mode
    pool_id = params.pool_id
    start_date = params.start_date
    end_date = params.end_date
    index_code = params.index_code
    initial_cash = params.initial_cash
    bench_full, _bench_err = _index_benchmark_curve(index_code, start_date, end_date)
    bench_aligned = _align_benchmark(bt["equity_curve"], bench_full) if bench_full else []
    ic = None
    note = None
    if mode == BACKTEST_ACCOUNT_SIM:
        ic = float(initial_cash) if initial_cash is not None else float(DEFAULT_INITIAL_CAPITAL)
        note = "T收盘选股→T+1开盘建仓；之后前一日收盘选股→次日开盘增量调仓（重叠持仓不动，卖出落选、买入新进）；整手；日末收盘价估值。"
    return {
        "backtest_mode": mode,
        "backtest_mode_label": _mode_label(mode),
        "metrics": {
            "total_return": bt["total_return"],
            "sharpe": bt["sharpe"],
            "max_drawdown": bt["max_drawdown"],
        },
        "equity_curve": bt["equity_curve"],
        "benchmark_curve": bench_aligned,
        "benchmark_label": _benchmark_name_for_pool(pool_id),
        "account_fills": bt.get("account_fills"),
        "fills_total": bt.get("fills_total"),
        "initial_capital": ic,
        "account_exec_note": note,
    }


def _first_successful_backtest(backtests):
    """优先 long_short → sim_trade → account_sim，用于列表摘要与顶层兼容字段。"""
    order = (BACKTEST_LONG_SHORT, BACKTEST_SIM_TRADE, BACKTEST_ACCOUNT_SIM)
    for k in order:
        block = (backtests or {}).get(k) or {}
        if block.get("error"):
            continue
        if block.get("metrics"):
            return k, block
    return None, None


def _factor_histogram(panel_with_factor, bins=24):
    last_date = panel_with_factor["trade_date"].max()
    sub = panel_with_factor[panel_with_factor["trade_date"] == last_date]["factor"].dropna()
    if len(sub) < 5:
        sub = panel_with_factor["factor"].dropna()
    arr = np.asarray(sub, dtype=float)
    arr = arr[np.isfinite(arr)]
    if len(arr) < 3:
        return {"labels": [], "counts": []}
    counts, edges = np.histogram(arr, bins=bins)
    labels = ["%.4g~%.4g" % (edges[i], edges[i + 1]) for i in range(len(counts))]
    return {"labels": labels, "counts": [int(x) for x in counts]}


@dataclass
class FactorMiningOptions:
    start_date: str | None = None
    end_date: str | None = None
    max_stocks: int | None = None
    pool_id: str | None = None
    backtest_mode: str | None = None
    initial_capital: float | None = None
    save_task: bool = True
    demo: bool = False


def run_factor_mining_pipeline(user_prompt, options=None):
    """返回 dict: { code, message, data? }；成功时 data 内含 task_id（若已保存）。"""
    opt = options or FactorMiningOptions()
    start_date = opt.start_date
    end_date = opt.end_date
    max_stocks = opt.max_stocks
    pool_id = opt.pool_id
    backtest_mode = opt.backtest_mode
    initial_capital = opt.initial_capital
    save_task = opt.save_task
    demo = opt.demo
    if pd is None:
        return {"code": 500, "message": "服务器未安装 pandas，无法运行因子挖掘"}

    user_prompt = (user_prompt or "").strip()
    if not user_prompt:
        return {"code": 400, "message": "请填写自然语言因子需求"}

    use_demo = _is_demo_requested(demo)
    task_id = storage.new_task_id()
    end_date = (end_date or "").strip().replace("-", "") or (
        datetime.now(timezone.utc).strftime("%Y%m%d") if use_demo else tushare_api.get_latest_trade_date()
    )
    if not start_date:
        end_dt = datetime.strptime(end_date, "%Y%m%d")
        lookback = 90 if use_demo else DEFAULT_LOOKBACK_DAYS
        start_date = (end_dt - timedelta(days=lookback)).strftime("%Y%m%d")
    else:
        start_date = start_date.strip().replace("-", "")

    max_n = int(max_stocks) if max_stocks else MAX_STOCKS
    max_n = max(10, min(max_n, 80))

    index_code = _pool_index_code(pool_id)

    if use_demo:
        factor_code = DEMO_FACTOR_CODE
        explanation = DEMO_EXPLANATION
        risk = DEMO_RISK
        err = None
    else:
        factor_code, explanation, risk, err = _llm_generate_structured(user_prompt)
    if err:
        rec = {
            "id": task_id,
            "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "prompt": user_prompt,
            "status": "error",
            "message": err,
            "data": None,
        }
        if save_task:
            storage.append_task(rec)
        return {"code": 500, "message": err, "data": {"task_id": task_id}}

    if use_demo:
        panel, err = _generate_demo_panel(n_stocks=max_n, n_days=60, start_date=start_date, end_date=end_date)
        codes = sorted(panel["ts_code"].unique().tolist()) if panel is not None and not panel.empty else []
    else:
        codes, err = _fetch_index_sample_codes(index_code, end_date, max_n=max_n)
        if err:
            rec = {
                "id": task_id,
                "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                "prompt": user_prompt,
                "status": "error",
                "message": err,
                "data": None,
            }
            if save_task:
                storage.append_task(rec)
            return {"code": 500, "message": err, "data": {"task_id": task_id}}
        panel, err = _load_panel(codes, start_date, end_date)
    if err:
        rec = {
            "id": task_id,
            "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "prompt": user_prompt,
            "status": "error",
            "message": err,
            "data": None,
        }
        if save_task:
            storage.append_task(rec)
        return {"code": 500, "message": err, "data": {"task_id": task_id}}

    n_days = panel["trade_date"].nunique()
    if n_days < MIN_TRADE_DAYS:
        msg = "交易日数据不足（当前约 %d 日），请扩大时间范围" % n_days
        rec = {
            "id": task_id,
            "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "prompt": user_prompt,
            "status": "error",
            "message": msg,
            "data": None,
        }
        if save_task:
            storage.append_task(rec)
        return {"code": 500, "message": msg, "data": {"task_id": task_id}}

    panel_f, err = _compute_factor_per_stock(panel, factor_code)
    if err:
        rec = {
            "id": task_id,
            "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "prompt": user_prompt,
            "status": "error",
            "message": err,
            "data": None,
        }
        if save_task:
            storage.append_task(rec)
        return {"code": 500, "message": err, "data": {"task_id": task_id}}

    ic = _parse_initial_capital(initial_capital)

    hist = _factor_histogram(panel_f)

    backtests = {}
    bt_ls, err_ls = _long_short_backtest(panel_f)
    if err_ls:
        backtests[BACKTEST_LONG_SHORT] = {"error": err_ls}
    else:
        backtests[BACKTEST_LONG_SHORT] = _pack_backtest_block(
            BacktestPackParams(bt_ls, BACKTEST_LONG_SHORT, pool_id, start_date, end_date, index_code, None)
        )

    bt_sim, err_sim = _simulated_trade_backtest(panel_f)
    if err_sim:
        backtests[BACKTEST_SIM_TRADE] = {"error": err_sim}
    else:
        backtests[BACKTEST_SIM_TRADE] = _pack_backtest_block(
            BacktestPackParams(bt_sim, BACKTEST_SIM_TRADE, pool_id, start_date, end_date, index_code, None)
        )

    bt_acc, err_acc = _account_sim_backtest(panel_f, initial_cash=ic)
    if err_acc:
        backtests[BACKTEST_ACCOUNT_SIM] = {"error": err_acc}
    else:
        backtests[BACKTEST_ACCOUNT_SIM] = _pack_backtest_block(
            BacktestPackParams(bt_acc, BACKTEST_ACCOUNT_SIM, pool_id, start_date, end_date, index_code, ic)
        )

    if use_demo:
        _apply_demo_benchmark(backtests)

    primary_key, primary_block = _first_successful_backtest(backtests)
    if primary_block is None:
        msg = "三种回测均未成功，请扩大日期范围或更换因子描述"
        rec = {
            "id": task_id,
            "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "prompt": user_prompt,
            "status": "error",
            "message": msg,
            "data": None,
        }
        if save_task:
            storage.append_task(rec)
        return {"code": 500, "message": msg, "data": {"task_id": task_id}}

    data = {
        "task_id": task_id,
        "pool_id": (pool_id or "").strip(),
        "factor_code": factor_code,
        "factor_explanation": explanation,
        "risk_reminder": risk,
        "universe": (
            "演示合成面板（%d 只股票）" % len(codes)
            if use_demo
            else "%s 成分股（抽样 %d 只）" % (_pool_display_name(pool_id), len(codes))
        ),
        "demo": bool(use_demo),
        "start_date": start_date,
        "end_date": end_date,
        "factor_distribution": hist,
        "backtests": backtests,
        # 兼容旧前端：顶层字段取首个成功回测（默认截面多空优先）
        "backtest_mode": primary_key,
        "backtest_mode_label": primary_block.get("backtest_mode_label"),
        "metrics": primary_block.get("metrics"),
        "equity_curve": primary_block.get("equity_curve"),
        "benchmark_curve": primary_block.get("benchmark_curve"),
        "benchmark_label": primary_block.get("benchmark_label"),
        "initial_capital": primary_block.get("initial_capital"),
        "account_exec_note": primary_block.get("account_exec_note"),
        "account_fills": primary_block.get("account_fills"),
        "fills_total": primary_block.get("fills_total"),
    }

    rec = {
        "id": task_id,
        "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "prompt": user_prompt,
        "status": "ok",
        "message": "ok",
        "data": data,
    }
    if save_task:
        storage.append_task(rec)

    return {
        "code": 200,
        "message": "ok",
        "data": data,
    }


def list_factor_tasks(limit=50):
    return storage.list_tasks(limit=limit)


def get_factor_task(task_id):
    return storage.get_task(task_id)


def delete_factor_task(task_id):
    return storage.delete_task(task_id)


def list_prompt_examples():
    return storage.list_prompt_examples()


def add_prompt_example_record(pool_id, requirement, title=None):
    return storage.add_prompt_example(pool_id, requirement, title=title)


def delete_prompt_example_record(example_id):
    return storage.delete_prompt_example(example_id)


def list_factor_mining_pools(for_select=False):
    return storage.list_pools_public(for_select=for_select)


def add_factor_mining_pool(name, index_code, desc=None):
    return storage.add_custom_pool(name, index_code, desc=desc)


def delete_factor_mining_pool(pool_id):
    return storage.delete_pool(pool_id)


def set_factor_mining_pool_enabled(pool_id, enabled):
    return storage.set_pool_enabled(pool_id, enabled)


def get_factor_mining_pool_constituents(pool_id, limit=500):
    return list_pool_constituents_snapshot(pool_id, limit=limit)
