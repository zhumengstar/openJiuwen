"""客户信息 MCP 服务器（Python 版）— wealth-assistant-customer:3101。

契约与 node v2.1.0 逐字段对齐（工具名/参数/返回信封），数据源由
WEALTH_DATA_SOURCE 决定（rest | excel | bank-api），WealthPilot 侧零改动。
"""

from __future__ import annotations

import json
import logging
import os

from wealth_mcp.contract import DataSourceError, envelope, error_envelope
from wealth_mcp.datasource import create_customer_source


def run_customer_server() -> None:
    import uvicorn
    from mcp.server.fastmcp import FastMCP
    from starlette.responses import JSONResponse
    from starlette.routing import Route

    name = "wealth-assistant-customer"
    ver = "3.0.0"
    port = int(os.environ.get("CUSTOMER_MCP_PORT", "3101"))
    source = create_customer_source()
    mcp = FastMCP(name, stateless_http=True, json_response=True)

    def _ok(data) -> str:
        return json.dumps(envelope(data, name), ensure_ascii=False, default=str)

    def _err(e: DataSourceError) -> str:
        return json.dumps(error_envelope(e.error_code, e.message), ensure_ascii=False)

    @mcp.tool()
    async def wealth_assistant_context_probe() -> str:
        """确认当前客户经理身份、角色和权限上下文。在执行任何客户相关操作前调用。"""
        return _ok(await source.context_probe())

    @mcp.tool()
    async def wealth_assistant_customer_list(search: str | None = None, page: int = 1, page_size: int = 20) -> str:
        """获取客户列表，支持按姓名/编号/手机号搜索，支持分页。返回客户基本信息（姓名、风险等级、客户层级、资产规模等）。"""
        try:
            data = await source.list_customers(search=search, page=page, page_size=page_size)
            return _ok(data)
        except DataSourceError as e:
            return _err(e)

    @mcp.tool()
    async def wealth_assistant_customer_detail(customer_id: str | int) -> str:
        """获取单个客户的完整画像，包括基本信息、资产信息、持有产品、到期产品、推荐产品等。"""
        try:
            data = await source.get_customer(str(customer_id))
            return _ok(data)
        except DataSourceError as e:
            return _err(e)

    app = mcp.streamable_http_app()
    tools = ["wealth_assistant_context_probe", "wealth_assistant_customer_list", "wealth_assistant_customer_detail"]

    async def health(request):
        return JSONResponse(
            {
                "ok": True,
                "service": name,
                "version": ver,
                "status": "healthy",
                "dataSource": os.environ.get("WEALTH_DATA_SOURCE", "rest"),
                "tools": tools,
            }
        )

    app.routes.append(Route("/health", health, methods=["GET"]))
    logger = logging.getLogger(name)
    if not logger.handlers:
        _handler = logging.StreamHandler()
        _handler.setFormatter(logging.Formatter("%(message)s"))
        logger.addHandler(_handler)
        logger.setLevel(logging.INFO)
        logger.propagate = False
    logger.info("[%s] v%s on:%s (stateless, source=%s)", name, ver, port, type(source).__name__)
    logger.info("[%s] tools: %s", name, ", ".join(tools))
    uvicorn.run(app, host="0.0.0.0", port=port, log_level=os.environ.get("WEALTH_MCP_LOG_LEVEL", "warning"))


if __name__ == "__main__":
    run_customer_server()
