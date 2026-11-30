"""演示数据集装载（数据文件驱动，REQ-0059/REQ-0066/REQ-0071）。

演示客户、法人主体、关系、授权与演示登录账号维护在 `app/data/*.json`，业务
代码只从这里读取，不在 `.py` 中硬编码姓名/机构/账号等字面量。数据文件缺失
或格式错误时直接失败，不静默降级为内置常量。

个人数据（客户手机号）在本目录数据文件中只保留脱敏值（`138****0001`）；
完整演示值由本地不入库的 `scripts/init_demo_db_local.py` 在初始化演示库时装载。
"""

from __future__ import annotations

import json
from functools import lru_cache
from pathlib import Path
from typing import Any

_DATA_DIR = Path(__file__).resolve().parent.parent / "data"


def _load(name: str) -> dict[str, Any]:
    with (_DATA_DIR / name).open(encoding="utf-8") as fh:
        return json.load(fh)


@lru_cache
def demo_seed() -> dict[str, Any]:
    """客户主档、法人主体、关系与授权的演示数据集。"""
    return _load("demo_seed.json")


@lru_cache
def demo_users() -> dict[str, dict[str, Any]]:
    """演示登录账号：username -> 角色/组织/可见范围/展示名。"""
    return {
        item["username"]: {
            "roles": tuple(item["roles"]),
            "org": item["org"],
            "owner_scope": tuple(item["owner_scope"]),
            "display": item["display"],
        }
        for item in _load("demo_users.json")["users"]
    }


def demo_owner_ids() -> list[str]:
    """演示客户归属的客户经理标识（顺序即 owner 槽位）。"""
    return list(demo_seed()["owners"])
