"""工作台名单服务（首组）。

客户检索 / 受控圈选 / 标签统计。核心原则：
- 授权过滤先于返回：先按 check_customer_access 圈定范围，再做确定性查询；
  绝不先全库 count 后裁剪，绝不泄漏范围外计数。
- 圈选走类型化 QueryPlan（字段/运算符白名单）→ 服务端校验 → 确定性查询；
  禁止模型自由 SQL；歧义澄清不默设高净值。
- 标签统计只统计当前权限范围内客户，计数 = 范围内实际命中。
"""

from __future__ import annotations

from datetime import UTC, datetime
from decimal import Decimal
from typing import cast

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import parse_iso, to_utc
from app.core.errors import ForbiddenError, UnprocessableEntityError
from app.db import models as m
from app.security.authz import check_customer_access
from app.security.principal import ROLE_AUDITOR, PrincipalContext
from app.services.state_service import query_states

# ---- 白名单（类型化 QueryPlan 的合法字段/运算符） ---------------------------- #

PLAN_FIELDS = {
    "city": {"ops": {"eq"}, "kind": "str"},
    "tier": {"ops": {"eq", "in"}, "kind": "str"},
    "risk_level": {"ops": {"eq"}, "kind": "str"},
    "owner": {"ops": {"eq"}, "kind": "str"},
    "intent": {"ops": {"eq"}, "kind": "state_key"},  # 当前有效意图（intent:xxx）
    "behavior": {"ops": {"eq"}, "kind": "state_key"},  # 当前有效行为标签
    "min_aum": {"ops": {"ge"}, "kind": "decimal"},
}
PLAN_SORT = {"name", "aum_desc", "aum_asc", "city"}
INTENT_KEYS = {
    "retirement",
    "education_fund",
    "wealth_growth",
    "insurance_protection",
    "asset_allocation",
    "family_governance",
}
BEHAVIOR_KEYS = {
    "active_investor",
    "frequent_browser",
    "dormant_user",
    "big_spender",
    "channel_pref_mobile",
    "early_adopter",
}

# ---- 权威业务分层字典（版本化） ------------------------------------ #
# 与 `app/services/seed.py` CUSTOMERS 的 tier 值域、`app/domain/scoring.py`
# TIER_BASE 评分字典同一来源（普通/金卡/白金/私行/小微）。自然语言圈选时
# 模型可能把中文分层翻译成英文编码（gold/platinum 等）——服务端按本字典
# 归一化：常见英文别名映射回官方中文值；字典外值不静默返回 0 人，而是
# 400 澄清（携带合法值域），由调用方（模型）改用官方值重试。
TIER_DICTIONARY_VERSION = "tier-dict-1"
TIER_LABELS: dict[str, str] = {
    "普通": "普通",
    "金卡": "金卡",
    "白金": "白金",
    "私行": "私行",
    "小微": "小微",
}
# 业务接受的显示别名（模型常见英文编码 → 官方中文分层）
TIER_ALIASES: dict[str, str] = {
    "standard": "普通",
    "basic": "普通",
    "gold": "金卡",
    "golden": "金卡",
    "platinum": "白金",
    "private_banking": "私行",
    "private": "私行",
    "pb": "私行",
    "micro": "小微",
    "micro_business": "小微",
    "sme": "小微",
}


def _normalize_tier_value(value: str) -> str:
    """tier 值归一化——官方中文值直用；英文别名映射；未知值抛澄清。

    不静默把未知值当作无命中返回 0 人（反例：gold/platinum 被当作
    合法值匹配 0 客户，模型回答"无符合条件客户"，漏客无提示）。
    """
    v = str(value).strip()
    if v in TIER_LABELS:
        return v
    if v.lower() in TIER_ALIASES:
        return TIER_ALIASES[v.lower()]
    raise UnprocessableEntityError(
        f"unknown tier value: {value!r} (official values: {sorted(TIER_LABELS)}; "
        f"aliases accepted: gold/platinum/standard/private_banking/micro 等，"
        f"请改用官方中文分层值)"
    )


def _require_business_role(principal: PrincipalContext) -> None:
    """审计角色不能借检索/圈选/统计推断客户（缺上下文默认拒绝）。"""
    if ROLE_AUDITOR in set(principal.roles) and not (set(principal.roles) & {"rm", "lead", "admin"}):
        raise ForbiddenError("auditor cannot run list operations")


def _scope_customers(session: Session, principal: PrincipalContext) -> list[m.Subject]:
    """先授权过滤：范围内的 PERSON 主体（先于任何业务筛选/计数）。"""
    rows = session.execute(select(m.Subject).where(m.Subject.subject_type == "PERSON")).scalars().all()
    scoped: list[m.Subject] = []
    for subj in rows:
        decision = check_customer_access(
            principal,
            customer_owner=subj.owner,
            customer_org=subj.org,
            view="customer_service",
            purpose=principal.purpose,
        )
        if decision.allow:
            scoped.append(subj)
    return scoped


# ---- owner 指代归一化（可信 Principal 解析，不让模型猜账号） ------- #
# 用户自然语言里的第一人称归属指代（"我/本人/我负责的客户"）由服务端按当前
# 登录身份解析；模型不需要也不可能知道自己的账号名。指代值集合封闭：
# 真实归属名（如 rm_demo_1）不走该分支，仍按字面量精确过滤。
OWNER_SELF_REFERENCES = {
    "self",
    "me",
    "myself",
    "mine",
    "my",
    "本人",
    "我",
    "我的",
    "我负责",
    "我名下",
    "自己",
    "自己负责",
}


def _resolve_owner_reference(principal: PrincipalContext, value: str) -> tuple[str, str]:
    """owner 过滤值归一化。

    返回 (resolved_kind, resolved_value)：
    - ("scope", "")：指代 → rm/lead 不加 owner 等值过滤（范围内客户本就按
      owner_scope 圈定，"我负责客户" = 当前范围全集）；admin 拒绝并澄清
      （admin 范围 = 全部，"我负责"无业务含义，要求明确归属或去掉指代）。
    - ("literal", 原值)：非指代 → 字面量精确过滤保持。
    解析结果不扩大范围：resolved 过滤仍受 _scope_customers 先行授权过滤约束，
    越权 owner 值不会泄漏范围外客户（只会在范围内匹配不到，如实 0 人）。
    """
    v = str(value).strip()
    if v not in OWNER_SELF_REFERENCES:
        return ("literal", v)
    roles = set(principal.roles)
    if roles & {"rm", "lead"}:
        return ("scope", "")
    if "admin" in roles:
        raise UnprocessableEntityError(
            "owner reference (self/me/本人/我) is ambiguous for admin: admin scope is "
            "all customers, 'my customers' has no business meaning; pass an explicit "
            "owner value (e.g. rm_demo_1) or drop the owner filter"
        )
    # auditor 已被 _require_business_role 拒绝；防御性兜底
    raise ForbiddenError("owner reference requires a business role (rm/lead)")


# ---- C-1 客户检索 ----------------------------------------------------------- #


def search_customers(
    session: Session,
    *,
    principal: PrincipalContext,
    q: str = "",
    city: str = "",
    tier: str = "",
    limit: int = 50,
) -> dict:
    _require_business_role(principal)
    if not q and not city and not tier:
        raise UnprocessableEntityError("search requires at least one of: q, city, tier")
    # 检索 tier 同样按权威业务字典归一化（与圈选同口径）
    if tier:
        tier = _normalize_tier_value(tier)
    limit = max(1, min(int(limit), 100))
    scoped = _scope_customers(session, principal)
    items = []
    for subj in scoped:
        if q and q not in subj.display_name and q not in subj.id:
            continue
        if city and (subj.city or "") != city:
            continue
        if tier and (subj.official_tier or "") != tier:
            continue
        items.append(_brief(subj))
        if len(items) >= limit:
            break
    return {
        "total_in_scope": len(scoped),
        "matched": len(items),
        "items": items,
        "query": {"q": q or None, "city": city or None, "tier": tier or None},
        "note": f"范围内共 {len(scoped)} 位客户；检索在授权范围内执行，不泄漏范围外数据。",
    }


def _brief(subj: m.Subject) -> dict:
    return {
        "id": subj.id,
        "name": subj.display_name,
        "city": subj.city,
        "tier": subj.official_tier,
        "risk_level": subj.official_risk_level,
        "owner": subj.owner,
        "aum": str(subj.aum) if subj.aum is not None else None,
        "aum_currency": subj.aum_currency,
    }


# ---- C-2 受控圈选（类型化 QueryPlan） --------------------------------------- #


def query_plans(
    session: Session,
    *,
    principal: PrincipalContext,
    plan: dict,
    now: datetime | None = None,
) -> dict:
    """类型化圈选计划：字段/运算符白名单 → 授权过滤 → 确定性查询。

    plan 结构：{"filters":[{field,op,value}...],"sort":"aum_desc","limit":50,
               "purpose":"customer_service","as_of":null}
    歧义（无法解析的意图）→ 400 澄清，不默设高净值。

    - in 语义修复：tier in [金卡] 与 tier eq 金卡 同结果（值规范化后成员判定）；
    - as_of 校验：无效时间 400/422，不回显"已应用"；purpose 由可信上下文
      绑定，不支持/不一致值拒绝（不写到返回 plan 冒充生效）。
    """
    _require_business_role(principal)
    if not isinstance(plan, dict):
        raise UnprocessableEntityError("plan must be an object")
    filters = plan.get("filters") or []
    if not isinstance(filters, list) or not filters:
        raise UnprocessableEntityError("plan.filters must be a non-empty list; describe your intent if unclear")
    parsed: list[tuple[str, str, object]] = []
    for f in filters:
        if not isinstance(f, dict):
            raise UnprocessableEntityError("filter must be an object")
        field = str(f.get("field", ""))
        op = str(f.get("op", ""))
        value = f.get("value")
        spec = PLAN_FIELDS.get(field)
        if spec is None:
            raise UnprocessableEntityError(f"unknown filter field: {field} (allowed: {sorted(PLAN_FIELDS)})")
        if op not in spec["ops"]:
            raise UnprocessableEntityError(f"operator {op!r} not allowed on {field} (allowed: {sorted(spec['ops'])})")
        if value is None or (isinstance(value, str) and not value):
            raise UnprocessableEntityError("filter value required")
        # in 的值必须是字符串数组（类型化白名单），单值/非串拒绝
        if op == "in":
            if not isinstance(value, list) or not value or not all(isinstance(v, str) and v.strip() for v in value):
                raise UnprocessableEntityError(f"{field} in requires a non-empty list of strings")
            value = [v.strip() for v in value]
        if spec["kind"] == "decimal":
            try:
                # 数值过滤保留数值类型回显（原样可重放）——
                # JSON 数字入参转 Decimal，回显时转回 int/float 原生类型
                value = Decimal(str(value))
                value = int(value) if value == value.to_integral_value() else float(value)
            except Exception as exc:  # noqa: BLE001
                raise UnprocessableEntityError(f"{field} must be a number") from exc
        if field == "tier":
            # 分层值按权威业务字典归一化（gold→金卡等英文别名
            # 映射；字典外值 400 澄清携带合法值域，不静默 0 人）
            if op == "in":
                value = [_normalize_tier_value(v) for v in cast(list[str], value)]
            else:
                value = _normalize_tier_value(str(value))
        if field == "intent":
            key = str(value)
            norm = key if key.startswith("intent:") else f"intent:{key}"
            if norm.split(":", 1)[1] not in INTENT_KEYS:
                raise UnprocessableEntityError(f"unknown intent key: {key} (allowed: {sorted(INTENT_KEYS)})")
            value = norm
        if field == "behavior":
            key = str(value)
            norm = key if key.startswith("behavior:") else f"behavior:{key}"
            if norm.split(":", 1)[1] not in BEHAVIOR_KEYS:
                raise UnprocessableEntityError(f"unknown behavior key: {key} (allowed: {sorted(BEHAVIOR_KEYS)})")
            value = norm
        parsed.append((field, op, value))

    sort = plan.get("sort", "aum_desc")
    if sort not in PLAN_SORT:
        raise UnprocessableEntityError(f"unknown sort: {sort} (allowed: {sorted(PLAN_SORT)})")
    limit = max(1, min(int(plan.get("limit", 50)), 100))
    # purpose 由可信上下文绑定——plan 声明值与当前 Principal purpose
    # 不一致时拒绝（不支持回显冒充生效）
    purpose = str(plan.get("purpose", principal.purpose or "customer_service"))
    if purpose != (principal.purpose or "customer_service"):
        raise UnprocessableEntityError(
            f"purpose bound to trusted context ({principal.purpose or 'customer_service'}); "
            f"plan purpose {purpose!r} not allowed"
        )
    # as_of 校验——无效时间 400/422，不回显得像已应用
    as_of = plan.get("as_of")
    if as_of is not None:
        if not isinstance(as_of, str) or not as_of.strip():
            raise UnprocessableEntityError("as_of must be an ISO-8601 datetime string")
        try:
            as_of_parsed = to_utc(parse_iso(as_of))
        except Exception as exc:  # noqa: BLE001
            raise UnprocessableEntityError(f"invalid as_of: {as_of!r} (expected ISO-8601 datetime)") from exc
        if as_of_parsed is None:
            raise UnprocessableEntityError(f"invalid as_of: {as_of!r} (expected ISO-8601 datetime)")
    else:
        as_of_parsed = None

    now = to_utc(now) if now else datetime.now(UTC)
    scoped = _scope_customers(session, principal)

    # owner 指代归一化——"self/me/本人/我负责"按当前
    # Principal 可信身份解析：rm/lead → 范围全集（不加 owner 等值过滤）；
    # admin → 澄清拒绝；字面量（如 rm_demo_1）保持精确过滤。解析结果不
    # 扩大范围（scope 已先行授权过滤）。
    # 可执行计划包：回显 plan 保留指代原值 {"field":"owner",
    # "op":"eq","value":"self"} 进 filters（self 是公开输入合法值，原样
    # 重放经同一解析路径得到同一范围）；解析说明放入返回体顶层只读
    # resolved_owner，不进 plan 本体——输出 plan 的每个字段都是
    # QueryPlanIn 合法输入（输出/输入合同对称）。
    resolved_owner: str | None = None
    effective_filters: list[tuple[str, str, object]] = []
    # 回显过滤与执行过滤分离——指代值（self 等）原样保留进回显
    # plan（原样重放合法），但执行时不做 owner 等值匹配（范围内全集）。
    replay_filters: list[tuple[str, str, object]] = []
    for field, op, value in parsed:
        if field == "owner":
            kind, resolved = _resolve_owner_reference(principal, str(value))
            if kind == "scope":
                resolved_owner = f"principal:{principal.actor_id}"
                # 回显保留指代原值（可重放）；执行时不加等值过滤
                replay_filters.append((field, op, value))
                continue
            replay_filters.append((field, op, value))
        else:
            replay_filters.append((field, op, value))
        effective_filters.append((field, op, resolved if field == "owner" else value))
    parsed = effective_filters

    # 确定性筛选：主体静态字段先筛，State 键走当前有效状态裁决
    simple: list[m.Subject] = []
    state_filters = [(fld, opr, val) for fld, opr, val in parsed if fld in {"intent", "behavior"}]
    static_filters = [(fld, opr, val) for fld, opr, val in parsed if fld not in {"intent", "behavior"}]
    for subj in scoped:
        ok = True
        for field, _op, value in static_filters:
            if field == "city":
                ok = (subj.city or "") == value
            elif field == "tier":
                # eq/in 统一成员判定语义（in 已规范化为字符串数组）
                if _op == "in":
                    ok = (subj.official_tier or "") in cast(list[str], value)
                else:
                    ok = (subj.official_tier or "") == value
            elif field == "risk_level":
                ok = (subj.official_risk_level or "") == value
            elif field == "owner":
                ok = subj.owner == value
            elif field == "min_aum":
                # value 已归一为 int/float（解析层），此处统一 Decimal 比较
                ok = subj.aum is not None and Decimal(str(subj.aum)) >= Decimal(str(value))
            if not ok:
                break
        if ok:
            simple.append(subj)

    # 每人入选原因/引用（State 键筛选时记录 state_id 依据）
    items: list[dict] = []
    matched_total = 0
    excluded_reasons: list[str] = []
    for subj in simple:
        entry = _brief(subj)
        reasons: list[str] = []
        refs: list[str] = []
        if state_filters:
            states = query_states(
                session,
                principal=principal,
                customer_id=subj.id,
                view="customer_service",
                as_of=as_of_parsed,
                include_history=False,
                now=now,
            )
            current = {s.state_key: s for s in states.states if s.is_current_effective}
            all_ok = True
            for _field, _op, value in state_filters:
                st = current.get(str(value))
                if st is None:
                    all_ok = False
                    excluded_reasons.append(f"{subj.id}: 缺当前有效 {value}")
                    break
                reasons.append(f"当前有效 {value}（{st.verification}）")
                refs.append(st.state_id)
            if not all_ok:
                continue
        else:
            reasons = [f"{fld} {opr} {val}" for fld, opr, val in static_filters] or ["范围内全部客户"]
        matched_total += 1
        entry["matched_reasons"] = reasons
        entry["basis_refs"] = refs
        items.append(entry)

    # 排序（确定性）
    if sort == "name":
        items.sort(key=lambda x: x["name"])
    elif sort == "aum_asc":
        items.sort(key=lambda x: Decimal(x["aum"]) if x["aum"] else Decimal(0))
    elif sort == "city":
        items.sort(key=lambda x: x["city"] or "")
    else:
        items.sort(key=lambda x: Decimal(x["aum"]) if x["aum"] else Decimal(0), reverse=True)

    return {
        "total_in_scope": len(scoped),
        "matched": matched_total,
        "returned": len(items[:limit]),
        "items": items[:limit],
        "plan": {
            # 回显保留原始类型（in 为数组、min_aum 为数值），原样可重放
            # owner 指代路径回显指代原值（self/me/本人/我），原样
            # 提交同一接口经同一解析路径得到同一范围——plan 本体不再携带
            # owner_ref（它不是 QueryPlanIn 合法字段，此前导致重放 422）。
            "filters": [{"field": fld, "op": opr, "value": val} for fld, opr, val in replay_filters],
            "sort": sort,
            "limit": limit,
            "purpose": purpose,
            "as_of": as_of,
        },
        "plan_version": "qplan-5",
        # 指代解析结果只读说明（元数据，不进 plan 本体）——
        # principal:<actor_id> 表示"已按当前登录身份解析为本人客户经理
        # 范围"；字面量路径为 None（未发生指代解析）。模型可据此知道
        # 指代已被解析，不再回答"无法对齐"。
        **({"resolved_owner": resolved_owner} if resolved_owner else {}),
        # 返回携带权威分层字典（版本化），模型/前端可据此校验合法值
        "tier_dictionary": {
            "version": TIER_DICTIONARY_VERSION,
            "official_values": sorted(TIER_LABELS),
            "aliases": dict(sorted(TIER_ALIASES.items())),
            "note": "tier 过滤值经本字典归一化（英文别名映射官方中文分层）；"
            "字典外值被拒绝并携带合法值域，不静默返回 0 人。",
        },
        "excluded_examples": excluded_reasons[:5],
        "note": "范围内总数先于筛选确定；筛选/排序服务端确定性执行；无自由 SQL。"
        "in/eq 同一成员判定语义；as_of 为业务时点回放（无效时间已被拒绝）。",
    }


# ---- C-3 标签统计 ----------------------------------------------------------- #


def tag_stats(session: Session, *, principal: PrincipalContext, now: datetime | None = None) -> dict:
    """当前权限范围内客户的意图/行为标签命中统计（计数 = 范围内实际命中）。"""
    _require_business_role(principal)
    now = to_utc(now) if now else datetime.now(UTC)
    scoped = _scope_customers(session, principal)
    intent_hits: dict[str, list[str]] = {}
    behavior_hits: dict[str, list[str]] = {}
    for subj in scoped:
        states = query_states(
            session,
            principal=principal,
            customer_id=subj.id,
            view="customer_service",
            as_of=None,
            include_history=False,
            now=now,
        )
        for s in states.states:
            if not s.is_current_effective:
                continue
            if s.state_key.startswith("intent:"):
                intent_hits.setdefault(s.state_key, []).append(subj.id)
            elif s.state_key.startswith("behavior:"):
                behavior_hits.setdefault(s.state_key, []).append(subj.id)
    return {
        "scope_customers": len(scoped),
        "intent": [
            {"state_key": k, "label": k.split(":", 1)[1], "customers": len(v), "customer_ids": v}
            for k, v in sorted(intent_hits.items())
        ],
        "behavior": [
            {"state_key": k, "label": k.split(":", 1)[1], "customers": len(v), "customer_ids": v}
            for k, v in sorted(behavior_hits.items())
        ],
        "note": f"统计仅在当前授权范围内 {len(scoped)} 位客户上执行；命中数为范围内实际命中。",
    }
