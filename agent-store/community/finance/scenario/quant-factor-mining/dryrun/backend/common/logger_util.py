"""简单日志输出（dryrun，基于 logging）。"""

from __future__ import annotations

import logging

_logger = logging.getLogger("quant_factor_mining.dryrun")
if not _logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("[%(levelname)s] %(message)s"))
    _logger.addHandler(_handler)
    _logger.setLevel(logging.INFO)
    _logger.propagate = False


def info(msg: str) -> None:
    _logger.info("%s", msg)


def warning(msg: str) -> None:
    _logger.warning("%s", msg)


def error(msg: str) -> None:
    _logger.error("%s", msg)
