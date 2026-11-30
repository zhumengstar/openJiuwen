#!/usr/bin/env python3
"""行动效果 Skill 自带只读脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/value_funnel.py --window-days 30
    python scripts/value_funnel.py --drill false --outcome-origin real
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


def _print_groups(groups: list[dict], prefix: str = "") -> None:
    for g in groups:
        stages = g.get("stages") or {}
        rate = g.get("conversion_rate")
        rate_text = f"{rate:.2%}" if isinstance(rate, (int, float)) else "隐藏（样本不足或分母为 0）"
        _emit(
            f"{prefix}- {g.get('action_type')}｜创建={stages.get('created')} 触达={stages.get('contacted')}"
            f" 反馈={stages.get('feedback')} 转化={stages.get('converted')} 流失={stages.get('lost')}"
            f"｜转化率={rate_text}"
        )
        if g.get("note"):
            _emit(f"{prefix}  {g['note']}")


def main() -> int:
    parser = argparse.ArgumentParser(description="读取行动类型漏斗（只读）")
    parser.add_argument("--window-days", type=int, default=30)
    parser.add_argument("--drill", choices=["true", "false"], default=None, help="true=演练 false=正式（缺省=全部）")
    parser.add_argument("--outcome-origin", choices=["real", "synthetic", "unknown"], default=None)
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
            "/api/actions/funnel-by-type",
            {"window_days": args.window_days, "drill": args.drill, "outcome_origin": args.outcome_origin},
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

    window = data.get("window") or {}
    _emit(
        f"口径：流程={data.get('scope')}｜来源={data.get('outcome_origin')}"
        f"｜窗口={window.get('days')} 天（{window.get('start')} ~ {window.get('end')}）"
    )
    _emit(f"去重：{data.get('dedup')}；分母：{data.get('denominators')}")
    _emit("\n主分组：")
    _print_groups(data.get("groups") or [])
    by_origin = data.get("by_origin") or {}
    for origin in ("real", "synthetic", "unknown"):
        block = by_origin.get(origin)
        if not block:
            continue
        _emit(f"\n来源分档 {origin}（{block.get('groups_total')} 类）：")
        _print_groups(block.get("groups") or [])
    if data.get("attribution_note"):
        _emit("\n" + str(data["attribution_note"]))
    if data.get("bias_note"):
        _emit(str(data["bias_note"]))
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
