from __future__ import annotations

import logging

from rag_extract_split.cli_logger import (
    _now_iso,
    configure_cli_console_logging,
    log_execution,
)


def test_now_iso_returns_timezone_aware_timestamp() -> None:
    value = _now_iso()
    assert "T" in value
    assert value[-6] in "+-" or value.endswith("Z")


def test_configure_cli_console_logging_returns_none() -> None:
    assert configure_cli_console_logging() is None


def test_configure_cli_console_logging_does_not_touch_root_logger() -> None:
    root_handler_count = len(logging.getLogger().handlers)
    configure_cli_console_logging()
    assert len(logging.getLogger().handlers) == root_handler_count
    package_logger = logging.getLogger("rag_extract_split")
    assert package_logger.handlers
    assert package_logger.propagate is False


def test_log_execution_does_not_raise() -> None:
    log_execution(["--help"], "success", {"returncode": 0, "stdout": "", "stderr": ""}, 0.01)
