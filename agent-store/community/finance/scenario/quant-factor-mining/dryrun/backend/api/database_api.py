"""MySQL 连接（可选 FACTOR_STORAGE_MODE=mysql）。"""

from __future__ import annotations

import os

try:
    from config import DB_HOST, DB_NAME, DB_PASSWORD, DB_PORT, DB_USER
except ImportError:
    DB_HOST = os.getenv("DB_HOST", "127.0.0.1")
    DB_PORT = int(os.getenv("DB_PORT", "3306"))
    DB_USER = os.getenv("DB_USER", "root")
    DB_PASSWORD = os.getenv("DB_PASSWORD", "")
    DB_NAME = os.getenv("DB_NAME", "__YOUR_DB_NAME__")


def get_connection():
    try:
        import pymysql

        return pymysql.connect(
            host=DB_HOST,
            port=DB_PORT,
            user=DB_USER,
            password=DB_PASSWORD,
            database=DB_NAME,
            charset="utf8mb4",
            cursorclass=pymysql.cursors.DictCursor,
            connect_timeout=5,
        )
    except Exception:
        return None
