"""Tushare 精简封装（dryrun 因子挖掘）。"""

from __future__ import annotations

import logging
import os
from datetime import datetime, timedelta, timezone

try:
    from config import TUSHARE_TOKEN as _CFG_TOKEN
except ImportError:
    _CFG_TOKEN = ""

_logger = logging.getLogger(__name__)


def get_tushare_pro():
    token = (os.getenv("TUSHARE_TOKEN") or _CFG_TOKEN or "").strip()
    if not token:
        return None
    try:
        import tushare as ts

        return ts.pro_api(token)
    except Exception as exc:
        _logger.warning("tushare pro_api init failed: %s", exc)
        return None


def get_latest_trade_date():
    """返回最近交易日 YYYYMMDD；无 token 时回退为昨日。"""
    pro = get_tushare_pro()
    if pro:
        try:
            now = datetime.now(timezone.utc)
            end = now.strftime("%Y%m%d")
            start = (now - timedelta(days=14)).strftime("%Y%m%d")
            df = pro.trade_cal(exchange="SSE", start_date=start, end_date=end, is_open="1")
            if df is not None and not df.empty:
                return str(df["cal_date"].max())
        except Exception as exc:
            _logger.warning("trade_cal failed: %s", exc)
    return (datetime.now(timezone.utc) - timedelta(days=1)).strftime("%Y%m%d")


def fetch_stock_list():
    """拉取 A 股列表 [{ts_code, name}, ...]；失败返回 []。"""
    pro = get_tushare_pro()
    if not pro:
        return []
    try:
        df = pro.stock_basic(exchange="", list_status="L", fields="ts_code,name")
    except Exception as exc:
        _logger.warning("stock_basic failed: %s", exc)
        return []
    if df is None or df.empty:
        return []
    out = []
    for _, row in df.iterrows():
        code = str(row.get("ts_code") or "").strip()
        name = str(row.get("name") or "").strip()
        if code:
            out.append({"ts_code": code, "name": name})
    return out
