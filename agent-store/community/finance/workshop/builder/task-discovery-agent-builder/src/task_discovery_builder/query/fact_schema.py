"""Closed public fact vocabulary; no private oracle or fuzzy entity inference."""

from __future__ import annotations

import re

FACT_ALIASES = {
    "营业时间": "service_hours", "开放时间": "service_hours",
    "预约方式": "booking_method", "会议室预约方式": "booking_method",
    "负责人": "owner", "当前执行人": "owner",
    "制度名称": "policy_identity", "适用制度": "policy_identity",
    "正式生效日期": "effective_date", "生效日期": "effective_date",
    "对外共享要求": "sharing_requirement", "材料对外共享要求": "sharing_requirement",
    "整改待办状态": "remediation_status", "个人整改待办状态": "remediation_status",
    "评审安排": "review_schedule", "遗留事项": "remaining_action",
    "公开活动": "public_activity", "开发要求": "engineering_requirement",
    "状态": "status",
}
FACT_SOURCES = {
    "owner": ("people", "mail", "news", "document"),
    "effective_date": ("document", "news"),
    "sharing_requirement": ("document", "wiki"),
    "remediation_status": ("todo",),
    "review_schedule": ("calendar", "mail"),
    "remaining_action": ("mail", "todo"),
    "public_activity": ("news", "calendar"),
    "engineering_requirement": ("wiki", "document"),
}
LITERAL_FACT = re.compile(r"^主体：([^；\r\n]+)；事项：([^；\r\n]+)；值：([^；\r\n]+)。$")


def canonical_predicate(value: str) -> str:
    """Normalize known synonyms without declaring an unknown predicate supported."""
    return FACT_ALIASES.get(value, value)


def fact_question_pairs(
    question: str, *, include_service_venues: bool = False,
    include_literal_task_fields: bool = False,
) -> tuple[tuple[str, str], ...]:
    """Recognize explicit named business facts only, not arbitrary Chinese prose.

    Whole clauses must match. Actions, pronouns, unknown facts and ambiguous
    coordination fall back to the existing compiler. Service venue syntax stays
    with its existing multi-object parser, including names containing 和.
    The material observer may opt into exact venue clauses without changing
    the compiler's multi-object execution semantics.
    The compiler may preserve an explicit named task's otherwise unknown
    literal field. This is an exact requirement, not a synonym or a promise
    that a source supports it; scoring observers keep the closed default.
    """
    question = question.strip().rstrip("。？?")
    if any(term in question for term in ("发送", "发邮件", "删除", "转发", "预订", "取消", "改期", "创建")):
        return ()
    # Compiler-only request grammar: keep the material observer's default
    # vocabulary unchanged, and never strip an action before the guard above.
    information_request = False
    if include_literal_task_fields:
        prefix = re.match(r"^(?:请告诉我|请告知|请说明|请列出|请提供)", question)
        if prefix:
            question = question[prefix.end():]
            information_request = True
    question = re.sub(r"^(?:请查清|请核实|请查询|请问|查询|查清|核实)", "", question)
    pairs = []
    allowed_facts = []
    for alias in sorted(FACT_ALIASES, key=len, reverse=True):
        predicate = canonical_predicate(alias)
        if predicate in FACT_SOURCES:
            allowed_facts.append(re.escape(alias))
        elif include_service_venues and predicate in {"service_hours", "booking_method"}:
            allowed_facts.append(re.escape(alias))
    facts = "|".join(allowed_facts)
    for clause in re.split(r"(?:，?以及|，|,|；|;)", question):
        match = re.fullmatch(
            rf"(?P<subject>[\u4e00-\u9fffA-Za-z0-9]{{2,32}}?)的(?P<fact>{facts})"
            r"(?:是什么|是谁|有哪些|是哪天)?", clause,
        )
        if match is None:
            match = re.fullmatch(r"([\u4e00-\u9fffA-Za-z0-9]{2,32}待办)是否完成", clause)
            if match is None:
                suffix = r"(?:是什么|有哪些|是哪天)" + ("?" if information_request else "")
                literal = re.fullmatch(
                    r"([\u4e00-\u9fffA-Za-z0-9_-]{2,32})的"
                    r"([\u4e00-\u9fffA-Za-z0-9_-]{2,24}?)" + suffix, clause,
                ) if include_literal_task_fields else None
                if literal is None:
                    return ()
                subject, predicate = literal.groups()
                if not re.search(r"(?:任务|待办)[A-Za-z0-9甲乙丙丁戊己庚辛壬癸一二三四五六七八九十_-]*$", subject):
                    return ()
                if len(re.findall(r"任务|待办", subject)) != 1:
                    return ()
                if subject in {"任务", "待办", "整改待办", "个人待办"}:
                    return ()
                if predicate in FACT_ALIASES or predicate in {"截止时间", "完成状态", "完成情况"}:
                    return ()
                if any(marker in predicate for marker in ("和", "与", "以及", "的")):
                    return ()
            else:
                subject, predicate = match.group(1), "remediation_status"
        else:
            subject, predicate = match.group("subject"), canonical_predicate(match.group("fact"))
        # A project owner is not a person's identity/tenure query. Do not
        # weaken existing identity corroboration for named people or roles.
        if predicate == "owner" and not subject.endswith(("项目", "流程", "任务", "待办")):
            return ()
        if predicate in {"service_hours", "booking_method"} and (
            subject in {"食堂", "会议室"} or not subject.endswith(("食堂", "会议室"))
        ):
            return ()
        if subject in {"这个", "那个", "我的", "他的", "她的"} or "的" in subject:
            return ()
        pairs.append((subject, predicate))
    return tuple(dict.fromkeys(pairs))
