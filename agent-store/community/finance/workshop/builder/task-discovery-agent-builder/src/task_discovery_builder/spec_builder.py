"""C1 规格构建组件：把业务方材料映射为"五块齐备的标准需求规格"。

三层取值策略（与 L2/L1 语义一致）：

1. 材料显式给定 —— 一律优先；
2. 默认值登记表命中 —— 自动采用并在输出中标注 ``origin: "default"``；
3. 结构化反问 —— 既无显式值也无默认值时聚合进 ``open_questions``，
   此时不出半成品规格（``status: needs_input``）。

首期默认值仅服务于读取与呈现侧；任何创建/排期类语义不在登记范围。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

ORIGIN_EXPLICIT = "explicit"
ORIGIN_DEFAULT = "default"

BLOCK_QUESTION_FORMS = "question_forms"
BLOCK_ANSWER_ELEMENTS = "answer_elements"
BLOCK_TIME_GLOSSARY = "time_glossary"
BLOCK_DATA_SCOPE = "data_scope"
BLOCK_ACCEPTANCE = "acceptance"

ANSWER_FOUR_ELEMENTS = ["时间", "事项摘要", "来源类型", "来源定位"]

#: 默认值登记表。新条目须写明来源与理由；开放集，随 Feature 演进登记。
DEFAULT_REGISTRY: dict[str, dict[str, Any]] = {
    "data_domains": {
        "value": ["schedule", "meeting", "todo", "oa_message", "email"],
        "source": "L0 个人事务线首期范围（2026-08-27）：五类个人事务数据域全量",
    },
    "data_scope": {
        "value": "personal",
        "source": "FEAT-001 仅落地个人范围（2026-08-27）",
    },
    "time_word.today": {
        "value": {
            "mode": "fixed_day",
            "days": 1,
            "label": "当日",
            "aliases": ["今天", "今日"],
        },
        "source": "L1 时间口径表缺省行（2026-08-27）",
    },
    "time_word.recent": {
        "value": {
            "mode": "rolling_days",
            "days": 7,
            "label": "未来 7 天",
            "aliases": ["近期"],
        },
        "source": "L1 时间口径表缺省行（2026-08-27）",
    },
    "item_time_missing_rendering": {
        "value": "标注\"未定时\"并归入所属日期区间展示，不虚构精确时间",
        "source": "需求提出方确认的证据可溯原则（2026-08-27）；"
        "创建/排期类默认值不属于本 Feature",
    },
}


@dataclass(frozen=True)
class FieldResolution:
    """单字段的三层取值结果。"""

    block: str
    key: str
    value: Any
    origin: str
    source_note: str = ""

    def rendered(self) -> dict[str, Any]:
        out: dict[str, Any] = {"value": self.value, "origin": self.origin}
        if self.origin == ORIGIN_DEFAULT and self.source_note:
            out["default_source"] = self.source_note
        return out


@dataclass
class SpecBuildResult:
    status: str
    spec: dict[str, Any] = field(default_factory=dict)
    open_questions: list[dict[str, str]] = field(default_factory=list)


def _question(block: str, key: str, reason: str) -> dict[str, str]:
    return {"block": block, "key": key, "reason": reason}


def _explicit_or_default(
    material: dict[str, Any],
    block: str,
    key: str,
    registry_key: str,
    open_questions: list[dict[str, str]],
    required_in_material: bool,
) -> FieldResolution | None:
    """按"显式值 > 默认值 > 反问"解析一个字段。

    ``required_in_material=False`` 表示结构允许缺省：无显式值时落到默认层，
    若默认层也无则给空值并标 default（视为登记为空的结构缺省），不反问。
    """

    raw_value = material.get(key)
    if raw_value not in (None, "", []):
        return FieldResolution(
            block=block,
            key=key,
            value=raw_value,
            origin=ORIGIN_EXPLICIT,
            source_note="业务方材料",
        )
    entry = DEFAULT_REGISTRY.get(registry_key)
    if entry is not None:
        return FieldResolution(
            block=block,
            key=key,
            value=entry["value"],
            origin=ORIGIN_DEFAULT,
            source_note=str(entry["source"]),
        )
    if required_in_material:
        open_questions.append(
            _question(
                block,
                key,
                "材料未提供且无已登记默认值；请补充后重试（不会静默假设）",
            )
        )
        return None
    # 结构性可省字段：保持占位但不阻塞
    return None


def _normalize_time_entry(value: Any) -> dict[str, Any] | None:
    """时间口径条目规范化：仅接受结构化对象或可识别的历史字面量。

    返回 None 表示无法解析——该词将触发结构化反问，而不是静默假设。
    ``aliases``（问题表面词列表）可选透传，供 C4 运行时动态匹配。
    """

    if isinstance(value, dict):
        mode = value.get("mode")
        label = str(value.get("label", "")).strip()
        aliases = value.get("aliases")
        alias_list = (
            [str(a) for a in aliases if str(a).strip()] if isinstance(aliases, list) else []
        )
        offset = value.get("start_offset_days", 0)
        offset = int(offset) if isinstance(offset, int) and offset >= 0 else 0

        def _out(mode_: str, days_: int) -> dict[str, Any]:
            out: dict[str, Any] = {"mode": mode_, "days": days_, "label": label}
            if offset:
                out["start_offset_days"] = offset
            if alias_list:
                out["aliases"] = alias_list
            return out

        if mode == "fixed_day" and label:
            return _out("fixed_day", 1)
        if mode == "rolling_days" and label:
            days = value.get("days")
            if isinstance(days, int) and days >= 1:
                return _out("rolling_days", days)
        return None
    if isinstance(value, str):
        # 历史纯文本形态：仅识别缺省表曾用文案，其余视为不可解析
        if value.startswith("当日"):
            return {"mode": "fixed_day", "days": 1, "label": value}
        if value.startswith("未来 ") and value.endswith(" 天"):
            try:
                return {"mode": "rolling_days", "days": int(value[2:-3]), "label": value}
            except ValueError:
                return None
    return None


def build_spec(material: dict[str, Any]) -> SpecBuildResult:
    """把原始材料装配成标准需求规格。

    任一"必须由业务方明确"的字段走完三层仍无取值时，结果状态为
    ``needs_input`` 并携带聚合反问清单，不产出半成品规格。
    """

    open_questions: list[dict[str, str]] = []
    resolved_fields: list[FieldResolution] = []

    answerable = _explicit_or_default(
        material, BLOCK_QUESTION_FORMS, "answerable", "", open_questions, True
    )
    if answerable is not None:
        resolved_fields.append(answerable)

    excluded = material.get("excluded_questions")
    question_forms_value: dict[str, Any] = {
        "answerable": answerable.value if answerable else [],
    }
    if excluded in (None, [], ""):
        question_forms_value["excluded"] = []
        question_forms_value["excluded_origin"] = ORIGIN_DEFAULT
    else:
        question_forms_value["excluded"] = excluded
        question_forms_value["excluded_origin"] = ORIGIN_EXPLICIT

    acceptance_ref = _explicit_or_default(
        material, BLOCK_ACCEPTANCE, "acceptance_ref", "", open_questions, True
    )

    if open_questions:
        return SpecBuildResult(status="needs_input", open_questions=open_questions)

    data_domains = _explicit_or_default(
        material, BLOCK_DATA_SCOPE, "data_domains", "data_domains", open_questions, False
    )
    if data_domains is None:
        raise RuntimeError("data domain defaults are not configured")
    data_scope = _explicit_or_default(
        material, BLOCK_DATA_SCOPE, "scope", "data_scope", open_questions, False
    )
    if data_scope is None:
        raise RuntimeError("data scope defaults are not configured")

    time_material: dict[str, Any] = dict(material.get("time_glossary") or {})
    glossary_fields: dict[str, dict[str, Any]] = {}

    def _set_word(word_key: str, entry: dict[str, Any], origin: str) -> None:
        out = dict(entry)
        out["origin"] = origin
        if origin == ORIGIN_DEFAULT:
            out["default_source"] = str(
                DEFAULT_REGISTRY[f"time_word.{word_key}"]["source"]
            ) if f"time_word.{word_key}" in DEFAULT_REGISTRY else "登记表外缺省"
        glossary_fields[word_key] = out

    for word_key, raw_value in time_material.items():
        normalized = _normalize_time_entry(raw_value)
        if normalized is None:
            open_questions.append(
                _question(
                    BLOCK_TIME_GLOSSARY,
                    word_key,
                    f"时间口径不可解析：{raw_value!r}；"
                    "请提供 {mode, days, label} 结构化口径",
                )
            )
            continue
        _set_word(str(word_key), normalized, ORIGIN_EXPLICIT)

    for word_key in ("today", "recent"):
        if word_key in glossary_fields:
            continue
        if f"time_word.{word_key}" not in DEFAULT_REGISTRY:
            continue
        entry = DEFAULT_REGISTRY[f"time_word.{word_key}"]
        _set_word(word_key, dict(entry["value"]), ORIGIN_DEFAULT)

    if open_questions:
        # 时间口径等延迟解析项的全部反问在此统一收口
        return SpecBuildResult(status="needs_input", open_questions=open_questions)

    untimed_entry = DEFAULT_REGISTRY["item_time_missing_rendering"]

    spec: dict[str, Any] = {
        BLOCK_QUESTION_FORMS: question_forms_value,
        BLOCK_ANSWER_ELEMENTS: {
            "elements": ANSWER_FOUR_ELEMENTS,
            "untimed_rendering": {
                "value": untimed_entry["value"],
                "origin": ORIGIN_DEFAULT,
                "default_source": str(untimed_entry["source"]),
            },
        },
        BLOCK_TIME_GLOSSARY: glossary_fields,
        BLOCK_DATA_SCOPE: {
            "data_domains": data_domains.rendered(),
            "scope": data_scope.rendered(),
        },
        BLOCK_ACCEPTANCE: {"acceptance_ref": acceptance_ref.rendered()},
    }
    for f in resolved_fields + [data_domains, data_scope]:
        spec[f.block][f.key] = f.rendered()

    return SpecBuildResult(status="ok", spec=spec)


def build_spec_from_questions(
    answerable: list[str], acceptance_ref: str, **extra: Any
) -> SpecBuildResult:
    """便捷入口：常见的最小合法材料直接构参调用。"""

    material: dict[str, Any] = {
        "answerable": answerable,
        "acceptance_ref": acceptance_ref,
    }
    material.update(extra)
    return build_spec(material)
