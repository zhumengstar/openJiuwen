"""损失数据收集（LDC）测试"""

import pandas as pd
from oprisk_engine import collect_loss_data


class TestLdc:
    """损失数据收集测试"""

    @staticmethod
    def sample_events():
        return pd.DataFrame(
            [
                {
                    "event_id": "E1",
                    "biz_line": "零售银行",
                    "event_type": "内部欺诈",
                    "loss_amount": 100.0,
                    "recovery_amount": 10.0,
                    "occurrence_date": "2023-01-01",
                    "discovery_date": "2023-01-02",
                },
                {
                    "event_id": "E2",
                    "biz_line": "零售银行",
                    "event_type": "外部欺诈",
                    "loss_amount": 200.0,
                    "recovery_amount": 50.0,
                    "occurrence_date": "2023-02-01",
                    "discovery_date": "2023-02-02",
                },
                {
                    "event_id": "E3",
                    "biz_line": "公司金融",
                    "event_type": "执行、交割和流程管理",
                    "loss_amount": 300.0,
                    "recovery_amount": 0.0,
                    "occurrence_date": "2023-03-01",
                    "discovery_date": "2023-03-02",
                },
            ]
        )

    @staticmethod
    def test_collect_totals():
        stats = collect_loss_data(TestLdc.sample_events())
        assert stats.total_events == 3
        assert stats.total_loss == 600.0
        # 净损失 = (100-10) + (200-50) + 300 = 540
        assert stats.total_net_loss == 540.0

    @staticmethod
    def test_aggregations():
        stats = collect_loss_data(TestLdc.sample_events())
        assert len(stats.by_biz_line) == 2
        assert len(stats.by_event_type) == 3
        # 零售银行损失总额 = 300
        retail = stats.by_biz_line[stats.by_biz_line["biz_line"] == "零售银行"].iloc[0]
        assert retail["total_loss"] == 300.0

    @staticmethod
    def test_severity_stats():
        stats = collect_loss_data(TestLdc.sample_events())
        assert stats.severity_stats["max"] == 300.0
        assert stats.severity_stats["mean"] == 200.0
        assert len(stats.top_events) == 3
