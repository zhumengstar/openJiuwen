# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.
"""数据源协议：客户侧与产品侧各自需要实现的取数方法。

实现方（rest / excel / bank_api）保证返回「契约形态」的数据（字段名与
Bank CRM REST 响应一致）；server 层只负责 MCP 工具 → 协议方法的映射与信封。
"""

from __future__ import annotations

from typing import Any, Protocol


class CustomerSource(Protocol):
    async def context_probe(self) -> dict[str, Any]:
        """客户经理上下文（身份/权限，静态语义）。"""
        ...

    async def list_customers(self, search: str | None = None, page: int = 1, page_size: int = 20) -> dict[str, Any]:
        """→ {customers: [...], pagination: {page, pageSize, total, totalPages}}"""
        ...

    async def get_customer(self, customer_id: str) -> dict[str, Any]:
        """→ customer_detail 的 data。

        customer/activityInfo/assetInfo/heldProducts/maturedProducts/recommendations；
        不存在抛 DataSourceError。
        """
        ...


class ProductSource(Protocol):
    async def search_products(
        self,
        keyword: str | None = None,
        type_: str | None = None,
        risk_rating: str | None = None,
        page: int = 1,
        page_size: int = 20,
    ) -> dict[str, Any]:
        """→ {products: [...], pagination: {...}}"""
        ...

    async def get_product(self, product_id: str) -> dict[str, Any]:
        """→ 产品详情（全量字段 + 兼容字段）；不存在抛 DataSourceError。"""
        ...

    async def get_fund_info(self, fund_code: str, fields: str | None = None) -> dict[str, Any]:
        """→ 基金详情各节字段。

        {detail, basicInfo, tradeRules, holding, navHistory, managerDetails,
        errors, requestedFields, productCode}（找不到基金时各节返回 BizError 形态）。
        """
        ...

    async def get_nav_history(self, product_id: str, dimension_type: str | None = None) -> dict[str, Any]:
        """→ 净值历史；产品不存在抛 DataSourceError。"""
        ...

    async def get_market_news(self) -> dict[str, Any]:
        """→ {news: [{id, title, content, publishTime, source}]}"""
        ...
