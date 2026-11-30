"""Traceable backend logging for CLI and file audit."""
from __future__ import annotations

import json
import logging
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, TextIO

from .config import LOG_DIR
from .pan import sanitize_conversation_id
from .paths import SKILL_ROOT

logger = logging.getLogger(__name__)
if not logger.handlers:
    _stderr_handler = logging.StreamHandler(sys.stderr)
    _stderr_handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(_stderr_handler)
    logger.propagate = False
logger.setLevel(logging.INFO)


class TraceLogger:
    """stderr 仅输出关键步骤一行摘要；完整 JSON 载荷仅写入日志文件。"""

    def __init__(self, conversation_id: str, *, echo: bool = True):
        self.conversation_id = sanitize_conversation_id(conversation_id)
        self.echo = echo
        self._entries: list[dict[str, Any]] = []
        log_root = SKILL_ROOT / LOG_DIR
        log_root.mkdir(parents=True, exist_ok=True)
        self._file_path = log_root / f"{self.conversation_id}.log"
        self._fp: TextIO | None = self._file_path.open("a", encoding="utf-8")

    def close(self) -> None:
        if self._fp is not None:
            self._fp.close()
            self._fp = None

    def __del__(self) -> None:
        try:
            self.close()
        except Exception:
            logger.debug("TraceLogger close failed in __del__", exc_info=True)

    def log(self, phase: str, message: str, *, echo: bool | None = None, **fields: Any) -> None:
        payload = fields.pop("payload", None)
        entry: dict[str, Any] = {
            "ts": datetime.now(timezone.utc).isoformat(timespec="milliseconds"),
            "conversationId": self.conversation_id,
            "phase": phase,
            "message": message,
            **fields,
        }
        if payload is not None:
            entry["payload"] = payload
        self._entries.append(entry)
        line = self._format_line(entry)
        if self._fp is None:
            self._fp = self._file_path.open("a", encoding="utf-8")
        self._fp.write(line + "\n")
        if payload is not None:
            self._fp.write(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        self._fp.flush()
        use_echo = self.echo if echo is None else echo
        if use_echo:
            logger.info("%s", line)

    def log_json(self, phase: str, label: str, payload: Any, *, echo: bool | None = None) -> None:
        """兼容旧调用：摘要写 stderr，完整 JSON 仅落盘。"""
        self.log(phase, label, payload=payload, echo=echo)

    @staticmethod
    def _format_line(entry: dict[str, Any]) -> str:
        base = f"[{entry['ts']}] [{entry['conversationId']}] [{entry['phase']}] {entry['message']}"
        extras = {
            k: v
            for k, v in entry.items()
            if k not in {"ts", "conversationId", "phase", "message", "payload"}
        }
        if extras:
            base += " " + json.dumps(extras, ensure_ascii=False)
        return base

    @property
    def file_path(self) -> Path:
        return self._file_path
