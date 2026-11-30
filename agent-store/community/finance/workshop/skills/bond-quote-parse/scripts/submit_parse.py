"""CLI：提交 BCCP 解析（调用场景 Agent bond_quote.parse_api）。"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import bootstrap_paths  # noqa: F401
from bond_quote.parse_api import batch  # type: ignore
from cli_log import setup_cli_logging, write_stdout_line


def main(argv: list[str] | None = None) -> None:
    logger = setup_cli_logging()
    parser = argparse.ArgumentParser(description="bond-quote-parse: BCCP batch parse")
    parser.add_argument("bccp_json", type=Path, help="BCCP JSON 文件路径")
    parser.add_argument("--debug", action="store_true")
    args = parser.parse_args(argv)

    payload = json.loads(args.bccp_json.read_text(encoding="utf-8"))
    out = batch(payload, debug=args.debug)
    write_stdout_line(json.dumps(out, ensure_ascii=False, indent=2))
    if out.get("code") != 200:
        logger.error("parse failed: %s", out.get("message") or out.get("code"))
        sys.exit(1)
    sys.exit(0)


if __name__ == "__main__":
    main()
