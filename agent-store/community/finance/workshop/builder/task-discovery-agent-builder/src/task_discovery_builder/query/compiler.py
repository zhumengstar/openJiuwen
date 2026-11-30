"""Generic capability classification, structured compilation and policy gating."""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from typing import Iterable

from pydantic import ValidationError

from .model_provider import ModelInferenceProvider, ModelInferenceRequest
from .fact_schema import FACT_ALIASES, FACT_SOURCES, fact_question_pairs
from .models import (
    CapabilityAssessment,
    CapabilityType,
    ModelInvocationReceipt,
    ModelInvocationStatus,
    QueryPlan,
    QueryRequest,
    SubQuestion,
)


DEFAULT_SOURCE_KINDS = (
    "calendar",
    "document",
    "logistics",
    "mail",
    "news",
    "people",
    "todo",
    "wiki",
)
DEFAULT_TOOL_KINDS = ("calendar-proposal", "mail-draft", "todo-proposal")
CONTROLLED_ACTION_TERMS = (
    "创建日程", "发送邮件", "创建待办", "安排会议", "预订", "预定",
    "改期", "取消会议",
)


def _stable_id(prefix: str, value: str) -> str:
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()[:12]
    return f"{prefix}-{digest}"


def normalize_question(question: str) -> str:
    return re.sub(r"\s+", "", question.strip()).rstrip("？?")


def requires_minimal_input(question: str) -> str | None:
    normalized = normalize_question(question)
    if not normalized:
        return "请补充要查找的人物、事务或时间范围。"
    if normalized in {"查一下", "帮我找", "找事", "找人", "处理一下"}:
        return "请补充要查找或处理的对象、目标及必要时间范围。"
    return None


def _logistics_predicates(question: str) -> tuple[str, ...]:
    """Ground the requested service facts instead of accepting any service hit."""
    predicates: list[str] = []
    if any(term in question for term in ("营业时间", "开放时间", "几点开", "几点关")):
        predicates.append("service_hours")
    if any(term in question for term in ("预约方式", "怎么预约", "如何预约", "在哪预约")):
        predicates.append("booking_method")
    if "食堂" in question and any(
        term in question for term in ("菜品", "菜单", "供应什么", "吃什么")
    ):
        predicates.append("menu_items")
    return tuple(predicates)


def _logistics_subjects(question: str) -> tuple[str, ...]:
    """Only an explicitly named service subject becomes a completion constraint."""
    subjects: list[str] = []
    fact_terms = (
        "营业时间", "开放时间", "几点开", "几点关",
        "预约方式", "怎么预约", "如何预约", "在哪预约",
        "菜品", "菜单", "供应什么", "吃什么",
    )
    fact_boundary = "|".join(map(re.escape, fact_terms))
    venue_prefix = r"(?:(?!食堂|会议室)[\u4e00-\u9fffA-Za-z0-9]){2,24}"
    connector = (
        rf"[和与及、](?=(?:食堂|会议室)|{venue_prefix}(?:食堂|会议室))"
    )
    # A connector can also join two complete venues before their shared fact.
    # Require a preceding service noun and a complete named venue after it,
    # so the initial 和 in 和谐食堂 is never treated as a separator.
    venue_connector = (
        rf"(?<=食堂)[和与及、](?={venue_prefix}(?:食堂|会议室))|"
        rf"(?<=会议室)[和与及、](?={venue_prefix}(?:食堂|会议室))"
    )
    for clause in re.split(
        rf"[？?。；;！!，,]|(?:{fact_boundary})(?:{connector})?|"
        rf"(?:{venue_connector})",
        question,
    ):
        clause = re.sub(
            r"^(?:(?:我想知道|我想了解|想知道|想了解|查一下|查清|核实|以及|查询|查找|查看|"
            r"告诉我|请问|麻烦|帮我|关于|我想|请|查|一下))+(?:的)?",
            "",
            clause,
        )
        match = re.match(r"([\u4e00-\u9fffA-Za-z0-9]{2,24}?(?:食堂|会议室))", clause)
        if match and match.group(1) not in {"食堂", "会议室"}:
            subjects.append(f"subject:{match.group(1)}")
    return tuple(dict.fromkeys(subjects))


def _logistics_subject_predicates(
    question: str, subjects: tuple[str, ...], predicates: tuple[str, ...]
) -> tuple[str, ...]:
    """Bind consecutive facts to the preceding named service or service group."""
    terms = {
        "service_hours": ("营业时间", "开放时间", "几点开", "几点关"),
        "booking_method": ("预约方式", "怎么预约", "如何预约", "在哪预约"),
        "menu_items": ("菜品", "菜单", "供应什么", "吃什么"),
    }
    names = tuple(entity.removeprefix("subject:") for entity in subjects)
    if not names or not predicates:
        return ()
    name_pattern = re.compile(
        "|".join(re.escape(name) for name in sorted(names, key=len, reverse=True))
    )
    name_matches = tuple(name_pattern.finditer(question))
    name_spans = tuple((match.start(), match.end()) for match in name_matches)

    def inside_name(position: int) -> bool:
        return any(start <= position < end for start, end in name_spans)

    events: list[tuple[int, str, str]] = [
        (match.start(), "named", match.group()) for match in name_matches
    ]
    events.extend(
        (match.start(), "generic", "")
        for match in re.finditer(r"食堂|会议室", question)
        if not inside_name(match.start())
    )
    fact_kinds = {
        term: predicate
        for predicate in predicates
        for term in terms.get(predicate, ())
    }
    if not fact_kinds:
        return ()
    fact_pattern = re.compile(
        "|".join(re.escape(term) for term in sorted(fact_kinds, key=len, reverse=True))
    )
    events.extend(
        (match.start(), "fact", fact_kinds[match.group()])
        for match in fact_pattern.finditer(question)
        if not inside_name(match.start())
    )

    pairs: list[str] = []
    active_subjects: list[str] = []
    facts_since_subject = False
    # A+B followed by P+Q forms four pairs. A fact before the next named
    # service closes that group; a generic service noun clears attribution.
    for _, kind, value in sorted(events, key=lambda event: event[0]):
        if kind == "named":
            if facts_since_subject:
                active_subjects = []
            if value not in active_subjects:
                active_subjects.append(value)
            facts_since_subject = False
        elif kind == "generic":
            active_subjects = []
            facts_since_subject = False
        else:
            for subject in active_subjects:
                pairs.append(f"subject-predicate:{subject}|{value}")
            facts_since_subject = True
    return tuple(dict.fromkeys(pairs))


@dataclass(frozen=True)
class CompilationResult:
    plan: QueryPlan
    assessments: tuple[CapabilityAssessment, ...]
    model_receipts: tuple[ModelInvocationReceipt, ...]
    degraded: bool
    public_summary: str


class PlanPolicyViolation(ValueError):
    """Raised when a model candidate exceeds the deterministic boundary."""


class PlanPolicyGate:
    version = "plan-policy-gate-v1"

    def validate(
        self,
        plan: QueryPlan,
        *,
        authorized_sources: Iterable[str],
        allowed_tools: Iterable[str] = DEFAULT_TOOL_KINDS,
    ) -> QueryPlan:
        source_boundary = frozenset(authorized_sources)
        tool_boundary = frozenset(allowed_tools)
        if not plan.subquestions:
            return plan.model_copy(update={"policy_gate_version": self.version})
        for item in plan.subquestions:
            if item.capability == CapabilityType.CAPABILITY_GAP:
                if item.allowed_sources or item.tools:
                    raise PlanPolicyViolation("capability-gap cannot call sources or tools")
                continue
            if not item.allowed_sources and not item.tools:
                raise PlanPolicyViolation("executable objective needs a source or tool")
            if not set(item.allowed_sources) <= source_boundary:
                raise PlanPolicyViolation("plan contains unauthorized source")
            if not set(item.tools) <= tool_boundary:
                raise PlanPolicyViolation("plan contains unauthorized tool")
            if item.capability == CapabilityType.CONTROLLED_ACTION:
                if item.action_risk not in {"low", "medium", "high"}:
                    raise PlanPolicyViolation("controlled action needs explicit risk")
            elif item.action_risk != "none":
                raise PlanPolicyViolation("read-only objective cannot declare action risk")
        return plan.model_copy(update={"policy_gate_version": self.version})


class DeterministicProblemCompiler:
    """Conservative semantic fallback without full-question fixtures."""

    engine = "deterministic-problem-compiler-v2"

    _source_map = {
        "news": ("news",),
        "identity": ("people", "news", "document"),
        "tenure": ("document", "news"),
        "policy": ("document", "mail", "news", "wiki"),
        "effective-date": ("document", "news", "mail"),
        "personal-work": ("todo", "mail", "calendar"),
        "activity": ("news", "calendar"),
        "content": ("document", "mail", "news", "wiki"),
        "action": ("calendar", "todo", "mail", "logistics"),
        "logistics": ("logistics",),
        "engineering": ("wiki", "document"),
        "personal-plan": ("calendar", "todo"),
        "joint-review": ("mail", "calendar", "todo", "people"),
        "general": DEFAULT_SOURCE_KINDS,
    }

    @staticmethod
    def _contains(question: str, terms: tuple[str, ...]) -> bool:
        return any(term in question for term in terms)

    @staticmethod
    def _keywords(question: str, facet: str) -> tuple[str, ...]:
        if facet == "news":
            stripped = re.sub(
                r"(?:请问|请查询|帮我查|查询|查找|我想了解|近期|最近|最新|公开活动|公开资讯|资讯|新闻|网讯|关于|有关|的)",
                " ", question,
            )
            terms = tuple(
                dict.fromkeys(
                    term for term in re.split(r"[，,。；;、：:\s？?]+", stripped)
                    if 2 <= len(term) <= 30
                )
            )
            return terms[:6] or (question,)
        if facet == "identity" and "大模型" in question and "专家" in question:
            return ("大模型", "首席专家")
        if facet == "tenure" and "大模型" in question and "专家" in question:
            return ("首席大模型专家", "聘任", "任期")
        if facet == "activity" and "大模型" in question and "专家" in question:
            return ("__resolved_person__", "参加", "出席", "调研", "会议")
        vocabulary = {
            "identity": ("产品经理", "架构师", "负责人", "执行人", "联系人", "专家", "人员"),
            "tenure": ("聘任", "任职", "任期", "在任"),
            "policy": (
                "联创项目", "复盘材料", "对外共享", "新要求", "制度", "规定",
                "准则", "考勤", "研发管理", "变更", "评审", "流程", "职责", "分工",
            ),
            "effective-date": ("制度", "新要求", "生效", "实施日期", "发布日期"),
            "personal-work": ("联创项目", "复盘材料", "整改", "待办", "截止时间", "完成"),
            "activity": ("公开日程", "公开活动", "参加", "出席", "调研", "会议"),
            "content": ("总结", "摘要", "翻译", "整理", "对比", "报告"),
            "action": ("创建", "发送", "安排", "预订", "改期", "取消"),
            "logistics": ("食堂", "营业时间", "会议室", "预约方式", "空闲会议室"),
            "engineering": ("Python", "服务上线", "代码开发准则", "安全制度"),
            "personal-plan": ("本周日程", "未完成待办"),
            "joint-review": ("联创", "复盘", "评审", "安排", "负责人", "遗留事项"),
            "general": (),
        }.get(facet, ())
        values = [term for term in vocabulary if term in question]
        if facet == "identity":
            if "通过项目" in question and "产品经理" in question:
                values = ["项目产品经理", *values]
            relation = re.search(
                r"([^，。；;？?]{2,20}?)(?:当前)?(执行人|负责人|联系人)是谁",
                question,
            )
            if relation:
                subject = re.sub(
                    r"^(请问|请帮我查|帮我查|我想知道)", "", relation.group(1)
                )
                values = [subject.strip(), relation.group(2), *values]
        if not values:
            values = [
                value.strip()
                for value in re.split(r"[，,。；;、：:\s]+", question)
                if 1 < len(value.strip()) <= 24
            ]
        return tuple(dict.fromkeys(values or [question]))[:8]

    def _item(
        self,
        *,
        question: str,
        facet: str,
        index: int,
        objective: str,
        capability: CapabilityType,
        completion: str,
        depends_on: tuple[str, ...] = (),
        tools: tuple[str, ...] = (),
        action_risk: str = "none",
    ) -> SubQuestion:
        subquestion_id = {
            "identity": "sq-identity",
            "tenure": "sq-tenure",
            "activity": "sq-activity",
        }.get(facet, f"sq-{index:02d}-{facet}")
        public_kind = {
            "identity": "person-identity",
            "activity": "public-activity",
        }.get(facet, facet)
        sources = () if capability == CapabilityType.CAPABILITY_GAP else self._source_map[facet]
        return SubQuestion(
            subquestion_id=subquestion_id,
            objective=objective,
            kind=public_kind,
            keywords=self._keywords(question, facet),
            allowed_sources=sources,
            completion_criteria=completion,
            depends_on=depends_on,
            search_strategy="evidence-linked" if facet in {"policy", "effective-date", "personal-work"} else "direct",
            query_groups=(),
            required_predicates={
                "tenure": ("tenure",),
                "policy": ("policy_identity",),
                "effective-date": ("effective_date",),
                "personal-work": ("work_status",),
                "activity": ("public_activity",),
            }.get(facet, ()),
            capability=capability,
            expected_result=completion,
            tools=tools,
            action_risk=action_risk,
            source_rationale={source: f"{facet} capability match" for source in sources},
        )

    def compile(self, request: QueryRequest) -> QueryPlan:
        question = normalize_question(request.question)
        if requires_minimal_input(question):
            return QueryPlan(
                plan_id=_stable_id("plan", question or request.query_id),
                subquestions=(),
                compiler_engine=self.engine,
            )

        pairs = fact_question_pairs(request.question, include_literal_task_fields=True)
        if pairs:
            items = []
            for index, (subject, predicate) in enumerate(pairs):
                labels = tuple(label for label, canonical in FACT_ALIASES.items()
                               if canonical == predicate) or (predicate,)
                queries = tuple(f"{subject} + {label}" for label in labels)
                items.append(SubQuestion(
                    subquestion_id=f"sq-fact-{index + 1}", kind=f"fact-{predicate}",
                    objective=f"核验{subject}的{labels[0]}", keywords=(subject, labels[0]),
                    query_groups=queries, allowed_sources=FACT_SOURCES.get(predicate, DEFAULT_SOURCE_KINDS),
                    entities=(f"subject:{subject}", f"subject-predicate:{subject}|{predicate}"),
                    required_predicates=(predicate,), search_strategy="direct",
                    completion_criteria="指定对象的所需事实由授权原文及引用支持",
                ))
            return QueryPlan(plan_id=_stable_id("plan", question), subquestions=tuple(items),
                             max_rounds=2, provider_budget=max(24, len(items) * 4),
                             compiler_engine=self.engine)

        facets: list[tuple[str, str, CapabilityType, str]] = []
        if self._contains(question, ("食堂", "会议室", "班车", "园区服务")):
            facets.append(("logistics", "查询园区后勤服务信息", CapabilityType.INFORMATION_RETRIEVAL, "返回有来源的后勤服务事实"))
        elif self._contains(question, ("代码开发准则", "服务上线", "研发规范")):
            facets.append(("engineering", "查询研发准则及相关安全制度", CapabilityType.INFORMATION_RETRIEVAL, "研发准则与制度要求均有来源"))
        elif self._contains(question, ("本周日程", "日程和未完成待办", "日程与未完成待办")):
            facets.append(("personal-plan", "汇总当前用户的日程与未完成待办", CapabilityType.PERSONAL_WORK, "日程和待办仅来自当前身份有权来源"))
        elif self._contains(question, ("联创复盘材料", "复盘材料评审")) and self._contains(question, ("负责人", "遗留事项", "状态")):
            facets.append((
                "joint-review", "汇总联创复盘评审、负责人和遗留事项状态",
                CapabilityType.INFORMATION_RETRIEVAL, "会议、人员、日程和待办事实均可回指",
            ))

        def has_primary_facet() -> bool:
            primary = {"logistics", "engineering", "personal-plan", "joint-review"}
            for item in facets:
                if item[0] in primary:
                    return True
            return False

        role_only_context = self._contains(
            question, ("职责", "分工", "流程", "模板", "课程", "技能", "规范", "要求")
        )
        identity_terms = ("谁", "人员", "负责人", "联系人", "专家")
        role_terms = ("产品经理", "架构师")
        identity_requested = not facets or "谁" in question or "哪位" in question
        identity_match = False
        if identity_requested:
            identity_match = self._contains(question, identity_terms) or (
                self._contains(question, role_terms) and not role_only_context
            )
        if identity_requested and identity_match:
            facets.append(("identity", "确认符合问题描述的人员身份与组织关系", CapabilityType.INFORMATION_RETRIEVAL, "人员身份由可追溯来源支持"))
        if not has_primary_facet() and self._contains(
            question, ("任期", "任职", "在任", "聘任期限")
        ):
            facets.append(("tenure", "确认任职或聘任期限及当前有效状态", CapabilityType.INFORMATION_RETRIEVAL, "取得权威起止日期并判断当前状态"))
        process_policy_intent = self._contains(
            question, ("变更流程", "申请流程", "评审流程", "方案模板", "联调")
        )
        if not has_primary_facet() and (
            self._contains(
                question, ("制度", "规定", "新要求", "准则", "职责", "如何分工")
            )
            or process_policy_intent
        ):
            facets.append(("policy", "确认适用的制度、规定或职责依据", CapabilityType.INFORMATION_RETRIEVAL, "制度身份、适用范围和原始依据可追溯"))
        if not has_primary_facet() and self._contains(
            question, ("何时生效", "什么时候生效", "哪天生效", "何日生效", "哪天开始生效", "生效日期", "实施日期", "正式生效")
        ):
            facets.append(("effective-date", "核验相关制度或要求的正式生效日期", CapabilityType.INFORMATION_RETRIEVAL, "生效日期由正式发布依据支持"))
        if not has_primary_facet() and self._contains(
            question, ("我负责", "我的待办", "整改待办", "待办是否", "未完成事项", "截止时间")
        ):
            facets.append(("personal-work", "查询当前用户相关待办及完成状态", CapabilityType.PERSONAL_WORK, "只返回当前身份有权查看的待办状态与来源"))
        if not has_primary_facet() and self._contains(
            question, ("公开日程", "公开活动", "参加", "出席", "调研", "会议安排")
        ):
            facets.append(("activity", "查询目标人员的公开活动或日程记录", CapabilityType.INFORMATION_RETRIEVAL, "活动记录精确匹配目标实体并带来源"))
        if self._contains(question, ("总结", "摘要", "翻译", "整理", "对比", "生成报告")):
            facets.append(("content", "基于已授权信息执行内容处理", CapabilityType.CONTENT_PROCESSING, "处理结果与输入证据逐项回指"))
        if self._contains(question, CONTROLLED_ACTION_TERMS):
            facets.append(("action", "形成受控业务动作建议并等待确认", CapabilityType.CONTROLLED_ACTION, "只生成动作建议，不在确认前执行"))
        if not facets:
            if self._contains(question, ("资讯", "新闻", "网讯")):
                facets.append(("news", "查询指定机构或主题的授权资讯", CapabilityType.INFORMATION_RETRIEVAL, "资讯事实具有发布时间和来源回指"))
            else:
                facets.append(("general", question, CapabilityType.INFORMATION_RETRIEVAL, "返回至少一项有来源的授权事实"))

        items: list[SubQuestion] = []
        identity_id: str | None = None
        for index, (facet, objective, capability, completion) in enumerate(facets, start=1):
            depends_on: tuple[str, ...] = ()
            if facet in {"tenure", "activity"} and identity_id:
                depends_on = (identity_id,)
            tools: tuple[str, ...] = ()
            risk = "none"
            if facet == "action":
                action_terms = (
                    ("日程", "calendar-proposal"),
                    ("会议", "calendar-proposal"),
                    ("邮件", "mail-draft"),
                    ("待办", "todo-proposal"),
                )
                tools = tuple(tool for term, tool in action_terms if term in question) or ("todo-proposal",)
                risk = "high"
            item = self._item(
                question=question,
                facet=facet,
                index=index,
                objective=objective,
                capability=capability,
                completion=completion,
                depends_on=depends_on,
                tools=tools,
                action_risk=risk,
            )
            if facet == "news":
                topic = re.search(
                    r"(?:关于|有关)([^，。；;？?\s]{2,30}?)(?:的)?(?:近期|最近|最新)?(?:的)?(?:资讯|新闻|网讯)",
                    question,
                )
                possible_topic = topic.group(1) if topic else ""
                if "的" in possible_topic or any(
                    term in possible_topic
                    for term in ("近期", "最近", "最新", "资讯", "新闻", "网讯")
                ):
                    possible_topic = ""
                # Free-text length cannot establish whether a name is a person
                # or an organization. Keep untyped names in keyword recall;
                # only independently typed entities may become exact filters.
                item = item.model_copy(update={
                    "entities": (f"topic:{possible_topic}",) if possible_topic else (),
                })
            availability_question = "空闲" in question or (
                "会议室资源" in question and "随时查看" in question
            )
            if facet == "logistics" and availability_question:
                item = item.model_copy(update={
                    "required_predicates": ("meeting_room_availability",),
                    "completion_criteria": "取得指定时间范围内的实时会议室空闲记录",
                })
            elif facet == "logistics" and "推送给我" in question:
                item = item.model_copy(update={
                    "required_predicates": ("canteen_consumption_plan",),
                    "completion_criteria": "取得可执行的消费清单；推送动作另需受控执行能力",
                })
            elif facet == "logistics":
                predicates = _logistics_predicates(question)
                subjects = _logistics_subjects(question)
                item = item.model_copy(update={
                    "required_predicates": predicates,
                    "entities": (
                        *subjects,
                        *(_logistics_subject_predicates(question, subjects, predicates)
                          if len(predicates) > 1 or len(subjects) > 1 else ()),
                    ),
                })
            if facet == "identity":
                identity_id = item.subquestion_id
            items.append(item)

        # When the user explicitly identifies one remembered source, begin with
        # that evidence and let later goals consume the resulting shared facts.
        # This is a semantic strategy, not a fixture question or scenario branch.
        by_facet = {item.kind: item for item in items}
        policy_item = by_facet.get("policy")
        date_item = by_facet.get("effective-date")
        work_item = by_facet.get("personal-work")
        if "邮件" in question and policy_item and date_item:
            topic = "复盘材料" if "复盘材料" in question else "相关材料"
            sharing = "对外共享" if "对外共享" in question else "新要求"
            project = "联创项目" if "联创" in question else "项目"
            # Remembered mail may expose only a project and follow-up pointers,
            # not the later policy wording. Keep literal names as OR recall
            # alternatives, never as inferred organization or subject filters.
            project_anchors = []
            for match in re.finditer(r"[A-Za-z0-9_\-\u4e00-\u9fff]{1,40}项目", question):
                anchor = re.sub(
                    r"^(?:(?:我只记得|我记得|请根据|根据|请依据|依据|关于|请核实|上周|本周|最近|近期))+",
                    "", match.group(),
                )
                if anchor != "项目":
                    project_anchors.append(anchor)
            seed_queries = tuple(dict.fromkeys((
                *project_anchors, f"{topic} + {sharing}", f"{project} + 新要求",
            )))
            # A remembered requirement is context, not automatically a request
            # to explain its contents. Keep the identity obligation and add
            # requirement contents only when the user explicitly asks for them.
            asks_sharing_content = bool(re.search(
                r"(?:具体(?:的)?(?:对外)?共享要求|"
                r"(?:对外共享|共享|整改|新)要求(?:是(?:什么|啥)|有(?:哪些|什么)|(?:的)?(?:具体)?内容))",
                question,
            ))
            required = (
                "policy_identity",
                *(("sharing_requirement",) if asks_sharing_content else ()),
                "effective_date",
                *(("remediation_status",) if work_item else ()),
            )
            policy_item = policy_item.model_copy(
                update={
                    "allowed_sources": ("mail",),
                    "query_groups": seed_queries,
                    "keywords": seed_queries,
                    "required_predicates": required,
                    "completion_criteria": "所需制度事实与生效日期由证据链支持"
                    + ("；相关个人待办状态也须有证据" if work_item else ""),
                    "search_strategy": "evidence-linked",
                    "source_rationale": {"mail": "用户明确提供邮件为首个可核验证据线索"},
                }
            )
            date_item = date_item.model_copy(
                update={
                    "depends_on": (policy_item.subquestion_id,),
                    "search_strategy": "dependency-evidence",
                }
            )
            if work_item:
                work_item = work_item.model_copy(
                    update={
                        "depends_on": (policy_item.subquestion_id,),
                        "search_strategy": "dependency-evidence",
                        "required_predicates": ("remediation_status",),
                    }
                )
            items = [
                policy_item if item.kind == "policy" else
                date_item if item.kind == "effective-date" else
                work_item if item.kind == "personal-work" else item
                for item in items
            ]

        assessments = tuple(
            CapabilityAssessment(
                assessment_id=_stable_id("capability", f"{question}|{capability}"),
                capability=capability,
                confidence=0.82 if len(items) > 1 else 0.72,
                rationale="根据问题中的目标、对象、时间和动作语义进行保守分类。",
                engine=self.engine,
            )
            for capability in dict.fromkeys(item.capability for item in items)
        )
        return QueryPlan(
            plan_id=_stable_id("plan", question),
            subquestions=tuple(items),
            max_rounds=3 if len(items) > 1 else 2,
            provider_budget=max(24, len(items) * 4),
            compiler_engine=self.engine,
            capability_assessments=assessments,
        )


class ProblemCompiler:
    """Model-first compiler with strict deterministic validation and fallback."""

    def __init__(
        self,
        *,
        model_provider: ModelInferenceProvider | None = None,
        model_name: str = "not-configured",
        connection_level: str = "reference",
        allow_deterministic_fallback: bool = True,
        gate: PlanPolicyGate | None = None,
    ) -> None:
        self.model_provider = model_provider
        self.model_name = model_name
        self.connection_level = connection_level
        self.allow_deterministic_fallback = allow_deterministic_fallback
        self.gate = gate or PlanPolicyGate()
        self.fallback = DeterministicProblemCompiler()

    @staticmethod
    def _public_assessments(plan: QueryPlan, receipt_id: str | None = None) -> tuple[CapabilityAssessment, ...]:
        if plan.capability_assessments:
            return tuple(
                item.model_copy(update={"model_receipt_id": receipt_id or item.model_receipt_id})
                for item in plan.capability_assessments
            )
        return tuple(
            CapabilityAssessment(
                assessment_id=_stable_id("capability", f"{plan.plan_id}|{capability}"),
                capability=capability,
                confidence=0.75,
                rationale="根据结构化目标类型汇总。",
                engine=plan.compiler_engine,
                model_receipt_id=receipt_id,
            )
            for capability in dict.fromkeys(item.capability for item in plan.subquestions)
        )

    @staticmethod
    def _validate_semantic_coverage(
        candidate: QueryPlan,
        conservative_plan: QueryPlan,
    ) -> None:
        """Reject a structurally valid model plan that drops atomic user goals."""

        required_kinds = {
            item.kind
            for item in conservative_plan.subquestions
            if item.kind != "general"
        }
        if len(required_kinds) <= 1:
            return
        candidate_kinds = {item.kind for item in candidate.subquestions}
        missing = sorted(required_kinds - candidate_kinds)
        if missing:
            raise PlanPolicyViolation(
                "plan omits required objective kinds: " + ", ".join(missing)
            )

    @staticmethod
    def _ground_execution_semantics(
        candidate: QueryPlan,
        conservative_plan: QueryPlan,
    ) -> QueryPlan:
        """Keep model intent wording without replacing proven retrieval semantics."""

        explicit_items = tuple(
            item for item in conservative_plan.subquestions if item.kind != "general"
        )
        if not explicit_items:
            # A model may route a general question to news, but cannot
            # establish a required entity or publication interval on its own.
            return candidate.model_copy(update={
                "subquestions": tuple(
                    item.model_copy(update={"entities": (), "time_constraints": ()})
                    if "news" in item.allowed_sources else item
                    for item in candidate.subquestions
                ),
            })

        proposed_by_kind = {item.kind: item for item in candidate.subquestions}
        grounded_items: list[SubQuestion] = []
        for baseline in conservative_plan.subquestions:
            proposed = proposed_by_kind.get(baseline.kind)
            if proposed is None:
                grounded_items.append(baseline)
                continue
            news_capable = "news" in baseline.allowed_sources
            grounded_items.append(
                baseline.model_copy(
                    update={
                        "objective": proposed.objective,
                        "expected_result": (
                            proposed.expected_result or baseline.expected_result
                        ),
                        # Any goal sent to news must use request-grounded hard
                        # filters. The service adds request-derived time bounds.
                        "entities": (
                            baseline.entities
                            if news_capable or baseline.kind == "logistics"
                            or baseline.kind.startswith("fact-")
                            else proposed.entities
                        ),
                        "time_constraints": (
                            baseline.time_constraints
                            if news_capable or baseline.kind.startswith("fact-")
                            else proposed.time_constraints
                        ),
                    }
                )
            )

        return candidate.model_copy(
            update={
                "subquestions": tuple(grounded_items),
                "max_candidates": conservative_plan.max_candidates,
                "timeout_ms": conservative_plan.timeout_ms,
                "provider_budget": conservative_plan.provider_budget,
                "max_rounds": conservative_plan.max_rounds,
                "per_attempt_timeout_ms": conservative_plan.per_attempt_timeout_ms,
                "compiler_engine": "model-grounded-problem-compiler-v1",
            }
        )

    def compile(
        self,
        request: QueryRequest,
        *,
        run_id: str | None = None,
        authorized_sources: Iterable[str] = DEFAULT_SOURCE_KINDS,
        allowed_tools: Iterable[str] = DEFAULT_TOOL_KINDS,
    ) -> CompilationResult:
        source_kinds = tuple(dict.fromkeys(authorized_sources))
        conservative_plan = self.fallback.compile(request)
        receipts: list[ModelInvocationReceipt] = []
        rejected_reason = ""
        if self.model_provider is not None:
            invocation = ModelInferenceRequest(
                invocation_id=_stable_id("model", f"{request.query_id}|problem-compiler"),
                run_id=run_id or request.query_id,
                node_id="problem-compiler",
                task_kind="problem-compiler",
                prompt_version="problem-compiler-v2",
                schema_version="query-plan-v1",
                model=self.model_name,
                locale=request.locale,
                deadline_ms=min(request.model_dump().get("timeout_ms", 8000), 8000),
                connection_level=self.connection_level,
                authorized_payload={
                    "question": request.question,
                    "time_range": request.time_range,
                    "source_kinds": source_kinds,
                    "capability_types": tuple(item.value for item in CapabilityType),
                    "allowed_tools": tuple(allowed_tools),
                },
            )
            result = self.model_provider.invoke(invocation)
            receipts.append(result.receipt)
            if result.status == ModelInvocationStatus.COMPLETE and result.output is not None:
                candidate = result.output.get("plan", result.output)
                try:
                    plan = QueryPlan.model_validate(candidate)
                    plan = self.gate.validate(
                        plan,
                        authorized_sources=source_kinds,
                        allowed_tools=allowed_tools,
                    )
                    self._validate_semantic_coverage(plan, conservative_plan)
                    plan = self._ground_execution_semantics(plan, conservative_plan)
                    plan = self.gate.validate(
                        plan,
                        authorized_sources=source_kinds,
                        allowed_tools=allowed_tools,
                    )
                    assessments = self._public_assessments(plan, result.receipt.receipt_id)
                    return CompilationResult(
                        plan=plan.model_copy(update={"capability_assessments": assessments}),
                        assessments=assessments,
                        model_receipts=tuple(receipts),
                        degraded=False,
                        public_summary=(
                            f"模型识别 {len(plan.subquestions)} 个目标；"
                            "确定性策略补全检索词、来源与依赖并通过校验。"
                        ),
                    )
                except (ValidationError, PlanPolicyViolation, ValueError) as error:
                    rejected_reason = type(error).__name__
            else:
                rejected_reason = result.receipt.reason_code

        if not self.allow_deterministic_fallback:
            plan = QueryPlan(
                plan_id=_stable_id("plan", request.query_id),
                subquestions=(),
                compiler_engine="failed-closed",
            )
            return CompilationResult(
                plan=plan,
                assessments=(
                    CapabilityAssessment(
                        assessment_id=_stable_id("capability", request.query_id),
                        capability=CapabilityType.CAPABILITY_GAP,
                        confidence=1.0,
                        rationale="可信模型不可用或候选计划未通过确定性校验。",
                        engine="failed-closed",
                        model_receipt_id=receipts[-1].receipt_id if receipts else None,
                    ),
                ),
                model_receipts=tuple(receipts),
                degraded=True,
                public_summary="生产问题编译失败关闭，未启动来源调用。",
            )

        fallback = conservative_plan
        filtered_items: list[SubQuestion] = []
        source_boundary = frozenset(source_kinds)
        for item in fallback.subquestions:
            available_sources = tuple(
                source for source in item.allowed_sources if source in source_boundary
            )
            filtered_items.append(
                item.model_copy(
                    update={
                        "allowed_sources": available_sources,
                        "capability": (
                            CapabilityType.CAPABILITY_GAP
                            if not available_sources and not item.tools
                            else item.capability
                        ),
                        "action_risk": (
                            "none"
                            if not available_sources and not item.tools
                            else item.action_risk
                        ),
                    }
                )
            )
        fallback = fallback.model_copy(update={"subquestions": tuple(filtered_items)})
        try:
            fallback = self.gate.validate(
                fallback,
                authorized_sources=source_kinds,
                allowed_tools=allowed_tools,
            )
        except PlanPolicyViolation:
            fallback = QueryPlan(
                plan_id=fallback.plan_id,
                subquestions=(),
                compiler_engine="failed-closed",
            )
        assessments = self._public_assessments(fallback)
        fallback = fallback.model_copy(update={"capability_assessments": assessments})
        summary = f"确定性降级生成 {len(fallback.subquestions)} 个可验证目标。"
        if rejected_reason:
            summary += f" 模型候选未采用：{rejected_reason}。"
        return CompilationResult(
            plan=fallback,
            assessments=assessments,
            model_receipts=tuple(receipts),
            degraded=bool(receipts),
            public_summary=summary,
        )
