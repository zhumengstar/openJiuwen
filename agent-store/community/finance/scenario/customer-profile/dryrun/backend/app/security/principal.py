"""可信主体上下文（REQ-0032、REQ-0033）。

身份来自认证与服务端绑定，不取模型生成值。缺 Principal 默认拒绝，不隐式降为 admin。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime

from app.core.clock import to_utc
from app.core.errors import AuthError
from app.domain.enums import Purpose


@dataclass(frozen=True)
class PrincipalContext:
    actor_id: str
    roles: tuple[str, ...]
    tenant: str
    org: str
    owner_scope: frozenset[str] = frozenset()  # 客户归属 / book 范围
    purpose: str = Purpose.CUSTOMER_SERVICE.value
    recipient: str = ""
    case_id: str = ""
    query_as_of: datetime | None = None
    policy_version: str = "authz-v1"
    request_id: str = ""
    run_id: str = ""
    is_demo: bool = False
    attributes: dict[str, str] = field(default_factory=dict)


# --- 角色定义 -------------------------------------------------------------- #
ROLE_RM = "rm"
ROLE_LEAD = "lead"
ROLE_AUDITOR = "auditor"
ROLE_ADMIN = "admin"

# 演示账号持久化在数据库（demo_accounts），由 `python -m app.cli seed` 播种；
# 本模块不持有任何账号/展示名字面量。

# 合法 视图—用途 组合矩阵（REQ-0033）：非法组合拒绝/裁剪，不靠换出口扩权
VIEW_PURPOSE_MATRIX: dict[str, set[str]] = {
    "customer_service": {Purpose.CUSTOMER_SERVICE.value, Purpose.ALL.value},
    "kyc": {Purpose.KYC_UBO.value, Purpose.RISK.value, Purpose.ALL.value},
    "family": {Purpose.FAMILY_GOVERNANCE.value, Purpose.CUSTOMER_SERVICE.value, Purpose.ALL.value},
    "enterprise": {Purpose.ENTERPRISE_SERVICE.value, Purpose.RISK.value, Purpose.ALL.value},
    "risk": {Purpose.RISK.value, Purpose.ALL.value},
    "audit": {Purpose.KYC_UBO.value, Purpose.RISK.value, Purpose.ALL.value},
    "governance": {Purpose.ALL.value, Purpose.CUSTOMER_SERVICE.value},
}


def require_principal(principal: PrincipalContext | None) -> PrincipalContext:
    if principal is None:
        raise AuthError("missing principal context")
    if not principal.actor_id:
        raise AuthError("empty actor")
    return principal


def purpose_valid_for_view(view: str, purpose: str) -> bool:
    allowed = VIEW_PURPOSE_MATRIX.get(view)
    if allowed is None:
        return False
    return purpose in allowed


def build_principal(
    *,
    actor_id: str,
    roles: tuple[str, ...],
    tenant: str = "default",
    org: str = "",
    owner_scope: frozenset[str] | tuple[str, ...] = (),
    purpose: str = Purpose.CUSTOMER_SERVICE.value,
    recipient: str = "",
    case_id: str = "",
    query_as_of: datetime | None = None,
    request_id: str = "",
    run_id: str = "",
    is_demo: bool = True,
    attributes: dict[str, str] | None = None,
) -> PrincipalContext:
    return PrincipalContext(
        actor_id=actor_id,
        roles=tuple(roles),
        tenant=tenant,
        org=org,
        owner_scope=frozenset(owner_scope),
        purpose=purpose,
        recipient=recipient,
        case_id=case_id,
        query_as_of=to_utc(query_as_of) if query_as_of else None,
        request_id=request_id,
        run_id=run_id,
        is_demo=is_demo,
        attributes=attributes or {},
    )
