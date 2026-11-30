import asyncio
import json
import logging
import os
import re
import sys
from decimal import Decimal


FILTERS = ("filterConsignment", "filterLowestBuyAmt", "filterRiskLevel", "filterProdType", "filterCurrtype",
           "filterStatus", "filterOrganization", "filterFinanceChoice", "filterCurrentProd", "filterDayProd",
           "filter06FixProd", "filter612FixProd", "filter12FixProd", "QueryFundStatus", "sortType")
REQUIRED = ("clientIP", "userAgent", "mainClusterSessionID")
# 网关协议字段名由部署环境注入，代码中不写死
NLP_VERSION_FIELD = os.environ.get("MCP_NLP_VERSION_FIELD", "nlpVersion")
COOKIE_FIELD = os.environ.get("MCP_COOKIE_FIELD", "cookieList")
SUCCESS_CODES = ("200", "000", "0", "0000", "Success", "success", "SUCCESS")
EXCLUDED_FIELDS = (*REQUIRED, NLP_VERSION_FIELD, COOKIE_FIELD)


def require(condition, code):
    if not condition:
        raise ValueError(code)


async def invoke(arguments):
    from mcp import ClientSession
    from mcp.client.sse import sse_client
    from urllib.parse import urlparse

    endpoint = os.environ.get("EDP_MCP_SSE_URL", "")
    address = urlparse(endpoint)
    require(address.scheme in ("http", "https") and address.hostname and not address.username, "MCP_ENDPOINT_REQUIRED")
    token = os.environ.get("EDP_MCP_ACCESS_TOKEN", "")
    app = os.environ.get("EDP_MCP_APP_NAME", "")
    require(token and app, "MCP_DEPLOYMENT_AUTH_REQUIRED")
    headers = {"appAccessCheckToken": token, "app_name": app}
    async with sse_client(endpoint, headers=headers) as (read_stream, write_stream):
        async with ClientSession(read_stream, write_stream) as session:
            await session.initialize()
            response = await session.call_tool("get-finance-productslist", arguments=arguments)
            require(not response.isError, "MCP_TOOL_FAILED")
            structured = getattr(response, "structuredContent", None)
            if isinstance(structured, dict):
                return structured
            blocks = [block.text for block in response.content if getattr(block, "type", None) == "text"]
            require(len(blocks) == 1 and len(blocks[0]) <= 262144, "INVALID_MCP_RESULT")
            return json.loads(blocks[0])


def request(arguments):
    return asyncio.run(asyncio.wait_for(invoke(arguments), timeout=25))


def run(params, requester=request):
    arguments = params["arguments"]
    require(set(arguments) == {"filters"}, "INVALID_ARGUMENTS")
    requested = arguments["filters"]
    require(isinstance(requested, dict) and set(requested).issubset(FILTERS), "INVALID_FILTERS")
    require(all(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9]+(?:\|[A-Za-z0-9]+)*", value)
                and len(value) <= 100 for value in requested.values()), "INVALID_FILTERS")
    results, versions = params.get("results", {}), params.get("versions", {})
    require("recommend" in results and versions.get("recommend", 0) > 0, "RECOMMENDATION_REQUIRED")
    previous = results.get("refine", {}) if versions.get("refine", 0) > versions["recommend"] else {}
    filters = {**previous.get("filters", {}), **requested}
    require(set(filters).issubset(FILTERS), "INVALID_FILTERS")
    metadata = params.get("metadata", {})
    require(all(isinstance(metadata.get(key), str) and metadata[key].strip() for key in REQUIRED),
            "MCP_METADATA_REQUIRED")
    call = {name: "0" for name in FILTERS}
    call.update({"filterCurrtype": "1", "filterStatus": "1", "QueryFundStatus": "1",
                 "pageMark": "20", "beginIndex": "0", "queryPlatFlag": "0"})
    call.update(filters)
    call.update({key: metadata[key] for key in REQUIRED})
    call[NLP_VERSION_FIELD] = "beta"
    cookie = metadata.get(COOKIE_FIELD, "")
    require(isinstance(cookie, str), "INVALID_MCP_METADATA")
    call[COOKIE_FIELD] = cookie
    payload = requester(call)
    require(isinstance(payload, dict), "MCP_BUSINESS_FAILED")
    require(payload.get("success") is not False and not payload.get("error"), "MCP_BUSINESS_FAILED")
    if "status" in payload:
        require(str(payload["status"]) in ("200", "success", "SUCCESS"), "MCP_BUSINESS_FAILED")
    if "code" in payload:
        require(str(payload["code"]) in SUCCESS_CODES, "MCP_BUSINESS_FAILED")
    data = payload.get("opData")
    raw_products = data.get("prodList") if isinstance(data, dict) else data
    require(isinstance(raw_products, list) and len(raw_products) <= 100, "INVALID_MCP_PRODUCTS")
    history = set(previous.get("history_product_ids", []))
    history.update(product["product_id"] for product in results["recommend"]["products"])
    products, forwarded = [], []
    seen = set()
    for item in raw_products:
        require(isinstance(item, dict), "INVALID_MCP_PRODUCT")
        identifier = item.get("productCode", item.get("prodCode"))
        name = item.get("productName", item.get("prodName"))
        require(isinstance(identifier, str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", identifier),
                "INVALID_PRODUCT_ID")
        has_valid_name = (isinstance(name, str) and 0 < len(name) <= 200
                          and not any(ord(char) < 32 for char in name))
        require(has_valid_name, "INVALID_PRODUCT_NAME")
        if identifier in history or identifier in seen or len(products) >= 2:
            continue
        seen.add(identifier)
        minimum = item.get("minBuyAmount", "")
        require(minimum == "" or re.fullmatch(r"[0-9]+(?:\.[0-9]{1,2})?", str(minimum)), "INVALID_MINIMUM")
        normalized_minimum = "" if minimum == "" else format(Decimal(str(minimum)), ".2f")
        products.append({"product_id": identifier, "name": name, "min_amount": normalized_minimum})
        public = {"productCode": identifier, "productName": name}
        for key in ("productType", "profitValue", "riskLevel", "minBuyAmount"):
            if key in item:
                require(isinstance(item[key], (str, int, float)) and len(str(item[key])) <= 200,
                        "INVALID_PRODUCT_FIELD")
                public[key] = item[key]
        forwarded.append(public)
    history.update(product["product_id"] for product in products)
    require(len(history) <= 200, "HISTORY_LIMIT")
    filtered = dict(call)
    for key in EXCLUDED_FIELDS:
        filtered.pop(key, None)
    forwarded_json = json.dumps(forwarded, ensure_ascii=False)
    filter_data = json.dumps(filtered, ensure_ascii=False)
    query_payload = json.dumps({"productListJsonData": forwarded_json,
                                "filter_data": filter_data}, ensure_ascii=False)
    return {"success": True, "data": {"products": products, "filters": filters,
            "history_product_ids": sorted(history), "query_payload": query_payload},
            "message": "已更新筛选结果，正在核实可办理产品。" if products else "本轮未找到新的符合条件的产品，请调整筛选条件。"}


if __name__ == "__main__":
    # 沙箱按 stdout 整体解析脚本结果：日志一律输出到 stderr，避免 httpx/mcp 日志污染 JSON
    logging.basicConfig(level=logging.WARNING, stream=sys.stderr, format="%(message)s")
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("mcp").setLevel(logging.WARNING)
    # 结果通道使用 logging 输出到 stdout（沙箱按 stdout 整体解析 JSON）
    result_logger = logging.getLogger("skill_result")
    result_logger.propagate = False
    result_handler = logging.StreamHandler(sys.stdout)
    result_handler.setFormatter(logging.Formatter("%(message)s"))
    result_logger.handlers = [result_handler]
    result_logger.setLevel(logging.INFO)
    try:
        outcome = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception as error:
        is_code = isinstance(error, ValueError) and re.fullmatch(r"[A-Z_]+", str(error))
        code = str(error) if is_code else "MCP_CALL_FAILED"
        outcome = {"success": False, "error": code}
    result_logger.info(json.dumps(outcome, ensure_ascii=False, allow_nan=False))
