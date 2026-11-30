#!/usr/bin/env python3
"""行动助手 Skill 自带门禁脚本（独立运行，仅依赖 Python 标准库）。

Agent Skills 规范约束：
- 不 import 本项目任何模块，不假设当前工作目录；整个 skill 目录可独立复制使用。
- 只调用服务端"行动协助"入口；依据/资格/指标/同意四类重验与审计都在服务端完成。
- 不发送消息、不写结果、不迁移状态：生成不等于发送。

用法：
    python scripts/action_gate.py --action-id act_001
    python scripts/action_gate.py --action-id act_001 --json
    python scripts/action_gate.py --action-id act_001 --fail-if-blocked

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
EXIT_BLOCKED = 5


def _request(method: str, url: str, token: str, purpose: str = "") -> dict:
    headers = {"Accept": "application/json", "Authorization": f"Bearer {token}"}
    if purpose:
        headers["X-Purpose"] = purpose
    data = b"" if method == "POST" else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _render(decision: dict) -> None:
    _emit(f"行动 {decision.get('action_id')}")
    _emit(f"允许生成草稿：{'是' if decision.get('allow') else '否'}")
    if not decision.get("allow"):
        _emit(f"阻断原因：{decision.get('reason_code') or '未提供'}")
    _emit(
        "依据变化：{}｜需人工复审：{}｜变更明细：{}".format(
            decision.get("basis_changed"), decision.get("review_required"), decision.get("changed_basis")
        )
    )
    consent = decision.get("consent") or {}
    if consent:
        _emit(f"同意：allow={consent.get('allow')} reason={consent.get('reason_code') or consent.get('reason') or ''}")
    qualification = decision.get("qualification") or {}
    if qualification:
        _emit(f"资格：allow={qualification.get('allow')} reason={qualification.get('reason_code') or ''}")
    metric_gate = decision.get("metric_gate")
    if metric_gate:
        _emit(f"指标硬门：{json.dumps(metric_gate, ensure_ascii=False)}")
    text = decision.get("text") or ""
    if text:
        source = decision.get("draft_source") or "template"
        label = "模型草稿（服务端已重验，未发送）" if source == "llm" else "服务端模板草稿（非模型生成，未发送）"
        _emit(f"\n{label}：\n" + text)
    else:
        _emit("\n未生成草稿：先解除上述阻断后再生成。")
    _emit("\n边界：本脚本不发送消息、不写结果、不迁移状态。")


def main() -> int:
    parser = argparse.ArgumentParser(description="获取正式行动的受控协助决策（生成不等于发送）")
    parser.add_argument("--action-id", required=True, help="正式行动 ID")
    parser.add_argument("--base-url", default=os.environ.get("CDP_SKILL_BASE_URL") or DEFAULT_BASE_URL)
    parser.add_argument("--token", default=os.environ.get("CDP_SKILL_TOKEN") or os.environ.get("CDP_TOKEN") or "")
    parser.add_argument("--purpose", default=os.environ.get("CDP_SKILL_PURPOSE") or "", help="业务用途（X-Purpose）")
    parser.add_argument("--json", action="store_true", help="输出原始 JSON（机器可读）")
    parser.add_argument("--fail-if-blocked", action="store_true", help="被阻断时以退出码 5 结束")
    args = parser.parse_args()

    if not args.token:
        _emit("缺少 token：请设置 CDP_SKILL_TOKEN 或传 --token", err=True)
        return 2

    base = (args.base_url or DEFAULT_BASE_URL).rstrip("/")
    url = f"{base}/api/actions/{urllib.parse.quote(args.action_id)}/assist"
    try:
        decision = _request("POST", url, args.token, args.purpose)
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace")[:300]
        _emit(f"服务端拒绝或出错：HTTP {exc.code} {detail}", err=True)
        return 3
    except urllib.error.URLError as exc:
        _emit(f"无法连接服务端：{exc.reason}", err=True)
        return 4

    if args.json:
        _emit(json.dumps(decision, ensure_ascii=False, indent=2))
    else:
        _render(decision)
    if args.fail_if_blocked and not decision.get("allow"):
        return EXIT_BLOCKED
    return 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001 —— 旧终端不支持重配置时保持默认
        pass
    sys.exit(main())
