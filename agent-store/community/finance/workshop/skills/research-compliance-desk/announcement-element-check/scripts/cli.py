"""CLI for announcement-element-check."""

from __future__ import annotations

import argparse
import json
import logging
from pathlib import Path

from run import run

logger = logging.getLogger(__name__)


def _setup_cli_logging() -> None:
    """仅配置本模块 logger，避免 basicConfig 改写根 logger。"""
    if logger.handlers:
        return
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(message)s"))
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False


def main() -> None:
    _setup_cli_logging()
    p = argparse.ArgumentParser(description="公告要素检查")
    p.add_argument("--input", required=True, help="input json path")
    args = p.parse_args()
    payload = json.loads(Path(args.input).read_text(encoding="utf-8"))
    logger.info("%s", json.dumps(run(payload), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
