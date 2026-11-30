#!/usr/bin/env python3
"""
Terminal chat loop for fund-collection integration testing.

Start from natural language, e.g.「我要买10000元产品A产品」, then follow HITL confirms.
Backend trace logs → tests/logs/<conversationId>.log
"""
from __future__ import annotations

import argparse
import json
import logging
import os
import sys
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SCRIPTS = ROOT / "scripts"
for path_entry in (ROOT, SCRIPTS):
    path_str = str(path_entry)
    if path_str not in sys.path:
        sys.path.append(path_str)

from runtime.agent import FundCollectionAgent  # noqa: E402
from runtime.conversation_id import new_conversation_id  # noqa: E402
from runtime.intent import IntentService  # noqa: E402
from runtime.mock_store import MockAccountStore  # noqa: E402
from runtime.money_format import format_log_kv, format_money_yuan  # noqa: E402
from runtime.trace_log import TraceLogger  # noqa: E402
from runtime.workflow_events import build_reply_only  # noqa: E402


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


def _print_assistant(text: str) -> None:
    _cli_print(f"\n助手 > {text}")


def _plan_input_hint(plans: list[dict]) -> str:
    options: list[str] = []
    for plan in plans:
        pid = plan.get("planId") or plan.get("id", "")
        if plan.get("recommended"):
            options.append(f"yes 或 {pid}(推荐)")
        else:
            options.append(pid)
    options.append("no(暂不归集)")
    return "输入 " + " / ".join(options)


def _print_confirm_card(card: dict) -> None:
    ctype = card.get("confirmType", "")
    _cli_print(f"\n--- [{ctype}] ---")
    if ctype != "PLAN":
        guidance = card.get("guidanceText") or card.get("promptText") or ""
        if guidance:
            _cli_print(guidance)
    plans = card.get("plans") or []
    for plan in plans:
        pid = plan.get("planId") or plan.get("id", "")
        rec = " (推荐)" if plan.get("recommended") else ""
        _cli_print(f"  · {pid}{rec}: {plan.get('summary', '')}")
    if ctype == "COLLECTION_PROMPT":
        _cli_print("  输入 yes(进行归集) / no(暂不归集)")
    elif ctype == "TRANSFER":
        _cli_print("  输入 yes / no 确认本笔转账")
    elif ctype == "PLAN":
        _cli_print(f"  {_plan_input_hint(plans)}")
    elif ctype == "TRANSFER_RECOVERY":
        _cli_print("  输入 change(更改方案) / cancel(彻底取消)")
    elif ctype == "AMOUNT_ADJUSTMENT":
        _cli_print("  输入新购买金额（如 15000 或 15000元），cancel 取消归集")


def _format_balance(amount: object) -> str:
    if amount is None:
        return ""
    if isinstance(amount, str) and amount.endswith("元"):
        return amount
    try:
        return format_money_yuan(float(amount))
    except (TypeError, ValueError):
        return str(amount)


def _print_page_cards(cards: list[dict]) -> None:
    for card in cards or []:
        ctype = card.get("type", "")
        if ctype == "guidance":
            _cli_print(f"  · {card.get('text', '')}")
        elif ctype == "balanceCard":
            name = card.get("accountName", "")
            _cli_print(f"  · {name}   {_format_balance(card.get('balance'))}")
        elif ctype == "bankCardList":
            title = card.get("narration") or "[名下银行卡]"
            if title.startswith("已获取"):
                _cli_print(f"  · [名下银行卡]")
            elif "归集后" in title:
                _cli_print(f"  · [归集后余额]")
            else:
                _cli_print(f"  · {title}")
            for row in card.get("cards") or []:
                card_no = row.get("cardNumber") or row.get("fullCardNo") or row.get("maskedNumber", "")
                bal = _format_balance(row.get("balance"))
                line = f"      {row.get('label', '')} 卡号 {card_no}"
                if bal:
                    line += f" {bal}"
                _cli_print(line)
        elif ctype == "transferReceipt":
            _cli_print(f"  · [转账回执] {card.get('narration', '')}")
            remit = card.get("transferRemit") or {}
            payer = remit.get("payerCardNumber") or card.get("sourceCard", "")
            payee = remit.get("payeeCardNumber", "")
            payee_name = remit.get("payeeBankName") or card.get("targetAccount", "理财账户")
            amount = remit.get("transferAmount") or _format_balance(card.get("amount"))
            status = remit.get("transferStatus", "1")
            status_text = "成功" if str(status) == "1" else f"失败({remit.get('failCause', '')})"
            _cli_print(f"      付款卡: {payer}")
            payee_detail = f"{payee_name} {payee}".strip()
            _cli_print(f"      收款方: {payee_detail}")
            _cli_print(f"      转账金额: {amount}")
            _cli_print(f"      转账状态: {status_text}")
            if card.get("wealthBalance") is not None:
                _cli_print(f"      理财余额: {_format_balance(card.get('wealthBalance'))}")
        elif card.get("text"):
            _cli_print(f"  · {card['text']}")


def _print_response(resp: dict) -> None:
    status = resp.get("workflowStatus")
    if resp.get("assistantMessage"):
        _print_assistant(resp["assistantMessage"])
    _print_page_cards(resp.get("pageCards") or [])
    if status == "WAITING_CONFIRM":
        for card in resp.get("confirmCards") or []:
            _print_confirm_card(card)
    elif status == "COMPLETED":
        _cli_print(f"\n=== 完成: {resp.get('resultStatus')} ===")
        cs = resp.get("collectionStatus") or {}
        if cs:
            _cli_print(
                f"  已归集={_format_balance(cs.get('collectedAmount', 0))} "
                f"转账笔数={cs.get('transferCount')} "
                f"理财余额={_format_balance(cs.get('finalWealthBalance', 0))}"
            )
            if cs.get("failureReason"):
                _cli_print(f"  失败原因: {cs['failureReason']}")
        if resp.get("handoffState"):
            _cli_print(f"  Handoff: {json.dumps(resp['handoffState'], ensure_ascii=False)}")
        logs = resp.get("workflowLogs") or []
        if logs:
            _cli_print("  工作流日志:")
            for line in logs[-6:]:
                _cli_print(f"    - {line}")
    elif status == "FAILED":
        _cli_print(f"\n[错误] {resp.get('error', 'unknown')}")


def run_chat(
    user_id: str,
    conversation_id: str,
    *,
    scripted: list[str] | None = None,
    quiet_trace: bool = False,
) -> int:
    trace = TraceLogger(conversation_id, echo=not quiet_trace)
    trace.log("SESSION", f"chat start user={user_id}")

    intent_svc = IntentService()
    agent = FundCollectionAgent(use_mock=True, trace=trace, versatile_trace=True)
    workflow_active = False
    resp: dict | None = None
    script_i = 0

    _cli_print("资金归集 Skill 终端联调（call_versatile + Mock 数据）")
    try:
        wa = MockAccountStore().get_wealth_account(user_id)
        _cli_print(f"用户：{user_id} 理财账户对应卡尾号为：{wa['suffix4']}")
    except KeyError:
        _cli_print(f"用户：{user_id} 理财账户对应卡尾号为：未知")
    _cli_print(f"会话 conversationId: {conversation_id}")
    _cli_print(f"后端日志: {trace.file_path}")
    _cli_print("示例: 我要买10000元产品A产品")
    _cli_print("工作流确认: yes / no / plan0 / plan1 / change / cancel | 金额修改: 数字 | 退出: quit\n")

    while True:
        if scripted and script_i < len(scripted):
            user_input = scripted[script_i]
            _cli_print(f"您 > {user_input}")
            script_i += 1
        else:
            try:
                user_input = input("您 > ").strip()
            except (EOFError, KeyboardInterrupt):
                _cli_print("\n再见。")
                trace.log("SESSION", "chat exit")
                return 0

        if not user_input:
            continue
        if user_input.lower() in {"quit", "exit", "q"}:
            trace.log("SESSION", "chat quit")
            _cli_print("再见。")
            return 0

        trace.log("USER_INPUT", user_input)

        if not workflow_active:
            intent = intent_svc.parse(
                user_input,
                conversation_id=conversation_id,
                user_id=user_id,
            )
            trace.log(
                "INTENT",
                f"intent={intent.intent} product={intent.product_name} "
                f"{format_log_kv('amount', intent.amount)}",
            )
            if intent.intent in {"unsupported", "invalid_amount", "invalid_product"}:
                resp = build_reply_only(conversation_id, intent.reply, reply_source="rule")
                _print_assistant(intent.reply)
                trace.log("REPLY_ONLY", intent.intent)
                continue
            if not intent.is_purchase():
                resp = build_reply_only(conversation_id, intent.reply, reply_source="rule")
                _print_assistant(intent.reply)
                trace.log("REPLY_ONLY", "missing_info")
                continue

            _print_assistant(intent.reply)
            _cli_print(
                f"  → 解析: 产品={intent.product_name}({intent.product_id}) "
                f"金额={format_money_yuan(intent.amount or 0)}"
            )
            resp = agent.start_conversation({
                "userId": user_id,
                "amount": intent.amount,
                "productId": intent.product_id,
                "conversationId": conversation_id,
            })
            workflow_active = True
            _print_response(resp)
            if resp.get("workflowStatus") == "COMPLETED":
                trace.log("SESSION", f"done {resp.get('resultStatus')}")
                return 0
            continue

        if resp is None:
            raise RuntimeError("expected agent response before continue_conversation")
        resp = agent.continue_conversation(conversation_id, user_input)
        _print_response(resp)
        if resp.get("workflowStatus") == "COMPLETED":
            trace.log("SESSION", f"done {resp.get('resultStatus')}")
            workflow_active = False
            return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="fund-collection terminal chat")
    parser.add_argument("--user", default="U10001", help="demo userId (default U10001 客户甲)")
    parser.add_argument(
        "--conversation-id",
        default=None,
        help="固定会话 ID；默认每次启动生成新 ID（YYYYMMDD+HHMMSS+14位随机数）",
    )
    parser.add_argument(
        "--script",
        help='分号分隔语句，如 "我要买10000元产品A产品;yes;yes;yes"',
    )
    parser.add_argument(
        "--quiet-trace",
        action="store_true",
        help="不在 stderr 打印后端 trace（仍写入 tests/logs/）",
    )
    args = parser.parse_args()
    conv_id = args.conversation_id or new_conversation_id()
    scripted = None
    if args.script:
        scripted = [s.strip() for s in args.script.split(";") if s.strip()]
    return run_chat(args.user, conv_id, scripted=scripted, quiet_trace=args.quiet_trace)


if __name__ == "__main__":
    sys.exit(main())
