# -*- coding: utf-8 -*-
"""RBAC 角色矩阵（REQ-0063/0064，规格§13.1 基线，可细化不弱化）。"""
from __future__ import annotations

from .auth import Principal
from .errors import ForbiddenError

# 权限点 -> 允许角色。admin 是演示超集；正式试点职责分离由 M4 IdP 承接。
ROLE_MATRIX: dict[str, set[str]] = {
    "client:read": {"admin", "reviewer", "expert", "publisher"},
    "analysis:run": {"admin", "expert"},
    "analysis:read": {"admin", "reviewer", "expert", "publisher"},
    "alert:read": {"admin", "reviewer", "expert", "publisher"},
    "alert:action": {"admin", "reviewer", "expert"},
    "agent:run": {"admin", "expert"},
    "agent:cancel": {"admin", "expert", "reviewer"},
    "evaluation:read": {"admin", "reviewer", "expert", "publisher"},
    "evaluation:run": {"admin"},
    "evaluation:case:write": {"admin"},
    "expert-review:submit": {"expert", "admin(demo)"},  # expert 被分派且有资格；admin 仅演示标记
    "closed-set:manage": {"admin", "reviewer"},
    "pair:collect": {"admin", "reviewer", "expert"},
    "pair:adjudicate": {"admin", "reviewer", "expert"},
    "protocol:write": {"admin"},
    "analysis:pin": {"admin"},
    "report:transition": {"admin", "reviewer", "expert", "publisher"},  # 具体状态门禁另行校验
    "report:publish": {"publisher"},
    "user:admin": {"admin"},
}


def check_permission(principal: Principal, permission: str) -> None:
    allowed = ROLE_MATRIX.get(permission)
    if allowed is None:
        raise ForbiddenError(f"未知权限点：{permission}")
    if principal.role not in allowed and not (principal.role == "admin" and "admin(demo)" in allowed):
        raise ForbiddenError(f"角色 {principal.role} 无权限执行 {permission}")


def has_permission(principal: Principal, permission: str) -> bool:
    try:
        check_permission(principal, permission)
        return True
    except ForbiddenError:
        return False


def require_permission(permission: str):
    """FastAPI 依赖工厂。"""

    def _dep(principal: Principal | None = None, **kwargs) -> Principal:
        from .auth import current_principal  # 延迟导入避免循环

        # 由路由通过 request 传入 principal 的情况在 api 层处理；此处兼容直接注入
        if principal is None:
            p = kwargs.get("request_principal")
            if p is None:
                raise ForbiddenError("缺少认证主体")
            principal = p
        check_permission(principal, permission)
        return principal

    return _dep
