"""日志测试：上下文注入、JSON 结构、幂等配置。"""

from __future__ import annotations

import io
import json
import logging

import pytest

from agent_observe.common.context import RequestContext, bind
from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.common.log import TextFormatter, configure_logging

_LOGGER = logging.getLogger("agent_observe.tests.log")


@pytest.fixture()
def stream() -> io.StringIO:
    return io.StringIO()


def _cleanup(handler: logging.Handler) -> None:
    logging.getLogger().removeHandler(handler)


def test_json_log_injects_request_context(stream: io.StringIO) -> None:
    handler = configure_logging("INFO", json_output=True, stream=stream)
    ctx = RequestContext(
        project_id="p-1", workspace_id="w-1", operator="alice", trace_id="t-1"
    )
    try:
        with bind(ctx):
            _LOGGER.info("轨迹已写入", extra={"span_count": 3})
    finally:
        _cleanup(handler)

    payload = json.loads(stream.getvalue().strip())
    assert payload["level"] == "INFO"
    assert payload["message"] == "轨迹已写入"
    assert payload["project_id"] == "p-1"
    assert payload["workspace_id"] == "w-1"
    assert payload["operator"] == "alice"
    assert payload["trace_id"] == "t-1"
    assert payload["span_count"] == 3


def test_log_without_context_uses_placeholder(stream: io.StringIO) -> None:
    handler = configure_logging("INFO", json_output=True, stream=stream)
    try:
        _LOGGER.info("后台任务")
    finally:
        _cleanup(handler)

    payload = json.loads(stream.getvalue().strip())
    assert payload["project_id"] == "-"
    assert payload["trace_id"] == "-"


def test_configure_is_idempotent_and_switches_format(stream: io.StringIO) -> None:
    first = configure_logging("INFO", json_output=True, stream=stream)
    second = configure_logging("DEBUG", json_output=False, stream=stream)
    try:
        assert first is second
        assert isinstance(first.formatter, TextFormatter)
        assert logging.getLogger().level == logging.DEBUG
    finally:
        _cleanup(second)


def test_text_format_contains_trace_id(stream: io.StringIO) -> None:
    handler = configure_logging("INFO", json_output=False, stream=stream)
    ctx = RequestContext(project_id="p-2", trace_id="t-2")
    try:
        with bind(ctx):
            _LOGGER.warning("慢查询")
    finally:
        _cleanup(handler)

    line = stream.getvalue().strip()
    assert "WARNING" in line
    assert "p-2/t-2" in line
    assert "慢查询" in line


@pytest.mark.parametrize("level", ["VERBOSE", "INFO2"])
def test_invalid_level_rejected(level: str) -> None:
    with pytest.raises(ObserveError) as err:
        configure_logging(level)
    assert err.value.code is ErrorCode.CONFIG_INVALID
