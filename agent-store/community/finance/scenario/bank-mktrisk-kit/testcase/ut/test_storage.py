"""SQLite 指标时序存储测试"""

import os

import pandas as pd
import pytest
from mktrisk_engine import (
    ENGINE_VERSION,
    load_history,
    save_metrics,
)

METRICS = [
    ("VaR_10d", 1.2e8, 2.0e8, False),
    ("sVaR", 3.5e8, 4.0e8, False),
    ("内部模型法资本", 3.9e8, 0.0, False),
    ("标准法资本合计", 4.05e7, 0.0, False),
]


def test_save_and_load(tmp_path, params):
    db_path = str(tmp_path / "history.db")
    assert save_metrics(db_path, METRICS, scenario="baseline", param_version=params.param_version) == 4
    df = load_history(db_path)
    assert len(df) == 4
    assert set(df["indicator"]) == {"VaR_10d", "sVaR", "内部模型法资本", "标准法资本合计"}
    assert (df["scenario"] == "baseline").all()
    assert (df["engine_version"] == ENGINE_VERSION).all()
    assert (df["param_version"] == params.param_version).all()

    row = df[df["indicator"] == "VaR_10d"].iloc[0]
    assert row["value"] == pytest.approx(1.2e8)
    assert row["threshold"] == pytest.approx(2.0e8)
    assert row["breached"] == 0


def test_history_accumulates_and_filters(tmp_path, params):
    db_path = str(tmp_path / "history.db")
    save_metrics(db_path, METRICS, scenario="baseline")
    save_metrics(db_path, METRICS, scenario="stress")
    df = load_history(db_path)
    assert len(df) == 8
    assert set(df["scenario"]) == {"baseline", "stress"}

    subset = load_history(db_path, indicator="sVaR")
    assert len(subset) == 2
    assert (subset["indicator"] == "sVaR").all()


def test_inf_value_stored_as_null(tmp_path):
    db_path = str(tmp_path / "inf.db")
    save_metrics(db_path, [("指标A", float("inf"), 1.0, False)])
    df = load_history(db_path)
    assert len(df) == 1
    assert pd.isna(df.loc[0, "value"])


def test_load_missing_db_returns_empty(tmp_path):
    df = load_history(str(tmp_path / "not_exists.db"))
    assert df.empty


def test_empty_metrics_writes_nothing(tmp_path):
    db_path = str(tmp_path / "empty.db")
    assert save_metrics(db_path, []) == 0
    df = load_history(db_path)
    assert df.empty


def test_db_file_created_in_nested_dir(tmp_path):
    db_path = str(tmp_path / "nested" / "dir" / "history.db")
    save_metrics(db_path, METRICS)
    assert os.path.exists(db_path)
