#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
validate_vault.py — 校验 wiki/ 下所有页面的 frontmatter 是否符合 Schema。

用法:
    python validate_vault.py --vault "D:/obsidian/edu/class-knowledge"

输出: {"checked": N, "violations": [...], "ok": true/false}
每条 violation: {"file":..., "type":..., "field":..., "issue":...}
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

REQUIRED = {
    "class": ["name", "grade"],
    "student": ["name", "class"],
    "weak_point": ["class", "student", "subject", "knowledge_point", "mastery", "status", "evidence"],
    "knowledge_point": ["subject"],
    "diagnostic": ["class", "date", "scope"],
}
STATUS_ENUM = {"open", "improving", "resolved"}
SCOPE_ENUM = {"class", "student"}


def parse_frontmatter(text: str):
    """极简 frontmatter 解析：支持 `key: value` 与单行 `[...]` 列表。"""
    if not text.startswith("---"):
        return {}, text
    m = re.match(r"^---\s*\n(.*?)\n---\s*\n?(.*)$", text, re.S)
    if not m:
        return {}, text
    fm_text, body = m.group(1), m.group(2)
    data = {}
    for line in fm_text.splitlines():
        mm = re.match(r"^([\w]+):\s*(.*)$", line)
        if not mm:
            continue
        k, v = mm.group(1), mm.group(2).strip()
        if v.startswith("[") and v.endswith("]"):
            inner = v[1:-1].strip()
            items = [x.strip().strip('"').strip("'") for x in inner.split(",") if x.strip()]
            data[k] = items
        else:
            data[k] = v
    return data, body


def validate_page(path: Path, violations):
    text = path.read_text(encoding="utf-8", errors="ignore")
    data, _ = parse_frontmatter(text)
    t = data.get("type")
    if not t:
        violations.append({"file": str(path), "type": None, "field": "type", "issue": "缺少 type 字段"})
        return
    if t not in REQUIRED:
        violations.append({"file": str(path), "type": t, "field": "type", "issue": f"未知 type: {t}"})
        return
    for field in REQUIRED[t]:
        if field not in data or data[field] in (None, "", [], {}):
            violations.append({"file": str(path), "type": t, "field": field, "issue": "必填字段缺失或为空"})
    # 枚举校验
    if t == "weak_point":
        if data.get("status") and data["status"] not in STATUS_ENUM:
            violations.append({"file": str(path), "type": t, "field": "status",
                               "issue": f"status 取值越界: {data['status']}"})
        try:
            m = float(data["mastery"])
            if not (0.0 <= m <= 1.0):
                violations.append({"file": str(path), "type": t, "field": "mastery",
                                   "issue": f"mastery 超出 0~1: {data['mastery']}"})
        except (TypeError, ValueError):
            violations.append({"file": str(path), "type": t, "field": "mastery",
                               "issue": f"mastery 非数值: {data.get('mastery')}"})
    if t == "diagnostic" and data.get("scope") and data["scope"] not in SCOPE_ENUM:
        violations.append({"file": str(path), "type": t, "field": "scope",
                           "issue": f"scope 取值越界: {data['scope']}"})


def main():
    ap = argparse.ArgumentParser(description="校验 Vault frontmatter")
    ap.add_argument("--vault", default="D:/obsidian/edu/class-knowledge")
    args = ap.parse_args()
    wiki = Path(args.vault) / "wiki"
    violations = []
    checked = 0
    if wiki.exists():
        for p in sorted(wiki.rglob("*.md")):
            if p.name.startswith("_"):
                continue
            checked += 1
            validate_page(p, violations)
    result = {"checked": checked, "violations": violations, "ok": len(violations) == 0}
    _log.info("%s", json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
