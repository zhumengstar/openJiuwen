# coding: utf-8

"""配置加载器严格段机制的判据（Feat-DFX-003b §4.3.1）。

## 判什么

严格段：配置数据类声明无注解的类属性 ``strict_section = True``（不是配置字段），
加载器绑定该段时把未知键从「记告警、忽略」改为「抛 ``ConfigError``（消息含完整键
路径）」。未打标记的段行为不变（只告警）。严格性向下继承：一旦严格，其下嵌套数据
类与映射值内部的未知键同样失败。

本组用**本地数据类**钉住机制（不 import 护栏配置类——它们的数据类在 M2b 单独落
笔），并单列 ``Any`` 漏检对照格：字段注解为 ``Any`` 时值原样透传、不做未知键检查，
是严格段覆盖不到的盲区（故护栏配置字段必须声明到具体类型，不落到 ``Any``）。

## 期望值来源

加载器参考实现（func-037-hostingb 的 loader.py 严格段差分 A–E）与详设 §4.3.1；
「未知键即启动失败、消息含键路径」由详设给出，不由被测代码反推。
"""

from __future__ import annotations

import dataclasses
from typing import Optional

import pytest

from agent_runtime.bootstrap.config.loader import (
    STRICT_SECTION_ATTR,
    _bind,
)
from agent_runtime.bootstrap.errors import ConfigError


@dataclasses.dataclass
class InnerStrict:
    """自身打了严格段标记的嵌套模型。"""

    strict_section = True  # 无注解类属性：类级标记、非字段（item A）

    x: str = ""


@dataclasses.dataclass
class InnerPlain:
    """无标记的嵌套模型——严格性靠父段继承。"""

    x: str = ""


@dataclasses.dataclass
class StrictSection:
    """严格段：含一个自身严格、一个无标记的嵌套模型。"""

    strict_section = True

    name: str = ""
    inner: InnerStrict = dataclasses.field(default_factory=InnerStrict)
    plain_inner: InnerPlain = dataclasses.field(default_factory=InnerPlain)


@dataclasses.dataclass
class LooseSection:
    """非严格段：未知键只告警、不拒绝。"""

    name: str = ""


@dataclasses.dataclass
class AnyBlindSection:
    """严格段，但 ``bag`` 注解为 ``Any``——值的内部不做未知键检查（盲区对照格）。"""

    strict_section = True

    name: str = ""
    bag: object = None


@dataclasses.dataclass
class StrictListSection:
    """严格段，``items`` 是「无自身标记」模型列表——列表项严格性靠继承传播（item D）。"""

    strict_section = True

    name: str = ""
    items: list[InnerPlain] = dataclasses.field(default_factory=list)


@dataclasses.dataclass
class StrictMapSection:
    """严格段，``entries`` 的值是「无自身标记」模型——映射值严格性靠继承传播（item D）。"""

    strict_section = True

    name: str = ""
    entries: dict[str, InnerPlain] = dataclasses.field(default_factory=dict)


@dataclasses.dataclass
class StrictOptionalSection:
    """严格段，``maybe`` 是 ``Optional[无标记模型]``——内层严格性靠继承传播（item D）。"""

    strict_section = True

    name: str = ""
    maybe: Optional[InnerPlain] = None


# ── 机制基本行为 ──────────────────────────────────────────────


def test_strict_section_marker_is_a_class_attribute_not_a_field():
    # item A：标记是无注解类属性，不进 dataclasses.fields（不是配置字段）。
    assert "strict_section" not in {f.name for f in dataclasses.fields(StrictSection)}
    assert getattr(StrictSection, STRICT_SECTION_ATTR, False) is True
    assert not getattr(LooseSection, STRICT_SECTION_ATTR, False)


def test_strict_section_unknown_key_raises_with_key_path():
    data = {"name": "ok", "bogus": "x"}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictSection, data, path="guardrail")
    # 消息含完整键路径（段名.键名）与「严格段」字样。
    assert "guardrail.bogus" in str(exc.value)
    assert "严格段" in str(exc.value)


def test_loose_section_unknown_key_warns_not_raises():
    # 非严格段：未知键被忽略（只告警），绑定照常。
    inst = _bind(LooseSection, {"name": "ok", "bogus": "x"}, path="loose")
    assert inst.name == "ok"


def test_strict_section_no_unknown_ok():
    data = {"name": "ok", "inner": {"x": "y"}, "plain_inner": {"x": "z"}}
    inst = _bind(StrictSection, data, path="guardrail")
    assert inst.name == "ok"
    assert inst.inner.x == "y"
    assert inst.plain_inner.x == "z"


def test_strict_multiple_unknown_reports_first_sorted():
    # 同层多个未知键：按文本排序取第一个报（报告确定，修一个再报下一个）。
    data = {"name": "ok", "zebra": 1, "apple": 2}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictSection, data, path="guardrail")
    assert "guardrail.apple" in str(exc.value)
    # 其余未知键一并列出。
    assert "zebra" in str(exc.value)


# ── 严格性向下继承 ────────────────────────────────────────────


def test_strict_propagates_to_nested_plain_inner():
    # 父段严格 → 无标记的 plain_inner 也严格（继承）：其未知键失败。
    data = {"name": "ok", "plain_inner": {"x": "y", "bogus": "z"}}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictSection, data, path="guardrail")
    assert "plain_inner.bogus" in str(exc.value)


def test_nested_strict_model_unknown_key_raises():
    # 嵌套模型自身严格：其未知键失败。
    data = {"name": "ok", "inner": {"x": "y", "bogus": "z"}}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictSection, data, path="guardrail")
    assert "inner.bogus" in str(exc.value)


def test_explicit_strict_flag_makes_plain_model_strict():
    # 显式传 strict=True（模拟父段严格继承下来）：无自身标记的模型也严格——
    # 继承标志生效（strict = 继承 or 自身标记）。
    data = {"name": "ok", "bogus": "x"}
    with pytest.raises(ConfigError) as exc:
        _bind(LooseSection, data, path="loose", strict=True)
    assert "loose.bogus" in str(exc.value)


# ── Any 漏检对照格（严格段的盲区）──────────────────────────────


def test_any_typed_field_is_a_blind_spot():
    # ``bag`` 注解为 object/Any：值原样透传，内部的未知键不被检查——这是严格段覆盖
    # 不到的盲区。护栏配置字段因此必须声明到具体类型（list[str]/GuardrailRule/...），
    # 不落到 Any，否则严格段对它的值失明。
    data = {"name": "ok", "bag": {"known": 1, "bogus": 2}}
    inst = _bind(AnyBlindSection, data, path="guardrail")
    assert inst.bag == {"known": 1, "bogus": 2}  # bogus 未被拒——盲区证
    # 但严格段对声明字段仍生效：顶层未知键照样失败。
    with pytest.raises(ConfigError):
        _bind(AnyBlindSection, {"name": "ok", "bogus": "x"}, path="guardrail")


# ── item D 严格性随值下传：列表项／映射值／Optional 内层 ──────────


def test_strict_list_item_unknown_key_raises():
    # 列表项是无自身标记的 InnerPlain：严格性靠列表项分支传下来的 strict。
    # 列表分支丢 strict 时该项不严格、未知键不失败 → 本条转红。
    data = {"name": "ok", "items": [{"x": "y", "bogus": "z"}]}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictListSection, data, path="guardrail")
    assert "bogus" in str(exc.value)


def test_strict_mapping_value_unknown_key_raises():
    # 映射值是无自身标记的 InnerPlain：严格性靠 _coerce_mapping 的值分支传下来
    # （键不拿 strict、值拿）。映射值分支丢 strict 时该项不严格 → 本条转红。
    data = {"name": "ok", "entries": {"a": {"x": "y", "bogus": "z"}}}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictMapSection, data, path="guardrail")
    assert "bogus" in str(exc.value)


def test_strict_optional_inner_unknown_key_raises():
    # Optional[InnerPlain]：剥掉 None 后按 InnerPlain 转、传 strict。Optional 分支
    # 丢 strict 时内层不严格 → 本条转红。
    data = {"name": "ok", "maybe": {"x": "y", "bogus": "z"}}
    with pytest.raises(ConfigError) as exc:
        _bind(StrictOptionalSection, data, path="guardrail")
    assert "bogus" in str(exc.value)
