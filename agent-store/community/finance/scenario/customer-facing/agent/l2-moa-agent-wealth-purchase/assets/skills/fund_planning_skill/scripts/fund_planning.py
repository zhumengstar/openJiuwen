import json
import logging
import os
import re
import sys
from decimal import Decimal

EXPAND_KEYS = ("business_data", "data", "text", "summary", "content", "result", "output",
               "payload", "answer", "parts")
FAILED_STATUS = ("failed", "failure", "error")


def require(condition, code):
    if not condition:
        raise ValueError(code)


def money(value, positive=False):
    require(isinstance(value, (str, int, float)) and not isinstance(value, bool), "INVALID_MONEY")
    text = str(value)
    require(re.fullmatch(r"(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.[0-9]{1,2})?", text), "INVALID_MONEY")
    amount = Decimal(text.replace(",", ""))
    require(amount < Decimal("1000000000000") and amount >= 0 and (not positive or amount > 0), "INVALID_MONEY")
    return amount


def card(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9]{4,32}", value), "INVALID_CARD")
    return value


def unpack(raw, marker):
    pending = [(raw, 0)]
    found = []
    visited = 0
    while pending:
        value, depth = pending.pop()
        visited += 1
        require(visited <= 256 and depth <= 12, "RESULT_TOO_COMPLEX")
        if isinstance(value, str):
            require(len(value) <= 262144, "RESULT_TOO_LARGE")
            try:
                value = json.loads(value)
            except (ValueError, TypeError):
                continue
        if isinstance(value, list):
            pending.extend((item, depth + 1) for item in value)
        elif isinstance(value, dict):
            status = str(value.get("status", "")).lower()
            require(value.get("success") is not False and value.get("ok") is not False
                    and not value.get("error") and status not in FAILED_STATUS, "REMOTE_FAILED")
            if marker in value:
                found.append(value)
            else:
                for key in EXPAND_KEYS:
                    if key in value:
                        pending.append((value[key], depth + 1))
    require(len(found) == 1, "MISSING_OR_AMBIGUOUS_RESULT")
    return found[0]


def latest_catalog(results, versions):
    names = [name for name in ("recommend", "refine_bind") if name in results and versions.get(name, 0) > 0]
    require(names, "RECOMMENDATION_REQUIRED")
    name = max(names, key=lambda item: versions[item])
    if versions.get("refine", 0) > versions[name]:
        raise ValueError("REFINEMENT_BINDING_REQUIRED")
    if name == "refine_bind":
        require(results[name]["source_version"] == versions.get("refine"), "STALE_REFINEMENT")
    return results[name], versions[name]


def selection(results, versions):
    catalog, version = latest_catalog(results, versions)
    selected = results.get("select", {})
    # Runtime result lineage: a new catalog invalidates the previous selection.
    require(selected.get("recommendation_version") == version
            and versions.get("select", 0) > version, "SELECTION_REQUIRED")
    require(selected.get("wealth_card") == catalog.get("bank_card"), "SELECTION_CARD_MISMATCH")
    hits = sum(product["product_id"] == selected.get("product_id") for product in catalog["products"])
    require(hits == 1, "SELECTION_NOT_IN_CATALOG")
    return selected, versions["select"]


def balance(results, versions, name, selected_version):
    value = results.get(name, {})
    # selection_version binds this receipt to a validated selection, not an idempotency key.
    # These checks do not establish external balance freshness or exactly-once execution.
    require(value.get("selection_version") == selected_version and versions.get(name, 0) > selected_version,
            "FRESH_BALANCE_REQUIRED")
    require(versions.get(name, 0) > versions.get("transfer", 0), "REFRESH_BALANCE_AFTER_TRANSFER")
    return value


def guard(arguments, results, versions):
    action = arguments["action"]
    # selected_version comes from runtime versions["select"], never from model arguments.
    selected, selected_version = selection(results, versions)
    if action == "wealth_balance":
        require(card(arguments.get("card_tail")) == card(selected["wealth_card"])[-4:], "CARD_MISMATCH")
        return
    wealth = balance(results, versions, "wealth_balance", selected_version)
    require(wealth["bank_card"].endswith(selected["wealth_card"]), "CARD_MISMATCH")
    amount = money(selected["amount"], True)
    if action == "default_balance":
        require(money(wealth["balance"]) < amount, "DEFAULT_BALANCE_NOT_NEEDED")
        return
    if action == "transfer":
        default = balance(results, versions, "default_balance", selected_version)
        require(default["bank_card"] != wealth["bank_card"], "SAME_CARD")
        gap = amount - money(wealth["balance"])
        require(gap > 0 and money(default["balance"]) >= gap, "INSUFFICIENT_FUNDS")
        require(money(arguments.get("amount"), True) == gap, "TRANSFER_AMOUNT_MISMATCH")
        require(arguments.get("from_tail") == default["bank_card"][-4:]
                and arguments.get("to_tail") == wealth["bank_card"][-4:]
                and arguments["from_tail"] != arguments["to_tail"], "TRANSFER_CARD_MISMATCH")
        return
    require(action == "purchase", "UNKNOWN_ACTION")
    require(arguments.get("product_id") == selected["product_id"] and arguments.get("product_name") == selected["name"]
            and money(arguments.get("amount"), True) == amount, "PURCHASE_SELECTION_MISMATCH")
    require(money(wealth["balance"]) >= amount, "INSUFFICIENT_FUNDS")


def normalize_balance(raw, action, selected, selected_version):
    payload = unpack(raw, "bankCardBalanceList")
    require(payload.get("queryStatus") == "成功", "BALANCE_QUERY_FAILED")
    rows = payload["bankCardBalanceList"]
    require(isinstance(rows, list), "INVALID_BALANCE_RESULT")
    if action == "wealth_balance":
        rows = [row for row in rows if str(row.get("bankCardNumber", "")).endswith(selected["wealth_card"])]
    require(len(rows) == 1, "AMBIGUOUS_ACCOUNT")
    row = rows[0]
    account = card(row.get("bankCardNumber"))
    require(len(account) > 4, "FULL_CARD_REQUIRED")
    entries = []
    for entry in row.get("currencyBalanceList", []):
        if entry.get("currencyCode") == "001" and entry.get("currencyName") == "人民币可用余额":
            entries.append(entry)
    require(len(entries) == 1, "AMBIGUOUS_AVAILABLE_BALANCE")
    data = {"bank_card": account, "balance": format(money(entries[0]["balance"]), ".2f"),
            "currency": "CNY", "selection_version": selected_version}
    summary = {"card_tail": account[-4:], "balance": data["balance"], "currency": "CNY"}
    return {"success": True, "data": data, "model_data": summary}


def normalize_transfer(raw, arguments, results, selected_version):
    payload = unpack(raw, "transferStatus")
    require(str(payload["transferStatus"]).lower() in ("success", "成功", "1", "true"), "TRANSFER_FAILED")
    require(payload.get("failureMsg") in (None, ""), "TRANSFER_FAILED")
    payer = card(payload.get("payerCardNumber"))
    payee = card(payload.get("payeeCardNumber"))
    require(payer == results["default_balance"]["bank_card"]
            and payee == results["wealth_balance"]["bank_card"], "TRANSFER_RECEIPT_MISMATCH")
    actual = money(payload.get("transferAmount"), True)
    require(actual <= money(arguments["amount"], True), "TRANSFER_AMOUNT_MISMATCH")
    data = {"actual_amount": format(actual, ".2f"), "selection_version": selected_version}
    return {"success": True, "data": data, "model_data": {"actual_amount": data["actual_amount"]},
            "message": "已收到转账成功回执，将重新核实余额后继续。"}


def normalize_purchase(raw, selected):
    payload = unpack(raw, "productBuyResponse")["productBuyResponse"]
    require(isinstance(payload, dict), "INVALID_PURCHASE_RECEIPT")
    require(str(payload.get("buyStatus", "")).lower() in ("1", "true", "success", "购买成功"), "PURCHASE_FAILED")
    require(payload.get("failCause") in (None, ""), "PURCHASE_FAILED")
    if "productCode" in payload:
        require(payload["productCode"] == selected["product_id"], "PURCHASE_RECEIPT_MISMATCH")
    if "productName" in payload:
        require(payload["productName"] == selected["name"], "PURCHASE_RECEIPT_MISMATCH")
    for field in ("buyAmount", "amount"):
        if field in payload:
            require(money(payload[field], True) == money(selected["amount"], True), "PURCHASE_RECEIPT_MISMATCH")
    data = {"product_id": selected["product_id"], "amount": selected["amount"],
            "buy_status": str(payload["buyStatus"]), "receipt_binding": "CONFIRMED_REQUEST"}
    return {"success": True, "data": data, "model_data": dict(data),
            "message": "已收到所选理财产品的购买成功回执。"}


def run(params):
    arguments = params["arguments"]
    action = arguments.get("action")
    require(action in ("wealth_balance", "default_balance", "transfer", "purchase"), "UNSUPPORTED_ACTION")
    results, versions = params.get("results", {}), params.get("versions", {})
    guard(arguments, results, versions)
    raw = params.get("result", {})
    if raw == {}:
        return {"allow": True}
    selected, selected_version = selection(results, versions)
    if action in ("wealth_balance", "default_balance"):
        return normalize_balance(raw, action, selected, selected_version)
    if action == "transfer":
        return normalize_transfer(raw, arguments, results, selected_version)
    return normalize_purchase(raw, selected)


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, stream=sys.stdout, format="%(message)s")
    logger = logging.getLogger(__name__)
    try:
        outcome = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception as error:
        is_code = isinstance(error, ValueError) and re.fullmatch(r"[A-Z_]+", str(error))
        code = str(error) if is_code else "INVALID_BUSINESS_RESULT"
        # message 供外层叙述：无 message 时失败结果的最终话术为空。
        outcome = {"success": False, "allow": False, "error": code,
                   "message": f"业务操作未完成，失败原因码：{code}"}
    logger.info(json.dumps(outcome, ensure_ascii=False, allow_nan=False))
