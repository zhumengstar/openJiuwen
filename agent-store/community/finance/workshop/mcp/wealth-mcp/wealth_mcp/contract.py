# Copyright (c) 2026 openJiuwen Community.
# Licensed under the MIT License. See LICENSE in the project root for license information.
"""统一返回契约：{ok, data, source, updatedAt} 信封 + 代码值 label 映射。

与 node 版（wealth-assistant-customer/product v2.1.0）逐字段对齐，
WealthPilot 前后端与 7 个 SKILL.md 绑定的字段名全部依赖于此，不可改动。
"""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Any


def _now() -> str:
    return (
        datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.")
        + f"{datetime.now(timezone.utc).microsecond // 1000:03d}Z"
    )


def envelope(data: Any, source: str) -> dict[str, Any]:
    """成功信封：{ok, data, source, updatedAt}。"""
    return {"ok": True, "data": data, "source": source, "updatedAt": _now()}


def error_envelope(error_code: str, message: str) -> dict[str, Any]:
    """失败信封：调用方（WealthMcpClient._data）按 ok=False 抛错/转 404。"""
    return {"ok": False, "errorCode": error_code, "message": message}


class DataSourceError(Exception):
    """数据源异常 → error_envelope（对齐 node 版 McpError）。"""

    def __init__(self, error_code: str, message: str):
        super().__init__(message)
        self.error_code = error_code
        self.message = message

    def to_envelope(self) -> dict[str, Any]:
        return error_envelope(self.error_code, self.message)


# ==================== 代码值 → label 映射（与 Bank CRM 数据一致） ====================

CUST_LVL_LABELS = {
    "0": "大众客户",
    "1": "富裕客户",
    "2": "贵宾 I 级客户",
    "3": "贵宾 II 级客户",
    "4": "私人银行客户",
}
GNDR_LABELS = {"1": "男性", "2": "女性", "9": "未说明"}  # 9=未说明 对齐画像规格 v2 枚举
MRG_ST_LABELS = {"10": "未婚", "20": "已婚", "22": "再婚", "30": "丧偶", "40": "离异"}
HGHST_EDU_LABELS = {
    "11": "博士研究生毕业",
    "14": "硕士研究生毕业",
    "21": "大学本科毕业",
    "31": "大学专科毕业",
    "41": "中等专科毕业",
    "71": "初中毕业",
    "81": "小学毕业",
    "90": "其他",
}
INDSY_CHRCC_LABELS = {
    "U": "其他",
    "J": "金融业",
    "F": "批发和零售业",
    "C": "制造业",
    "I": "信息传输、软件和信息技术服务业",
    "E": "建筑业",
    "S": "公共管理、社会保障和社会组织",
    "L": "租赁和商务服务业",
    "K": "房地产业",
    "P": "教育",
    "H": "住宿和餐饮业",
}
RSK_LVL_LABELS = {
    "0": "未评定",
    "1": "R1低风险",
    "2": "R2较低风险",
    "3": "R3中风险",
    "4": "R4较高风险",
    "5": "R5高风险",
}
CUSTM_RSK_LABELS = {"01": "保守型", "02": "稳健型", "03": "平衡型", "04": "成长型", "05": "进取型"}
CHRG_CTGRY_LABELS = {"A": "前收费", "B": "后收费"}
PRFT_PTRN_LABELS = {"0": "净值类", "1": "现金管理类", "2": "普通收益类"}


def _label(mapping: dict[str, str], code: Any) -> str | None:
    if code is None:
        return None
    return mapping.get(str(code), str(code))


def apply_customer_labels(cust: dict[str, Any]) -> dict[str, Any]:
    """给客户对象补 *_label 字段（customer_list 返回形态需要）。"""
    out = dict(cust)
    for field, mapping in (
        ("CUST_LVL_CD", CUST_LVL_LABELS),
        ("GNDR_CD", GNDR_LABELS),
        ("MRG_ST", MRG_ST_LABELS),
        ("HGHST_EDU", HGHST_EDU_LABELS),
        ("INDSY_CHRCC_CD", INDSY_CHRCC_LABELS),
        ("CUSTM_RSK_LVL_CD", CUSTM_RSK_LABELS),
    ):
        if field in out and out[field] is not None:
            out[f"{field}_label"] = _label(mapping, out[field])
    return out


def apply_product_labels(prd: dict[str, Any]) -> dict[str, Any]:
    out = dict(prd)
    for field, mapping in (
        ("rsk_lvl_cd", RSK_LVL_LABELS),
        ("chrg_ctgry_cd", CHRG_CTGRY_LABELS),
        ("prft_ptrn_cd", PRFT_PTRN_LABELS),
    ):
        if field in out and out[field] is not None:
            out[f"{field}_label"] = _label(mapping, out[field])
    return out


def customer_compat_fields(cust: dict[str, Any], id_: int) -> dict[str, Any]:
    """从契约字段派生前端兼容字段（id/name/phone/...，frontend Customer 类型依赖）。"""
    lvl = str(cust.get("CUST_LVL_CD", "")) if cust.get("CUST_LVL_CD") is not None else ""
    return {
        "id": id_,
        "name": cust.get("CUST_NAME"),
        "phone": cust.get("CUST_PHONE_NO"),
        "address": cust.get("NTV_PLC"),
        "age": cust.get("AGE"),
        "gender": _label(GNDR_LABELS, cust.get("GNDR_CD")) if cust.get("GNDR_CD") is not None else None,
        "occupation": cust.get("occupation"),
        "customer_level": CUST_LVL_LABELS.get(lvl, lvl) or None,
        "created_at": _now(),
        "updated_at": _now(),
    }


def product_compat_fields(prd: dict[str, Any], id_: int, type_name: str) -> dict[str, Any]:
    """从契约字段派生产品兼容字段（id/code/name/type/risk_rating/status）。"""
    return {
        "id": id_,
        "code": prd.get("prd_no"),
        "name": prd.get("prd_nm"),
        "type": type_name,
        "risk_rating": str(prd.get("rsk_lvl_cd")) if prd.get("rsk_lvl_cd") is not None else None,
        "status": "active",
    }
