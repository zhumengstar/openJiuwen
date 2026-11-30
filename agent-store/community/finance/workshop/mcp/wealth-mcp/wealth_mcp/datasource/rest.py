"""REST 数据源：代理已部署 Bank CRM REST（对齐 node 版 api-client 行为）。

环境变量：
  WEALTH_API_BASE_URL  默认 http://127.0.0.1:3002/api
  WEALTH_API_TOKEN     可选 Bearer token
"""

from __future__ import annotations

import os
from typing import Any

import httpx

from ..contract import DataSourceError

TIMEOUT_S = 30.0


class RestBase:
    """GET + Bearer + 30s 超时；非 2xx 抛 DataSourceError（对齐 API_{status}）。"""

    def __init__(self, source_tag: str):
        self._base = os.environ.get("WEALTH_API_BASE_URL", "http://127.0.0.1:3002/api").rstrip("/")
        self._token = os.environ.get("WEALTH_API_TOKEN", "")
        self._source = source_tag
        self._client = httpx.AsyncClient(timeout=TIMEOUT_S)

    async def _get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        headers = {"Content-Type": "application/json"}
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        resp = await self._client.get(f"{self._base}{path}", params=params, headers=headers)
        if resp.status_code != 200:
            raise DataSourceError(f"API_{resp.status_code}", f"API {resp.status_code}: {resp.text[:200]}")
        return resp.json()

    async def aclose(self) -> None:
        await self._client.aclose()


class RestCustomerSource(RestBase):
    """客户侧：/customers、/customers/{id}。"""

    def __init__(self):
        super().__init__("wealth-assistant-customer")

    async def context_probe(self) -> dict[str, Any]:
        # node 版语义：探测列表可达即视为上下文有效（不依赖具体行数）
        await self._get("/customers", {"page": 1, "pageSize": 1})
        return {
            "role": "客户经理",
            "agentId": "unknown",
            "permissions": ["customer_read", "product_read"],
            "dataScope": "当前客户经理可见客户",
            "verified": True,
        }

    async def list_customers(self, search: str | None = None, page: int = 1, page_size: int = 20) -> dict[str, Any]:
        params: dict[str, Any] = {"page": page or 1, "pageSize": page_size or 20}
        if search:
            params["search"] = search
        return await self._get("/customers", params)

    async def get_customer(self, customer_id: str) -> dict[str, Any]:
        data = await self._get(f"/customers/{customer_id}")
        # REST 404 会走 DataSourceError；这里处理业务层「不存在」标记
        if isinstance(data, dict) and data.get("error"):
            raise DataSourceError("NOT_FOUND", str(data["error"]))
        return data


class RestProductSource(RestBase):
    """产品侧：/products、/products/{id}、fund-info、nav-history、market-news。"""

    def __init__(self):
        super().__init__("wealth-assistant-product")

    async def search_products(
        self,
        keyword: str | None = None,
        type_: str | None = None,
        risk_rating: str | None = None,
        page: int = 1,
        page_size: int = 20,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"page": page or 1, "pageSize": page_size or 20}
        if keyword:
            params["search"] = keyword
        if type_:
            params["type"] = type_
        if risk_rating:
            params["risk_rating"] = risk_rating
        return await self._get("/products", params)

    async def get_product(self, product_id: str) -> dict[str, Any]:
        data = await self._get(f"/products/{product_id}")
        if isinstance(data, dict) and data.get("error"):
            raise DataSourceError("NOT_FOUND", str(data["error"]))
        # 基金类产品自动附带基金详情（对齐 node 版 getProductInfo）
        if isinstance(data, dict) and data.get("type") == "基金" and data.get("code"):
            try:
                fund = await self._get(
                    f"/products/fund-info/{data['code']}",
                    {"fields": "detail,basicInfo,tradeRules,holding"},
                )
                data["fundDetail"] = fund
            except DataSourceError:
                pass  # 基金详情失败不阻塞基础信息
        return data

    async def get_fund_info(self, fund_code: str, fields: str | None = None) -> dict[str, Any]:
        params = {"fields": fields} if fields else None
        return await self._get(f"/products/fund-info/{fund_code}", params)

    async def get_nav_history(self, product_id: str, dimension_type: str | None = None) -> dict[str, Any]:
        params = {"dimensionType": dimension_type} if dimension_type else None
        return await self._get(f"/products/{product_id}/nav-history", params)

    async def get_market_news(self) -> dict[str, Any]:
        return await self._get("/workstation/market-news")
