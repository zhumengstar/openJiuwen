#!/usr/bin/env python3
"""行动结果 Skill 自带只读脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/action_outcome.py --action-id act_001
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request


def _emit(text: object, *, err: bool = False) -> None:
    """输出一行文本（脚本输出契约，不经 print 内置）。"""
    (sys.stderr if err else sys.stdout).write(f"{text}\n")


DEFAULT_BASE_URL = "http://127.0.0.1:28030"


def _get(base: str, path: str, params: dict, token: str, purpose: str) -> dict:
    query = {k: v for k, v in (params or {}).items() if v not in (None, "")}
    url = f"{base.rstrip('/')}{path}" + (f"?{urllib.parse.urlencode(query)}" if query else "")
    headers = {"Accept": "application/json", "Authorization": f"Bearer {token}"}
    if purpose:
        headers["X-Purpose"] = purpose
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main() -> int:
    parser = argparse.ArgumentParser(description="读取行动结果与迁移历史（只读）")
    parser.add_argument("--action-id", required=True)
    parser.add_argument("--base-url", default=os.environ.get("CDP_SKILL_BASE_URL") or DEFAULT_BASE_URL)
    parser.add_argument("--token", default=os.environ.get("CDP_SKILL_TOKEN") or os.environ.get("CDP_TOKEN") or "")
    parser.add_argument("--purpose", default=os.environ.get("CDP_SKILL_PURPOSE") or "")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    if not args.token:
        _emit("缺少 token：请设置 CDP_SKILL_TOKEN 或传 --token", err=True)
        return 2
    action_path = f"/api/actions/{urllib.parse.quote(args.action_id)}"
    try:
        outcomes = _get(args.base_url, f"{action_path}/outcomes", {}, args.token, args.purpose)
        history = _get(args.base_url, f"{action_path}/history", {}, args.token, args.purpose)
    except urllib.error.HTTPError as exc:
        _emit(f"服务端拒绝或出错：HTTP {exc.code} {exc.read().decode('utf-8', 'replace')[:300]}", err=True)
        return 3
    except urllib.error.URLError as exc:
        _emit(f"无法连接服务端：{exc.reason}", err=True)
        return 4

    if args.json:
        _emit(json.dumps({"outcomes": outcomes, "history": history}, ensure_ascii=False, indent=2))
        return 0

    rows = outcomes.get("items") or []
    _emit(f"行动 {args.action_id} 结果 {len(rows)} 条")
    for row in rows:
        evidence = row.get("evidence") or {}
        source = evidence.get("source") if isinstance(evidence, dict) else None
        _emit(
            f"- {row.get('outcome_type')}｜来源={source or row.get('source') or '未知'}"
            f"｜人工={row.get('manual')}｜发生={row.get('occurred_at') or '未知'}"
        )
    if not rows:
        _emit("- 未记录结果（不推断已触达或已转化）")
    events = history.get("items") or []
    _emit(f"\n迁移/操作历史 {len(events)} 条")
    for row in events:
        _emit(f"- {row.get('at')}｜{row.get('actor')}｜{row.get('action')}｜{row.get('reason') or ''}")
    _emit("\n提示：converted 只说明系统记录已转化，不等于真实成交；演练/合成要单独标注。")
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
