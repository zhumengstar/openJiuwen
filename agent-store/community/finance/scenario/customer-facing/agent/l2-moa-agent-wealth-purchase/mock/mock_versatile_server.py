#!/usr/bin/env python3
"""Mock versatile adapter servers for the moa-edp demo.

Provides A2A-compatible SSE endpoints for versatile-account (18094),
versatile-transfer (18095), versatile-wealth (18096), versatile-creditcard (18097),
and versatile-general (18093).

Each server responds with a deterministic business result so that
the skill engine can complete a full execution flow without real backends.

SSE format follows A2A JSON-RPC 2.0 protocol, one ``event:jsonrpc`` + ``data:`` pair per
JSON-RPC response, where the ``data`` line carries:

  {"jsonrpc":"2.0","id":"<id>","result":{"task":{"id":"...","contextId":"...",
   "status":{"state":"TASK_STATE_COMPLETED"},"artifacts":[{"artifactId":"...",
   "parts":[{"text":"<business_json>"}]}]}}}
"""
import json
import logging
import re
import sys
import threading
import uuid
from datetime import datetime, timezone
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

logger = logging.getLogger(__name__)

# 转账补足状态：context_id -> 最近一次转账金额（字符串）。
# versatile-transfer 收到转账后记录；此后 versatile-account 对同一会话的
# 理财卡余额查询返回 原余额+转账金额，模拟资金到账。
TRANSFERRED = {}

WEALTH_CARD = "0000000000000000001"
DEFAULT_CARD = "0000000000000000002"
WEALTH_BASE_BALANCE = Decimal("10000.00")
DEFAULT_CARD_BALANCE = "2000000.00"


def make_handler(name, port):
    class MockVersatileHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            logger.info("[%s] %s - %s", name, self.address_string(), fmt % args)

        def _send_event(self, payload):
            data = json.dumps(payload, ensure_ascii=False)
            self.wfile.write(f"event:jsonrpc\ndata: {data}\n\n".encode("utf-8"))
            self.wfile.flush()

        def _handle_get(self):
            if self.path == "/.well-known/agent-card.json":
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                card = {
                    "capabilities": {
                        "streaming": True,
                        "pushNotifications": False,
                        "extendedAgentCard": False,
                        "extensions": []
                    },
                    "defaultInputModes": ["text"],
                    "defaultOutputModes": ["text"],
                    "description": f"Mock {name} versatile adapter",
                    "name": name,
                    "version": "1.0.0",
                    "url": f"http://127.0.0.1:{port}",
                    "skills": [{
                        "id": "default",
                        "name": name,
                        "description": f"Mock {name} business service",
                        "tags": ["mock", name],
                        "examples": []
                    }],
                    "securitySchemes": {},
                    "securityRequirements": [],
                    "supportedInterfaces": [{
                        "protocolBinding": "JSONRPC",
                        "url": f"http://127.0.0.1:{port}/a2a",
                        "protocolVersion": "1.0"
                    }]
                }
                self.wfile.write(json.dumps(card).encode())
                return
            if self.path == "/health":
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"status": "ok"}).encode())
                return
            self.send_response(404)
            self.end_headers()

        def _handle_post(self):
            length = int(self.headers.get("Content-Length", 0))
            body = self.rfile.read(length).decode("utf-8") if length else "{}"
            logger.info("[%s] POST path=%s bodyLen=%s", name, self.path, length)
            logger.info("[%s] POST body=%s", name, body[:1000])
            try:
                params = json.loads(body)
            except Exception:
                params = {}

            # Extract query text from JSON-RPC message parts
            rpc_id = params.get("id", str(uuid.uuid4()))
            message = params.get("params", {}).get("message", {})
            context_id = message.get("contextId", "conv-default")
            task_id = message.get("taskId") or str(uuid.uuid4())
            parts = message.get("parts", [])
            msg_text = ""
            for part in parts:
                if isinstance(part, dict) and "text" in part:
                    msg_text = part["text"]
                    break
                elif isinstance(part, str):
                    msg_text = part
                    break

            # Build a deterministic business result
            result_text = self._build_result(msg_text, params, context_id)

            # SSE streaming response in A2A JSON-RPC format
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "keep-alive")
            self.end_headers()

            # 1. Send status update: WORKING
            now = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
            status_working = {
                "jsonrpc": "2.0",
                "id": rpc_id,
                "result": {
                    "statusUpdate": {
                        "taskId": task_id,
                        "contextId": context_id,
                        "status": {"state": "TASK_STATE_WORKING", "timestamp": now}
                    }
                }
            }
            self._send_event(status_working)

            # 2. Send artifact update with business result
            artifact_update = {
                "jsonrpc": "2.0",
                "id": rpc_id,
                "result": {
                    "artifactUpdate": {
                        "taskId": task_id,
                        "contextId": context_id,
                        "artifact": {
                            "artifactId": "result-1",
                            "name": "result",
                            "description": "Business result",
                            "parts": [{"text": result_text}]
                        }
                    }
                }
            }
            self._send_event(artifact_update)

            # 3. Send terminal status update: TASK_STATE_COMPLETED is a final state, which the SDK
            #    treats as the terminal event. A bare Task object here makes the SDK
            #    ClientTaskManager fail with "Task is already set, create new manager for new tasks".
            task_complete = {
                "jsonrpc": "2.0",
                "id": rpc_id,
                "result": {
                    "statusUpdate": {
                        "taskId": task_id,
                        "contextId": context_id,
                        "status": {"state": "TASK_STATE_COMPLETED", "timestamp": now}
                    }
                }
            }
            self._send_event(task_complete)

        def _build_result(self, query, params, context_id):
            q = query.lower() if isinstance(query, str) else str(query)
            if name == "versatile-account" or "余额" in q or "查" in q:
                if "尾号" in q:
                    # wealth_balance：理财卡余额；同会话发生过转账后按到账金额补足
                    balance = WEALTH_BASE_BALANCE
                    top_up = TRANSFERRED.get(context_id)
                    if top_up:
                        balance = balance + Decimal(top_up.replace(",", ""))
                    return json.dumps({
                        "success": True,
                        "business_data": {
                            "queryStatus": "成功",
                            "bankCardBalanceList": [
                                {
                                    "bankCardNumber": WEALTH_CARD,
                                    "currencyBalanceList": [
                                        {"currencyCode": "001", "currencyName": "人民币可用余额",
                                         "balance": format(balance, ".2f")}
                                    ]
                                }
                            ]
                        }
                    }, ensure_ascii=False)
                # default_balance（固定 query "查余额"）：默认卡（非理财卡）大额余额，
                # 供余额不足时转账补足；normalize_balance 对 default 不过滤卡号。
                return json.dumps({
                    "success": True,
                    "business_data": {
                        "queryStatus": "成功",
                        "bankCardBalanceList": [
                            {
                                "bankCardNumber": DEFAULT_CARD,
                                "currencyBalanceList": [
                                    {"currencyCode": "001", "currencyName": "人民币可用余额",
                                     "balance": DEFAULT_CARD_BALANCE}
                                ]
                            }
                        ]
                    }
                }, ensure_ascii=False)
            if name == "versatile-transfer" or "转" in q:
                # 契约对齐 fund_planning.py normalize_transfer: transferStatus 回执；
                # 回显请求转账金额并记录会话补足状态（此后理财卡余额按到账补足）。
                m_amount = re.search(r"转账([0-9,]+(?:\.[0-9]+)?)元", query or "")
                amount = m_amount.group(1) if m_amount else "500.00"
                TRANSFERRED[context_id] = amount
                return json.dumps({
                    "success": True,
                    "business_data": {
                        "transferStatus": "success",
                        "failureMsg": "",
                        "payerCardNumber": DEFAULT_CARD,
                        "payeeCardNumber": WEALTH_CARD,
                        "transferAmount": amount
                    }
                }, ensure_ascii=False)
            is_wealth_channel = name == "versatile-wealth"
            is_wealth_intent = any(k in q for k in ("理财", "推荐", "购买"))
            if is_wealth_channel or is_wealth_intent:
                if "二次选品" in q or "productListJsonData" in q:
                    # refine_bind（换一批核实）：回显 query_payload 中转发的产品列表 + 办理卡；
                    # 契约对齐 normalize_binding.py unpack "productList"。
                    products = []
                    try:
                        payload_text = query.split("：", 1)[1] if "：" in query else query
                        inner = json.loads(payload_text)
                        products = json.loads(inner.get("productListJsonData", "[]"))
                    except Exception:
                        products = []
                    if not products:
                        products = [{"productCode": "WF003", "productName": "理财产品3", "minBuyAmount": "1000"}]
                    for product in products:
                        product.setdefault("minBuyAmount", "1000")
                    return json.dumps({"success": True, "productList": products,
                                       "bankCardNumber": WEALTH_CARD}, ensure_ascii=False)
                if "推荐" in q or "recommend" in q.lower():
                    return json.dumps({
                        "success": True,
                        "productList": [
                            {"productCode": "WF001", "productName": "稳盈财富1号", "minBuyAmount": "1000"},
                            {"productCode": "WF002", "productName": "稳盈财富2号", "minBuyAmount": "5000"}
                        ],
                        "bankCardNumber": WEALTH_CARD
                    }, ensure_ascii=False)
                if "购买" in q or "purchase" in q.lower():
                    # 契约对齐 fund_planning.py normalize_purchase: productBuyResponse 回执
                    m_name = re.search(r"产品名称：([^，,]+)", query)
                    m_code = re.search(r"产品代码：([^，,]+)", query)
                    m_amount = re.search(r"金额：([0-9,]+(?:\.[0-9]+)?)元", query)
                    product_code = m_code.group(1).strip() if m_code else "WF001"
                    if product_code == "WF002":
                        # 异常场景：推荐后产品下架，购买回执失败；
                        # normalize_purchase 校验 buyStatus/failCause 后拒绝（PURCHASE_FAILED）。
                        return json.dumps({
                            "success": True,
                            "business_data": {
                                "productBuyResponse": {
                                    "buyStatus": "购买失败",
                                    "failCause": "产品已下架",
                                    "productCode": product_code,
                                    "productName": m_name.group(1) if m_name else "稳盈财富2号",
                                    "buyAmount": m_amount.group(1) if m_amount else "5000.00"
                                }
                            }
                        }, ensure_ascii=False)
                    return json.dumps({
                        "success": True,
                        "business_data": {
                            "productBuyResponse": {
                                "buyStatus": "购买成功",
                                "failCause": "",
                                "productCode": product_code,
                                "productName": m_name.group(1) if m_name else "稳盈财富1号",
                                "buyAmount": m_amount.group(1) if m_amount else "10000.00"
                            }
                        }
                    }, ensure_ascii=False)
                return json.dumps({
                    "success": True,
                    "productList": [
                        {"productCode": "WF001", "productName": "稳盈财富1号", "minBuyAmount": "1000"}
                    ],
                    "bankCardNumber": WEALTH_CARD
                }, ensure_ascii=False)
            return json.dumps({
                "success": True,
                "reply": "您好，这是通用服务的模拟回复。",
                "query": q
            }, ensure_ascii=False)

        # BaseHTTPRequestHandler 按 "do_<METHOD>" 约定方法名分发请求，命名无法改成 snake_case；
        # 这里在类体内做别名绑定，等价于定义 do_GET/do_POST，同时满足命名风格要求（G.NAM.01）。
        do_GET = _handle_get
        do_POST = _handle_post

    return MockVersatileHandler


def start_server(name, port):
    server = ThreadingHTTPServer(("127.0.0.1", port), make_handler(name, port))
    logger.info("[%s] Starting on 127.0.0.1:%s", name, port)
    server.serve_forever()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, stream=sys.stdout, format="%(message)s")
    servers = [
        ("versatile-general", 18093),
        ("versatile-account", 18094),
        ("versatile-transfer", 18095),
        ("versatile-wealth", 18096),
        ("versatile-creditcard", 18097),
    ]
    threads = []
    for name, port in servers:
        t = threading.Thread(target=start_server, args=(name, port), daemon=True)
        t.start()
        threads.append(t)
    logger.info("All versatile mock servers started.")
    # Keep main thread alive
    for t in threads:
        t.join()
