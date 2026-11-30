"""行内字段映射：行内 API 报文字段 → 契约字段（CUST_NO/BAL/prd_nm/...）。

映射配置来自 JSON 文件（WEALTH_BANK_API_CONFIG，见 bank_api.py），
此处实现「映射 + 值转换」两件事：

  field_mapping = {"customer": {"custNo": "CUST_NO", "custNm": "CUST_NAME", ...}}
  value_converters = {
    "fen_to_yuan":   ["BAL", "DUE_AMT"],        # 金额：分 → 元
    "date_compact":  ["OPN_ACC_DT", "DUE_DT"],  # 日期：20240201 → 2024-02-01
    "risk_code_1to5": ["CUSTM_RSK_LVL_CD"]      # 1..5 → "01".."05"
  }
"""

from __future__ import annotations

import datetime as _dt
from typing import Any


def _fen_to_yuan(v: Any) -> Any:
    if isinstance(v, (int, float)):
        return round(v / 100, 2)
    return v


def _date_compact(v: Any) -> Any:
    """20240201 / 20240201123045 → ISO 日期。"""
    if isinstance(v, str) and len(v) == 8 and v.isdigit():
        return f"{v[:4]}-{v[4:6]}-{v[6:]}"
    if isinstance(v, _dt.datetime):
        return v.strftime("%Y-%m-%d")
    return v


def _risk_code_1to5(v: Any) -> Any:
    """行内 1..5 → 契约两位代码 "01".."05"。"""
    if isinstance(v, (int, str)) and str(v).strip().isdigit():
        s = str(int(v))
        return s.zfill(2) if len(s) == 1 else s
    return v


CONVERTERS = {
    "fen_to_yuan": _fen_to_yuan,
    "date_compact": _date_compact,
    "risk_code_1to5": _risk_code_1to5,
}


def map_record(
    record: dict[str, Any] | None,
    mapping: dict[str, str] | None,
    converters: dict[str, list[str]] | None,
) -> dict[str, Any]:
    """单条记录：字段改名 + 指定字段值转换；映射未覆盖的字段原样保留。"""
    if not isinstance(record, dict):
        return {}
    out: dict[str, Any] = {}
    mapping = mapping or {}
    converters = converters or {}
    conv_fields = {f: fn for fn, fields in converters.items() for f in fields}
    for k, v in record.items():
        target = mapping.get(k, k)
        fn = conv_fields.get(target)
        out[target] = CONVERTERS[fn](v) if fn else v
    return out


def map_list(
    records: list[Any] | None,
    mapping: dict[str, str] | None,
    converters: dict[str, list[str]] | None,
) -> list[dict[str, Any]]:
    if not isinstance(records, list):
        return []
    return [map_record(r, mapping, converters) for r in records]
