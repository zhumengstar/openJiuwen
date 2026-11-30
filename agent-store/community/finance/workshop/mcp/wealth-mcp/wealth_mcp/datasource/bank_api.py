"""行内 API 数据源（行内部署阶段二）：可配置 ESB/网关适配器。

同一份配置文件描述「端点 + 报文包装 + 字段映射」，行内接口确定后
只改配置不改代码。配置来源（优先级高 → 低）：
  1. 环境变量 WEALTH_BANK_API_CONFIG 指向的 JSON 文件
  2. 环境变量 WEALTH_BANK_API_BASE_URL（只覆盖 base_url，其余用内置默认）

配置结构（含内置默认值，ESB 风格样例）：
  base_url        行内网关地址
  auth            {type: bearer|header|none, token, header_name}
  timeout_s       请求超时（默认 30）
  endpoints       各能力的 {method, path}；缺省的能力调用时报 ENDPOINT_NOT_CONFIGURED
  request         参数名映射（page_field/page_size_field/search_field/extra 附加报文头）
  unwrap          行内响应包装：{code_field, success_values, data_field}
  list_fields     列表接口在 retBody 内的列表字段/总数字段
  detail_sections 客户详情接口在 retBody 内的各分节字段
  field_mapping   各分节 行内字段 → 契约字段（见 mapper.py）
  value_converters 值转换（fen_to_yuan / date_compact / risk_code_1to5）
"""

from __future__ import annotations

import json
import os
from typing import Any

import httpx

from ..contract import (
    DataSourceError,
    apply_customer_labels,
    apply_product_labels,
    customer_compat_fields,
    product_compat_fields,
)
from ..mapper import map_list, map_record

# 内置默认配置：典型 ESB 风格（POST + retCode/retBody 包装 + 驼峰字段 + 金额单位分），
# ESB 风格内置默认，行内真实接口确定后按接口文档调整此文件即可。
DEFAULT_CONFIG: dict[str, Any] = {
    "base_url": "http://127.0.0.1:9000/esb",
    "auth": {"type": "none", "token": "", "header_name": ""},
    "timeout_s": 30,
    "endpoints": {
        "customer_list": {"method": "POST", "path": "/cust/list"},
        "customer_detail": {"method": "POST", "path": "/cust/detail"},
        "product_list": {"method": "POST", "path": "/prd/list"},
        "product_detail": {"method": "POST", "path": "/prd/detail"},
        "fund_info": {"method": "POST", "path": "/fund/info"},
        "nav_history": {"method": "POST", "path": "/fund/nav"},
        "market_news": {"method": "POST", "path": "/news/list"},
    },
    "request": {
        "page_field": "pageNum",
        "page_size_field": "pageSize",
        "search_field": "keyword",
        "customer_id_field": "curNo",
        "product_id_field": "prdNo",
        "extra": {"sysId": "WP", "channel": "MCP"},
    },
    "unwrap": {"code_field": "retCode", "success_values": ["000000"], "data_field": "retBody"},
    "list_fields": {"customer_list": "custInfos", "product_list": "prdInfos", "news": "newsList"},
    "detail_sections": {
        "customer": "custInfo",
        "activityInfo": "custActivity",
        "assetInfo": "astInfo",
        "heldProducts": "holdList",
        "maturedProducts": "dueList",
        "recommendations": "recList",
    },
    "field_mapping": {
        "customer_list_item": {
            "curNo": "CUST_NO",
            "custNm": "CUST_NAME",
            "mblNo": "CUST_PHONE_NO",
            "age": "AGE",
            "gndCd": "GNDR_CD",
            "ntvPlc": "NTV_PLC",
            "occup": "occupation",
            "lvlCd": "CUST_LVL_CD",
            "opnAccDt": "OPN_ACC_DT",
            "mrstCd": "MRG_ST",
            "eduCd": "HGHST_EDU",
        },
        "customer": {
            "curNo": "CUST_NO",
            "custNm": "CUST_NAME",
            "mblNo": "CUST_PHONE_NO",
            "ntvPlc": "NTV_PLC",
            "gndCd": "GNDR_CD",
            "age": "AGE",
            "occup": "occupation",
            "mrstCd": "MRG_ST",
            "eduCd": "HGHST_EDU",
            "opnAccDt": "OPN_ACC_DT",
            "mngrNo": "CUST_MNGR_NO",
            "lvlCd": "CUST_LVL_CD",
            "wrkUnt": "WRK_UNT_DESC",
            "rskLvlCd": "CUSTM_RSK_LVL_CD",
            "rskVldDt": "CUST_RSK_RT_VLD_DT",
        },
        "asset": {
            "dpstBalFen": "DPST_CNY_BAL",
            "trmDpstBalFen": "TRM_DPST_CNY_BAL",
            "fincAstBalFen": "FINC_AST_CNY_BAL",
            "chremBalFen": "GNR_PIN_CHREM_CNY_BAL",
        },
        "activity": {"curNo": "CUST_NO", "hldPrdNum": "HLD_PRD_CTLG_NUM", "mauInd": "MAU_CUST_IND"},
        "held_product": {
            "curNo": "cust_no",
            "prdNo": "prd_no",
            "typ": "typ",
            "prdNm": "prd_nm",
            "balFen": "BAL",
            "hldShare": "hld_share",
            "hldDt": "hld_dt",
        },
        "matured_product": {
            "curNo": "CUST_NO",
            "prdNo": "PRD_NO",
            "prdNm": "PRD_NM",
            "dueDt": "DUE_DT",
            "dueAmtFen": "DUE_AMT",
            "limtUnt": "LIMT_UNT",
            "lmt": "LMT",
        },
        "recommendation": {"curNo": "cust_no", "prdNo": "prd_no", "score": "score", "prio": "priority"},
        "product_list_item": {
            "prdNo": "prd_no",
            "prdNm": "prd_nm",
            "admnrNm": "prd_admnr_nm",
            "rskLvlCd": "rsk_lvl_cd",
            "prdTypCd": "prd_typ_cd",
            "typNm": "type_name",
            "prchsStrtAmtFen": "prchs_strt_amt",
            "netVal": "unt_net_val",
        },
        "product": {
            "prdNo": "prd_no",
            "prdNm": "prd_nm",
            "admnrNm": "prd_admnr_nm",
            "cmprBss": "prfrc_cmpr_bss",
            "rskLvlCd": "rsk_lvl_cd",
            "prdTypCd": "prd_typ_cd",
            "typNm": "type_name",
            "rsStrtDt": "rs_strt_dt",
            "rsEndDt": "rs_end_dt",
            "prdFndDt": "prd_fnd_dt",
            "cyclDueDt": "cycl_due_dt",
            "cyclDay": "cycl_day",
            "prchsStrtAmtFen": "prchs_strt_amt",
            "netVal": "unt_net_val",
            "netValDt": "net_val_dt",
            "chrgCd": "chrg_ctgry_cd",
            "prftPtrnCd": "prft_ptrn_cd",
            "yrAnlzRt": "lst_1_y_anlz_rtrn_rt",
            "hldAnlzRt": "hld_anlz_rtrn_rt",
        },
        "fund_basic": {
            "fundCd": "fundCode",
            "fundNm": "fundName",
            "fundTyp": "fundType",
            "rskLvl": "riskLevel",
            "estDt": "establishDate",
            "scaleFen": "scale",
            "mgrNm": "managerName",
        },
        "nav": {"navDt": "nav_dt", "navVal": "nav"},
        "news": {"ttl": "title", "cnt": "content", "src": "source", "pubTm": "publishTime"},
    },
    "value_converters": {
        "fen_to_yuan": [
            "DPST_CNY_BAL",
            "TRM_DPST_CNY_BAL",
            "FINC_AST_CNY_BAL",
            "GNR_PIN_CHREM_CNY_BAL",
            "BAL",
            "DUE_AMT",
            "prchs_strt_amt",
            "scale",
        ],
        "date_compact": [
            "OPN_ACC_DT",
            "DUE_DT",
            "rs_strt_dt",
            "rs_end_dt",
            "prd_fnd_dt",
            "cycl_due_dt",
            "net_val_dt",
            "hld_dt",
            "establishDate",
        ],
        "risk_code_1to5": ["CUSTM_RSK_LVL_CD"],
    },
}


def _deep_merge(base: dict, override: dict) -> dict:
    out = dict(base)
    for k, v in (override or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = v
    return out


class BankApiClient:
    """transport + 行内报文包装解包（retCode/retBody）。"""

    def __init__(self):
        cfg = dict(DEFAULT_CONFIG)
        cfg_path = os.environ.get("WEALTH_BANK_API_CONFIG", "")
        if cfg_path and os.path.exists(cfg_path):
            with open(cfg_path, encoding="utf-8") as f:
                cfg = _deep_merge(cfg, json.load(f))
        if os.environ.get("WEALTH_BANK_API_BASE_URL"):
            cfg["base_url"] = os.environ["WEALTH_BANK_API_BASE_URL"]
        self.cfg = cfg
        self._client = httpx.AsyncClient(timeout=cfg.get("timeout_s", 30))

    # ---------- transport ----------

    async def call(self, capability: str, params: dict[str, Any]) -> Any:
        """调一个行内端点并解包；行内返回失败码 → DataSourceError。"""
        ep = (self.cfg.get("endpoints") or {}).get(capability)
        if not ep:
            raise DataSourceError(
                "ENDPOINT_NOT_CONFIGURED",
                f"行内端点 {capability} 未配置（WEALTH_BANK_API_CONFIG 的 endpoints 段）",
            )
        headers = {"Content-Type": "application/json"}
        auth = self.cfg.get("auth") or {}
        if auth.get("type") == "bearer" and auth.get("token"):
            headers["Authorization"] = f"Bearer {auth['token']}"
        elif auth.get("type") == "header" and auth.get("token"):
            headers[auth.get("header_name") or "X-API-KEY"] = auth["token"]
        body = dict(params)
        body.update((self.cfg.get("request") or {}).get("extra") or {})
        url = self.cfg["base_url"].rstrip("/") + ep["path"]
        method = (ep.get("method") or "POST").upper()
        if method == "GET":
            resp = await self._client.get(url, params=params, headers=headers)
        else:
            resp = await self._client.post(url, json=body, headers=headers)
        if resp.status_code != 200:
            raise DataSourceError(
                f"BANK_API_{resp.status_code}", f"行内接口 HTTP {resp.status_code}: {resp.text[:200]}"
            )
        payload = resp.json()
        unwrap = self.cfg.get("unwrap") or {}
        code = payload.get(unwrap.get("code_field", "retCode"))
        if code not in (unwrap.get("success_values") or ["000000"]):
            raise DataSourceError(
                f"BANK_BIZ_{code}",
                f"行内业务失败 retCode={code} retMsg={payload.get('retMsg', '')}",
            )
        return payload.get(unwrap.get("data_field", "retBody"))

    # ---------- 组装契约形态 ----------

    def _mapping(self, section: str) -> dict[str, str]:
        return (self.cfg.get("field_mapping") or {}).get(section) or {}

    def _converters(self) -> dict[str, list[str]]:
        return self.cfg.get("value_converters") or {}

    async def _paged(self, capability: str, opts: dict[str, Any]):
        list_key = opts["list_key"]
        section = opts["section"]
        search = opts.get("search")
        page = opts.get("page") or 1
        page_size = opts.get("page_size") or 20
        extra_params = opts.get("extra_params")
        req = self.cfg.get("request") or {}
        params: dict[str, Any] = {
            req.get("page_field", "pageNum"): page,
            req.get("page_size_field", "pageSize"): page_size,
        }
        if search:
            params[req.get("search_field", "keyword")] = search
        params.update(extra_params or {})
        body = await self.call(capability, params)
        rows = map_list((body or {}).get(list_key), self._mapping(section), self._converters())
        total = int((body or {}).get("total") or len(rows))
        return rows, {
            "page": page,
            "pageSize": page_size,
            "total": total,
            "totalPages": (total + page_size - 1) // page_size,
        }

    async def aclose(self) -> None:
        await self._client.aclose()


class BankApiCustomerSource(BankApiClient):
    """客户侧：行内 cust/list + cust/detail → 契约形态。"""

    async def context_probe(self) -> dict[str, Any]:
        await self.call(
            "customer_list",
            {
                self.cfg["request"].get("page_field", "pageNum"): 1,
                self.cfg["request"].get("page_size_field", "pageSize"): 1,
            },
        )
        return {
            "role": "客户经理",
            "agentId": "unknown",
            "permissions": ["customer_read", "product_read"],
            "dataScope": "当前客户经理可见客户",
            "verified": True,
        }

    async def list_customers(self, search: str | None = None, page: int = 1, page_size: int = 20) -> dict[str, Any]:
        list_key = (self.cfg.get("list_fields") or {}).get("customer_list", "custInfos")
        rows, pagination = await self._paged(
            "customer_list",
            {
                "list_key": list_key,
                "section": "customer_list_item",
                "search": search,
                "page": page,
                "page_size": page_size,
            },
        )
        customers = []
        base_index = (page - 1) * page_size  # 行内未回传行号时以分页推导 id（稳定性依赖行内排序）
        for i, r in enumerate(rows):
            id_ = int(r.get("id") or base_index + i + 1)
            item = dict(r)
            item.update(customer_compat_fields(r, id_))
            customers.append(apply_customer_labels(item))
        return {"customers": customers, "pagination": pagination, "_dataSource": "bank-api"}

    async def get_customer(self, customer_id: str) -> dict[str, Any]:
        req = self.cfg.get("request") or {}
        body = await self.call("customer_detail", {req.get("customer_id_field", "curNo"): str(customer_id)}) or {}
        sections = self.cfg.get("detail_sections") or {}
        cust = map_record(body.get(sections.get("customer", "custInfo")), self._mapping("customer"), self._converters())
        if not cust:
            raise DataSourceError("NOT_FOUND", f"行内未返回客户 {customer_id}")
        cust_no = str(cust.get("CUST_NO", ""))

        def section_rows(section: str, mapping_key: str) -> list[dict[str, Any]]:
            return map_list(body.get(sections.get(section, section)), self._mapping(mapping_key), self._converters())

        held = section_rows("heldProducts", "held_product")
        matured = section_rows("maturedProducts", "matured_product")
        recs = section_rows("recommendations", "recommendation")
        return {
            # 与 list_customers（:236）一致补 *_label，裸代码模型读不懂
            "customer": apply_customer_labels(cust),
            "activityInfo": (
                map_record(
                    body.get(sections.get("activityInfo", "custActivity")),
                    self._mapping("activity"),
                    self._converters(),
                )
                or None
            ),
            "assetInfo": (
                map_record(body.get(sections.get("assetInfo", "astInfo")), self._mapping("asset"), self._converters())
                or None
            ),
            "heldProducts": held,
            "maturedProducts": matured,
            "recommendations": recs,
            "_dataSource": "bank-api",
        }


class BankApiProductSource(BankApiClient):
    """产品侧：行内 prd/* → 契约形态。"""

    _TYPE_FALLBACK = {"01": "理财", "02": "基金", "03": "保险", "04": "存款"}

    async def search_products(
        self,
        keyword: str | None = None,
        type_: str | None = None,
        risk_rating: str | None = None,
        page: int = 1,
        page_size: int = 20,
    ) -> dict[str, Any]:
        list_key = (self.cfg.get("list_fields") or {}).get("product_list", "prdInfos")
        extra: dict[str, Any] = {}
        if type_:
            extra["prdTyp"] = type_
        if risk_rating:
            extra["rskLvl"] = risk_rating
        rows, pagination = await self._paged(
            "product_list",
            {
                "list_key": list_key,
                "section": "product_list_item",
                "search": keyword,
                "page": page,
                "page_size": page_size,
                "extra_params": extra,
            },
        )
        products = []
        base_index = (page - 1) * page_size
        for i, r in enumerate(rows):
            id_ = int(r.get("id") or base_index + i + 1)
            products.append(self._item(r, id_))
        return {"products": products, "pagination": pagination, "_dataSource": "bank-api"}

    async def get_product(self, product_id: str) -> dict[str, Any]:
        req = self.cfg.get("request") or {}
        body = await self.call("product_detail", {req.get("product_id_field", "prdNo"): str(product_id)}) or {}
        prd = map_record(body, self._mapping("product"), self._converters())
        if not prd:
            raise DataSourceError("NOT_FOUND", f"行内未返回产品 {product_id}")
        # id：行内详情不含行号时回退用列表序号不可得 → 用产品编号哈希稳定化？不行：
        # 前端跳转依赖列表 id。这里要求行内详情返回 id/行号字段（映射到 id），否则用 0 占位
        id_ = int(prd.get("id") or 0)
        item = self._item(prd, id_)
        if self._type_name(prd) == "基金" and prd.get("prd_no"):
            item["fundDetail"] = await self.get_fund_info(str(prd["prd_no"]))
        return item

    async def get_fund_info(self, fund_code: str, fields: str | None = None) -> dict[str, Any]:
        requested = [f.strip() for f in (fields or "").split(",") if f.strip()]
        try:
            body = await self.call("fund_info", {"fundCd": str(fund_code)}) or {}
        except DataSourceError as e:
            body = {"bizError": e.message}
        basic = map_record(
            body.get("basicInfo") or body.get("basic") or {}, self._mapping("fund_basic"), self._converters()
        )
        if basic:
            basic.setdefault("fundCode", str(fund_code))
        return {
            "detail": body.get("detail") or {"type": "fundDetail", "code": str(fund_code)},
            "basicInfo": basic
            or {
                "type": "BizError",
                "code": "NOT_FOUND_FUND_BASIC",
                "msg": "找不到基金信息",
                "detail": {"fundCode": fund_code},
            },
            "tradeRules": body.get("tradeRules") or {},
            "holding": body.get("holding")
            or {
                "fundCode": str(fund_code),
                "fundInvests": [],
                "stockInvests": [],
                "bondInvests": [],
                "projectInvests": [],
            },
            "navHistory": body.get("navHistory") or {"code": str(fund_code), "data": []},
            "managerDetails": body.get("managerDetails") or [],
            "errors": {},
            "requestedFields": requested or ["detail", "basicInfo", "tradeRules", "holding"],
            "productCode": str(fund_code),
            "productInfo": body.get("productInfo"),
        }

    async def get_nav_history(self, product_id: str, dimension_type: str | None = None) -> dict[str, Any]:
        req = self.cfg.get("request") or {}
        body = (
            await self.call(
                "nav_history",
                {req.get("product_id_field", "prdNo"): str(product_id), "dim": dimension_type or "year"},
            )
            or {}
        )
        navs = map_list(body.get("navList") or body.get("data"), self._mapping("nav"), self._converters())
        return {
            "code": body.get("code") or str(product_id),
            "curDimensionType": dimension_type or "year",
            "data": navs,
            "allDimension": [{"type": t, "isValid": bool(navs)} for t in ("oneMonth", "quarter", "year", "threeYear")],
        }

    async def get_market_news(self) -> dict[str, Any]:
        list_key = (self.cfg.get("list_fields") or {}).get("news", "newsList")
        body = await self.call("market_news", {}) or {}
        news = map_list(
            body.get(list_key) if isinstance(body, dict) else body, self._mapping("news"), self._converters()
        )
        for i, n in enumerate(news, 1):
            n.setdefault("id", i)
        return {"news": news, "_dataSource": "bank-api"}

    # ---------- 内部 ----------

    @classmethod
    def _type_name(cls, prd: dict[str, Any]) -> str:
        if prd.get("type_name"):
            return str(prd["type_name"])
        return cls._TYPE_FALLBACK.get(str(prd.get("prd_typ_cd", "")), "理财")

    def _item(self, prd: dict[str, Any], id_: int) -> dict[str, Any]:
        item = dict(prd)
        item.pop("type_name", None)
        item.update(product_compat_fields(item, id_, self._type_name(prd)))
        return apply_product_labels(item)
