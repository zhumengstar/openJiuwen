"""Flask 响应 JSON 序列化辅助。"""

from __future__ import annotations

from datetime import date, datetime
from decimal import Decimal

import numpy as np


def _json_safe(obj):
    """递归将 numpy 类型、datetime 等转为 JSON 可序列化对象。"""
    if obj is None or isinstance(obj, (bool, str, int, float)):
        return obj
    if isinstance(obj, (datetime, date)):
        return obj.isoformat()
    if isinstance(obj, Decimal):
        return float(obj)
    if isinstance(obj, np.generic):
        return obj.item()
    if isinstance(obj, np.ndarray):
        return obj.tolist()
    if isinstance(obj, dict):
        return {str(k): _json_safe(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple, set)):
        return [_json_safe(x) for x in obj]
    return str(obj)
