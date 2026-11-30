"""模拟数据生成器测试"""

from oprisk_engine import (
    BusinessLine,
    EventType,
    OpriskSimulationConfig,
    generate_oprisk_data,
)


class TestDataGenerator:
    """模拟数据生成测试"""

    @staticmethod
    def test_reproducible_same_seed():
        a = generate_oprisk_data(OpriskSimulationConfig(seed=42))
        b = generate_oprisk_data(OpriskSimulationConfig(seed=42))
        assert a.loss_events.equals(b.loss_events)
        assert a.income_statement.equals(b.income_statement)

    @staticmethod
    def test_different_seed_differs():
        a = generate_oprisk_data(OpriskSimulationConfig(seed=42))
        b = generate_oprisk_data(OpriskSimulationConfig(seed=99))
        assert not a.loss_events.equals(b.loss_events)

    @staticmethod
    def test_loss_event_columns_and_ranges(sim_data):
        events = sim_data.loss_events
        for col in [
            "event_id",
            "biz_line",
            "event_type",
            "loss_amount",
            "recovery_amount",
            "occurrence_date",
            "discovery_date",
        ]:
            assert col in events.columns
        assert (events["loss_amount"] >= 0).all()
        assert (events["recovery_amount"] >= 0).all()
        # 事件类型与业务条线均在枚举范围内
        valid_types = {t.value for t in EventType}
        valid_lines = {b.value for b in BusinessLine}
        assert set(events["event_type"].unique()).issubset(valid_types)
        assert set(events["biz_line"].unique()).issubset(valid_lines)

    @staticmethod
    def test_income_statement_shape(sim_data):
        stmt = sim_data.income_statement
        assert len(stmt) == sim_data.config.n_years
        assert "gross_income" in stmt.columns
        assert (stmt["gross_income"] > 0).all()

    @staticmethod
    def test_rcsa_and_kri_shapes(sim_data):
        rcsa = sim_data.rcsa_records
        assert rcsa["unit_id"].nunique() == sim_data.config.n_units
        assert set(rcsa["inherent_risk"].unique()).issubset({1, 2, 3, 4, 5})
        assert len(sim_data.kri_records) == sim_data.config.n_kris
