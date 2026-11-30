#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
scan_raw.py — 扫描 raw/ 下未处理的原始证据，输出待处理清单（JSON）。

用法:
    python scan_raw.py --vault "D:/obsidian/edu/class-knowledge"
    python scan_raw.py --vault "..." --log ".../log.md"   # 排除已在 log.md 记录的处理项

输出: {"pending_sources": [...], "count": N}
"""
import argparse
import json
import logging
import re
import sys
from pathlib import Path

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
_log = logging.getLogger(__name__)
if not _log.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_handler)
_log.setLevel(logging.INFO)
_log.propagate = False

RAW_SUBDIRS = ["exams", "homework", "wrong_questions", "chat", "observations"]


def scan(vault: Path):
    raw = vault / "raw"
    pending = []
    if not raw.exists():
        return pending
    for sub in RAW_SUBDIRS:
        d = raw / sub
        if not d.is_dir():
            continue
        for f in sorted(d.rglob("*")):
            if f.is_file() and f.name.lower() != "readme.md":
                rel = f.relative_to(vault).as_posix()
                pending.append(rel)
    return pending


def filter_processed(pending, log_path: Path):
    if not log_path or not log_path.exists():
        return pending
    text = log_path.read_text(encoding="utf-8", errors="ignore")
    processed = set(re.findall(r"来源:(raw/[^\s|]+)", text))
    return [p for p in pending if p not in processed]


def main():
    ap = argparse.ArgumentParser(description="扫描 raw/ 未处理来源")
    ap.add_argument("--vault", default="D:/obsidian/edu/class-knowledge")
    ap.add_argument("--log", default=None, help="log.md 路径，用于排除已处理项")
    args = ap.parse_args()

    vault = Path(args.vault)
    pending = scan(vault)
    pending = filter_processed(pending, Path(args.log) if args.log else (vault / "log.md"))

    payload = {"pending_sources": pending, "count": len(pending)}
    _log.info("%s", json.dumps(payload, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
