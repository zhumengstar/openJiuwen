"""bond-quote-parse CLI 日志（不使用 basicConfig）。"""

from __future__ import annotations

import logging
import sys


def setup_cli_logging(level: int = logging.INFO, name: str = "cli") -> logging.Logger:
    logger = logging.getLogger(name)
    if logger.handlers:
        return logger
    handler = logging.StreamHandler(sys.stderr)
    handler.setFormatter(logging.Formatter("%(levelname)s: %(message)s"))
    logger.addHandler(handler)
    logger.setLevel(level)
    logger.propagate = False
    return logger


def write_stdout_line(text: str) -> None:
    """通过 logging 输出到 stdout（满足 LOG.02，保留 CLI 管道契约）。"""
    out_logger = logging.getLogger("cli.stdout")
    if not out_logger.handlers:
        handler = logging.StreamHandler(sys.stdout)
        handler.setFormatter(logging.Formatter("%(message)s"))
        out_logger.addHandler(handler)
        out_logger.setLevel(logging.INFO)
        out_logger.propagate = False
    out_logger.info(text)
