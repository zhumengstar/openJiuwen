# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.
"""Excel 数据源（行内部署阶段一）：openpyxl 读入内存 + mtime 热重载。

Excel 结构（Sheet 名固定，列头直接使用契约字段名，模板见 scripts/make_templates.py）：
  客户        CUST_NO/CUST_NAME/CUST_PHONE_NO/AGE/GNDR_CD/NTV_PLC/occupation/
              CUST_LVL_CD/CUSTM_RSK_LVL_CD/OPN_ACC_DT/CUST_MNGR_NO/WRK_UNT_DESC/
              MRG_ST/HGHST_EDU/INDSY_CHRCC_CD/CUST_RSK_RT_VLD_DT
  客户活动*   CUST_NO + activityInfo 任意字段
  资产信息*   CUST_NO + assetInfo 任意字段
  持仓产品    cust_no/prd_no/typ/prd_nm/BAL/hld_share/hld_dt
  到期产品    CUST_NO/PRD_NO/PRD_NM/DUE_DT/DUE_AMT/PRD_LRG_CLS_CD/LIMT_UNT/LMT
  推荐产品    cust_no/prd_no/score/priority
  产品目录    prd_no/prd_nm/prd_admnr_nm/rsk_lvl_cd/prd_typ_cd/type_name/
              prchs_strt_amt/unt_net_val/...（契约字段任意扩展）
  基金详情*   fundCode/fundName/fundType/riskLevel/establishDate/scale/managerName
  净值历史*   prd_no/nav_dt/nav
  市场新闻*   title/content/source
  （* 为可选 Sheet，缺失时对应能力返回空态）

环境变量：WEALTH_EXCEL_PATH（默认 data/wealth.xlsx）
客户/产品 id = 所在 Sheet 的行序号（与列表分页序一致），customerId/prd_no 均可查询。
"""

from __future__ import annotations

import os
import threading
from typing import Any

from openpyxl import load_workbook

from ..contract import (
    DataSourceError,
    apply_customer_labels,
    apply_product_labels,
    customer_compat_fields,
    product_compat_fields,
)


def _biz_error(code: str, msg: str) -> dict[str, str]:
    """构造 BizError 错误信封（保持 node 版 {"type":"BizError",...} 契约形态）。"""
    return {"type": "BizError", "code": code, "msg": msg, "detail": code}


def _cell(v: Any) -> Any:
    """openpyxl 单元格值规整：datetime → ISO 日期；其余原样。"""
    import datetime as _dt

    if isinstance(v, (_dt.datetime, _dt.date)):
        return v.strftime("%Y-%m-%d")
    return v


class _WorkbookCache:
    """mtime 变化才重读：客户经理替换 Excel 后无需重启服务。

    统一缓存「矩阵」（每 Sheet 的原始行值）；宽表 dict 形态按需从矩阵派生。
    openpyxl 解析失败（WPS 等工具生成的样式问题）时降级 raw XML 解析。
    """

    def __init__(self, path: str):
        self._path = path
        self._lock = threading.Lock()
        self._mtime: float | None = None
        self._matrix: dict[str, list[tuple]] = {}
        self._sheets: dict[str, list[dict[str, Any]]] | None = None

    def matrix(self) -> dict[str, list[tuple]]:
        with self._lock:
            self._ensure()
            return self._matrix

    def sheets(self) -> dict[str, list[dict[str, Any]]]:
        with self._lock:
            self._ensure()
            if self._sheets is None:
                self._sheets = {name: self._read_sheet(rows) for name, rows in self._matrix.items()}
            return self._sheets

    def _ensure(self) -> None:
        try:
            mtime = os.stat(self._path).st_mtime
        except OSError as e:
            raise DataSourceError("EXCEL_MISSING", f"Excel 文件不存在：{self._path}") from e
        if mtime != self._mtime:
            self._matrix = self._load()
            self._mtime = mtime
            self._sheets = None

    def _load(self) -> dict[str, list[tuple]]:
        try:
            wb = load_workbook(self._path, read_only=True, data_only=True)
            try:
                return {
                    ws.title: [tuple(_cell(v) for v in r) for r in ws.iter_rows(values_only=True)]
                    for ws in wb.worksheets
                }
            finally:
                wb.close()
        except Exception as openpyxl_err:
            from ..xlsx_raw import read_xlsx_matrix

            try:
                return {name: [tuple(r) for r in rows] for name, rows in read_xlsx_matrix(self._path).items()}
            except Exception as raw_err:
                raise DataSourceError(
                    "EXCEL_READ_FAIL",
                    f"Excel 读取失败（openpyxl: {openpyxl_err}; 兼容解析: {raw_err}）：{self._path}",
                ) from raw_err

    @staticmethod
    def _read_sheet(rows: list[tuple]) -> list[dict[str, Any]]:
        it = iter(rows)
        try:
            header = [str(h).strip() if h is not None else "" for h in next(it)]
        except StopIteration:
            return []
        out = []
        for r in it:
            if all(v is None or v == "" for v in r):
                continue
            out.append({h: _cell(v) for h, v in zip(header, r) if h})
        return out


class _ExcelBase:
    def __init__(self):
        path = os.environ.get("WEALTH_EXCEL_PATH", os.path.join("data", "wealth.xlsx"))
        if not os.path.isabs(path):
            path = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(__file__))), path)
        self._wb = _WorkbookCache(path)

    def _sheet(self, name: str) -> list[dict[str, Any]]:
        return self._wb.sheets().get(name) or []

    @staticmethod
    def _paginate(items: list, page: int, page_size: int) -> tuple[list, dict]:
        total = len(items)
        page = max(1, page or 1)
        page_size = max(1, page_size or 20)
        start = (page - 1) * page_size
        return items[start: start + page_size], {
            "page": page,
            "pageSize": page_size,
            "total": total,
            "totalPages": (total + page_size - 1) // page_size,
        }


class ExcelCustomerSource(_ExcelBase):
    """客户侧 Excel 实现（契约形态与 Bank CRM /customers、/customers/{id} 对齐）。

    自动嗅探文件格式：
      - 存在「基础画像」Sheet → 画像区块格式（profile_excel.py）
      - 否则 → 旧宽表格式（每 Sheet 一张表，列头即契约字段名）
    """

    def __init__(self):
        super().__init__()
        self._profile = None
        if "基础画像" in self._wb.matrix():
            from .profile_excel import ProfileExcelCustomerSource

            self._profile = ProfileExcelCustomerSource(self._wb.matrix)

    async def context_probe(self) -> dict[str, Any]:
        if self._profile:
            return await self._profile.context_probe()
        return {
            "role": "客户经理",
            "agentId": "unknown",
            "permissions": ["customer_read", "product_read"],
            "dataScope": "当前客户经理可见客户",
            "verified": True,
        }

    async def list_customers(self, search: str | None = None, page: int = 1, page_size: int = 20) -> dict[str, Any]:
        if self._profile:
            return await self._profile.list_customers(search=search, page=page, page_size=page_size)
        rows = self._sheet("客户")
        if search:
            kw = str(search).strip().lower()
            hits = []
            for r in rows:
                if (
                    kw in str(r.get("CUST_NAME", "")).lower()
                    or kw in str(r.get("CUST_NO", "")).lower()
                    or kw in str(r.get("CUST_PHONE_NO", "")).lower()
                ):
                    hits.append(r)
            rows = hits
        page_rows, pagination = self._paginate(rows, page, page_size)
        # 全量列表中的行序号 = 稳定 id（用下标而非 rows.index，避免重复行时 id 错位）
        index_of = {id(r): i for i, r in enumerate(rows, 1)}
        customers = []
        for r in page_rows:
            id_ = index_of[id(r)]
            item = dict(r)
            item.update(customer_compat_fields(r, id_))
            item["_customWealth"] = True
            customers.append(apply_customer_labels(item))
        return {"customers": customers, "pagination": pagination, "_dataSource": "excel"}

    async def get_customer(self, customer_id: str) -> dict[str, Any]:
        if self._profile:
            return await self._profile.get_customer(customer_id)
        rows = self._sheet("客户")
        target = None
        cid = str(customer_id)
        for i, r in enumerate(rows, 1):
            if str(i) == cid or str(r.get("CUST_NO", "")) == cid:
                target = r
                break
        if target is None:
            raise DataSourceError("NOT_FOUND", "客户不存在")
        cust_no = str(target.get("CUST_NO", ""))

        def by_cust_no(sheet: str, key: str) -> list[dict[str, Any]]:
            return [dict(r) for r in self._sheet(sheet) if str(r.get(key, "")) == cust_no]

        activity_rows = by_cust_no("客户活动", "CUST_NO")
        asset_rows = by_cust_no("资产信息", "CUST_NO")
        return {
            # 与 list_customers（:187）一致补 *_label：裸代码（MRG_ST="20" 等）模型读不懂
            "customer": apply_customer_labels(dict(target)),
            "activityInfo": (dict(activity_rows[0]) if activity_rows else None),
            "assetInfo": (dict(asset_rows[0]) if asset_rows else None),
            "heldProducts": by_cust_no("持仓产品", "cust_no"),
            "maturedProducts": by_cust_no("到期产品", "CUST_NO"),
            "recommendations": by_cust_no("推荐产品", "cust_no"),
            "_dataSource": "excel",
        }


class ExcelProductSource(_ExcelBase):
    """产品侧 Excel 实现（契约形态与 Bank CRM /products* 对齐）。"""

    # prd_typ_cd → 兼容 type 名（产品目录缺 type_name 列时的兜底）
    _TYPE_FALLBACK = {"01": "理财", "02": "基金", "03": "保险", "04": "存款"}

    async def search_products(
        self,
        keyword: str | None = None,
        type_: str | None = None,
        risk_rating: str | None = None,
        page: int = 1,
        page_size: int = 20,
    ) -> dict[str, Any]:
        rows = self._sheet("产品目录")
        if keyword:
            kw = str(keyword).strip().lower()
            rows = [r for r in rows if kw in str(r.get("prd_nm", "")).lower() or kw in str(r.get("prd_no", "")).lower()]
        if type_:
            rows = [r for r in rows if self._type_name(r) == type_]
        if risk_rating:
            rows = [r for r in rows if str(r.get("rsk_lvl_cd", "")) == str(risk_rating)]
        page_rows, pagination = self._paginate(rows, page, page_size)
        index_of = {id(r): i for i, r in enumerate(rows, 1)}
        products = []
        for r in page_rows:
            products.append(self._product_item(r, index_of[id(r)]))
        return {"products": products, "pagination": pagination, "_dataSource": "excel"}

    async def get_product(self, product_id: str) -> dict[str, Any]:
        row, id_ = self._find_product(product_id)
        item = self._product_item(row, id_)
        if self._type_name(row) == "基金" and row.get("prd_no"):
            fund = await self.get_fund_info(str(row["prd_no"]))
            item["fundDetail"] = fund  # 对齐 REST：基金类产品附带基金详情
        return item

    async def get_fund_info(self, fund_code: str, fields: str | None = None) -> dict[str, Any]:
        code = str(fund_code)
        requested = [f.strip() for f in (fields or "").split(",") if f.strip()]
        row = next((r for r in self._sheet("基金详情") if str(r.get("fundCode", "")) == code), None)
        if row is None:
            basic_info = _biz_error("NOT_FOUND_FUND_BASIC", "找不到基金信息")
            basic_info["detail"] = {"fundCode": code}
            basic_info["fundTags"] = {"riskLevel": None, "fundType": None, "riskLevelCode": None, "fundTypeCode": None}
            return {
                "detail": _biz_error("FAIL_NOT_FIND_FUND", "未找到基金信息"),
                "basicInfo": basic_info,
                "tradeRules": _biz_error("FAIL_NOT_FIND_FUND", "未找到该基金"),
                "holding": {
                    "fundCode": code,
                    "reportDate": None,
                    "fundInvestRatio": None,
                    "fundInvests": [],
                    "stockInvestRatio": None,
                    "stockInvests": [],
                    "bondInvestRatio": None,
                    "bondInvests": [],
                    "projectInvestRatio": None,
                    "projectInvests": [],
                },
                "navHistory": self._nav_history_data(code, "quarter"),
                "managerDetails": [],
                "errors": {
                    "detail": None,
                    "basicInfo": None,
                    "tradeRules": None,
                    "holding": None,
                    "navHistory": None,
                    "managerDetails": "该基金没有基金经理信息",
                },
                "requestedFields": requested or ["detail", "basicInfo", "tradeRules", "holding"],
                "productCode": code,
                "productInfo": None,
            }
        basic = {k: v for k, v in row.items() if k != "fundCode"}
        return {
            "detail": {"type": "fundDetail", "code": code, "name": row.get("fundName")},
            "basicInfo": {"fundCode": code, **basic},
            "tradeRules": {},
            "holding": {
                "fundCode": code,
                "reportDate": None,
                "fundInvestRatio": None,
                "fundInvests": [],
                "stockInvestRatio": None,
                "stockInvests": [],
                "bondInvestRatio": None,
                "bondInvests": [],
                "projectInvestRatio": None,
                "projectInvests": [],
            },
            "navHistory": self._nav_history_data(code, "quarter"),
            "managerDetails": ([{"name": row["managerName"]}] if row.get("managerName") else []),
            "errors": {},
            "requestedFields": requested or ["detail", "basicInfo", "tradeRules", "holding"],
            "productCode": code,
            "productInfo": None,
        }

    async def get_nav_history(self, product_id: str, dimension_type: str | None = None) -> dict[str, Any]:
        row, _ = self._find_product(product_id)  # 产品不存在时与 REST 404 语义对齐
        code = str(row.get("prd_no", ""))
        return self._nav_history_data(code, dimension_type or "year")

    async def get_market_news(self) -> dict[str, Any]:
        news = [
            {
                "id": i,
                "title": r.get("title", ""),
                "content": r.get("content", ""),
                "publishTime": r.get("publishTime"),
                "source": r.get("source", ""),
            }
            for i, r in enumerate(self._sheet("市场新闻"), 1)
        ]
        return {"news": news, "_dataSource": "excel"}

    # ---------- 内部 ----------

    def _find_product(self, product_id: str) -> tuple[dict[str, Any], int]:
        rows = self._sheet("产品目录")
        pid = str(product_id)
        for i, r in enumerate(rows, 1):
            if str(i) == pid or str(r.get("prd_no", "")) == pid:
                return r, i
        raise DataSourceError("API_404", "API 404: 产品不存在")

    @classmethod
    def _type_name(cls, row: dict[str, Any]) -> str:
        if row.get("type_name"):
            return str(row["type_name"])
        return cls._TYPE_FALLBACK.get(str(row.get("prd_typ_cd", "")), "理财")

    def _nav_history_data(self, code: str, dimension: str) -> dict[str, Any]:
        navs = [
            {"date": str(r.get("nav_dt", "")), "nav": r.get("nav")}
            for r in self._sheet("净值历史")
            if str(r.get("prd_no", "")) == code
        ]
        return {
            "code": code,
            "curDimensionType": dimension,
            "data": navs,
            "allDimension": [{"type": t, "isValid": bool(navs)} for t in ("oneMonth", "quarter", "year", "threeYear")],
        }

    def _product_item(self, row: dict[str, Any], id_: int) -> dict[str, Any]:
        item = dict(row)
        item.pop("type_name", None)
        item.update(product_compat_fields(item, id_, self._type_name(row)))
        item["_rowIndex"] = id_ + 1  # Excel 行号（表头占第 1 行），对齐 REST 习惯
        return apply_product_labels(item)
