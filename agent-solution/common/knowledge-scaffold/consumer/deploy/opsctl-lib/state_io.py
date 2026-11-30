#!/usr/bin/env python3
"""Small filesystem helpers used by release deployment scripts."""

from __future__ import annotations

import argparse
import json
import logging
import os
import sys
from pathlib import Path

LOGGER = logging.getLogger(__name__)
OPERATIONS = (
    "fsync-file",
    "replace",
    "fsync-dir",
    "encode",
    "decode",
    "manifest-digest",
)


def _configure_logging() -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter("%(message)s"))
    LOGGER.handlers.clear()
    LOGGER.addHandler(handler)
    LOGGER.setLevel(logging.INFO)
    LOGGER.propagate = False


def main() -> int:
    _configure_logging()
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=OPERATIONS)
    parser.add_argument("paths", nargs="+")
    args = parser.parse_args()

    if args.operation == "encode":
        value = args.paths[0]
        if any(ch in value for ch in "\x00\r\n"):
            raise SystemExit("path contains an unsupported control character")
        LOGGER.info("%s", value.encode("utf-8").hex())
        return 0
    if args.operation == "decode":
        try:
            value = bytes.fromhex(args.paths[0]).decode("utf-8")
        except ValueError as exc:
            raise SystemExit(f"invalid encoded path: {exc}") from exc
        if not value.startswith("/") or any(ch in value for ch in "\x00\r\n"):
            raise SystemExit("decoded path must be absolute and contain no control characters")
        LOGGER.info("%s", value)
        return 0
    if args.operation == "manifest-digest":
        payload = json.loads(Path(args.paths[0]).read_text(encoding="utf-8"))
        digest = payload.get("tree_sha256")
        if not isinstance(digest, str) or len(digest) != 64:
            raise SystemExit("invalid storage tree digest")
        LOGGER.info("%s", digest)
        return 0
    if args.operation == "replace":
        if len(args.paths) != 2:
            raise SystemExit("replace requires source and target")
        os.replace(args.paths[0], args.paths[1])
        return 0
    if len(args.paths) != 1:
        raise SystemExit(f"{args.operation} requires one path")
    path = Path(args.paths[0])
    directory_flag = getattr(os, "O_DIRECTORY", 0) if args.operation == "fsync-dir" else 0
    descriptor = os.open(path, os.O_RDONLY | directory_flag, 0o600)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
