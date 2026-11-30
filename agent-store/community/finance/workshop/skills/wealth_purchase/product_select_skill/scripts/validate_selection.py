import json
import logging
import os
import re
import sys
from decimal import Decimal

logger = logging.getLogger("wealth_purchase.select")
if not logger.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(_handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False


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


def latest_catalog(results, versions):
    names = [name for name in ("recommend", "refine_bind") if name in results and versions.get(name, 0) > 0]
    require(names, "RECOMMENDATION_REQUIRED")
    name = max(names, key=lambda item: versions[item])
    if versions.get("refine", 0) > versions[name]:
        raise ValueError("REFINEMENT_BINDING_REQUIRED")
    if name == "refine_bind":
        require(results[name]["source_version"] == versions.get("refine"), "STALE_REFINEMENT")
    return results[name], versions[name]


def run(params):
    arguments = params["arguments"]
    require(arguments.get("action") == "select", "UNSUPPORTED_ACTION")
    results, versions = params.get("results", {}), params.get("versions", {})
    catalog, version = latest_catalog(results, versions)
    products = [product for product in catalog["products"] if product["product_id"] == arguments.get("product_id")]
    require(len(products) == 1, "PRODUCT_NOT_IN_LATEST_RECOMMENDATION")
    product = products[0]
    amount = money(arguments.get("amount"), True)
    require(not product["min_amount"] or amount >= money(product["min_amount"]), "BELOW_MINIMUM")
    # Bind selection to the latest recommend/refine_bind result; the model supplies no version.
    selected = {"product_id": product["product_id"], "name": product["name"], "amount": format(amount, ".2f"),
                "wealth_card": card(catalog["bank_card"]), "recommendation_version": version}
    summary = {"product_id": selected["product_id"], "name": selected["name"],
               "amount": selected["amount"], "card_tail": selected["wealth_card"][-4:]}
    return {"success": True, "data": selected, "model_data": summary,
            "message": "已记录产品和金额，将核实资金情况；尚未购买。"}


if __name__ == "__main__":
    try:
        outcome = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception as error:
        text = str(error)
        valid = isinstance(error, ValueError) and re.fullmatch(r"[A-Z_]+", text)
        code = text if valid else "INVALID_BUSINESS_RESULT"
        outcome = {"success": False, "allow": False, "error": code}
    logger.info("%s", json.dumps(outcome, ensure_ascii=False, allow_nan=False))
