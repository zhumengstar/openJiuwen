from __future__ import annotations

from agent_observe.common.errors import ErrorCode, ObserveError


def test_payload_shape() -> None:
    err = ObserveError(ErrorCode.CONTEXT_MISSING, "缺少上下文", detail={"a": 1})
    payload = err.to_payload("trace-1")

    assert payload == {
        "error": {
            "code": 106600,
            "name": "CONTEXT_MISSING",
            "message": "缺少上下文",
            "detail": {"a": 1},
            "trace_id": "trace-1",
        }
    }
    assert err.http_status == 400
    assert "CONTEXT_MISSING" in str(err)


def test_http_status_mapping() -> None:
    assert ObserveError(ErrorCode.UNAUTHORIZED, "x").http_status == 401
    assert ObserveError(ErrorCode.NOT_FOUND, "x").http_status == 404
    assert ObserveError(ErrorCode.CLICKHOUSE_CONNECT_FAILED, "x").http_status == 503
    assert ObserveError(ErrorCode.UNKNOWN, "x").http_status == 500


def test_default_detail_is_empty_dict() -> None:
    assert ObserveError(ErrorCode.UNKNOWN, "x").detail == {}
