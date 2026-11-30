#!/usr/bin/env python3
"""Normalize Versatile / low-code responses (§6.5 doc format)."""
from __future__ import annotations

import argparse
import json
import sys


def _balance_from_list(raw: dict) -> float:
    if raw.get("bankCardBalanceList"):
        cbl = raw["bankCardBalanceList"][0].get("currencyBalanceList") or []
        if cbl:
            return float(cbl[0].get("balance", 0))
    return float(raw.get("balance") or raw.get("wealthBalance") or 0)


def normalize(cmd: str, raw: dict) -> dict:
    if raw.get("queryStatus") == "0":
        return {"success": False, "failCause": raw.get("failCause", "")}

    if cmd == "GET_MYCARD_NO":
        return {
            "success": True,
            "fullCardNo": raw.get("bankCardNumber"),
            "suffix4": raw.get("suffix4"),
            "maskedNumber": raw.get("maskedNumber"),
            "queryStatus": raw.get("queryStatus"),
        }

    if cmd == "GET_ACCOUNT_BALANCE":
        return {
            "success": True,
            "balance": _balance_from_list(raw),
            "queryStatus": raw.get("queryStatus", "1"),
            "responseData": raw.get("responseData"),
        }

    if cmd in ("GET_MYCARD_INFO", "GET_MYALLCARD_INFO"):
        cards = []
        for entry in raw.get("bankCardBalanceList") or []:
            meta = entry.get("_meta") or {}
            cbl = entry.get("currencyBalanceList") or [{}]
            cards.append({
                "fullCardNo": entry.get("bankCardNumber"),
                "label": meta.get("cardLabel", ""),
                "suffix4": meta.get("suffix4", ""),
                "balance": float(cbl[0].get("balance", 0)),
            })
        return {"success": True, "cards": cards, "queryStatus": raw.get("queryStatus")}

    if cmd == "QUICK_TRANSFER":
        remit = raw.get("transferRemit") or {}
        return {
            "success": remit.get("transferStatus") == "1",
            "transferStatus": remit.get("transferStatus"),
            "transferRemit": remit,
            "wealthBalance": raw.get("wealthBalance"),
            "queryStatus": raw.get("queryStatus"),
        }

    return {"success": False, "error": f"Unknown command: {cmd}"}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cmd", required=True)
    parser.add_argument("--input", default="-", help="JSON stdin or file path")
    args = parser.parse_args()

    if args.input == "-":
        raw = json.load(sys.stdin)
    else:
        with open(args.input, encoding="utf-8") as f:
            raw = json.load(f)

    json.dump(normalize(args.cmd, raw), sys.stdout, ensure_ascii=False)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
