"""多文件模块 Excel 数据源（wealth-mcp/data/modules）。

数据组织：每个 Excel 文件对应一个业务模块，文件名即模块名；每个文件内一个或多个 Sheet，
Sheet 第一行为表头，后续为数据行。

客户数据由 6 个客户模块 Excel 聚合，产品/基金数据由 3 个基金模块 Excel 聚合。
本数据源通过 客户号/FUND_CODE 做关联，对外保持与 REST/旧 Excel 数据源一致的契约。
"""

from __future__ import annotations

import datetime as _dt
import os
import threading
from typing import Any

from openpyxl import load_workbook

from ..contract import (
    CUSTM_RSK_LABELS,
    DataSourceError,
    apply_customer_labels,
    apply_product_labels,
    customer_compat_fields,
    product_compat_fields,
)


def _s(v: Any) -> str:
    return "" if v is None else str(v).strip()


def _num(v: Any) -> float | None:
    if v is None or v == "":
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


# 风险评估等级（中文 / 规格代码） → CUSTM_RSK_LVL_CD
RSK_MAP = {
    "低风险": "01",
    "中低风险": "02",
    "中风险": "03",
    "中高风险": "04",
    "高风险": "05",
    "DW002": "",
    "DW003": "01",
    "DW004": "02",
    "DW005": "03",
    "DW006": "04",
    "DW007": "05",
}

# 性别 → GNDR_CD
GENDER_MAP = {"男": "1", "女": "2"}


class _ModulesCache:
    """多文件 Excel 缓存：mtime 变化时整体重载。"""

    def __init__(self, dir_path: str):
        self._dir = dir_path
        self._lock = threading.Lock()
        self._mtime: float | None = None
        self._matrix: dict[str, dict[str, list[list]]] = {}  # file -> sheet -> rows
        self._sheets: dict[str, dict[str, list[dict[str, Any]]]] = {}

    def _load(self) -> dict[str, dict[str, list[list]]]:
        matrix: dict[str, dict[str, list[list]]] = {}
        for fname in sorted(os.listdir(self._dir)):
            if not fname.endswith(".xlsx") or fname.startswith("~") or fname.startswith("_"):
                continue
            path = os.path.join(self._dir, fname)
            wb = load_workbook(path, read_only=True, data_only=True)
            try:
                sheets: dict[str, list[list]] = {}
                for ws in wb.worksheets:
                    rows = [list(r) for r in ws.iter_rows(values_only=True)]
                    if rows:
                        sheets[ws.title] = rows
                matrix[fname] = sheets
            finally:
                wb.close()
        return matrix

    def _ensure(self) -> None:
        try:
            mtime = max(
                os.stat(os.path.join(self._dir, f)).st_mtime
                for f in os.listdir(self._dir)
                if f.endswith(".xlsx") and not f.startswith("~") and not f.startswith("_")
            )
        except (OSError, ValueError) as e:
            raise DataSourceError("MODULES_DIR_MISSING", f"模块数据目录不存在或无 Excel：{self._dir}") from e
        if mtime != self._mtime:
            self._matrix = self._load()
            self._mtime = mtime
            self._sheets = {}

    def matrix(self) -> dict[str, dict[str, list[list]]]:
        with self._lock:
            self._ensure()
            return self._matrix

    def sheets(self) -> dict[str, dict[str, list[dict[str, Any]]]]:
        with self._lock:
            self._ensure()
            if not self._sheets:
                self._sheets = {}
                for fname, sheets in self._matrix.items():
                    d: dict[str, list[dict[str, Any]]] = {}
                    for sh, rows in sheets.items():
                        d[sh] = self._to_dicts(rows)
                    self._sheets[fname] = d
            return self._sheets

    @staticmethod
    def _to_dicts(rows: list[list]) -> list[dict[str, Any]]:
        it = iter(rows)
        try:
            header = [_s(v) for v in next(it)]
        except StopIteration:
            return []
        out = []
        for r in it:
            if all(v is None or v == "" for v in r):
                continue
            out.append({h: v for h, v in zip(header, r) if h})
        return out


class _BaseModulesSource:
    def __init__(self):
        dir_path = os.environ.get(
            "WEALTH_MODULES_DIR",
            os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(__file__))), "data", "modules"),
        )
        self._cache = _ModulesCache(dir_path)

    def _sheet(self, file_name: str, sheet_name: str) -> list[dict[str, Any]]:
        return self._cache.sheets().get(file_name, {}).get(sheet_name, [])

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


class ModulesCustomerSource(_BaseModulesSource):
    """多文件模块 Excel 客户数据源。"""

    # 文件与主 sheet 的对应关系
    _FILE_MAIN = "基础画像评测集.xlsx"
    _MAIN_SHEET = "基础画像评测集"

    async def context_probe(self) -> dict[str, Any]:
        return {
            "role": "客户经理",
            "agentId": "unknown",
            "permissions": ["customer_read", "product_read"],
            "dataScope": "当前客户经理可见客户",
            "verified": True,
        }

    async def list_customers(self, search: str | None = None, page: int = 1, page_size: int = 20) -> dict[str, Any]:
        rows = self._sheet(self._FILE_MAIN, self._MAIN_SHEET)
        if search:
            kw = str(search).strip().lower()
            rows = [r for r in rows if kw in _s(r.get("客户号")).lower()]
        page_rows, pagination = self._paginate(rows, page, page_size)
        customers = [self._list_item(r) for r in page_rows]
        return {"customers": customers, "pagination": pagination, "_dataSource": "modules-excel"}

    async def get_customer(self, customer_id: str) -> dict[str, Any]:
        cid = _s(customer_id)
        persona = next(
            (r for r in self._sheet(self._FILE_MAIN, self._MAIN_SHEET) if _s(r.get("客户号")) == cid),
            None,
        )
        if persona is None:
            raise DataSourceError("NOT_FOUND", "客户不存在")
        cid = _s(persona.get("客户号"))
        customer = self._customer_fields(persona)
        customer = apply_customer_labels(customer)
        return {
            "customer": customer,
            "activityInfo": self._activity_info(cid) or None,
            "assetInfo": self._asset_info(cid) or None,
            "heldProducts": self._held_products(cid),
            "maturedProducts": self._matured_products(cid),
            "recommendations": [],
            "_insights": self._insights(cid),
            "_dataSource": "modules-excel",
        }

    # ---------- 字段映射 ----------

    def _customer_fields(self, p: dict[str, Any]) -> dict[str, Any]:
        rsk_raw = _s(p.get("风险评估等级"))
        rsk_cd = RSK_MAP.get(rsk_raw, RSK_MAP.get(rsk_raw.replace("风险", ""), ""))
        years = _num(p.get("开户时长（年）"))
        open_dt = None
        if years is not None:
            try:
                open_dt = (_dt.date.today() - _dt.timedelta(days=round(years * 365))).isoformat()
            except (ValueError, OverflowError):
                open_dt = None
        gndr = _s(p.get("客户性别"))
        gndr_cd = GENDER_MAP.get(gndr, gndr) or None
        cid = _s(p.get("客户号"))
        # AUM/客户级别从持仓分析主表补
        aum = None
        for r in self._sheet("持仓分析评测集.xlsx", "持仓分析评测集"):
            if _s(r.get("客户号")) == cid:
                aum = _num(r.get("当前AUM"))
                break
        cust_lvl = None
        if aum is not None:
            if aum >= 6_000_000:
                cust_lvl = "4"
            elif aum >= 3_000_000:
                cust_lvl = "3"
            elif aum >= 500_000:
                cust_lvl = "2"
            elif aum >= 50_000:
                cust_lvl = "1"
            else:
                cust_lvl = "0"
        cust = {
            "CUST_NO": cid,
            "CUST_NAME": f"客户{cid}",
            "CUST_PHONE_NO": cid,
            "AGE": _num(p.get("客户年龄")),
            "GNDR_CD": gndr_cd,
            "性别": p.get("客户性别"),
            "occupation": _s(p.get("客户职业")) or None,
            "CUST_LVL_CD": cust_lvl,
            "CUSTM_RSK_LVL_CD": rsk_cd or None,
            "风险评估等级": rsk_raw or None,
            "风险评估测评状态": _s(p.get("风险评估测评状态")) or None,
            "投资经验年限": _s(p.get("投资经验（年限）")) or None,
            "是否高学历客户": p.get("是否高学历客户"),
            "风险适配诊断结果": _s(p.get("风险适配诊断结果")) or None,
            "风险适配诊断测评稳定性": _s(p.get("风险适配诊断测评稳定性")) or None,
            "开户时长（年）": years,
            "OPN_ACC_DT": open_dt,
        }
        if cust.get("CUSTM_RSK_LVL_CD"):
            cust["CUSTM_RSK_LVL_CD_label"] = CUSTM_RSK_LABELS.get(cust["CUSTM_RSK_LVL_CD"], cust["CUSTM_RSK_LVL_CD"])
        return cust

    def _list_item(self, p: dict[str, Any]) -> dict[str, Any]:
        cust = self._customer_fields(p)
        cid = _s(cust.get("CUST_NO"))
        try:
            id_ = int(cid)
        except ValueError:
            id_ = cid
        cust.update(customer_compat_fields(cust, id_))
        cust["_customWealth"] = True
        return apply_customer_labels(cust)

    def _activity_info(self, cid: str) -> dict[str, Any] | None:
        act: dict[str, Any] = {}
        # 行为洞察：各渠道联系统计
        contact = [
            r for r in self._sheet("行为洞察评测集.xlsx", "客户近6个月各渠道联系统计") if _s(r.get("客户号")) == cid
        ]
        if contact:
            act["近6月联系总次数"] = sum(_num(r.get("联系总次数")) or 0 for r in contact)
            act["近6月有效联系总次数"] = sum(_num(r.get("有效联系总次数")) or 0 for r in contact)
        # 消费洞察：消费汇总
        spend = [r for r in self._sheet("消费洞察评测集.xlsx", "客户近6个月消费汇总数据") if _s(r.get("客户号")) == cid]
        if spend:
            act["近6月消费总金额"] = round(sum(_num(r.get("交易金额总和")) or 0 for r in spend), 2)
            act["近6月消费总笔数"] = sum(_num(r.get("交易笔数")) or 0 for r in spend)
        # 基础画像：APP 访问
        app = [
            r for r in self._sheet("基础画像评测集.xlsx", "客户近30天APP功能访问TOP50") if _s(r.get("客户号")) == cid
        ]
        if app:
            act["近30天APP访问总次数"] = sum(_num(r.get("访问总次数")) or 0 for r in app)
        return act or None

    def _asset_info(self, cid: str) -> dict[str, Any] | None:
        asset: dict[str, Any] = {}
        aum_rows = [
            r for r in self._sheet("持仓分析评测集.xlsx", "客户近6个月AUM规模数据") if _s(r.get("客户号")) == cid
        ]
        if aum_rows:
            asset["AUM"] = _num(aum_rows[-1].get("AUM"))
        for r in self._sheet("持仓分析评测集.xlsx", "客户最新资产大类持仓结构"):
            if _s(r.get("客户号")) == cid:
                name = _s(r.get("资产大类"))
                if name:
                    asset[f"持仓_{name}"] = _num(r.get("持仓金额"))
        return asset or None

    def _held_products(self, cid: str) -> list[dict[str, Any]]:
        out = []
        for i, r in enumerate(
            [r for r in self._sheet("持仓分析评测集.xlsx", "客户最新持仓结构") if _s(r.get("客户号")) == cid], 1
        ):
            name = _s(r.get("产品分类"))
            if not name:
                continue
            out.append(
                {
                    "prd_no": f"CAT{i:02d}",
                    "prd_nm": name,
                    "BAL": _num(r.get("持仓金额")),
                    "持仓占比": _num(r.get("持仓占比")),
                }
            )
        return out

    def _matured_products(self, cid: str) -> list[dict[str, Any]]:
        out = []
        for r in self._sheet("持仓分析评测集.xlsx", "客户近1月行内产品赎回明细数据"):
            if _s(r.get("客户号")) != cid:
                continue
            if "到期" not in _s(r.get("交易类型")):
                continue
            name = _s(r.get("产品名称"))
            amt = _num(r.get("交易金额总和"))
            out.append(
                {
                    "PRD_NO": name,
                    "PRD_NM": name,
                    "DUE_DT": _s(r.get("交易日期")) or None,
                    "DUE_AMT": amt,
                }
            )
        return out

    def _insights(self, cid: str) -> dict[str, Any]:
        sources = [
            ("持仓分析评测集.xlsx", "客户近3年账户年收益"),
            ("持仓分析评测集.xlsx", "客户账户最新累计收益"),
            ("持仓分析评测集.xlsx", "客户近1月行内产品交易汇总数据"),
            ("资金洞察评测集.xlsx", "客户近6个月代发明细数据"),
            ("资金洞察评测集.xlsx", "客户近6个月转账汇总数据"),
            ("资金洞察评测集.xlsx", "客户近6个月行外投资汇总数据"),
            ("消费洞察评测集.xlsx", "客户近6个月消费汇总数据"),
            ("行为洞察评测集.xlsx", "客户近6个月沟通记录"),
            ("行为洞察评测集.xlsx", "客户近6个月沟通时段分布"),
            ("通话挖掘评测集.xlsx", "客户近6个月沟通内容"),
            ("三方行管评测集.xlsx", "客户近1年三方交易（月维度）"),
            ("基金投资洞察评测集.xlsx", "客户近6个月基金交易明细数据"),
        ]
        out: dict[str, Any] = {}
        for file_name, sheet in sources:
            rows = [r for r in self._sheet(file_name, sheet) if _s(r.get("客户号")) == cid]
            if rows:
                out[sheet] = [{k: v for k, v in r.items() if k != "客户号" and v is not None} for r in rows[:6]]
        return out


class ModulesProductSource(_BaseModulesSource):
    """多文件模块 Excel 产品/基金数据源。"""

    _FUND_FILE = "基金产品.xlsx"
    _FUND_SHEET = "基金产品"
    _MANAGER_FILE = "基金经理.xlsx"
    _MANAGER_SHEET = "基金经理"
    _REL_FILE = "基金和基金经理关系.xlsx"
    _REL_SHEET = "基金和基金经理关系"

    async def search_products(
        self,
        keyword: str | None = None,
        type_: str | None = None,
        risk_rating: str | None = None,
        page: int = 1,
        page_size: int = 20,
    ) -> dict[str, Any]:
        rows = self._sheet(self._FUND_FILE, self._FUND_SHEET)
        if keyword:
            kw = str(keyword).strip().lower()
            hits = []
            for r in rows:
                if (
                    kw in _s(r.get("F_INFO_FULLNAME")).lower()
                    or kw in _s(r.get("FUND_CODE")).lower()
                    or kw in _s(r.get("F_INFO_NAME")).lower()
                ):
                    hits.append(r)
            rows = hits
        if type_:
            rows = [r for r in rows if _s(r.get("FUND_TYPE")) == type_]
        if risk_rating is not None:
            rows = [r for r in rows if str(_num(r.get("BP_RISKLEVEL"))) == str(risk_rating)]
        page_rows, pagination = self._paginate(rows, page, page_size)
        index_of = {id(r): i for i, r in enumerate(rows, 1)}
        products = [self._product_item(r, index_of[id(r)]) for r in page_rows]
        return {"products": products, "pagination": pagination, "_dataSource": "modules-excel"}

    async def get_product(self, product_id: str) -> dict[str, Any]:
        row, id_ = self._find_product(product_id)
        item = self._product_item(row, id_)
        item["fundDetail"] = self._build_fund_detail(_s(row.get("FUND_CODE")))
        return item

    async def get_fund_info(self, fund_code: str, fields: str | None = None) -> dict[str, Any]:
        return self._build_fund_detail(fund_code, fields)

    async def get_nav_history(self, product_id: str, dimension_type: str | None = None) -> dict[str, Any]:
        row, _ = self._find_product(product_id)
        code = _s(row.get("FUND_CODE"))
        return self._nav_history_data(code)

    async def get_market_news(self) -> dict[str, Any]:
        return {"news": [], "_dataSource": "modules-excel"}

    # ---------- 内部 ----------

    def _find_product(self, product_id: str) -> tuple[dict[str, Any], int]:
        rows = self._sheet(self._FUND_FILE, self._FUND_SHEET)
        pid = str(product_id)
        for i, r in enumerate(rows, 1):
            if str(i) == pid or _s(r.get("FUND_CODE")) == pid:
                return r, i
        raise DataSourceError("API_404", "API 404: 产品不存在")

    def _product_item(self, row: dict[str, Any], id_: int) -> dict[str, Any]:
        item = self._to_contract(row)
        item.update(product_compat_fields(item, id_, _s(item.get("type_name"))))
        item["_rowIndex"] = id_ + 1
        return apply_product_labels(item)

    @staticmethod
    def _to_contract(row: dict[str, Any]) -> dict[str, Any]:
        """基金产品原始字段 → 旧契约字段（同时保留原始英文字段）。"""
        item = dict(row)
        # 常用中文别名，skill 中已声明
        item["产品代码"] = item.get("FUND_CODE")
        item["产品名称"] = item.get("F_INFO_FULLNAME")
        item["产品简称"] = item.get("F_INFO_NAME")
        item["产品类型"] = item.get("FUND_TYPE")
        item["发行机构"] = item.get("F_INFO_CORP_FUNDMANAGEMENTCOMP")
        item["托管人"] = item.get("F_INFO_CUSTODIANBANK")
        item["风险等级"] = item.get("BP_RISKLEVEL")
        item["业绩比较基准"] = item.get("F_INFO_BENCHMARK")
        item["近1周收益"] = item.get("RETURN_1WEEK")
        item["近1月收益"] = item.get("RETURN_1MONTH")
        item["近3月收益"] = item.get("RETURN_3MONTH")
        item["近6月收益"] = item.get("RETURN_6MONTH")
        item["近1年收益"] = item.get("RETURN_1YEAR")
        item["今年以来收益"] = item.get("YTD")
        item["成立以来收益"] = item.get("RETURN_LIFE")
        item["历史最大回撤"] = item.get("HISTORY_MAX_DRAWDOWN")
        item["申购费率"] = item.get("BP_PURCHASE_RATE")
        item["管理费率"] = item.get("AD_FEE_RATE")
        item["托管费率"] = item.get("TK_FEE_RATE")
        item["销售服务费率"] = item.get("SS_FEE_RATE")
        item["赎回费率"] = item.get("RATE")
        item["成立日期"] = item.get("INCEPTION_DATE")
        item["基金规模"] = item.get("F_PRT_NETASSET")
        item["基金经理"] = item.get("managerName")
        # 契约字段（与 REST/旧 Excel 对齐）
        item["prd_no"] = item.get("FUND_CODE")
        item["prd_nm"] = item.get("F_INFO_FULLNAME")
        item["prd_admnr_nm"] = item.get("F_INFO_CORP_FUNDMANAGEMENTCOMP")
        item["rsk_lvl_cd"] = _num(item.get("BP_RISKLEVEL"))
        item["prd_typ_cd"] = "02"  # 基金
        item["type_name"] = _s(item.get("FUND_TYPE")) or "基金"
        item["prchs_strt_amt"] = _num(item.get("F_PCHREDM_PCHMINAMT"))
        item["unt_net_val"] = _num(item.get("F_NAV_DIVACCUMULATED"))
        return item

    def _build_fund_detail(self, fund_code: str, fields: str | None = None) -> dict[str, Any]:
        requested = [f.strip() for f in (fields or "").split(",") if f.strip()]
        row = next(
            (r for r in self._sheet(self._FUND_FILE, self._FUND_SHEET) if _s(r.get("FUND_CODE")) == fund_code), None
        )
        if row is None:
            return {
                "detail": {"type": "fundDetail", "code": fund_code, "name": None},
                "basicInfo": {"fundCode": fund_code},
                "tradeRules": {},
                "holding": {
                    "fundCode": fund_code,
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
                "navHistory": self._nav_history_data(fund_code),
                "managerDetails": [],
                "errors": {
                    "detail": None,
                    "basicInfo": None,
                    "tradeRules": None,
                    "holding": None,
                    "navHistory": None,
                    "managerDetails": None,
                },
                "requestedFields": requested or ["detail", "basicInfo", "tradeRules", "holding"],
                "productCode": fund_code,
                "productInfo": None,
            }
        item = self._to_contract(row)
        # 基金经理
        rels = [r for r in self._sheet(self._REL_FILE, self._REL_SHEET) if _s(r.get("FUND_CODE")) == fund_code]
        managers: list[dict[str, Any]] = []
        for rel in rels:
            mgr = next(
                (
                    m
                    for m in self._sheet(self._MANAGER_FILE, self._MANAGER_SHEET)
                    if _s(m.get("MANAGER_CODE")) == _s(rel.get("MANAGER_CODE"))
                ),
                {},
            )
            if mgr:
                managers.append(
                    {
                        "name": _s(rel.get("MANAGER_NAME")),
                        "managerCode": _s(rel.get("MANAGER_CODE")),
                        "resume": _s(mgr.get("RESUME")),
                        "company": _s(mgr.get("CURRENT_COMPANY_NAME")),
                        "fundCount": _num(mgr.get("FUND_COUNT")),
                    }
                )
        return {
            "detail": {"type": "fundDetail", "code": fund_code, "name": item.get("产品名称")},
            "basicInfo": {"fundCode": fund_code, **item},
            "tradeRules": {},
            "holding": {
                "fundCode": fund_code,
                "reportDate": None,
                "fundInvestRatio": _num(item.get("F_PRT_FUNDTONAV")),
                "fundInvests": [],
                "stockInvestRatio": _num(item.get("F_PRT_STOCKTONAV")),
                "stockInvests": [],
                "bondInvestRatio": _num(item.get("F_PRT_BONDTONAV")),
                "bondInvests": [],
                "projectInvestRatio": None,
                "projectInvests": [],
            },
            "navHistory": self._nav_history_data(fund_code),
            "managerDetails": managers,
            "errors": {},
            "requestedFields": requested or ["detail", "basicInfo", "tradeRules", "holding"],
            "productCode": fund_code,
            "productInfo": None,
        }

    def _nav_history_data(self, code: str) -> dict[str, Any]:
        return {
            "code": code,
            "curDimensionType": "quarter",
            "data": [],
            "allDimension": [{"type": t, "isValid": False} for t in ("oneMonth", "quarter", "year", "threeYear")],
        }
