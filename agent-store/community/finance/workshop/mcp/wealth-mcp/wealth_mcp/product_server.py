# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.
"""产品信息 MCP 服务器（Python 版）— wealth-assistant-product:3102。

工具名/返回信封与 node v2.1.0 对齐；参数名统一 snake_case（原 node 契约为
camelCase，Java 侧 WealthMcpClient 传参键名已同步）。数据源由
WEALTH_DATA_SOURCE 决定（rest | excel | bank-api）。

product_search 的 product_type 对应原契约字段 type（避免遮蔽内置名 type）。
"""

from __future__ import annotations

import json
import logging
import os

from wealth_mcp.contract import DataSourceError, envelope, error_envelope
from wealth_mcp.datasource import create_product_source


def run_product_server() -> None:
    import uvicorn
    from mcp.server.fastmcp import FastMCP
    from starlette.responses import JSONResponse
    from starlette.routing import Route

    name = "wealth-assistant-product"
    ver = "3.0.0"
    port = int(os.environ.get("PRODUCT_MCP_PORT", "3102"))
    source = create_product_source()
    mcp = FastMCP(name, stateless_http=True, json_response=True)

    def _ok(data) -> str:
        return json.dumps(envelope(data, name), ensure_ascii=False, default=str)

    def _err(e: DataSourceError) -> str:
        return json.dumps(error_envelope(e.error_code, e.message), ensure_ascii=False)

    @mcp.tool()
    async def wealth_assistant_product_info(product_id: str | int) -> str:
        """获取产品详情（基础信息/风险等级/收益/期限）。基金类产品自动附带基金详情（基本信息/费率/持仓）。做产品分析、推荐、对比前先调用。"""
        try:
            return _ok(await source.get_product(str(product_id)))
        except DataSourceError as e:
            return _err(e)

    @mcp.tool()
    async def wealth_assistant_product_search(
        keyword: str | None = None,
        product_type: str | None = None,
        risk_rating: str | None = None,
        page: int = 1,
        page_size: int = 20,
    ) -> str:
        """搜索产品：按关键词（名称/代码）、类型（基金/理财/保险等）、风险等级（R1-R5）过滤，支持分页。

        参数 product_type 对应原契约字段 type（避免遮蔽内置名 type）。
        """
        try:
            data = await source.search_products(
                keyword=keyword,
                type_=product_type,
                risk_rating=risk_rating,
                page=page,
                page_size=page_size,
            )
            return _ok(data)
        except DataSourceError as e:
            return _err(e)

    @mcp.tool()
    async def wealth_assistant_fund_info(fund_code: str, fields: str | None = None) -> str:
        """按基金代码获取基金详情（基本信息/交易费率/持仓/净值历史/基金经理）。

        fields 可选 detail,basicInfo,tradeRules,holding,navHistory,managerDetails。
        """
        try:
            return _ok(await source.get_fund_info(str(fund_code), fields))
        except DataSourceError as e:
            return _err(e)

    @mcp.tool()
    async def wealth_assistant_nav_history(product_id: str | int, dimension_type: str | None = None) -> str:
        """获取基金净值历史（用于走势分析），dimension_type 支持 quarter/year。"""
        try:
            return _ok(await source.get_nav_history(str(product_id), dimension_type))
        except DataSourceError as e:
            return _err(e)

    @mcp.tool()
    async def wealth_assistant_wealth_product(product_id: str | int) -> str:
        """获取理财产品详情（预期收益/最低投资/投资期限等）。"""
        try:
            return _ok(await source.get_product(str(product_id)))
        except DataSourceError as e:
            return _err(e)

    @mcp.tool()
    async def wealth_assistant_market_news() -> str:
        """获取最新市场新闻/行情摘要，用于市场观点和营销话术背景。"""
        try:
            return _ok(await source.get_market_news())
        except DataSourceError as e:
            return _err(e)

    app = mcp.streamable_http_app()
    tools = [
        "wealth_assistant_product_info",
        "wealth_assistant_product_search",
        "wealth_assistant_fund_info",
        "wealth_assistant_nav_history",
        "wealth_assistant_wealth_product",
        "wealth_assistant_market_news",
    ]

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
    run_product_server()
