"""SQLite 指标时序存储测试"""

from liqrisk_engine import (
    ENGINE_VERSION,
    compute_all_metrics,
    load_history,
    save_metrics,
)
from liqrisk_engine.ledger_input import LedgerMetricInput

INDICATORS = {"流动性覆盖率", "净稳定资金比例", "流动性比例", "流动性匹配率", "优质流动性资产充足率"}


def test_save_writes_five_indicators(tmp_path, sim_data, params):
    metrics = compute_all_metrics(
        LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, sim_data.fx_rates, params)
    )
    db_path = str(tmp_path / "history.db")
    assert save_metrics(db_path, metrics, scenario="baseline") == 5

    df = load_history(db_path)
    assert len(df) == 5
    assert set(df["indicator"]) == INDICATORS
    assert (df["scenario"] == "baseline").all()
    assert (df["engine_version"] == ENGINE_VERSION).all()
    assert (df["param_version"] == params.param_version).all()

    row = df[df["indicator"] == "流动性覆盖率"].iloc[0]
    assert row["value"] == metrics.lcr.lcr  # 有限值直接落库
    assert row["threshold"] == metrics.lcr.threshold
    assert row["breached"] == int(metrics.lcr.breached)


def test_history_accumulates_and_filters(tmp_path, sim_data, params):
    metrics = compute_all_metrics(
        LedgerMetricInput(sim_data.assets, sim_data.liabilities, sim_data.off_balance, sim_data.fx_rates, params)
    )
    db_path = str(tmp_path / "history.db")
    save_metrics(db_path, metrics, scenario="baseline")
    save_metrics(db_path, metrics, scenario="stress")

    df = load_history(db_path)
    assert len(df) == 10
    assert set(df["scenario"]) == {"baseline", "stress"}

    lcr_rows = load_history(db_path, indicator="流动性覆盖率")
    assert len(lcr_rows) == 2
    assert (lcr_rows["indicator"] == "流动性覆盖率").all()


def test_load_missing_db_returns_empty(tmp_path):
    df = load_history(str(tmp_path / "not_exists.db"))
    assert df.empty
