"""统一授权判定：RBAC ∩ ABAC ∩ PBAC。

允许域 = 角色 ∩ 机构 ∩ 客户归属 ∩ 用途 ∩ 接收方 ∩ owner/share ∩ 敏感度 ∩ 有效期。
HTTP/工具/360/图谱/State/分群/Memory/行动复用同一判定器，不换出口扩权。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from app.security.principal import (
    ROLE_ADMIN,
    ROLE_AUDITOR,
    ROLE_LEAD,
    ROLE_RM,
    PrincipalContext,
    purpose_valid_for_view,
)


@dataclass
class AccessDecision:
    allow: bool
    reason_code: str
    pruned_fields: set[str] = field(default_factory=set)
    detail: dict = field(default_factory=dict)


SENSITIVE_FIELDS = {"aum", "amount", "balance", "churn_score", "income", "asset_value"}
HIGH_SENSITIVITY = {"high", "sensitive"}
# 高敏数据可见的用途集合：用途限定制裁剪，不靠出口隐藏）
HIGH_SENS_PURPOSES = {"family_governance", "kyc_ubo", "risk", "all"}


def _is_privileged_service(principal: PrincipalContext) -> bool:
    """系统作业服务主体：可审计、显式声明，不隐式出现。"""
    return principal.attributes.get("service") == "true"


def check_customer_access(
    principal: PrincipalContext,
    *,
    customer_owner: str,
    customer_org: str,
    view: str,
    purpose: str,
    sensitivity: str = "low",
    owner_share: set[str] | None = None,
    recipient_ok: bool = True,
) -> AccessDecision:
    """客户数据访问判定。缺上下文默认拒绝。

    维度完整落实：角色 ∩ 机构 ∩ book ∩ 用途 ∩ 接收方 ∩
    共享范围 ∩ 敏感度。所有参数都必须真实参与判定，不允许签名式放行。
    """
    if principal is None or not principal.actor_id:
        return AccessDecision(False, "no_context")

    if not purpose_valid_for_view(view, purpose):
        return AccessDecision(False, "view_purpose_mismatch", detail={"view": view, "purpose": purpose})

    # 接收方维度：调用方已判定接收方不适用（如 Consent recipient 不匹配）时直接拒绝
    if not recipient_ok:
        return AccessDecision(False, "recipient_not_allowed", detail={"purpose": purpose})

    roles = set(principal.roles)

    # 合规/审计：只有审计视图，且不创建营销/业务动作；无敏感权限不见金额
    business_roles = roles & {ROLE_RM, ROLE_LEAD, ROLE_ADMIN}
    if ROLE_AUDITOR in roles and not business_roles:
        if view != "audit":
            return AccessDecision(False, "audit_scope_only")
        pruned = set(SENSITIVE_FIELDS)
        return AccessDecision(True, "audit_masked", pruned_fields=pruned)

    # 技术管理员：正式环境不因技术角色自动获得业务明文；演示标记才可用业务视图
    if ROLE_ADMIN in roles and not (ROLE_RM in roles or ROLE_LEAD in roles):
        if view in {"customer_service", "family", "enterprise", "kyc", "risk"} and not principal.is_demo:
            return AccessDecision(False, "admin_no_business_data")

    # 共享范围维度（owner_share）：数据仅显式共享给集合内主体；不在集合内且非 book/团队链路时拒绝
    if owner_share is not None:
        if principal.actor_id not in owner_share and customer_owner not in principal.owner_scope:
            return AccessDecision(False, "not_in_share_scope", detail={"sensitivity": sensitivity})

    # 敏感度维度：高敏数据要求用途匹配（用途受限裁剪）
    if sensitivity in HIGH_SENSITIVITY and purpose not in HIGH_SENS_PURPOSES:
        return AccessDecision(False, "sensitivity_purpose_mismatch", detail={"sensitivity": sensitivity})

    # 团队长：团队范围
    if ROLE_LEAD in roles:
        if customer_owner in principal.owner_scope or customer_org == principal.org:
            return AccessDecision(True, "lead_scope")

    # 客户经理：本人 book 范围（或团队长同机构）
    if ROLE_RM in roles:
        if customer_owner in principal.owner_scope:
            return AccessDecision(True, "rm_book")
        if _is_privileged_service(principal):
            return AccessDecision(True, "service_scope")
        return AccessDecision(False, "not_in_book")

    if _is_privileged_service(principal):
        return AccessDecision(True, "service_scope")

    if principal.is_demo and ROLE_ADMIN in roles:
        return AccessDecision(True, "demo_admin")

    return AccessDecision(False, "not_covered")


def redact_sensitive(value: dict, fields: set[str]) -> dict:
    """深层裁剪：列表/dict/嵌套敏感值均处理，不用顶层 dict 过滤假脱敏（GOV-17）。"""
    if not fields:
        return value

    def _walk(node):
        if isinstance(node, dict):
            out = {}
            for k, v in node.items():
                if k in fields:
                    out[k] = None if v is None else "***"
                else:
                    out[k] = _walk(v)
            return out
        if isinstance(node, list):
            return [_walk(item) for item in node]
        return node

    return _walk(value)
