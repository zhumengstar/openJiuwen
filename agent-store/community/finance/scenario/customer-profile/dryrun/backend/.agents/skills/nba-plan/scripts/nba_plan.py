#!/usr/bin/env python3
"""NBA 建议 Skill 自带只读脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/nba_plan.py --customer-id cust001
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
    parser = argparse.ArgumentParser(description="读取客户 NBA 建议（只读）")
    parser.add_argument("--customer-id", required=True)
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
            f"/api/customers/{urllib.parse.quote(args.customer_id)}/nba",
            {},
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
    eligible = [x for x in items if x.get("eligible")]
    _emit(f"NBA 候选 {len(items)} 条（可执行 {len(eligible)}）")
    for item in items:
        status = "可执行" if item.get("eligible") else "已排除"
        _emit(f"- [{status}] {item.get('title')}｜产品={item.get('target_product')}｜到期={item.get('expires_at') or '未定'}")
        if item.get("matched_reasons"):
            _emit(f"  命中：{'；'.join(item['matched_reasons'])}")
        if item.get("excluded_reasons"):
            _emit(f"  排除：{'；'.join(item['excluded_reasons'])}")
        if item.get("basis_refs"):
            _emit(f"  依据：{', '.join(item['basis_refs'])}")
    _emit("提示：NBA 是规则建议不是客户 State；排除≠低优先级；到期后建议失效。")
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
