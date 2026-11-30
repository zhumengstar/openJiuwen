"""日志：结构化输出与请求上下文自动注入。

- 每条日志自动带上 project_id / workspace_id / operator / trace_id；
- 默认 JSON 单行输出，便于采集；开发环境可切 text；
- 重复调用 configure_logging 只更新级别与格式，不会叠加 handler。
"""

from __future__ import annotations

import json
import logging
import sys
from datetime import UTC, datetime
from typing import Any, TextIO

from .context import try_current
from .errors import ErrorCode, ObserveError

_CONTEXT_FIELDS = ("project_id", "workspace_id", "operator", "trace_id")
_HANDLER_MARK = "_agent_observe_handler"
_SKIP_FIELDS = frozenset(
    {
        "args",
        "asctime",
        "created",
        "exc_info",
        "exc_text",
        "filename",
        "funcName",
        "levelname",
        "levelno",
        "lineno",
        "message",
        "module",
        "msecs",
        "msg",
        "name",
        "pathname",
        "process",
        "processName",
        "relativeCreated",
        "stack_info",
        "taskName",
        "thread",
        "threadName",
    }
)


class ContextFilter(logging.Filter):
    """把当前请求上下文写入日志记录；无上下文时填 "-"。"""

    def filter(self, record: logging.LogRecord) -> bool:
        ctx = try_current()
        for field in _CONTEXT_FIELDS:
            if getattr(record, field, None) is None:
                value = getattr(ctx, field, None) if ctx is not None else None
                setattr(record, field, value or "-")
        return True


class JsonFormatter(logging.Formatter):
    """单行 JSON 日志，附带 extra 字段与异常栈。"""

    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, Any] = {
            "ts": datetime.fromtimestamp(record.created, UTC).isoformat(
                timespec="milliseconds"
            ),
            "level": record.levelname,
            "logger": record.name,
            "message": record.getMessage(),
        }
        for field in _CONTEXT_FIELDS:
            payload[field] = getattr(record, field, "-")
        for key, value in record.__dict__.items():
            if key in _SKIP_FIELDS or key in _CONTEXT_FIELDS or key.startswith("_"):
                continue
            payload[key] = value
        if record.exc_info:
            payload["exc_info"] = self.formatException(record.exc_info)
        return json.dumps(payload, ensure_ascii=False, default=str)


class TextFormatter(logging.Formatter):
    """便于本地阅读的单行文本格式。"""

    def __init__(self) -> None:
        super().__init__(
            "%(asctime)s %(levelname)s [%(project_id)s/%(trace_id)s] "
            "%(name)s - %(message)s",
            datefmt="%Y-%m-%dT%H:%M:%S%z",
        )


def configure_logging(
    level: str | int = "INFO",
    *,
    json_output: bool = True,
    stream: TextIO | None = None,
) -> logging.Handler:
    """配置根日志；返回复用的 handler，重复调用不会叠加输出。"""

    root = logging.getLogger()
    handler = next(
        (item for item in root.handlers if getattr(item, _HANDLER_MARK, False)), None
    )
    if handler is not None and stream is not None:
        if getattr(handler, "stream", None) is not stream:
            root.removeHandler(handler)
            handler = None
    if handler is None:
        handler = logging.StreamHandler(stream or sys.stderr)
        setattr(handler, _HANDLER_MARK, True)
        root.addHandler(handler)

    handler.setFormatter(JsonFormatter() if json_output else TextFormatter())
    if not any(isinstance(item, ContextFilter) for item in handler.filters):
        handler.addFilter(ContextFilter())
    root.setLevel(_resolve_level(level))
    return handler


def _resolve_level(level: str | int) -> int:
    if isinstance(level, int) and not isinstance(level, bool):
        return level
    resolved = logging.getLevelName(str(level).strip().upper())
    if not isinstance(resolved, int):
        raise ObserveError(
            ErrorCode.CONFIG_INVALID,
            f"非法日志级别: {level!r}",
            detail={"supported": ["DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL"]},
        )
    return resolved


def get_logger(name: str = "agent_observe") -> logging.Logger:
    """获取业务 logger；上下文由根 handler 上的过滤器注入。"""

    return logging.getLogger(name)


__all__ = [
    "ContextFilter",
    "JsonFormatter",
    "TextFormatter",
    "configure_logging",
    "get_logger",
]
