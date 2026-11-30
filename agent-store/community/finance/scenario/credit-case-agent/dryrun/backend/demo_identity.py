# -*- coding: utf-8 -*-
"""演示主体主数据（虚构）：代码以 ID 引用主体，展示名称集中在此目录。

- 代码/接口只使用 caseId、entityId、角色ID（RM/APR/PER/PL）等稳定标识；
  企业名称等展示信息由本目录提供，等价于部署时从数据库客户主数据读取。
- 本目录全部为虚构演示数据，不对应任何真实机构或个人。
- 生产接入应将 ENTITY_NAMES / ORG_NAMES 替换为数据库主数据查询，不把真实
  客户名称写回源码。
"""
from __future__ import annotations

from typing import Dict

# 关联图谱实体（entityId → 展示名称；人员统一用角色ID，不写真实姓名）
ENTITY_NAMES: Dict[str, str] = {
    "ent-hongyuan": "深圳市宏远精密制造有限公司",
    "ent-hongyuan-holding": "宏远控股集团有限公司",
    "ent-zhang": "实际控制人-PER-001",
    "ent-hengxin": "深圳市恒信五金制品有限公司",
    "ent-yunqi": "广州启润贸易有限公司",
    "ent-yunqi-holding": "启润投资控股有限公司",
    "ent-li": "实际控制人-PER-002",
}

# 案件主体（caseId → 展示名称/简称；用于演示脚本与记忆文本的占位替换）
ORG_NAMES: Dict[str, str] = {
    "CS-2026-001": "深圳市宏远精密制造有限公司",
    "CS-2026-002": "广州启润贸易有限公司",
    "CS-2026-003": "深圳市恒信五金制品有限公司",
    "CS-2026-004": "佛山市宏达金属表面处理有限公司",
    "CS-2026-005": "惠州市朗越电子材料有限公司",
}

ORG_SHORT_NAMES: Dict[str, str] = {
    "CS-2026-001": "宏远精密",
    "CS-2026-002": "启润贸易",
    "CS-2026-003": "恒信五金",
    "CS-2026-004": "宏达金属",
    "CS-2026-005": "朗越电子",
}


def entity_name(entity_id: str) -> str:
    """实体展示名称（未登记时回退为 ID，不猜造名称）。"""
    return ENTITY_NAMES.get(entity_id) or entity_id


def org_name(case_id: str) -> str:
    """案件主体全称（未登记时回退为 caseId）。"""
    return ORG_NAMES.get(case_id) or case_id


def org_short_name(case_id: str) -> str:
    """案件主体简称（未登记时回退为 caseId）。"""
    return ORG_SHORT_NAMES.get(case_id) or case_id
