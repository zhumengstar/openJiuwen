"""
统一日志接口
格式: [日期-时间][用户][日志级别][具体信息]
"""

import logging
import os
from datetime import datetime, timezone

# 日志目录：backend/common -> 上级两级到项目根 -> log
LOG_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "log"))
BACKEND_LOG_FILE = os.path.join(LOG_DIR, "backend.log")
logger = logging.getLogger(__name__)


def log(level, msg, user="-"):
    """
    统一写日志，格式: [日期-时间][用户][日志级别][具体信息]
    level: 'info' | 'warning' | 'error'
    msg: 日志内容
    user: 用户标识，无请求上下文时用 '-'
    """
    ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
    lev = str(level).lower()
    if lev == "warn":
        lev = "warning"
    line = "[%s][%s][%s]%s\n" % (ts, user, lev, msg)
    try:
        os.makedirs(LOG_DIR, exist_ok=True)
        with open(BACKEND_LOG_FILE, "a", encoding="utf-8") as log_fp:
            log_fp.write(line)
    except Exception as _exc:
        logger.debug("write log failed: %s", _exc)


def info(msg, user="-"):
    log("info", msg, user)


def warning(msg, user="-"):
    log("warning", msg, user)


def error(msg, user="-"):
    log("error", msg, user)
