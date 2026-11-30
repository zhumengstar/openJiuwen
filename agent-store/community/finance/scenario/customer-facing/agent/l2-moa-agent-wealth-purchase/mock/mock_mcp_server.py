#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""MCP SSE mock server for the refine (换一批) skill operation.

Exposes tool `get-finance-productslist` returning a new batch of wealth
products (different from the A2A recommend mock's WF001/WF002), simulating
an external MCP business system. call_mcp.py connects from the sandbox
jail via EDP_MCP_SSE_URL (container eth0 IP, e.g. __YOUR_IP_ADDRESS__:8322/sse —
the jail runs in an isolated network namespace, so 127.0.0.1 is not
reachable from inside it).
"""
import json

import mcp.types as types
import uvicorn
from mcp.server import Server
from mcp.server.sse import SseServerTransport
from starlette.applications import Starlette
from starlette.routing import Mount, Route

PORT = 8322
sse = SseServerTransport("/messages/")
server = Server("mock-finance-mcp")

PRODUCTS = [
    {"productCode": "WF003", "productName": "理财产品3", "minBuyAmount": "1000",
     "productType": "1", "profitValue": "2.85", "riskLevel": "2"},
    {"productCode": "WF004", "productName": "理财产品4", "minBuyAmount": "5000",
     "productType": "2", "profitValue": "3.15", "riskLevel": "3"},
    {"productCode": "WF005", "productName": "理财产品5", "minBuyAmount": "2000",
     "productType": "1", "profitValue": "2.95", "riskLevel": "2"},
]


@server.call_tool()
async def call_tool(name: str, arguments: dict):
    if name != "get-finance-productslist":
        raise ValueError(f"unknown tool: {name}")
    # 契约对齐 call_mcp.py：success/status/opData.prodList 单文本块 JSON
    payload = {"success": True, "status": "200", "opData": {"prodList": PRODUCTS}}
    return [types.TextContent(type="text", text=json.dumps(payload, ensure_ascii=False))]


@server.list_tools()
async def list_tools():
    return [types.Tool(
        name="get-finance-productslist",
        description="按筛选条件获取可购买的理财产品列表",
        inputSchema={"type": "object"})]


class SseEndpoint:
    """原生 ASGI endpoint（starlette 1.x 移除了 Request.send，需直传 send）。

    ASGI app 必须是实例而非普通函数，否则 starlette 会按 request-response 包装。
    """

    async def __call__(self, scope, receive, send):
        async with sse.connect_sse(scope, receive, send) as streams:
            await server.run(streams[0], streams[1], server.create_initialization_options())


app = Starlette(routes=[
    Route("/sse", endpoint=SseEndpoint()),
    Mount("/messages/", app=sse.handle_post_message),
])

if __name__ == "__main__":
    uvicorn.run(app, host="0.0.0.0", port=PORT)
