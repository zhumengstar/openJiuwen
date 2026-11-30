#!/usr/bin/env python3
"""客户时间线 Skill 自带只读脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/customer_timeline.py --customer-id cust001 --limit 20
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


def _line(item: dict) -> str:
    parts = [
        f"- {item.get('occurred_at') or '发生时间未知'}｜{item.get('event_type')}",
        f"渠道={item.get('channel') or '未知'}",
        f"说话人={item.get('speaker') or '未标注'}",
        f"接收={item.get('received_at') or '未知'}",
    ]
    if item.get("synthetic"):
        parts.append("来源=合成/演示")
    text = (item.get("raw_text") or "").replace("\n", " ")[:80]
    if text:
        parts.append(f"内容：{text}")
    return "｜".join(parts)


def main() -> int:
    parser = argparse.ArgumentParser(description="读取客户事件时间线（只读）")
    parser.add_argument("--customer-id", required=True)
    parser.add_argument("--limit", type=int, default=20)
    parser.add_argument("--cursor", default="")
    parser.add_argument("--base-url", default=os.environ.get("CDP_SKILL_BASE_URL") or DEFAULT_BASE_URL)
    parser.add_argument("--token", default=os.environ.get("CDP_SKILL_TOKEN") or os.environ.get("CDP_TOKEN") or "")
    parser.add_argument("--purpose", default=os.environ.get("CDP_SKILL_PURPOSE") or "")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    if not args.token:
        _emit("缺少 token：请设置 CDP_SKILL_TOKEN 或传 --token", err=True)
        return 2
    try:
        data = _get(
            args.base_url,
            f"/api/customers/{urllib.parse.quote(args.customer_id)}/timeline",
            {"limit": args.limit, "cursor": args.cursor},
            args.token,
            args.purpose,
        )
    except urllib.error.HTTPError as exc:
        _emit(f"服务端拒绝或出错：HTTP {exc.code} {exc.read().decode('utf-8', 'replace')[:300]}", err=True)
        return 3
    except urllib.error.URLError as exc:
        _emit(f"无法连接服务端：{exc.reason}", err=True)
        return 4

    if args.json:
        _emit(json.dumps(data, ensure_ascii=False, indent=2))
        return 0

    items = data.get("items") or []
    _emit(f"客户 {data.get('customer_id')} 时间线 {len(items)} 条（页大小 {data.get('limit')}）")
    for item in items:
        _emit(_line(item))
    unknown = data.get("unknown_occurred") or []
    if unknown:
        _emit(f"\n发生时间未知 {len(unknown)} 条（不与已知时间混排）：")
        for item in unknown:
            _emit(_line(item))
    if data.get("has_more"):
        _emit(f"\n还有更多：next_cursor={data.get('next_cursor')}")
    if data.get("note"):
        _emit(str(data["note"]))
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
