#!/usr/bin/env python3
"""校验 BCCP JSON。"""

from __future__ import annotations

import json
import sys

import bootstrap_paths  # noqa: F401
from bond_quote.parse_api import validate  # type: ignore
from cli_log import setup_cli_logging
from parse_env import load_skill_parse_env


def main(argv: list[str] | None = None) -> None:
    logger = setup_cli_logging()
    args = list(sys.argv[1:] if argv is None else argv)
    if len(args) < 1:
        logger.error("用法: python validate_bccp.py <corpus.json>")
        sys.exit(2)
    load_skill_parse_env()
    with open(args[0], encoding="utf-8") as f:
        payload = json.load(f)
    out = validate(payload)
    logger.info("%s", json.dumps(out, ensure_ascii=False, indent=2))
    sys.exit(0 if out.get("code") == 200 else 1)


if __name__ == "__main__":
    main()
