"""
指标时序存储模块 (SQLite Metric History)
=======================================

使用 SQLite（原型存储，可迁移 PostgreSQL）保存监管指标历史时序，
记录计算时间、情景、参数版本与引擎版本，保证可复现、可审计。

⚠️ 重要声明：本模块仅用于教学演示的指标历史留存，
不满足生产级内控与审计要求，不可直接用于银行生产合规。
"""

import logging
import os
import sqlite3
import time

import pandas as pd

from .params import ENGINE_VERSION
from .ratios import MetricsResult

logger = logging.getLogger(__name__)

_CREATE_TABLE = """
CREATE TABLE IF NOT EXISTS metric_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    recorded_at TEXT NOT NULL,
    scenario TEXT NOT NULL,
    indicator TEXT NOT NULL,
    value REAL,
    threshold REAL,
    breached INTEGER,
    param_version TEXT,
    engine_version TEXT
)
"""


def save_metrics(
    db_path: str,
    metrics: MetricsResult,
    scenario: str = "baseline",
) -> int:
    """保存一次全指标计算结果到时序表，返回写入行数。"""
    os.makedirs(os.path.dirname(os.path.abspath(db_path)), exist_ok=True)
    recorded_at = time.strftime("%Y-%m-%d %H:%M:%S")
    rows = [
        ("流动性覆盖率", metrics.lcr.lcr, metrics.lcr.threshold, metrics.lcr.breached),
        ("净稳定资金比例", metrics.nsfr.nsfr, metrics.nsfr.threshold, metrics.nsfr.breached),
        (
            "流动性比例",
            metrics.liquidity_ratio.value,
            metrics.liquidity_ratio.threshold,
            metrics.liquidity_ratio.breached,
        ),
        ("流动性匹配率", metrics.match_ratio.value, metrics.match_ratio.threshold, metrics.match_ratio.breached),
        (
            "优质流动性资产充足率",
            metrics.hqla_adequacy.value,
            metrics.hqla_adequacy.threshold,
            metrics.hqla_adequacy.breached,
        ),
    ]
    conn = sqlite3.connect(db_path)
    try:
        conn.execute(_CREATE_TABLE)
        conn.executemany(
            "INSERT INTO metric_history "
            "(recorded_at, scenario, indicator, value, threshold, breached, "
            " param_version, engine_version) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            [
                (
                    recorded_at,
                    scenario,
                    name,
                    None if value == float("inf") else float(value),
                    float(threshold),
                    int(breached),
                    metrics.lcr.param_version,
                    ENGINE_VERSION,
                )
                for name, value, threshold, breached in rows
            ],
        )
        conn.commit()
    finally:
        conn.close()
    logger.info("指标历史写入 %s：%d 行（情景=%s）", db_path, len(rows), scenario)
    return len(rows)


def load_history(db_path: str, indicator: str = None) -> pd.DataFrame:
    """读取指标历史时序（可按指标名过滤）。"""
    if not os.path.exists(db_path):
        return pd.DataFrame()
    conn = sqlite3.connect(db_path)
    try:
        query = (
            "SELECT recorded_at, scenario, indicator, value, threshold, "
            "breached, param_version, engine_version "
            "FROM metric_history ORDER BY recorded_at, indicator"
        )
        df = pd.read_sql_query(query, conn)
    finally:
        conn.close()
    if indicator:
        df = df[df["indicator"] == indicator]
    return df
