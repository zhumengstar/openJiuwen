# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.

"""画像区块格式解析：区块布局 → 现有 MCP 客户契约。

目标格式（画像区块格式，骨架见 scripts/make_templates.py）与旧宽表差异：
  - 一 Sheet 纵向堆叠多个区块：标题行（仅 A 列）→ 表头行（A=客户编号）→ 数据行 → 空行
  - 区块无客户标识/姓名/手机号列 → 约定「客户人口特征」区块必补
    客户ID（12 位）/ 客户姓名 / 客户手机号 / 客户级别代码 列
  - 枚举代码在数据源层翻译为可读值后返回给模型：
      客户性别 1=男/2=女/9=未说明、是否高学历客户 0=否/1=是、
      风险评估等级 DW002~DW007 → CUSTM_RSK_LVL_CD 01~05 + 可读 label
      （模型读到裸代码无法可靠推断含义，必须翻译或附带说明）
  - 持仓按「产品分类」汇总 → heldProducts（BAL=持仓金额）
  - 无推荐产品概念 → recommendations 恒为空（前端已兼容空态）

契约字段（CUST_NAME/BAL/DUE_AMT…）与 customer_detail 分节保持不变，
WealthPilot 前后端 / SKILL.md / 提示词零改动；画像专属洞察（消费/行为/通话/
三方存管/基金交易）聚合进 customer_detail["_insights"] 与 customer 扩展字段。
"""

from __future__ import annotations

import datetime as _dt
from typing import Any

from ..contract import (
    DataSourceError,
    apply_customer_labels,
    customer_compat_fields,
)

# 风险评估等级（规格代码/中文）→ CUSTM_RSK_LVL_CD
RSK_MAP = {
    "DW002": "",
    "DW003": "01",
    "DW004": "02",
    "DW005": "03",
    "DW006": "04",
    "DW007": "05",
    "无": "",
    "低风险": "01",
    "中低风险": "02",
    "中风险": "03",
    "中高风险": "04",
    "高风险": "05",
}
# 测评状态 → 契约里的测评有效期（CUST_RSK_RT_VLD_DT）
RSK_STATUS_VLD = {"有效": "2027-12-31", "已过期": "2026-06-30", "未评测": None}

# v2 规格枚举代码 → 可读值（数据按代码存放，模型只能读懂可读值）
GENDER_MAP = {"1": "男", "2": "女", "9": "未说明"}
EDU_MAP = {"0": "否", "1": "是"}

# _insights 聚合各区块的最多行数（控制 token）
_INSIGHT_ROW_CAP = 6
_LIST_INSIGHT_KEYS = 5

# 区块标题别名：生成器为区分基础画像里的同名 5 列区块，把消费洞察的 6 列区块命名为
# 「…（含大额）」；数据团队若按规格书原区块名「客户近6个月消费汇总数据」交付（规格里
# 两个区块分属不同 Sheet，本就无歧义），经此别名同样能读到，不致静默丢区块。
_BLOCK_TITLE_ALIASES = {
    "客户近6个月消费汇总数据（含大额）": ("客户近6个月消费汇总数据（含大额）", "客户近6个月消费汇总数据"),
}


def _s(v: Any) -> str:
    return "" if v is None else str(v).strip()


def _num(v: Any) -> float | None:
    if v is None or v == "":
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


class _Block:
    __slots__ = ("title", "header", "rows")

    def __init__(self, title: str, header: list[str]):
        self.title = title
        self.header = header
        self.rows: list[dict[str, Any]] = []


def parse_blocks(matrix: list[list]) -> list[_Block]:
    """区块布局矩阵 → 区块列表。标题行 = 仅 A 列有值；空行结束当前区块。"""
    blocks: list[_Block] = []
    cur: _Block | None = None
    header_seen = False
    for row in matrix:
        nonempty = [(i, v) for i, v in enumerate(row) if v is not None and _s(v) != ""]
        if not nonempty:
            cur, header_seen = None, False
            continue
        only_title = len(nonempty) == 1 and nonempty[0][0] == 0
        if cur is not None and header_seen and only_title:
            cur, header_seen = None, False  # 下一个区块标题行
        if cur is None:
            if len(nonempty) == 1 and nonempty[0][0] == 0:
                cur = _Block(_s(nonempty[0][1]), [])
                blocks.append(cur)
            continue
        if not header_seen:
            cur.header = [_s(v) for v in row]
            header_seen = True
        else:
            cur.rows.append({h: v for h, v in zip(cur.header, row) if h})
    return blocks


class ProfileExcelCustomerSource:
    """画像格式 Excel 客户数据源（customer_list / customer_detail 契约不变）。"""

    def __init__(self, matrix_fn):
        """matrix_fn: () -> dict[sheet名, 矩阵行]（带 mtime 热重载的缓存）。"""
        self._matrix = matrix_fn

    # ---------- 解析 ----------

    def _blocks(self, sheet: str, title: str | None = None) -> list[_Block]:
        blocks = parse_blocks(self._matrix().get(sheet) or [])
        if title is None:
            return blocks
        return [b for b in blocks if b.title == title]

    def _block_rows(self, sheet: str, title: str) -> list[dict[str, Any]]:
        rows: list[dict[str, Any]] = []
        for t in _BLOCK_TITLE_ALIASES.get(title, (title,)):
            for b in self._blocks(sheet, t):
                rows.extend(b.rows)
        return rows

    def _by_customer(self, sheet: str, title: str) -> dict[str, list[dict[str, Any]]]:
        out: dict[str, list[dict[str, Any]]] = {}
        for r in self._block_rows(sheet, title):
            out.setdefault(_s(r.get("客户编号")), []).append(r)
        return out

    def _personas(self) -> list[dict[str, Any]]:
        return self._block_rows("基础画像", "客户人口特征")

    # ---------- 契约方法 ----------

    async def context_probe(self) -> dict[str, Any]:
        return {
            "role": "客户经理",
            "agentId": "unknown",
            "permissions": ["customer_read", "product_read"],
            "dataScope": "当前客户经理可见客户",
            "verified": True,
        }

    async def list_customers(self, search: str | None = None, page: int = 1, page_size: int = 20) -> dict[str, Any]:
        rows = self._personas()
        if search:
            kw = str(search).strip().lower()
            hits = []
            for r in rows:
                if any(kw in _s(r.get(f)).lower() for f in ("客户姓名", "客户编号", "客户ID", "客户手机号")):
                    hits.append(r)
            rows = hits
        total = len(rows)
        page = max(1, page or 1)
        page_size = max(1, page_size or 20)
        start = (page - 1) * page_size
        customers = [self._list_item(r) for r in rows[start: start + page_size]]
        return {
            "customers": customers,
            "pagination": {
                "page": page,
                "pageSize": page_size,
                "total": total,
                "totalPages": (total + page_size - 1) // page_size,
            },
            "_dataSource": "excel-profile",
        }

    async def get_customer(self, customer_id: str) -> dict[str, Any]:
        cid = _s(customer_id)
        persona = next(
            (
                r
                for r in self._personas()
                if _s(r.get("客户编号")) == cid or _s(r.get("客户ID")) == cid or _s(r.get("客户姓名")) == cid
            ),
            None,
        )
        if persona is None:
            raise DataSourceError("NOT_FOUND", "客户不存在")
        cid = _s(persona.get("客户编号"))

        # 代码值统一经 apply_customer_labels 补 *_label（含 CUSTM_RSK_LVL_CD 保守~进取）
        customer = apply_customer_labels(self._customer_fields(persona))
        asset = self._asset_info(cid)
        activity = self._activity_info(cid)
        return {
            "customer": customer,
            "activityInfo": activity or None,
            "assetInfo": asset or None,
            "heldProducts": self._held_products(cid),
            "maturedProducts": self._matured_products(cid),
            "recommendations": [],  # 画像规格无推荐产品，前端已兼容空态
            "_insights": self._insights(cid),
            "_dataSource": "excel-profile",
        }

    # ---------- 字段映射 ----------

    def _customer_fields(self, p: dict[str, Any]) -> dict[str, Any]:
        rsk_raw = _s(p.get("风险评估等级"))
        rsk_cd = RSK_MAP.get(rsk_raw, RSK_MAP.get(rsk_raw.replace("风险", ""), ""))
        status = _s(p.get("风险评估测评状态"))
        years = _num(p.get("开户时长（年）"))
        open_dt = None
        if years is not None:
            try:
                open_dt = (_dt.date.today() - _dt.timedelta(days=round(years * 365))).isoformat()
            except (ValueError, OverflowError):
                open_dt = None
        # 管户关系取最新一条
        rel = self._by_customer("基础画像", "客户近1年管户关系变化").get(_s(p.get("客户编号")), [])
        rel = rel[-1] if rel else {}
        gndr_cd = _s(p.get("客户性别"))
        edu_raw = p.get("是否高学历客户")
        edu_label = EDU_MAP.get(_s(edu_raw), _s(edu_raw)) or None
        cust = {
            "CUST_NO": _s(p.get("客户编号")),
            "CUST_ID": _s(p.get("客户ID")) or None,  # v2 规格 12 位客户ID（非大模型输入，系统关联用）
            "CUST_NAME": _s(p.get("客户姓名")),
            "CUST_PHONE_NO": _s(p.get("客户手机号")),
            "AGE": _num(p.get("客户年龄")),
            "GNDR_CD": gndr_cd or None,
            "性别": GENDER_MAP.get(gndr_cd, gndr_cd) or None,  # 1/2/9 裸代码模型读不懂 → 翻译
            "occupation": _s(p.get("客户职业")) or None,
            "CUST_LVL_CD": _s(p.get("客户级别代码")) or None,
            "CUSTM_RSK_LVL_CD": rsk_cd or None,
            "CUST_RSK_RT_VLD_DT": RSK_STATUS_VLD.get(status, ""),
            "OPN_ACC_DT": open_dt,
            # ---- 画像扩展（规格字段，枚举一律给可读值） ----
            "风险评估测评状态": status or None,
            "投资经验年限": _s(p.get("投资经验（年限）")) or None,
            "是否高学历客户": edu_label,  # 0/1 → 是/否
            "风险适配诊断结果": _s(p.get("风险适配诊断结果")) or None,
            "风险适配诊断测评稳定性": _s(p.get("风险适配诊断测评稳定性")) or None,
            "开户时长（年）": years,
            "归属支行": _s(rel.get("归属支行名称")) or None,
            "归属客户经理": _s(rel.get("归属客户经理名称")) or None,
        }
        return cust

    def _list_item(self, p: dict[str, Any]) -> dict[str, Any]:
        cust = self._customer_fields(p)
        try:
            id_ = int(_s(p.get("客户编号")))
        except ValueError:
            id_ = _s(p.get("客户编号"))
        cust.update(customer_compat_fields(cust, id_))
        cust["_customWealth"] = True
        return apply_customer_labels(cust)

    def _asset_info(self, cid: str) -> dict[str, Any]:
        asset: dict[str, Any] = {}
        aum_rows = self._by_customer("持仓分析", "客户近6个月AUM规模数据").get(cid, [])
        if aum_rows:
            asset["AUM"] = _num(aum_rows[-1].get("AUM"))
        for r in self._by_customer("持仓分析", "客户最新资产大类持仓结构").get(cid, []):
            name = _s(r.get("资产大类"))
            if name:
                asset[f"持仓_{name}"] = _num(r.get("持仓金额"))
        # 近 1 年月均收益
        mr = self._by_customer("持仓分析", "客户近1年账户月收益率汇总").get(cid, [])
        if mr:
            asset["近1年月平均收益率"] = _num(mr[0].get("月平均收益率"))
        return asset

    def _activity_info(self, cid: str) -> dict[str, Any]:
        act: dict[str, Any] = {}
        contact = self._by_customer("行为洞察", "客户近6个月各渠道联系统计").get(cid, [])
        if contact:
            act["近6月联系总次数"] = sum(_num(r.get("联系总次数")) or 0 for r in contact)
            act["近6月有效联系总次数"] = sum(_num(r.get("有效联系总次数")) or 0 for r in contact)
        spend = self._by_customer("消费洞察", "客户近6个月消费汇总数据（含大额）").get(cid, [])
        if spend:
            act["近6月消费总金额"] = round(sum(_num(r.get("交易金额总和")) or 0 for r in spend), 2)
            act["近6月消费总笔数"] = sum(_num(r.get("交易笔数")) or 0 for r in spend)
        app = self._by_customer("基础画像", "客户近30天APP功能访问TOP50").get(cid, [])
        if app:
            act["近30天APP访问总次数"] = sum(_num(r.get("访问总次数")) or 0 for r in app)
        return act

    def _held_products(self, cid: str) -> list[dict[str, Any]]:
        out = []
        for i, r in enumerate(self._by_customer("持仓分析", "客户最新持仓结构").get(cid, []), 1):
            name = _s(r.get("产品分类"))
            if not name:
                continue
            out.append(
                {
                    "prd_no": f"CAT{i:02d}",  # 画像按产品分类汇总，无产品编号
                    "prd_nm": name,
                    "BAL": _num(r.get("持仓金额")),
                    "持仓占比": _num(r.get("持仓占比")),
                }
            )
        return out

    def _matured_products(self, cid: str) -> list[dict[str, Any]]:
        out = []
        for r in self._by_customer("持仓分析", "客户近1月行内产品赎回明细数据").get(cid, []):
            if "到期" not in _s(r.get("交易类型")):
                continue  # 主动赎回不算自然到期
            name = _s(r.get("产品名称"))
            amt = _num(r.get("交易金额总和"))
            if amt is None:
                amt = _num(r.get("交易金额"))  # 兼容旧 4 列表头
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
        """画像洞察聚合：供 agent 深度分析（消费/资金/行为/通话/三方存管/基金）。"""
        sheet_title = [
            ("持仓分析", "客户近3年账户年收益"),
            ("持仓分析", "客户账户最新累计收益"),
            ("持仓分析", "客户近1月行内产品交易汇总数据"),
            ("资金洞察", "客户近6个月代发明细数据"),
            ("资金洞察", "客户近6个月转账汇总数据"),
            ("资金洞察", "客户近6个月行外投资汇总数据"),
            ("消费洞察", "客户近6个月消费汇总数据（含大额）"),
            ("行为洞察", "客户近6个月沟通记录"),
            ("行为洞察", "客户近6个月沟通时段分布"),
            ("通话挖掘", "客户近6个月沟通内容"),
            ("三方存管洞察", "客户近1年三方交易（月维度）"),
            ("基金投资洞察", "客户近6个月基金交易明细数据"),
        ]
        out: dict[str, Any] = {}
        for sheet, title in sheet_title:
            rows = self._by_customer(sheet, title).get(cid, [])
            if not rows:
                continue

            def clean(r: dict[str, Any]) -> dict[str, Any]:
                return {k: v for k, v in r.items() if k != "客户编号" and v is not None}

            out[title] = [clean(r) for r in rows[:_INSIGHT_ROW_CAP]]
        return out
