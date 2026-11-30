#!/usr/bin/env python3
"""客户洞察 Skill 自带只读取数脚本（独立运行，仅依赖 Python 标准库）。

Agent Skills 规范约束：
- 不 import 本项目任何模块，不假设当前工作目录；整个 skill 目录可独立复制使用。
- 只调用服务端公开 HTTP 接口：授权、脱敏、有效窗口与核验裁决全部在服务端完成。
- 只读：不创建/迁移/写回任何业务数据，不发送任何消息。

用法：
    python scripts/customer_brief.py --customer-id cust001
    python scripts/customer_brief.py --customer-id cust001 --include-history --with-actions
    python scripts/customer_brief.py --customer-id cust001 --json

环境变量（均可用命令行覆盖）：
    CDP_SKILL_BASE_URL  服务地址，默认 http://127.0.0.1:28030
    CDP_SKILL_TOKEN     Bearer token（必填，除非 --token）
    CDP_SKILL_PURPOSE   业务用途（可选，透传 X-Purpose）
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


def _endpoint(base_url: str, path: str, params: dict | None = None) -> str:
    base = (base_url or DEFAULT_BASE_URL).rstrip("/")
    query = {k: v for k, v in (params or {}).items() if v not in (None, "")}
    suffix = f"?{urllib.parse.urlencode(query)}" if query else ""
    return f"{base}{path}{suffix}"


def _request(method: str, url: str, token: str, purpose: str = "") -> dict:
    headers = {"Accept": "application/json", "Authorization": f"Bearer {token}"}
    if purpose:
        headers["X-Purpose"] = purpose
    data = b"" if method == "POST" else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _fmt_state(state: dict) -> str:
    window = f"{state.get('display_from') or '未知'} ~ {state.get('display_to') or '未知'}"
    current = state.get("is_current_effective")
    current_text = {True: "当前有效", False: f"非当前({state.get('noncurrent_reason') or '未标注'})"}.get(
        current, "当前性未标注"
    )
    verification = state.get("verification") or "unknown"
    return (
        f"- {state.get('state_type')}:{state.get('state_key')} [{state.get('status')}]"
        f" 核验={verification} 窗口={window} {current_text}"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="读取单个客户的受控画像与状态（只读）")
    parser.add_argument("--customer-id", required=True, help="客户主体 ID")
    parser.add_argument("--base-url", default=os.environ.get("CDP_SKILL_BASE_URL") or DEFAULT_BASE_URL)
    parser.add_argument("--token", default=os.environ.get("CDP_SKILL_TOKEN") or os.environ.get("CDP_TOKEN") or "")
    parser.add_argument("--purpose", default=os.environ.get("CDP_SKILL_PURPOSE") or "", help="业务用途（X-Purpose）")
    parser.add_argument("--include-history", action="store_true", help="包含历史版本")
    parser.add_argument("--with-actions", action="store_true", help="同时列出该客户行动")
    parser.add_argument("--json", action="store_true", help="输出原始 JSON（机器可读）")
    args = parser.parse_args()

    if not args.token:
        _emit("缺少 token：请设置 CDP_SKILL_TOKEN 或传 --token", err=True)
        return 2

    try:
        states = _request(
            "GET",
            _endpoint(
                args.base_url,
                f"/api/customers/{urllib.parse.quote(args.customer_id)}/states",
                {"include_history": "true" if args.include_history else "false"},
            ),
            args.token,
            args.purpose,
        )
        summary = _request(
            "GET",
            _endpoint(args.base_url, f"/api/customers/{urllib.parse.quote(args.customer_id)}/summary"),
            args.token,
            args.purpose,
        )
        actions = None
        if args.with_actions:
            actions = _request(
                "GET",
                _endpoint(args.base_url, "/api/actions", {"customer_id": args.customer_id}),
                args.token,
                args.purpose,
            )
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace")[:300]
        _emit(f"服务端拒绝或出错：HTTP {exc.code} {detail}", err=True)
        return 3
    except urllib.error.URLError as exc:
        _emit(f"无法连接服务端：{exc.reason}", err=True)
        return 4

    if args.json:
        payload = {"states": states, "summary": summary}
        if actions is not None:
            payload["actions"] = actions
        _emit(json.dumps(payload, ensure_ascii=False, indent=2))
        return 0

    items = states.get("states") or []
    current = [s for s in items if s.get("is_current_effective") is True]
    _emit(f"客户 {states.get('customer_id')}｜视角 as_of={states.get('as_of')}｜含历史={states.get('includes_history')}")
    _emit(f"状态 {len(items)} 条（当前有效 {len(current)}）")
    for state in items:
        _emit(_fmt_state(state))
    coverage = states.get("coverage") or {}
    if coverage:
        _emit(f"覆盖：{json.dumps(coverage, ensure_ascii=False)}")
    _emit("\n摘要：" + str(summary.get("summary_text") or "（无）"))
    if summary.get("missing_fields"):
        _emit("缺失字段：" + ", ".join(summary["missing_fields"]))
    if actions is not None:
        rows = actions.get("items") or []
        _emit(f"\n行动 {len(rows)} 条")
        for row in rows:
            blocked = row.get("blocked_reason") or ""
            _emit(f"- {row.get('id')} [{row.get('status')}] {row.get('title')}" + (f"｜{blocked}" if blocked else ""))
    _emit("\n提示：有效 ≠ 已核验；非当前版本按 noncurrent_reason 解释；未知写未知。")
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001 —— 旧终端不支持重配置时保持默认
        pass
    sys.exit(main())
