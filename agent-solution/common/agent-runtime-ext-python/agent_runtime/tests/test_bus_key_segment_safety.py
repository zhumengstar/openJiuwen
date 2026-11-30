# coding: utf-8

"""总线三个键的分段安全判据（对外兼容 · 状态外置）。

## 它锁的是什么

总线的三个 Redis 键都是 `前缀 + 租户 + ':' + 后段` 的形态：

| 键 | 形态 |
|---|---|
| 准入记录 | `runtime:bus:admission:{租户}:{幂等键}` |
| 投影记录 | `runtime:bus:projection:{租户}:{事件标识}` |
| 任务反向索引 | `runtime:bus:task-index:{租户}:{任务标识}` |

修前三处都把租户标识**原样 f-string 拼进键面，零形态约束**。租户含冒号时键面错位：
租户 `a:b` 与幂等键 `c` 拼出的键，与租户 `a`、幂等键 `b:c` 拼出的**完全相同**——
两个不同租户的记录落到同一个键上，一方的写入覆盖另一方的。

这不是理论风险：租户标识来自入站请求。

## 权威依据

`Technical-AF/docs/develop/02-features/FEAT-017-bus-event-subscription-consumption.md`
的租户隔离 MUST：「runtime 消费事件、创建 Task、查询 Task、取消 Task、订阅流和
发布响应事件时必须强制校验 `tenantId`；**禁止跨租户 fallback**」。
键面碰撞正是一种跨租户读写，且它不产生任何错误信号。

## 落地形态受对外兼容限制

需求原文写的是「不合格即拒」，那会**改变受理结果**——存量接受的请求不得在本版
变成拒绝，且我方已两次以同一理由裁定不在这层新增拒绝（空 query、请求体大小）。

故落地是**不改变受理结果的防护**：键构造侧编码 + 可观测告警。

## 为什么编码而不是删除或替换

编码可逆，排查时看得出原值。删除或换成别的字符会让两个不同的标识映射到同一个键——
那是把一种碰撞换成另一种。

**这组判据必须能红**（各条注有失败条件，均已实跑变异）。
"""
from __future__ import annotations

import logging

import pytest

from agent_runtime.adapters.outbound.bus.redis_admission import (
    admission_key_of,
    projection_key_of,
    task_index_key_of,
)
from agent_runtime.domain.bus.admission import AdmissionKey


def _admission(tenant: str, idem: str) -> str:
    return admission_key_of(AdmissionKey(tenant_id=tenant, idempotency_key=idem))


def test_a_separator_in_the_tenant_cannot_collide_with_another_tenant() -> None:
    """**含分段符的租户标识不与另一租户的键碰撞。**

    这是本条要消除的那个缺陷本身：修前两侧拼出的键逐字节相同。
    断言的是**两个键不相等**，不是「键里有租户标识」——后者在碰撞时同样成立。

    失败条件（实测）：去掉 `admission_key_of` 里对租户标识的 `_safe_segment` 调用，
    两个键相等，本条转红。
    """
    left = _admission("a:b", "c")
    right = _admission("a", "b:c")

    assert left != right, f"两个不同租户的键碰撞了：{left}"


@pytest.mark.parametrize(
    ("prefix", "build", "name"),
    [
        ("runtime:bus:admission:", lambda t: _admission(t, "idem"), "准入记录"),
        ("runtime:bus:projection:", lambda t: projection_key_of(t, "evt"), "投影记录"),
        ("runtime:bus:task-index:", lambda t: task_index_key_of(t, "task"), "任务反向索引"),
    ],
)
def test_every_key_keeps_the_tenant_in_exactly_one_segment(
    prefix: str, build, name: str  # noqa: ANN001
) -> None:
    """**三个键都把租户压在恰好一段里，段内无裸分段符。**

    这是键面**可解析性**的要求，与碰撞是两件事：任一侧防护就能消除跨段碰撞，
    但只有两侧都防护，按分段符切键面才切得对。运维工具、键扫描、
    以及将来任何按段解析键的东西都依赖这一点。

    逐个枚举而不是抽样：漏掉一个的后果与三个都不防一样。

    **前缀要逐个给**：三个键的前缀本身含分段符，用一个公共前缀去掉再切，
    切出来的是前缀的尾段而不是租户段——初版就这么写的，于是租户侧防护被拿掉时
    本条照样绿。变异实测抓出。

    失败条件（实测）：任一键的构造去掉租户侧的 `_safe_segment`，
    该参数化用例转红（另两个仍绿，故本条指得出是哪一个漏了）。
    """
    key = build("x:y")

    assert key.startswith(prefix), f"{name}的前缀变了：{key}"
    tenant_segment = key.removeprefix(prefix).split(":", 1)[0]
    assert ":" not in tenant_segment, f"{name}的租户段里仍有裸分段符：{tenant_segment}"
    assert tenant_segment == "x%3Ay", f"{name}的租户段编码不对：{tenant_segment}"


def test_the_trailing_segment_is_protected_too() -> None:
    """**后段同样压在一段里，不是只防租户。**

    幂等键、事件标识、任务标识同样来自外部。只防租户时，键面仍切不对——
    段数随入参而变，按段解析的一方拿到的东西取决于用户传了什么。

    **不比「两个键不等」**：任一侧防护就能让那两个键不等，
    那种断言在后段防护被拿掉时照样绿。变异实测抓出。

    失败条件（实测）：去掉 `admission_key_of` 里对幂等键的 `_safe_segment` 调用，
    键被切成四段而不是三段，本条转红。
    """
    key = _admission("t", "b:c").removeprefix("runtime:bus:admission:")

    assert key.count(":") == 1, f"后段未防护，键面多切出一段：{key}"
    assert key == "t:b%3Ac", f"后段编码不对：{key}"


def test_normal_identifiers_are_unchanged() -> None:
    """**不含分段符的标识零变化。**

    防护不得改变正常路径的键面——改了等于把已落盘的数据全部读不回来。

    失败条件（实测）：把 `_safe_segment` 改成无条件编码（去掉 `if` 判定），
    正常标识也被处理，键面变化，本条转红。
    """
    assert _admission("t-1", "k-1") == "runtime:bus:admission:t-1:k-1"
    assert projection_key_of("t-1", "e-1") == "runtime:bus:projection:t-1:e-1"
    assert task_index_key_of("t-1", "task-1") == "runtime:bus:task-index:t-1:task-1"


def test_the_encoding_is_reversible() -> None:
    """**编码可逆：从键面还原得出原标识。**

    排查时要看得出原值。删除或换成别的字符做不到这一点，
    且会让两个不同的标识映射到同一个键——把一种碰撞换成另一种。

    失败条件（实测）：把 `_ESCAPED_SEPARATOR` 改成 `"_"`，
    `a:b` 与 `a_b` 编码后相同，本条转红。
    """
    from urllib.parse import unquote

    tenant_segment = _admission("a:b:c", "k").removeprefix("runtime:bus:admission:")
    encoded_tenant = tenant_segment.rsplit(":", 1)[0]

    assert unquote(encoded_tenant) == "a:b:c"
    # 两个不同的原值编码后仍不同——换成删除或替换成 `_` 时这一条会红。
    assert _admission("a:b", "k") != _admission("a_b", "k")


def test_the_encoding_is_injective() -> None:
    """**编码是单射：不同的原标识必落到不同的键。**

    这一条是施工中实测抓出来的。初版只转义分段符，于是 `b:c` 编成 `b%3Ac`，
    而字面量 `b%3Ac` 不含分段符、原样保留——**两个不同的标识落到同一个键上**，
    正是本条要消除的那种碰撞换了个形态。修法是先转义转义符本身。

    枚举的这几组覆盖了转义链的每一步：裸分段符、裸转义符、
    编码后的字面量、以及两者混排。

    失败条件（实测）：去掉 `_safe_segment` 里 `value.replace(_ESCAPE_CHAR, ...)`
    那一步，`b:c` 与 `b%3Ac` 的键相等，本条转红。
    """
    originals = ["b:c", "b%3Ac", "b%c", "b%253Ac", "b:%c", "b"]
    keys = [_admission("t", value) for value in originals]

    assert len(set(keys)) == len(originals), (
        f"编码不是单射，有标识撞到同一个键：{list(zip(originals, keys, strict=True))}"
    )


def test_an_abnormal_identifier_leaves_an_observable_warning(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """**含分段符的标识产生可观测告警。**

    它是异常形态，运维需要看得见——可能是上游的配置错误，
    也可能是有人在试探键面。编码本身不产生任何对外信号，日志是唯一线索。

    失败条件（实测）：去掉 `_safe_segment` 里的 `_logger.warning`，
    `caplog` 里没有记录，本条转红。
    """
    with caplog.at_level(logging.WARNING):
        _admission("a:b", "k")

    warnings = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert warnings, "含分段符的标识未留下告警"
    assert "a:b" in warnings[0].getMessage(), "告警里应带上原标识，否则排查无从下手"


def test_a_normal_identifier_does_not_log(caplog: pytest.LogCaptureFixture) -> None:
    """**正常标识不记日志。**

    每次建键都记一条会把日志淹掉，运维反而看不见真正的异常。

    失败条件（实测）：把 `_safe_segment` 的告警移到 `if` 判定之外，
    正常标识也记日志，本条转红。
    """
    with caplog.at_level(logging.WARNING):
        _admission("t-1", "k-1")
        projection_key_of("t-1", "e-1")
        task_index_key_of("t-1", "task-1")

    assert [r for r in caplog.records if r.levelno == logging.WARNING] == []
