from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest
from pydantic import ValidationError

from agent_observe.storage.models import MetricPoint, RowModel, TraceRecord


def test_trace_row_serialization() -> None:
    record = TraceRecord(
        trace_id="t-1",
        project_id="p-1",
        start_time=datetime(2026, 1, 1, 8, 0, 0),
        tags={"channel": "api"},
        attributes={"steps": 3},
    )

    row = record.to_row()
    assert row["start_time"].utcoffset() == timedelta(0)
    assert row["tags"] == '{"channel":"api"}'
    assert row["attributes"] == '{"steps":3}'
    assert row["status"] == "ok"
    assert tuple(row) == TraceRecord.columns()


def test_timezone_normalized_to_utc() -> None:
    shanghai = timezone(timedelta(hours=8))
    record = TraceRecord(
        trace_id="t-1",
        project_id="p-1",
        start_time=datetime(2026, 1, 1, 8, 0, 0, tzinfo=shanghai),
    )
    assert record.start_time.hour == 0
    assert record.start_time.tzinfo == timezone.utc


def test_metric_point_requires_known_granularity() -> None:
    point = MetricPoint(
        project_id="p-1",
        metric="latency_p95",
        granularity="hour",
        window_start=datetime(2026, 1, 1, 0, 0, 0),
        window_end=datetime(2026, 1, 1, 1, 0, 0),
        dims={"agent_id": "a-1"},
        value=12.5,
    )
    assert point.to_row()["dims"] == '{"agent_id":"a-1"}'

    with pytest.raises(ValidationError):
        MetricPoint(
            project_id="p-1",
            metric="latency_p95",
            granularity="year",
            window_start=datetime(2026, 1, 1),
            window_end=datetime(2026, 1, 2),
            value=1,
        )


def test_extra_field_rejected_and_model_frozen() -> None:
    with pytest.raises(ValidationError):
        TraceRecord(
            trace_id="t-1",
            project_id="p-1",
            start_time=datetime(2026, 1, 1),
            unknown=1,
        )

    record = TraceRecord(
        trace_id="t-1", project_id="p-1", start_time=datetime(2026, 1, 1)
    )
    with pytest.raises(ValidationError):
        record.trace_id = "t-2"  # type: ignore[misc]


def test_base_model_requires_table() -> None:
    class Anonymous(RowModel):
        pass

    with pytest.raises(Exception):
        Anonymous.table_name()
