#!/usr/bin/env python3
"""名单经营 Skill 自带检索脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/prospect_search.py --tier 金卡 --limit 20
    python scripts/prospect_search.py --q 教育 --json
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
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main() -> int:
    parser = argparse.ArgumentParser(description="受控客户检索（只读）")
    parser.add_argument("--q", default="", help="关键词（姓名/备注等）")
    parser.add_argument("--city", default="", help="城市")
    parser.add_argument("--tier", default="", help="分层（官方中文：普通/金卡/白金/私行/小微）")
    parser.add_argument("--limit", type=int, default=20)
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
            "/api/prospects/search",
            {"q": args.q, "city": args.city, "tier": args.tier, "limit": args.limit},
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
    _emit(f"命中 {data.get('matched', len(items))} 人（授权范围内共 {data.get('total_in_scope', '未知')} 人）")
    for row in items:
        aum = row.get("aum")
        _emit(f"- {row.get('name')}｜分层={row.get('tier') or '未知'}｜AUM={aum if aum is not None else '未知'}")
    if data.get("note"):
        _emit(str(data["note"]))
    _emit("提示：授权过滤先于计数；未知字段写未知，不推测范围外客户。")
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
