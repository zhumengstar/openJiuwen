#!/usr/bin/env python3
"""转介协作 Skill 自带只读脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/referral_packs.py --customer-id cust001
    python scripts/referral_packs.py --json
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
    parser = argparse.ArgumentParser(description="读取客户转介包（只读）")
    parser.add_argument("--customer-id", default="", help="缺省则按当前授权范围列出")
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
            "/api/professionals/referral-packs",
            {"customer_id": args.customer_id},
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
    _emit(f"转介包 {len(items)} 个（当前授权范围）")
    for pack in items:
        valid = "仍有效" if pack.get("still_valid") else "已失效"
        _emit(
            f"- [{valid}] {pack.get('id')}｜协作方={pack.get('party_id') or '未知'}"
            f"｜用途={pack.get('purpose') or '未知'}｜状态={pack.get('status')}"
        )
        recheck = pack.get("recheck") or {}
        if not recheck.get("passed") and recheck.get("reasons"):
            _emit(f"  失效原因：{'；'.join(str(r) for r in recheck['reasons'])}")
        elif not pack.get("still_valid"):
            _emit("  失效原因：未提供")
    if not items:
        _emit("- 当前无可见转介包（不是无法转介，需先走治理准入）")
    _emit("提示：共享内容需另行确认同意与用途；本脚本不发送、不共享。")
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
