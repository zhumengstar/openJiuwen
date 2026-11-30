#!/usr/bin/env python3
"""
CLI interactive confirm loop for fund-collection.

Spec: docs/资金归集Skill测试和部署指导文档.md（§4.2 CLI、§4.3 e2e testcases）
"""
from __future__ import annotations

import argparse
import json
import logging
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
E2E = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
DEMO_USERS_PATH = ROOT / "resources" / "data" / "demo-users.json"
for path_entry in (ROOT, SCRIPTS, E2E):
    path_str = str(path_entry)
    if path_str not in sys.path:
        sys.path.append(path_str)

from runtime.agent import FundCollectionAgent  # noqa: E402
from scenario_loader import load_scenarios  # noqa: E402


_out_logger = logging.getLogger(__name__ + ".stdout")
if not _out_logger.handlers:
    _stdout_handler = logging.StreamHandler(sys.stdout)
    _stdout_handler.setFormatter(logging.Formatter("%(message)s"))
    _out_logger.addHandler(_stdout_handler)
    _out_logger.propagate = False
_out_logger.setLevel(logging.INFO)

_err_logger = logging.getLogger(__name__ + ".stderr")
if not _err_logger.handlers:
    _stderr_handler = logging.StreamHandler(sys.stderr)
    _stderr_handler.setFormatter(logging.Formatter("%(message)s"))
    _err_logger.addHandler(_stderr_handler)
    _err_logger.propagate = False
_err_logger.setLevel(logging.INFO)


def _cli_print(*args, file=None, **kwargs):
    del kwargs
    msg = " ".join(str(a) for a in args)
    if file is sys.stderr:
        _err_logger.info("%s", msg)
    else:
        _out_logger.info("%s", msg)


def load_user(user_id: str) -> dict:
    with DEMO_USERS_PATH.open(encoding="utf-8") as f:
        data = json.load(f)
    for u in data.get("users", []):
        if u["userId"] == user_id:
            return u
    raise ValueError(f"Unknown user: {user_id}")


def run_interactive(args):
    user_id, amount, product = args.user, args.amount, args.product
    confirmations: list[str] = []
    expect: dict = {}
    if args.scenario:
        scenarios = load_scenarios()
        if args.scenario not in scenarios:
            _cli_print(
                f"Unknown scenario {args.scenario!r}. "
                f"Use testcase-01…testcase-10 or T1…T10.",
                file=sys.stderr,
            )
            return 2
        sc = scenarios[args.scenario]
        user_id = sc["userId"]
        amount = sc["amount"]
        product = sc["productId"]
        confirmations = list(sc.get("confirmations", []))
        expect = dict(sc.get("expect") or {})
        _cli_print(
            f"[scenario] {sc['id']} ({sc.get('alias', '')}) "
            f"[{sc.get('category', '')}]: {sc.get('description', '')}"
        )

    load_user(user_id)
    conv_id = args.conversation_id or f"cli-{user_id}"
    agent = FundCollectionAgent(use_mock=True)
    _cli_print("[info] Using agent.py FundCollectionAgent")
    resp = agent.start_conversation({
        "userId": user_id,
        "amount": amount,
        "productId": product,
        "conversationId": conv_id,
    })

    ci = 0
    while resp.get("workflowStatus") == "WAITING_CONFIRM":
        card = resp["confirmCards"][0]
        ctype = card["confirmType"]
        _cli_print(f"\n[{ctype}] {card.get('guidanceText', '')}")
        for plan in card.get("plans") or []:
            pid = plan.get("planId") or plan.get("id", "")
            _cli_print(f"  - {pid}: {plan.get('summary', '')}")

        if ci < len(confirmations):
            answer = confirmations[ci]
            _cli_print(f"> {answer} (scripted)")
            ci += 1
        else:
            answer = input("> ").strip()
        resp = agent.continue_conversation(conv_id, answer)

    _cli_print(f"\n[DONE] {resp.get('resultStatus')}")
    if resp.get("handoffState"):
        _cli_print(f"  handoff: {json.dumps(resp['handoffState'], ensure_ascii=False)}")
    cs = resp.get("collectionStatus") or {}
    if cs:
        _cli_print(f"  collection: {json.dumps(cs, ensure_ascii=False)}")

    if args.scenario and expect.get("resultStatus"):
        if resp.get("resultStatus") != expect["resultStatus"]:
            _cli_print(f"[FAIL] expected {expect['resultStatus']}", file=sys.stderr)
            return 1
        _cli_print("[PASS] scenario expectations met")
    return 0


def main():
    parser = argparse.ArgumentParser(description="fund-collection CLI confirm loop")
    parser.add_argument("--user", default="U10001")
    parser.add_argument("--amount", type=float, default=10000)
    parser.add_argument("--product", default="PRODUCT_A")
    parser.add_argument(
        "--scenario",
        help="testcase-01…testcase-10 or alias T1…T10 (tests/e2e/testcases/)",
    )
    parser.add_argument("--conversation-id", default=None)
    args = parser.parse_args()
    sys.exit(run_interactive(args))


if __name__ == "__main__":
    main()
