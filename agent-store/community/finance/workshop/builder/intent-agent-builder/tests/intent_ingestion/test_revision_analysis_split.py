"""分析/执行分离翻译层的确定性约束单元测试。"""

from __future__ import annotations

import pytest

from intent_ingestion.feedback import FindingFeedback
from intent_ingestion.intelligence.openjiuwen_model import (
    _analyses_schema_error,
    _translate_analyses,
)
from intent_ingestion.models import IntentRecord


def _rows():
    return (
        IntentRecord("信用卡", "信用卡服务", "信用卡"),
        IntentRecord("理财", "理财服务", "理财"),
        IntentRecord("基金", "基金服务", "基金"),
    )


def _finding(index: int, *locations: str) -> FindingFeedback:
    return FindingFeedback(
        finding_id=f"semantic-{index:016x}",
        finding_kind="description_boundary_overlap",
        status="conflict",
        affected_intents=locations,
        locations=tuple(locations),
        evidence=("描述边界重叠",),
        reason="边界重叠",
        suggestion=None,
        user_action_required="已确认，可生成修订草案",
    )


def test_translate_replaces_name_and_description() -> None:
    rows = _rows()
    finding = _finding(1, "信用卡", "理财")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡首页",
                "new_description": "信用卡首页入口；不含分期",
                "reason": "与根层同名，追加限定词消歧",
            },
        ),
    )

    assert len(changes) == 1
    change = changes[0]
    assert change.finding_id == finding.finding_id
    assert change.action == "replace"
    assert change.before == rows[0]
    assert change.after is not None
    assert change.after.intent_name == "信用卡首页"
    assert change.after.layer == "信用卡"
    assert change.reason == "与根层同名，追加限定词消歧"


def test_translate_remove_binds_only_after_field() -> None:
    rows = _rows()
    finding = _finding(1, "理财")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "理财",
                "action": "remove",
                "new_intent_name": "",
                "new_description": "",
                "reason": "冗余入口，覆盖面被信用卡行包含",
            },
        ),
    )

    assert len(changes) == 1
    change = changes[0]
    assert change.action == "remove"
    assert change.after is None
    assert change.before == rows[1]


def test_translate_prefers_unaddressed_finding_on_shared_row() -> None:
    """歧义消歧：中间行被两条 finding 覆盖时优先绑定未寻址的一条。

    f0=（信用卡，理财）、f1=（理财，基金）：先翻译「信用卡」绑定 f0，
    再翻译「理财」时 f0 已寻址，必须绑定 f1，两条 finding 均有 change。
    """
    rows = _rows()
    findings = (_finding(0, "信用卡", "理财"), _finding(1, "理财", "基金"))

    changes = _translate_analyses(
        rows,
        findings,
        (
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡首页",
                "new_description": "rows0",
                "reason": "消歧",
            },
            {
                "target_layer": "理财",
                "action": "replace",
                "new_intent_name": "理财首页",
                "new_description": "rows1",
                "reason": "消歧",
            },
        ),
    )

    assert [change.finding_id for change in changes] == [
        findings[0].finding_id,
        findings[1].finding_id,
    ]


def test_translate_drops_missing_target_and_keeps_valid() -> None:
    """目标行不存在/无覆盖 finding/未知 action 的项丢弃，有效项保留。"""
    rows = _rows()
    finding = _finding(1, "信用卡")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "不存在的行",
                "action": "replace",
                "new_intent_name": "x",
                "new_description": "y",
                "reason": "目标行不存在",
            },
            {
                "target_layer": "基金",
                "action": "replace",
                "new_intent_name": "x",
                "new_description": "y",
                "reason": "行不在任何 finding 的 locations 内",
            },
            {
                "target_layer": "信用卡",
                "action": "merge",
                "new_intent_name": "x",
                "new_description": "y",
                "reason": "未知 action",
            },
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡首页",
                "new_description": "y",
                "reason": "唯一有效项",
            },
        ),
    )

    assert len(changes) == 1
    assert changes[0].after is not None
    assert changes[0].after.intent_name == "信用卡首页"


def test_translate_drops_noop_and_enforces_row_single_write() -> None:
    rows = _rows()
    finding = _finding(1, "信用卡")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡",
                "new_description": "信用卡服务",
                "reason": "与当前完全相同，被丢弃且不认领该行",
            },
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡首页",
                "new_description": "y",
                "reason": "无效果项之后的有效分析",
            },
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡客服",
                "new_description": "z",
                "reason": "该行已被前一条有效分析认领，行单写丢弃",
            },
        ),
    )

    assert len(changes) == 1
    assert changes[0].after is not None
    assert changes[0].after.intent_name == "信用卡首页"


def test_translate_returns_empty_when_all_dropped() -> None:
    rows = _rows()
    finding = _finding(1, "信用卡")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {"target_layer": "不存在", "action": "replace", "reason": "x"},
            {},
        ),
    )

    assert changes == ()


def test_analyses_schema_error_messages() -> None:
    assert _analyses_schema_error({"changes": []}) == ("revision analyses must be a list")
    assert _analyses_schema_error({"analyses": ["x"]}) == ("every analysis item must be an object")
    assert _analyses_schema_error({"analyses": []}) is None


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("target_layer", None),
        ("action", 1),
        ("new_intent_name", 1),
        ("new_intent_name", {"name": "信用卡"}),
        ("new_intent_name", ["信用卡"]),
        ("new_description", 1),
        ("new_description", {"text": "信用卡服务"}),
        ("new_description", ["信用卡服务"]),
        ("reason", 1),
        ("reason", {"text": "消歧"}),
        ("reason", ["消歧"]),
    ],
)
def test_analyses_schema_rejects_non_string_text_fields(
    field: str,
    value: object,
) -> None:
    analysis = {
        "target_layer": "信用卡",
        "action": "replace",
        "new_intent_name": "信用卡服务",
        "new_description": "信用卡专属服务",
        "reason": "消歧",
    }
    analysis[field] = value

    error = _analyses_schema_error({"analyses": [analysis]})

    assert error == f"analysis item 0 field {field} must be a string" + (
        " or null" if field in {"new_intent_name", "new_description", "reason"} else ""
    )


def test_translate_treats_nullable_optional_fields_as_omitted() -> None:
    rows = _rows()
    finding = _finding(1, "信用卡")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": None,
                "new_description": "信用卡专属服务",
                "reason": None,
            },
        ),
    )

    assert len(changes) == 1
    assert changes[0].after is not None
    assert changes[0].after.intent_name == "信用卡"
    assert changes[0].after.intent_description == "信用卡专属服务"
    assert changes[0].reason == "语义消歧"


@pytest.mark.parametrize(
    ("field", "value", "drop_reason"),
    [
        ("target_layer", None, "target_layer must be a string"),
        ("action", [], "action must be a string"),
        ("new_intent_name", 123, "new_intent_name must be a string or null"),
        (
            "new_description",
            {"text": "x"},
            "new_description must be a string or null",
        ),
        ("reason", ["x"], "reason must be a string or null"),
    ],
)
def test_translate_drops_non_string_text_fields_for_direct_callers(
    field: str,
    value: object,
    drop_reason: str,
) -> None:
    rows = _rows()
    finding = _finding(1, "信用卡")
    analysis = {
        "target_layer": "信用卡",
        "action": "replace",
        "new_intent_name": "信用卡服务",
        "new_description": "信用卡专属服务",
        "reason": "消歧",
    }
    analysis[field] = value
    dropped: dict[str, int] = {}

    changes = _translate_analyses(rows, (finding,), (analysis,), dropped)

    assert changes == ()
    assert dropped == {drop_reason: 1}


def test_translate_rejects_missing_fields_for_replace() -> None:
    """replace 分析缺新值字段时回落原值，若整行无差异则丢弃。"""
    rows = _rows()
    finding = _finding(1, "信用卡")

    changes = _translate_analyses(
        rows,
        (finding,),
        ({"target_layer": "信用卡", "action": "replace", "reason": "缺新值"},),
    )

    assert changes == ()


def test_translate_drops_remove_of_layer_with_children() -> None:
    """删除仍有子行的层会产生 missing_parent，翻译层拦截该分析项。"""
    rows = (
        IntentRecord("财富管理", "财富管理服务", "财富管理"),
        IntentRecord("理财", "理财服务", "财富管理.理财"),
        IntentRecord("基金", "基金服务", "基金"),
    )
    finding = _finding(1, "财富管理", "基金")

    dropped: dict[str, int] = {}
    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "财富管理",
                "action": "remove",
                "reason": "父行与子行边界重叠",
            },
            {
                "target_layer": "基金",
                "action": "replace",
                "new_intent_name": "基金",
                "new_description": "基金申购与赎回；不含理财持仓",
                "reason": "唯一有效项",
            },
        ),
        dropped,
    )

    assert len(changes) == 1
    assert changes[0].before.layer == "基金"
    assert dropped == {"target layer has child rows and cannot be removed": 1}


def test_translate_drops_rename_colliding_with_existing_name() -> None:
    """结构复验按 name 唯一判定，改名撞已有 Intent 名的分析项被拦截。"""
    rows = _rows()
    finding = _finding(1, "信用卡", "理财")

    dropped: dict[str, int] = {}
    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "理财",
                "new_description": "x",
                "reason": "撞上已有行名",
            },
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡首页",
                "new_description": "y",
                "reason": "唯一新名",
            },
        ),
        dropped,
    )

    assert len(changes) == 1
    assert changes[0].after is not None
    assert changes[0].after.intent_name == "信用卡首页"
    assert dropped == {"new intent name already exists in the catalog": 1}


def test_translate_dropped_out_reports_all_reasons() -> None:
    rows = _rows()
    finding = _finding(1, "信用卡")

    dropped: dict[str, int] = {}
    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {"target_layer": "不存在", "action": "replace", "reason": "x"},
            {
                "target_layer": "基金",
                "action": "replace",
                "new_intent_name": "x",
                "new_description": "y",
                "reason": "无覆盖 finding",
            },
            {"target_layer": "信用卡", "action": "merge", "reason": "未知"},
        ),
        dropped,
    )

    assert changes == ()
    assert dropped == {
        "unknown target_layer": 1,
        "no covering finding": 1,
        "unknown action": 1,
    }


@pytest.mark.parametrize("layer", ["", "   "])
def test_translate_drops_blank_target_layer(layer: str) -> None:
    rows = _rows()
    finding = _finding(1, "信用卡")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": layer,
                "action": "replace",
                "new_intent_name": "x",
                "new_description": "y",
                "reason": "空目标",
            },
        ),
    )

    assert changes == ()


def test_rename_frees_old_name_within_batch() -> None:
    """批内改名释放的旧名应可被后续分析复用（此前被一次性拉黑误丢）。"""
    rows = (
        IntentRecord("信用卡", "信用卡服务", "信用卡"),
        IntentRecord("信用卡分期", "信用卡分期服务", "信用卡.分期"),
    )
    finding = _finding(1, "信用卡", "信用卡.分期")

    changes = _translate_analyses(
        rows,
        (finding,),
        (
            {
                "target_layer": "信用卡",
                "action": "replace",
                "new_intent_name": "信用卡首页",
                "new_description": "信用卡首页入口；不含分期",
                "reason": "为分期行让出基础名",
            },
            {
                "target_layer": "信用卡.分期",
                "action": "replace",
                "new_intent_name": "信用卡",
                "new_description": "信用卡主体服务（含分期）",
                "reason": "分期行升级为基础信用卡行",
            },
        ),
    )

    assert [c.before.layer for c in changes] == ["信用卡", "信用卡.分期"]
    assert changes[1].after is not None
    assert changes[1].after.intent_name == "信用卡"
