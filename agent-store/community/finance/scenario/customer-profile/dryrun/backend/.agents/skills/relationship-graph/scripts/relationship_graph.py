#!/usr/bin/env python3
"""关系图谱 Skill 自带只读脚本（独立运行，仅依赖 Python 标准库）。

用法：
    python scripts/relationship_graph.py --subject-id cust001 --max-depth 2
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
    parser = argparse.ArgumentParser(description="读取客户关系图谱（只读）")
    parser.add_argument("--subject-id", required=True)
    parser.add_argument("--max-depth", type=int, default=2)
    parser.add_argument("--predicate", default="", help="逗号分隔的谓词类型过滤")
    parser.add_argument("--at", default="", help="业务时点（ISO8601，可选）")
    parser.add_argument("--known-at", default="", help="系统获知时点（ISO8601，可选）")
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
            "/api/v2/graph",
            {
                "subject_id": args.subject_id,
                "max_depth": args.max_depth,
                "predicate": args.predicate,
                "at": args.at,
                "known_at": args.known_at,
            },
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

    counts = data.get("counts") or {}
    _emit(
        f"图谱（视角 {data.get('view')}）节点 {counts.get('nodes')} / 边 {counts.get('edges')}"
        f"｜裁剪边 {counts.get('hidden_restricted')}｜截断={data.get('truncated')}"
    )
    for node in data.get("nodes") or []:
        _emit(
            f"- 节点 {node.get('id')}"
            f"（{node.get('subject_type') or node.get('type') or '未知'}）{node.get('display_name') or ''}"
        )
    for edge in data.get("edges") or []:
        _emit(
            f"- 关系 {edge.get('source')} --{edge.get('label') or edge.get('predicate')}--> {edge.get('target')}"
            f"｜状态={edge.get('status')}｜有效={edge.get('valid_from') or '未知'}~{edge.get('valid_to') or '未定'}"
        )
    if data.get("hidden_restricted"):
        _emit("提示：存在因当前授权不可见的关系（只给数量，不给内容）。")
    _emit("提示：节点可见不等于边可见；缺控制证据不宣布控制结论。")
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    sys.exit(main())
