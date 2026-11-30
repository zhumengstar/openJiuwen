# coding: utf-8

"""对外形态的契约锁：期望值从冻结清单**导入**，不在判据里抄写。

## 这一层拦的是哪一类错

设计文档写错对外形态时，四道门禁都发现不了——它们检的是形式（路径真实、行号有效、
分层方向、交付合规），而写错形态在形式上完全合规。本项目实证过一次：一份详设把
**进队列的中间事件**当成对外报文写进「对外兼容面，字段逐字锁定」，六道自检全过。

文档层的守门器（`tools/contract_source_guard.py`）拦的是「取证方式不对」；
本层拦的是「形态本身不对」——**产出的东西与冻结清单不符即红**，与文档怎么写无关。

## 期望值为什么必须导入

判据的期望值若在判据里抄一遍，就和被测代码一样是「我写的」——存量冻结清单变了，
判据不会知道，两边一起漂。故本组判据的期望值全部来自 `frozen_contract_facts`，
而那份抄件又有一条判据与转录件比对（`test_mirror_matches_the_transcript_frozen_facts`），
转录件与存量代码的一致由快照判据守；转录件与这两类判据都不随本仓交付（2026-10-26 迁出）。

**链条是：存量代码 → 转录件 → 抄件 → 判据期望值 → 我方产出。** 任何一环断了都有一条判据转红。

## 缺口在这里是 xfail，不是文档里的一行字

未实现的对外形态用 `xfail(strict=True)` 锁住：**没实现时它是已知失败（可见）；
一旦实现就变成意外通过（strict 下报错），提醒来把标记摘掉**。
登记在文档里的缺口没人会回头看，登记在判据里的每次跑都会露面。
"""

from __future__ import annotations

from agent_runtime.adapters.inbound.rest.projection import to_agent_envelope
from agent_runtime.tests import frozen_contract_facts as mirror


def test_mirror_declares_every_constant_it_holds() -> None:
    """抄件的比对面 `MIRRORED` 必须等于它定义的全部大写常量——不许自报。

    检察官 2026-08-26 实测：改一条常量并把它从 `MIRRORED` 摘掉，原判据 6 passed、门禁仍绿。
    比对面由被比对方自己声明，等于没有比对面。**这条判据能失败**：从 `MIRRORED` 摘掉任一常量即红。
    """
    declared = set(mirror.MIRRORED)

    def _is_frozen_constant(name: str, value: object) -> bool:
        # 比对面本身与转录件路径不是冻结事实
        if name in ("MIRRORED", "FROZEN_SOURCE") or name.startswith("_"):
            return False
        return name.isupper() and not callable(value)

    defined = {name for name, value in vars(mirror).items() if _is_frozen_constant(name, value)}
    assert declared == defined, {
        "抄件里有、比对面没列": sorted(defined - declared),
        "比对面列了、抄件里没有": sorted(declared - defined),
    }


# ── 我方产出对齐冻结形态 ────────────────────────────────────


def _envelope(**overrides):
    base = dict(
        event_type="thought",
        content="内容",
        data={},
        agent_id="ag",
        conversation_id="conv",
        elapsed=0.5,
    )
    base.update(overrides)
    return to_agent_envelope(**base)


def test_outer_envelope_field_order_matches_frozen() -> None:
    """外层字段**顺序**与冻结清单一致。

    顺序即序列化输出顺序，属逐字节兼容面——顺序变了，按位置解析的存量客户端就读错。

    **这条判据能失败**：调换投射件里任意两个字段的写入顺序即红。
    """
    assert tuple(_envelope().keys()) == mirror.AGENT_EVENT_FIELDS


def test_custom_rsp_data_field_order_matches_frozen() -> None:
    """`custom_rsp_data` 字段顺序与冻结清单一致。

    **这条判据能失败**：调换内层任意两个字段的写入顺序即红。
    """
    crd = _envelope()["custom_rsp_data"]
    assert tuple(crd.keys()) == mirror.AGENT_CUSTOM_RSP_DATA_FIELDS


def test_display_appended_only_when_given() -> None:
    """`display` 仅在显式传入时追加，且**位置在 plugin 之后**。

    不传时不得出现该键——多一个键即破坏字段集相等的比对。

    **这条判据能失败**：改成恒定追加即红；追加到别的位置也红。
    """
    without = _envelope()["custom_rsp_data"]
    assert mirror.AGENT_OPTIONAL_DISPLAY_FIELD not in without

    with_display = _envelope(display=True)["custom_rsp_data"]
    expected = mirror.AGENT_CUSTOM_RSP_DATA_FIELDS + (mirror.AGENT_OPTIONAL_DISPLAY_FIELD,)
    assert tuple(with_display.keys()) == expected


def test_error_frame_keeps_the_same_outer_shape() -> None:
    """错误帧走的仍是**智能体信封**，不是错误信封。

    存量把 `error`／`interrupt` 归一为 `interrupt_start` 帧（智能体信封，
    `success` 分别为假／真）。若误用六字段错误信封，字段集与键序都不同。

    **这条判据能失败**：把错误帧改成走错误信封即红。
    """
    frame = _envelope(success=False, error="炸了")
    assert tuple(frame.keys()) == mirror.AGENT_EVENT_FIELDS
    assert frame["success"] is False
    assert frame["error"] == "炸了"
    assert tuple(frame.keys()) != mirror.ERROR_ENVELOPE_FIELDS


# ── 缺口：未实现的对外形态 ──────────────────────────────────


def test_sub_task_projection_exists() -> None:
    """子任务事件的投射件产出四键 `custom_rsp_data`，内层生命周期帧原样透传。

    这条曾以预期失败挂着，用来让「投射链路零实现」这个缺口每次跑判据都露面；
    链路建成后它转为意外通过并报错，提醒摘掉标记——**缺口的闭环由判据自己宣告**。
    """
    from agent_runtime.adapters.inbound.rest import projection

    to_sub_task = getattr(projection, "to_sub_task_envelope", None)
    assert to_sub_task is not None, "子任务投射件不存在"

    frame = to_sub_task(
        sub_task_path=["A"],
        node_kind="agent",
        inner={"event": "node_start", "entity_name": "A"},
        agent_id="ag",
        conversation_id="conv",
        elapsed=0.5,
    )
    assert tuple(frame.keys()) == mirror.SUB_TASK_EVENT_FIELDS
    crd = frame["custom_rsp_data"]
    assert tuple(crd.keys()) == mirror.SUB_TASK_CUSTOM_RSP_DATA_FIELDS
    assert crd["event"] == mirror.SUB_TASK_EVENT_TYPE
    # 生命周期帧原样透传：键集合不变（键序与数值类型不锁，见 §2.3.2 实测结论）
    assert set(crd["data"]) == {"event", "entity_name"}
