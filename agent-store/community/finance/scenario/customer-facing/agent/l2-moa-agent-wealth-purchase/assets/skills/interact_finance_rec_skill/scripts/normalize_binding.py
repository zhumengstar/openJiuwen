import ast
import json
import logging
import os
import re
import sys
from decimal import Decimal

EXPAND_KEYS = ("business_data", "data", "text", "content", "result", "output", "payload",
               "answer", "parts")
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


def product_list(value):
    if isinstance(value, str):
        require(len(value) <= 65536, "PRODUCTS_TOO_LARGE")
        try:
            value = json.loads(value)
        except ValueError:
            value = ast.literal_eval(value)
    require(isinstance(value, list) and len(value) <= 100, "INVALID_PRODUCTS")
    products = []
    identifiers = set()
    for item in value:
        require(isinstance(item, dict), "INVALID_PRODUCT")
        identifier = item.get("productCode", item.get("prodCode", item.get("product_id")))
        name = item.get("productName", item.get("prodName", item.get("name")))
        require(isinstance(identifier, str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", identifier),
                "INVALID_PRODUCT_ID")
        has_valid_name = (isinstance(name, str) and 0 < len(name) <= 200
                          and not any(ord(char) < 32 for char in name))
        require(has_valid_name, "INVALID_PRODUCT_NAME")
        require(identifier not in identifiers, "DUPLICATE_PRODUCT")
        identifiers.add(identifier)
        minimum = item.get("minBuyAmount", item.get("min_amount", ""))
        products.append({"product_id": identifier, "name": name,
                         "min_amount": "" if minimum in (None, "") else format(money(minimum), ".2f")})
    require(len(products) <= 20, "PRODUCTS_TOO_LARGE")
    return products


def run(params):
    arguments = params["arguments"]
    require(arguments.get("action") == "refine_bind", "UNSUPPORTED_ACTION")
    results, versions = params.get("results", {}), params.get("versions", {})
    require("refine" in results and versions.get("refine", 0) > versions.get("recommend", 0), "REFINEMENT_REQUIRED")
    require(arguments.get("query_payload") == results["refine"]["query_payload"], "REFINEMENT_PAYLOAD_CHANGED")
    raw = params.get("result", {})
    if raw == {}:
        return {"allow": True}
    payload = unpack(raw, "productList")
    products = product_list(payload["productList"])
    bank_card = card(payload.get("bankCardNumber")) if products else ""
    # Runtime-assigned upstream step version; detects stale refinement, not duplicate transactions.
    source_version = versions["refine"]
    offered = {product["product_id"] for product in results["refine"]["products"]}
    require(all(product["product_id"] in offered for product in products), "UNEXPECTED_FILTERED_PRODUCT")
    data = {"products": products, "bank_card": bank_card, "source_version": source_version}
    message = "\n".join(f"{index}. {product['name']}" for index, product in enumerate(products, 1))
    summary = {"products": products, "card_tail": bank_card[-4:] if bank_card else ""}
    return {"success": True, "data": data, "model_data": summary,
            "message": message or "本轮没有符合条件的产品，可调整条件后重试。"}


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, stream=sys.stdout, format="%(message)s")
    logger = logging.getLogger(__name__)
    try:
        outcome = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception as error:
        is_code = isinstance(error, ValueError) and re.fullmatch(r"[A-Z_]+", str(error))
        code = str(error) if is_code else "INVALID_BUSINESS_RESULT"
        outcome = {"success": False, "allow": False, "error": code}
    logger.info(json.dumps(outcome, ensure_ascii=False, allow_nan=False))
