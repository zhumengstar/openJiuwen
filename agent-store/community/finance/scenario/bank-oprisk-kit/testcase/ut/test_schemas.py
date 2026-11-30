"""pydantic 数据契约校验测试"""

import pytest
from oprisk_engine import (
    BusinessLine,
    EventType,
    GrossIncomeRecord,
    KriRecord,
    LossEventRecord,
    RcsaRecord,
)
from pydantic import ValidationError


class TestSchemas:
    """pydantic 数据契约测试"""

    @staticmethod
    def test_loss_event_record_valid(loss_event_row):
        record = LossEventRecord(**loss_event_row)
        assert record.net_loss == 900_000.0
        assert record.event_type == EventType.INTERNAL_FRAUD

    @staticmethod
    def test_loss_event_negative_amount_rejected(loss_event_row):
        loss_event_row["loss_amount"] = -1.0
        with pytest.raises(ValidationError):
            LossEventRecord(**loss_event_row)

    @staticmethod
    def test_rcsa_risk_level_range():
        RcsaRecord(
            unit_id="U1", biz_line="公司金融", risk_category="内部欺诈", inherent_risk=1, control_effectiveness=5
        )
        with pytest.raises(ValidationError):
            RcsaRecord(
                unit_id="U1", biz_line="公司金融", risk_category="内部欺诈", inherent_risk=6, control_effectiveness=5
            )
        with pytest.raises(ValidationError):
            RcsaRecord(
                unit_id="U1", biz_line="公司金融", risk_category="内部欺诈", inherent_risk=3, control_effectiveness=0
            )

    @staticmethod
    def test_kri_direction_literal():
        record = KriRecord(
            kri_id="K1",
            name="系统可用率",
            biz_line="零售银行",
            value=99.0,
            threshold_warning=95.0,
            threshold_critical=90.0,
            direction="lower",
        )
        assert record.direction == "lower"
        with pytest.raises(ValidationError):
            KriRecord(
                kri_id="K2",
                name="x",
                biz_line="零售银行",
                value=1.0,
                threshold_warning=2.0,
                threshold_critical=3.0,
                direction="sideways",
            )

    @staticmethod
    def test_gross_income_record_computed():
        record = GrossIncomeRecord(
            year=2023,
            interest_income=100.0,
            interest_expense=60.0,
            dividend_income=10.0,
            dividend_expense=4.0,
            fee_income=20.0,
            other_income=8.0,
        )
        # 毛收入 = (100-60) + (10-4) + 20 + 8 = 74
        assert record.gross_income == pytest.approx(74.0)

    @staticmethod
    def test_enum_member_counts():
        assert len(list(EventType)) == 7
        assert len(list(BusinessLine)) == 8
