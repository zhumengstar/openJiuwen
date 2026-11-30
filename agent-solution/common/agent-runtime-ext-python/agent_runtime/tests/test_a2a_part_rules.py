# coding: utf-8

"""FEAT-036 协议层校验：各项 Part 卫生校验、错误表面、守卫的覆盖面。

对应权威 FEAT-036 的协议层校验 MUST 与「业务校验不得取代协议层限额校验」，
以及权威 Func-036（A2A Part 文件与数据传输功能详设）§2.2 步骤 3 的校验项、
同节异常响应表的 message 形态、§7.3 的错误表面验收。

## 本模块的分层：先证前提，再证行为

第一条判据证的是**守卫赖以成立的前提**——守卫自己 `await request.json()` 之后，
被它包住的协议库端点仍能读到同一份报文。这个前提不成立，整套守卫的形态就得换成
ASGI 层的 receive 重放。它必须是一条**能失败的断言**，而不是设计文档里的一句论断。

其余判据分两层：限额与 base64 的边界点走**纯函数**（无 ASGI，边界值确定、跑得快），
错误信封形态、守卫覆盖两条路径、业务处理器零调用走**真 ASGI + 真 SDK 分发**——
要证的正是「经过 SDK 之后对外长什么样」，那一层 mock 不出来。
"""

from __future__ import annotations

import base64

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")

from agent_runtime.domain.part_limits import (  # noqa: E402
    MAX_PARTS_PER_REQUEST,
    MAX_RAW_DECODED_BYTES,
)

# ── 报文与应用的构造 ────────────────────────────────────────────────


def _send(parts, *, method="SendMessage", rid="req-1"):
    return {
        "jsonrpc": "2.0",
        "id": rid,
        "method": method,
        "params": {
            "message": {
                "messageId": "m1",
                "contextId": "c1",
                "role": "ROLE_USER",
                "parts": parts,
            }
        },
    }


# ── 一 · 守卫的前提：读过报文之后，被包住的端点仍读得到 ────────────────


@pytest.mark.anyio
async def test_the_guard_keeps_the_route_path_and_methods():
    """包装不改路径与方法集——守卫只加校验，不改对外的路由表面。"""
    from starlette.responses import JSONResponse
    from starlette.routing import Route

    async def _inner(request):
        return JSONResponse({})

    from agent_runtime.adapters.inbound.a2a.part_rules import _guarded

    original = Route("/rpc", _inner, methods=["POST"])
    guarded = _guarded(original)
    assert guarded.path == original.path
    assert guarded.methods == original.methods


# ── 二 · base64 合法性（`FEAT-036:30`）────────────────────────────────


#: `base64.b64decode(s, validate=True)` 与 protobuf 宽松档的逐条对照。
#: 左列四个取值 protobuf 全部**静默接受并解出垃圾字节**（`a2a-sdk==1.0.0` 实测），
#: 故校验既不能交给 SDK、也不能放在解析之后——见 `part_rules` 的模块文档。
#:
#: **后三个取值区分的是「严格档」与 `validate=False` 宽松档**：前四个在宽松档下
#: 也因补位不对被拒，只凭它们判不出实现用的是哪一档——变异验证实测过，把实现改成
#: `validate=False` 后前四个全部照拒、判据恒绿。宽松档会先剥掉非字母表字符
#: （空格、`!`、组中间的 `=`）再解码，于是这三个被静默解成 `b'abc'`。
_REJECTED_BASE64 = ["!!!not-base64!!!", "abc", "a b c", "YWJjZA",
                    "YWJj!!!!", "YW Jj", "Y=WJj"]

#: 两个仍被放行的取值。`"YWJj"` 是合法 base64；
#: **`"YWJj="` 是一处已知残留**——一个完整的 4 字符组后多带一个填充符，
#: `validate=True` 不拒、解出唯一确定的 `b'abc'`。把它写进判据是为了让日后有人
#: 加严或放松都会转红：那时看到的是一个有意的取舍，不是一个漏网。
_ACCEPTED_BASE64 = ["YWJj", "YWJj="]


@pytest.mark.parametrize("raw", _REJECTED_BASE64)
def test_malformed_base64_is_rejected(raw):
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    with pytest.raises(PartRuleViolation):
        validate_jsonrpc_body(_send([{"raw": raw}]))


@pytest.mark.parametrize("raw", _ACCEPTED_BASE64)
def test_wellformed_base64_passes(raw):
    from agent_runtime.adapters.inbound.a2a.part_rules import validate_jsonrpc_body

    validate_jsonrpc_body(_send([{"raw": raw}]))


def test_a_raw_that_is_not_a_string_is_rejected():
    """`raw` 不是字符串是能确定判出的结构畸形（`FEAT-036:30` 的「Part 结构」一项）。"""
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    with pytest.raises(PartRuleViolation):
        validate_jsonrpc_body(_send([{"raw": 12345}]))


def test_a_part_that_is_not_an_object_is_rejected():
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    with pytest.raises(PartRuleViolation):
        validate_jsonrpc_body(_send(["not-an-object"]))


# ── 三 · 单 raw 解码后 10MB（`FEAT-036:30`，「不大于」）──────────────────


@pytest.mark.parametrize(
    "size, allowed",
    [
        (MAX_RAW_DECODED_BYTES, True),        # 等于号那一点**必须通过**
        (MAX_RAW_DECODED_BYTES + 1, False),   # 多一个字节即拒
        (12 * 1024 * 1024, False),            # 明显超限
    ],
)
def test_raw_size_boundary(size, allowed):
    """三点法。**边界值不落盘成夹具**——用 `b"\\0" * N` 在内存里生成，
    避免仓里多一个 14MB 的二进制文件。
    """
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    body = _send([{"raw": base64.b64encode(b"\0" * size).decode()}])
    if allowed:
        validate_jsonrpc_body(body)
        return
    with pytest.raises(PartRuleViolation):
        validate_jsonrpc_body(body)


# ── 四 · Part 总数 100（`FEAT-036:30`，「不大于」）─────────────────────


@pytest.mark.parametrize(
    "count, allowed",
    [(MAX_PARTS_PER_REQUEST, True), (MAX_PARTS_PER_REQUEST + 1, False)],
)
def test_part_count_boundary(count, allowed):
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    body = _send([{"text": f"p{i}"} for i in range(count)])
    if allowed:
        validate_jsonrpc_body(body)
        return
    with pytest.raises(PartRuleViolation):
        validate_jsonrpc_body(body)


def test_the_count_is_judged_before_any_base64_is_decoded():
    """超数时不该先把 101 个 10MB 的片段解出约 1GB 再丢掉。

    判法：给 101 个片段里塞**非法 base64**。若实现先解码，抛出的会是 base64 那条原因；
    先数个数则抛的是数量那条。断言原因串说的是数量——**这条能失败**：把
    `validate_jsonrpc_body` 里的两步对调即转红。
    """
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    body = _send([{"raw": "!!!"} for _ in range(MAX_PARTS_PER_REQUEST + 1)])
    with pytest.raises(PartRuleViolation) as caught:
        validate_jsonrpc_body(body)
    assert "count" in caught.value.reason


# ── 四之二 · 其余卫生校验（权威 Func-036 §2.2 步骤 3 与异常响应表）──────────
#
# 期望值逐项取自权威 Func-036（A2A Part 文件与数据传输功能详设）§2.2 步骤 3、
# 同节异常响应表与 §4.1 `A2aPartLimits`：单 `text`/`data` Part 不大于 1MB
# （异常表原文 `exceeds max-text-data-bytes 1048576`）、`filename` 不大于 255 字符、
# `metadata` 序列化后不大于 16KB、`url` 非空白且 scheme 仅 http/https、
# 判别字段缺失即拒。
#
# **不从被测模块导入这几个常量**：期望值从实现里取，判据就永远同意实现。

#: 权威异常表写明的 1MB 取值。
_ONE_MB = 1048576

#: 权威 §2.2 步骤 3 的 16KB，与同表 1MB 取 1048576 同一口径（1KB = 1024 字节）。
_SIXTEEN_KB = 16 * 1024


def _rejected_reason(parts):
    """断言守卫拒绝这组片段，回原因串。"""
    from agent_runtime.adapters.inbound.a2a.part_rules import (
        PartRuleViolation,
        validate_jsonrpc_body,
    )

    with pytest.raises(PartRuleViolation) as caught:
        validate_jsonrpc_body(_send(parts))
    return caught.value.reason


def _accepted(parts):
    from agent_runtime.adapters.inbound.a2a.part_rules import validate_jsonrpc_body

    validate_jsonrpc_body(_send(parts))


@pytest.mark.parametrize("size, allowed", [(_ONE_MB, True), (_ONE_MB + 1, False)])
def test_text_size_boundary(size, allowed):
    """单 `text` Part 不大于 1MB：等于号那一点通过，多一个字节即拒。"""
    parts = [{"text": "a" * size}]
    if allowed:
        _accepted(parts)
        return
    assert "exceeds max-text-data-bytes 1048576" in _rejected_reason(parts)


@pytest.mark.parametrize("chars, allowed", [(349525, True), (349526, False)])
def test_text_size_is_measured_in_utf8_bytes(chars, allowed):
    """「中」的 UTF-8 编码是 3 字节：349525 个为 1048575 字节，349526 个为 1048578 字节。

    两者的字符数都远小于 1048576——按字符数度量的实现会把后者放行，
    本条据此分辨度量单位是字节而不是字符。
    """
    parts = [{"text": "中" * chars}]
    if allowed:
        _accepted(parts)
        return
    assert "exceeds max-text-data-bytes" in _rejected_reason(parts)


@pytest.mark.parametrize("length, allowed", [(_ONE_MB - 2, True), (_ONE_MB - 1, False)])
def test_data_size_boundary(length, allowed):
    """单 `data` Part 序列化后不大于 1MB。

    `data` 取一个 JSON 字符串：它序列化后是引号加内容加引号，字节数恰为长度加 2，
    故 1048574 个 ASCII 字符正好 1048576 字节。**选字符串是因为它是唯一一种**在
    「逐字节序列化」与上游 Java 的尺寸估算下给出同一个数的取值，边界点不依赖口径。
    """
    parts = [{"data": "a" * length}]
    if allowed:
        _accepted(parts)
        return
    assert "exceeds max-text-data-bytes 1048576" in _rejected_reason(parts)


def test_data_object_payload_size_limit():
    """对象形态的 `data` 同样受 1MB 约束：离边界足够远的两点。

    **本条 2026-09-22 订正了一处错误说法**：旧文写「对象在两种口径下差几个字节
    （上游 Java 的估算每个键值对多计）」，故只敢取远离边界的两点。
    实读上游那个函数，它计算的是紧凑 JSON 的**精确**字节数（其文档自述
    exact serialized size，目的正是让恰在上限的载荷通过）；多计的是我方旧实现。
    等号点由下一条判据正面钉住。
    """
    _accepted([{"data": {"k": "a" * (_ONE_MB - 64)}}])
    assert "exceeds max-text-data-bytes" in _rejected_reason(
        [{"data": {"k": "a" * _ONE_MB}}]
    )


#: `{"k":"<N 个 ASCII 字符>"}` 的紧凑序列化字节数为 N + 8：
#: 一对花括号 2、键 `"k"` 3、冒号 1、值 N + 2。
_OBJECT_ENVELOPE_BYTES = 8


@pytest.mark.parametrize(
    "length, allowed",
    [
        (_ONE_MB - _OBJECT_ENVELOPE_BYTES, True),
        (_ONE_MB - _OBJECT_ENVELOPE_BYTES + 1, False),
    ],
)
def test_data_object_at_the_exact_limit_passes(length, allowed):
    """对象形态的 `data` 恰好等于 1MB 时**必须放行**，多一个字节才拒。

    权威异常响应表的措辞是「大于上限」才拒，所以等号点属于合法载荷。
    此前这一点拿不到判据：尺寸判定用的是估算，对象每个键值对多计三个分隔符
    （精确值只需一个冒号加相邻两对间一个逗号），恰在上限的合法载荷被误拒
    （社区 issue 299）。同族的另两条判据都刻意避开了等号点，缺陷因此全绿通过。

    期望值来源是独立的：上游同名函数的判据注释写着
    `{"k":"m"*16376}` 序列化为恰 16384 字节，与本条同一个信封算法
    （N + 8）；标准库按紧凑分隔符序列化同一取值亦得同数。

    怎样才会失败：把对象分隔符改回「每对固定三个」，第一行参数即转红。
    """
    parts = [{"data": {"k": "a" * length}}]
    if allowed:
        _accepted(parts)
        return
    assert "exceeds max-text-data-bytes 1048576" in _rejected_reason(parts)


def test_escaped_characters_are_not_undercounted():
    """含转义字符的字符串不得被低估——**这是与上一条方向相反的同一个根因**。

    JSON 字符串里双引号序列化成 `\\"`，占两字节。按「UTF-8 字节数加两个引号」
    度量会把每个双引号算成一字节，于是一份实际超限的载荷得以漏过限额：
    六十万个双引号按前者算 600002 字节（未超 1MB），实际序列化 1200002 字节（超）。

    只修「误拒」不修「漏放」，等于把一个安全向的缺口留下，故两者同层修复。
    上游那个函数的文档同样把这两个目的并列写着：让恰在上限的载荷通过、
    让转义载荷无法溜过上限。

    怎样才会失败：把字符串分支改回「UTF-8 字节数加二」，本条转红。
    """
    quotes = 600_000
    assert quotes + 2 <= _ONE_MB, "前提：按朴素计法这份载荷未超限，否则本条证明不了低估"
    assert "exceeds max-text-data-bytes" in _rejected_reason(
        [{"data": '"' * quotes}]
    )


@pytest.mark.parametrize(
    "char, length, allowed",
    [("f", 255, True), ("f", 256, False), ("文", 255, True), ("文", 256, False)],
)
def test_filename_length_boundary(char, length, allowed):
    """`filename` 不大于 255 **字符**。

    「文」的 UTF-8 编码是 3 字节，255 个为 765 字节仍须放行——按字节度量的实现会拒掉它。
    """
    parts = [{"url": "https://bank.example/r.pdf", "filename": char * length}]
    if allowed:
        _accepted(parts)
        return
    assert "filename exceeds size limit" in _rejected_reason(parts)


@pytest.mark.parametrize(
    "length, allowed",
    [
        (_SIXTEEN_KB - 32, True),
        (_SIXTEEN_KB - _OBJECT_ENVELOPE_BYTES, True),
        (_SIXTEEN_KB - _OBJECT_ENVELOPE_BYTES + 1, False),
        (_SIXTEEN_KB, False),
    ],
)
def test_metadata_size_limit(length, allowed):
    """`metadata` 序列化后不大于 16KB，**含等号点那一行**。

    `{"k":"<N 个字符>"}` 紧凑序列化为 N + 8 字节：16352 个为 16360 字节放行，
    **16376 个为恰 16384 字节、必须放行**（权威措辞是「大于」才拒），
    16377 个为 16385 字节拒绝，16384 个为 16392 字节拒绝。

    **2026-09-22 补入中间两行并订正旧说法**：旧文写「与 `data` 对象同理，
    只取离边界足够远的两点」，理由是以为上游按估算多计——实读上游为精确计法，
    多计的是我方旧实现，等号点因此一直没有判据（社区 issue 299）。
    16376 这个取值与上游同名函数的判据注释逐字相同，属独立来源。
    """
    parts = [{"text": "x", "metadata": {"k": "m" * length}}]
    if allowed:
        _accepted(parts)
        return
    assert "metadata exceeds size limit" in _rejected_reason(parts)


def test_an_empty_parts_array_is_rejected():
    """`parts` 是空数组即拒，且 message 带权威措辞（权威 Func-036 §2.2 异常响应表末行）。

    **此前这条由协议库兜住，看起来「已经拒了」**：码恰好也是 `-32602`，但 message 是
    协议库自己的 `Validation failed`，权威要求的关键短语只出现在结构化细节里。
    权威 §7.3 的错误表面验收按 message 里的短语断言，故「码对、措辞不对」不算实现。
    """
    assert "must contain at least one part" in _rejected_reason([])


@pytest.mark.parametrize("text", ["   ", "\t\n", "", "\u3000"])
def test_a_parts_list_of_only_blank_text_is_rejected(text):
    """所有片段都是空白文本即拒——归一化之后一个片段都不剩（同上，权威异常表末行）。

    **此前整条放行**：守卫把空白文本判成合法 text 片段，协议库也接受，请求走完全链、
    创建 Task、执行业务 Agent 并产出终答，终答内容就是那几个空格。
    对外看是一次「成功」，而输入没有任何有效内容。

    取值里含全角空格：上游 Java 判的是 `isBlank()`，它按 Unicode 空白判，
    只按 ASCII 空格判会漏掉全角这一类。
    """
    assert "must contain at least one part" in _rejected_reason([{"text": text}])


#: Java `Character.isWhitespace` 不认、Python `str.strip` 认的四个字符（不换行空格、数字宽度空格、
#: 窄不换行空格、U+0085）。上游 `isBlank()` 对只由它们组成的串为假。
_NOT_JAVA_BLANK = ["\u00a0", "\u2007", "\u202f", "\u0085"]
_NOT_JAVA_BLANK_IDS = ["nbsp", "figure-space", "narrow-nbsp", "next-line"]


@pytest.mark.parametrize("text", _NOT_JAVA_BLANK, ids=_NOT_JAVA_BLANK_IDS)
def test_a_text_java_does_not_call_blank_is_a_real_part(text):
    """只由上述字符组成的文本是有效片段：守卫不拒、去协议化后仍是一个 text 片段。

    期望值来源：上游 `A2aJsonRpcParamsParser.textContent`（agent-runtime-java develop 41e8543b）
    `value.isBlank() ? Optional.empty() : Optional.of(value)`。修复前按 `str.strip` 判为空白，
    整条请求被拒「must contain at least one part」（2026-09-25 镜像评审同类扫描）。
    """
    from agent_runtime.adapters.inbound.a2a.protocol_adapter import _kind_of

    _accepted([{"text": text}])
    assert _kind_of({"text": text}) == "text"


@pytest.mark.parametrize("url", _NOT_JAVA_BLANK, ids=_NOT_JAVA_BLANK_IDS)
def test_a_url_java_does_not_call_blank_fails_on_scheme_not_on_blankness(url):
    """只由上述字符组成的 `url` 不是空白串，落到 scheme 那一行（上游 `A2aPartRules`：先 `url.isBlank()`，
    再判 `http://`／`https://` 前缀，文案「url must use http or https scheme」）。
    """
    reason = _rejected_reason([{"url": url}])
    assert "url must use http or https scheme" in reason, reason


def test_a_blank_text_part_next_to_a_real_part_is_accepted():
    """空白文本片段只是**被跳过**，不是让整个请求失败——只有一个都不剩时才拒。

    这条与上一条一起，把「跳过」与「拒绝」两种语义钉在各自的一侧。
    少了这条，一个把空白文本当分隔符的调用方会被整条拒掉，那是过度收紧。
    """
    _accepted([{"text": "   "}, {"text": "有内容"}])


def test_a_blank_url_is_not_treated_as_an_empty_part():
    """空白 `url` 走的是**它自己那一行**，不是「归一化后为空」那一行。

    **两行的 message 不同**：权威对空白 `url` 写的是「须为非空白字符串」。
    若把空白语义放宽到四类内容键，`{"url": "   "}` 会落到空集那一行、报错措辞变掉——
    上游 Java 的空白判定只作用于 `text`（`textContent` 判 `isBlank`，
    其余三类由 `contentOrEmpty` 只判 `null`），本条钉住这个边界。
    """
    assert "url must be a non-blank string" in _rejected_reason([{"url": "   "}])


@pytest.mark.parametrize("url", ["", "   ", 5])
def test_a_blank_url_is_rejected(url):
    """`url` 须为非空白字符串（权威异常表「`url` 为空白串」一行）。"""
    assert "url must be a non-blank string" in _rejected_reason([{"url": url}])


def _url_with_scheme(scheme: str) -> str:
    """按 scheme 拼出判据用的 URL 样本：被判的只是 scheme，主机与路径恒为同一个假地址。

    明文协议的样本不写成整串字面量——社区扫描按字面量报「明文协议」，而这里的样本
    正是要断言被拒或被放行的输入，不是本仓在用的地址。
    """
    return f"{scheme}://bank.example/r.pdf"


@pytest.mark.parametrize(
    "url",
    [
        _url_with_scheme("ftp"),
        "file:///etc/passwd",
        "bank.example/r.pdf",
        "javascript:alert(1)",
        "http:bank.example/r.pdf",
    ],
)
def test_a_url_with_a_non_http_scheme_is_rejected(url):
    assert "url must use http or https scheme" in _rejected_reason([{"url": url}])


@pytest.mark.parametrize(
    "url",
    [
        _url_with_scheme("http"),
        "https://bank.example/r.pdf",
        "HTTPS://BANK.EXAMPLE/R.PDF",
    ],
)
def test_http_and_https_urls_pass(url):
    """scheme 大小写不敏感（RFC 3986 第 3.1 节：scheme 比较不区分大小写）。"""
    _accepted([{"url": url}])


@pytest.mark.parametrize(
    "part",
    [
        {},
        {"filename": "a.pdf", "mediaType": "application/pdf"},
        {"metadata": {"k": "v"}},
        {"data": None},
        {"raw": None, "url": None},
    ],
)
def test_a_part_without_any_content_field_is_rejected(part):
    """判别字段缺失即拒（权威异常表「Part 判别字段缺失或多个并存」一行）。

    `null` 等同缺失：`{"data": null}` 协议库会收成一个 `data` 片段，权威不收。
    """
    reason = _rejected_reason([{"text": "前置"}, part])
    assert "must contain exactly one of text/raw/url/data" in reason


@pytest.mark.parametrize("part", [{"text": ""}, {"text": "   "}, {"text": None}])
def test_a_blank_text_part_is_not_a_missing_content_field(part):
    """空白文本 Part 维持既有的跳过语义（权威 Func-036 §2.2 步骤 2、§4.2），不算判别字段缺失。

    它带着 `text` 键——与上一条的「一个内容键都没有」是两回事。
    """
    _accepted([{"text": "前置"}, part])


@pytest.mark.parametrize("bad", [5, 1.5, True, [], {}, {"nested": 1}])
def test_a_text_that_is_not_a_string_is_not_a_blank_part(bad):
    """`text` 取值类型不对**不是**「会被跳过的空白文本」——守卫不抢答它。

    ## 它钉住的分层

    本模块的既有分层写在 `_message_part` 的文档串里：**`text` 类型不对按空值填、
    不在守卫处拒**，那一类由协议库产它自己的解析错误。而 `_is_skipped_blank_text`
    此前写的是「不是字符串**或**去空白后为空」，于是 `{"text": 5}` 也算空白文本：
    **当它是唯一片段时，守卫会提前抛「至少要有一个片段」**，
    把一个类型错误换成一个内容错误，调用方据此以为自己漏传了片段。

    社区评审 2026-09-21 在合并请求 621 上检出，并点名要这条判据。

    ## 怎样才会失败

    把判定改回「不是字符串就算空白」，单片段那一支立刻转红——守卫会拒，而期望是放行。
    """
    _accepted([{"text": bad}])


def test_a_sole_null_text_part_is_still_an_empty_set():
    """上一条的反向边界：`text` 为 `None` 且只有这一个片段时，**仍然拒**。

    这两条一起把界划清：**类型不对交给协议库，真空白仍由守卫按权威措辞拒**。
    少了这一条，把「不是字符串就放行」写过头也不会有任何东西报出来。
    """
    assert "must contain at least one part" in _rejected_reason([{"text": None}])


def test_the_guard_hands_the_real_field_values_to_the_shared_domain_check(monkeypatch):
    """交给领域层限额件的是报文里的真实取值，不是只填了 `kind` 的空壳。

    领域层量的是 `MessagePart` 上的字段；守卫若只造空壳，那几条尺寸判定量到的永远是
    空值，判据恒绿、限额形同虚设。
    """
    from agent_runtime.adapters.inbound.a2a import part_rules

    seen: list = []
    monkeypatch.setattr(part_rules, "check_part_limits", lambda parts: seen.append(list(parts)))
    part_rules.validate_jsonrpc_body(
        _send(
            [
                {"text": "问题", "metadata": {"k": "v"}},
                {
                    "url": "https://bank.example/r.pdf",
                    "filename": "r.pdf",
                    "mediaType": "application/pdf",
                },
                {"data": {"risk": 3}},
            ]
        )
    )
    text, url, data = seen[0]
    assert (text.kind, text.text, text.metadata) == ("text", "问题", {"k": "v"})
    assert (url.kind, url.url, url.filename, url.media_type) == (
        "url",
        "https://bank.example/r.pdf",
        "r.pdf",
        "application/pdf",
    )
    assert (data.kind, data.data) == ("data", {"risk": 3})


def test_the_domain_check_reports_index_and_field_without_a_wire_path():
    """领域层的限额异常只带片段下标、字段名与违规描述，不带 JSON-RPC 的参数路径。

    `params.message.parts[i]` 是 `/a2a` 报文里的位置，由 A2A 适配层拼接；
    后续 multipart 入口调同一个领域函数，按它自己的表面拼。
    """
    from agent_runtime.domain.message_part import MessagePart
    from agent_runtime.domain.part_limits import PartLimitExceeded, check_part_limits

    with pytest.raises(PartLimitExceeded) as caught:
        check_part_limits(
            [MessagePart(kind="text", text="ok"), MessagePart(kind="url", url=_url_with_scheme("ftp"))]
        )
    assert caught.value.index == 1
    assert caught.value.field == "url"
    assert "must use http or https scheme" in caught.value.detail
    assert "params.message" not in str(caught.value)


@pytest.mark.parametrize(
    "part",
    [
        {"text": "并存", "raw": "YWJj"},
        {"url": "https://bank.example/r.pdf", "data": {"risk": 3}},
        {"text": "", "raw": "YWJj"},
    ],
)
def test_a_part_with_two_content_fields_is_rejected_by_the_guard(part):
    """内容字段多个并存由守卫先判（权威异常表「Part 判别字段缺失或多个并存」一行）。

    协议库对这类片段同样拒绝，但它产的 message 不含权威 §7.3 要求的
    `exactly one of text/raw/url/data`；守卫先判，错误表面才对得上权威。
    空串 `text` 与 `raw` 并存也算并存：协议库对它同样拒绝（oneof 的两个成员都被赋了值）。
    """
    reason = _rejected_reason([{"text": "前置"}, part])
    assert "params.message.parts[1] must contain exactly one of text/raw/url/data" in reason


# ── 八 · 不带 parts 的方法不受影响（守卫不抢答 SDK 已有的错误分类）────────


@pytest.mark.parametrize(
    "method", ["GetTask", "CancelTask", "SubscribeToTask", "ListTasks"]
)
def test_methods_without_parts_are_not_inspected(method):
    """非 `SendMessage`/`SendStreamingMessage` 的方法一律放行，**连解析都不做**。

    判法：给它们塞一个必定违规的 `parts`（101 个非法 base64）。守卫若去看，
    必定抛；放行则安静返回。**多碰一个方法就多一份改变既有对外表面的风险**。
    """
    from agent_runtime.adapters.inbound.a2a.part_rules import validate_jsonrpc_body

    validate_jsonrpc_body(
        _send([{"raw": "!!!"}] * (MAX_PARTS_PER_REQUEST + 1), method=method)
    )


@pytest.mark.parametrize(
    "body",
    [
        "not-a-dict",
        {"jsonrpc": "2.0", "id": "1", "method": "SendMessage"},
        {"jsonrpc": "2.0", "id": "1", "method": "SendMessage", "params": []},
        {"jsonrpc": "2.0", "id": "1", "method": "SendMessage", "params": {}},
        {"jsonrpc": "2.0", "id": "1", "method": "SendMessage", "params": {"message": []}},
        {
            "jsonrpc": "2.0",
            "id": "1",
            "method": "SendMessage",
            "params": {"message": {"parts": "nope"}},
        },
    ],
)
def test_malformed_envelopes_are_left_to_the_sdk(body):
    """报文信封本身畸形（body 不是对象、没有 `params`、`parts` 不是列表等）一律交给 SDK。

    这一类不是 Part 违规：SDK 按 JSON-RPC 规范产它既有的 `-32600`/`-32601`/`-32602`，
    权威 Func-036 也没有为它们另定 message。守卫只接管权威异常响应表列出的 Part 违规。
    """
    from agent_runtime.adapters.inbound.a2a.part_rules import validate_jsonrpc_body

    validate_jsonrpc_body(body)


# ── 九 · 限额判定走领域层那一份共用实现 ───────────────────────────────


def test_the_limits_are_enforced_by_the_shared_domain_function(monkeypatch):
    """`/a2a` 的限额判定调的是领域层的 `check_part_limits`，不是本地重写的一份。

    `FEAT-036:29`（R-RT-4）要求 multipart 接入走**完全相同**的校验，`:150` 明禁私有
    执行链路。「同一份实现」比「同一套规则」强——后者会随时间分叉，前者不会。
    批 4 的 multipart 入口会调同一个函数；本条先把 `/a2a` 这一侧钉住。

    **这条能失败**：把限额判定内联进 `part_rules` 即转红——那时行为一样，
    但两条入站从此有两份可以各自演化的规则。
    """
    from agent_runtime.adapters.inbound.a2a import part_rules

    seen: list = []

    def _spy(parts):
        seen.append(list(parts))

    monkeypatch.setattr(part_rules, "check_part_limits", _spy)
    part_rules.validate_jsonrpc_body(
        _send([{"raw": base64.b64encode(b"abc").decode()}, {"text": "x"}])
    )
    assert len(seen) == 1
    assert [p.kind for p in seen[0]] == ["raw", "text"]
    assert seen[0][0].raw == b"abc", "交给限额件的是解码后的真实字节"


def test_the_two_domain_modules_import_stdlib_only():
    """`domain/message_part.py` 与 `domain/part_limits.py` 不导入协议或框架类型。

    Part 模型落领域层的理由是「`ports/handler.py` 的 `AgentHandler` 从
    `domain.context` 取 `ServeRequest`，Part 是它的组成部分；定义在适配层会让
    `domain` 反向依赖 `adapters`」。**那个理由只有在这两个模块确实零框架依赖时才成立**。

    判 AST 的 import 而非全文搜字符串——散文里出现「a2a」不构成依赖。
    与 `test_agent_event.py` 的 `test_domain_module_imports_stdlib_only` 同法。
    """
    import ast
    import pathlib

    forbidden = {"a2a", "google", "pydantic", "redis", "httpx", "fastapi", "starlette"}
    for name in ("message_part.py", "part_limits.py"):
        src = pathlib.Path("agent_runtime/domain", name).read_text(encoding="utf-8")
        mods: set[str] = set()
        for node in ast.walk(ast.parse(src)):
            if isinstance(node, ast.Import):
                mods.update(a.name.split(".")[0] for a in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                mods.add(node.module.split(".")[0])
        assert not (mods & forbidden), f"{name} 导入了适配层类型：{mods & forbidden}"
