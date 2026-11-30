"""数据库连接模块"""

import logging

import pymysql

logger = logging.getLogger(__name__)

try:
    from backend.config import DB_CONFIG
except ImportError:
    try:
        from config import DB_CONFIG
    except ImportError:
        from .config import DB_CONFIG


def get_connection():
    """获取数据库连接"""
    try:
        charset = (DB_CONFIG.get("charset") or "utf8mb4").strip() or "utf8mb4"
        conn = pymysql.connect(
            host=DB_CONFIG["host"],
            port=DB_CONFIG["port"],
            user=DB_CONFIG["user"],
            password=DB_CONFIG["password"],
            database=DB_CONFIG["database"],
            charset=charset,
            autocommit=False,
            init_command=("SET NAMES %s" % charset),
        )
        return conn
    except Exception as e:
        logger.error(
            "[database_api] 数据库连接失败 host=%s user=%s db=%s: %s",
            DB_CONFIG.get("host"),
            DB_CONFIG.get("user"),
            DB_CONFIG.get("database"),
            e,
        )
        return None
