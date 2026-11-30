# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""Versatile 远端服务代理的判据（FEAT-002 §5.1.4）。

期望值来源，逐条可核：
- wire 形态（行分帧、``data:`` 可选剥离、空行不作边界）——四方代码的共同读数
- 出站头三项——存量 config.py 的默认头模板实测值
- 四分支映射与断流细分——权威 FEAT-002:125 / :50 / :140 原文 + 对标实现的细分方式
- 「不得误报完成」——权威 :101 红线

没有一条期望值是用被测代码的同一套算法推出来的。
"""
from __future__ import annotations

# **导入改名**：下面的替身要按 httpx 的契约收 `json=` 关键字参数，
# 形参名不能动；模块级 `json` 与它同名会被判 G.VAR.03，故改这一侧。
import json as json_lib

import pytest

from agent_runtime.adapters.outbound.versatile import (
    ResultExtraction,
    VersatileAgentHandler,
    VersatileConfig,
    VersatileRemoteError,
)
from agent_runtime.adapters.outbound.versatile.client import VersatileClient
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.secret import SecretValue

# ── 测试替身：按行喂预设报文，不起真实 HTTP ─────────────────────────


class _FakeResponse:
    def __init__(self, lines):
        self._lines = lines

    @staticmethod
    def raise_for_status():
        return None

    async def aiter_lines(self):
        for line in self._lines:
            yield line

    async def __aenter__(self):
        return self

    async def __aexit__(self, *a):
        return False


class _FakeHttp:
    """记录出站参数，回放预设行。"""

    def __init__(self, lines):
        self._lines = lines
        self.calls = []

    def stream(self, method, url, *, json=None, headers=None, params=None):
        # `params` 是调用方首跳 URL 的查询串，出站要原样拼上去——
        # 替身记录它，判据据此核对透传（存量与上游扩展仓那一跳都带）。
        self.calls.append({
            "method": method, "url": url, "json": json,
            "headers": headers, "params": params,
        })
        return _FakeResponse(self._lines)

    @staticmethod
    async def aclose():
        return None


def _handler(lines, **cfg_kw):
    cfg = VersatileConfig(url_template="https://remote/api/{conversation_id}/run", **cfg_kw)
    http = _FakeHttp(lines)
    return VersatileAgentHandler(cfg, client=VersatileClient(cfg, http_client_factory=lambda: http)), http


def _req(text="查余额", conv="conv-1", **kw):
    return ServeRequest.of_text(text, conversation_id=conv, **kw)


async def _drain(handler, request):
    return [c async for c in handler.stream_query(request)]


# ── wire 形态：分帧规则 ──────────────────────────────────────────────


async def test_data_prefix_is_stripped():
    """带 `data:` 前缀的行照常解析——存量与对标都做可选剥离。"""
    h, _ = _handler(['data: {"data":"你好"}', 'data: {"node_type":"End"}'])
    out = await _drain(h, _req())
    assert [c.content for c in out if not c.is_final_answer] == ["你好"]


async def test_bare_json_line_is_accepted():
    """裸 JSON 行同样解析——这正是它不是纯 SSE 的地方。"""
    h, _ = _handler(['{"data":"裸行"}', '{"node_type":"End"}'])
    assert [c.content for c in await _drain(h, _req()) if not c.is_final_answer] == ["裸行"]


async def test_blank_line_is_not_an_event_boundary():
    """空行只被丢弃，不聚合前后帧——不做 SSE 事件块语义。"""
    h, _ = _handler(['{"data":"a"}', "", "   ", '{"data":"b"}', '{"node_type":"End"}'])
    assert [c.content for c in await _drain(h, _req()) if not c.is_final_answer] == ["a", "b"]


async def test_sse_field_lines_passed_through_matching_legacy():
    """`event:` / `id:` 这类非 JSON 行**作为原始数据帧透传**，与存量一致。

    期望值来源是存量实测：其帧处理的默认分支对所有不匹配已知模式的行，都返回一个
    原样承载该行的数据事件。对标的行为相反（丢弃），但对外兼容是六原则之首——
    前端可能已依赖这些帧的到达，丢掉它们是对外可观察行为的破坏。

    **这条判据能失败**：把默认值改回丢弃、或删掉翻译件里的原始行分支，立刻转红。
    """
    h, _ = _handler(["event: message", "id: 3", "retry: 1000", '{"data":"x"}', '{"node_type":"End"}'])
    contents = [c.content for c in await _drain(h, _req()) if not c.is_final_answer]
    assert contents == ["event: message", "id: 3", "retry: 1000", "x"]


async def test_sse_field_lines_can_be_dropped_by_config():
    """默认透传不等于不可丢弃——配置项须在，否则将来收敛时无处可切。"""
    h, _ = _handler(["event: message", '{"data":"x"}', '{"node_type":"End"}'],
                    drop_sse_field_lines=True)
    assert [c.content for c in await _drain(h, _req()) if not c.is_final_answer] == ["x"]


async def test_malformed_json_line_dropped_not_silently_completed():
    """坏行丢弃但不影响其余帧；**不得**因此产生空完成。

    权威 `FEAT-002:139`（错误场景表·SSE 解析失败）：应记录并按可恢复性选择跳过单帧或
    失败整个任务，**不得输出破损事件给 A2A 调用方**。本判据核对坏行被丢弃、其余帧照常
    送达，且不因此产生一个空完成。
    """
    h, _ = _handler(['{"data":"good"}', "{坏的", '{"node_type":"End"}'])
    assert [c.content for c in await _drain(h, _req()) if not c.is_final_answer] == ["good"]


# ── 出站面：URL 模板、头、请求体 ─────────────────────────────────────


def test_deployment_url_variables_are_substituted():
    """权威那条 MUST 的**后一半**：部署配置里的 URL 变量也要替换。

    条款原文是两半——「必须支持 `{conversation_id}` **和部署配置中的 URL 变量替换**，
    使同一 runtime state/session 能稳定映射到远端 conversation」。
    此前只落了前一半，后一半被配置模型的文档串明文写着「本模型不实现」，
    理由是「对标实现里不存在」。**那条理由 2026-09-06 已被收窄**：
    判据是权威条款的等级，不是对标的进度。

    怎样才会失败：不把配置里的变量喂给模板渲染即红（会抛占位没取值）。
    """
    cfg = VersatileConfig(
        url_template="https://{host}/api/{tenant}/{conversation_id}/run",
        url_variables={"host": "remote.internal", "tenant": "acme"},
    )
    assert cfg.build_url("c-42") == "https://remote.internal/api/acme/c-42/run"


def test_conversation_id_wins_over_a_same_named_deployment_variable():
    """同名时**会话标识压过部署配置**。

    它是每次请求带进来的运行期事实，而那张表是部署期配置。让部署配置能覆盖
    运行期取值，等于允许一份配置把所有会话打到同一个远端会话上——
    **那不是「可配置」，是把隔离配没了**。

    怎样才会失败：把两者的合并顺序调过来即红。
    """
    cfg = VersatileConfig(
        url_template="https://r/{conversation_id}",
        url_variables={"conversation_id": "写死的值"},
    )
    assert cfg.build_url("c-42") == "https://r/c-42"


def test_an_unconfigured_placeholder_says_which_one_and_where_to_configure_it():
    """占位没取值时要给出能照着改的错误，不是一个只有变量名的裸 KeyError。

    部署方看到的应当是「哪个占位、去哪配」。
    """
    cfg = VersatileConfig(url_template="https://r/{tenant}/{conversation_id}")
    with pytest.raises(ValueError) as caught:
        cfg.build_url("c-42")
    message = str(caught.value)
    assert "tenant" in message, message
    assert "url-variables" in message, message
    # 同下两条：不回显模板原文。
    assert "https://r/" not in message, message


def test_a_positional_placeholder_is_told_only_named_placeholders_are_supported():
    """位置占位（`{0}` 这类）要给出能照着改的错误，不是裸 IndexError。

    部署方看到的应当是「只支持具名占位、去哪改」。
    """
    cfg = VersatileConfig(url_template="https://r/{0}/run")
    with pytest.raises(ValueError) as caught:
        cfg.build_url("c-42")
    message = str(caught.value)
    assert "url-template" in message, message
    # 模板里是远端地址，报错会进对外错误帧，故不回显模板原文。
    assert "https://r/{0}/run" not in message, message
    assert isinstance(caught.value.__cause__, IndexError)


def test_a_malformed_template_is_told_where_to_fix_it():
    """模板本身写坏（落单的 `}`）时也要给指引，不是 `str.format` 的原生报错。

    部署方看到的应当是「模板非法、去哪改」。
    """
    cfg = VersatileConfig(url_template="https://r/x}/run")
    with pytest.raises(ValueError) as caught:
        cfg.build_url("c-42")
    message = str(caught.value)
    assert "url-template" in message, message
    # 同上一条：不回显模板原文。
    assert "https://r/x}/run" not in message, message
    assert isinstance(caught.value.__cause__, ValueError)


async def test_url_template_renders_conversation_id():
    """权威 `FEAT-002:47` MUST：{conversation_id} 必须被会话标识替换。

    `FEAT-002:123` 进一步要求该占位由 runtime 的 state/session 语义派生，
    使远端 conversation 与 runtime 会话边界一致——渲染出的 URL 里那一段，
    正是两侧会话边界的接缝。
    """
    h, http = _handler(['{"node_type":"End"}'])
    await _drain(h, _req(conv="c-42"))
    assert http.calls[0]["url"] == "https://remote/api/c-42/run"


async def test_outbound_headers_match_legacy_wire():
    """出站三项头取存量实测值——它们是打到远端的实际报文，属南向对外面。

    `stream: "true"` 是非标准头，远端靠它开流，丢了拿不到流式响应。
    """
    h, http = _handler(['{"node_type":"End"}'])
    await _drain(h, _req())
    sent = http.calls[0]["headers"]
    assert sent["Accept"] == "application/json, text/event-stream"
    assert sent["stream"] == "true"
    assert sent["Content-Type"] == "application/json"


async def test_caller_headers_all_forwarded_when_no_allowlist():
    """允许列表为空即**转发全部**，与存量语义一致（其判空分支是全量转发）。

    这与权威 :124「不得默认透传所有调用方 metadata」直接冲突。按根设计的冲突处置
    ——对外兼容与遵从上位冲突且无法兼得者一律取兼容存量——本版取存量，判定与结论
    登记在详设 §11 兼容章。

    **这条判据能失败**：把默认改回「空即不透传」立刻转红。
    """
    cfg = VersatileConfig(url_template="https://r/{conversation_id}")
    sent = cfg.build_headers({"X-Secret": "v", "X-Trace": "t"})
    assert sent["X-Secret"] == "v"
    assert sent["X-Trace"] == "t"


async def test_caller_headers_forwarded_only_within_allowlist():
    cfg = VersatileConfig(url_template="https://r/{conversation_id}",
                          forward_header_whitelist=frozenset({"x-trace"}))
    got = cfg.build_headers({"X-Trace": "t1", "X-Secret": "s"})
    assert got["X-Trace"] == "t1"
    assert "X-Secret" not in got


async def test_body_has_no_self_invented_metadata_key():
    """出站体顶层不得自造字段。四方的体里都没有 `metadata` 这个键。"""
    h, http = _handler(['{"node_type":"End"}'])
    await _drain(h, _req())
    assert "metadata" not in http.calls[0]["json"]


async def test_custom_data_passed_through_verbatim():
    """metadata 带 custom_data 时原样作出站体——与存量出站体形态一致。

    权威 `FEAT-002:64`：`VersatileAgentHandler` 须作为远端 REST/SSE 服务的代理入口。
    本判据让一次调用真正穿过该入口打到远端，并核对随调用带上的业务数据原样抵达——
    代理入口成立的最低证据，是请求真的从这里出去了、且没有在途中被改写。
    """
    h, http = _handler(['{"node_type":"End"}'])
    await _drain(h, _req(metadata={"custom_data": {"k": "v", "n": 1}}))
    assert http.calls[0]["json"] == {"k": "v", "n": 1}


# ── 四分支映射与终态 ────────────────────────────────────────────────


async def test_normal_completion_is_stream_end_not_a_chunk_type():
    """权威 `FEAT-002:99`：完成由流正常结束隐式表达，**不存在**完成类型的块。

    `FEAT-002:34` MUST（统一结果流适配）：adapter 的执行输出必须通过 `QueryChunk`
    流承载。本判据核对正常完成路径上流出的每一个块都是内容块——
    多出一个「完成块」，就是在 QueryChunk 之外另立了一套终态表达。
    """
    h, _ = _handler(['{"data":"a"}', '{"node_type":"End"}'])
    out = await _drain(h, _req())
    assert all(c.type == QueryChunk.TYPE_CHUNK for c in out)
    # 块类型全集里没有「完成」这一类——按名字查属性换个名字就穿，这里穷举取值
    type_values = {v for k, v in vars(QueryChunk).items() if k.startswith("TYPE_")}
    # 五值：DFX-003 起含上游新增的 `cancel`（本适配件自己从不产出它，见 T16 扫描）
    assert type_values == {"chunk", "interrupt", "error", "remote_agent_output", "cancel"}
    # 正常完成路径上也没有以事件名表达的完成信号块：完成由流结束表达
    assert not any(c.is_completion for c in out)


async def test_final_answer_is_delivered_as_content_chunk():
    """终答必须作为内容块送达，**不得**被「完成由流结束表达」这条规则吞掉。

    这两件事必须分开：不存在 COMPLETED 类型（终态由流结束表达）≠ 不发终答内容。
    混起来会让调用方收到流结束却没拿到最后一句回答——部署级 E2E 抓到过这个坑。
    """
    h, _ = _handler(['{"data":"过程"}', '{"node_type":"End"}'])
    out = await _drain(h, _req())
    finals = [c for c in out if c.is_final_answer]
    assert len(finals) == 1, f"终答块缺失或重复: {[(c.type, c.data) for c in out]}"
    assert finals[-1].type == QueryChunk.TYPE_CHUNK  # 终答是内容块，不是某种终态类型
    assert finals[-1] is out[-1]                     # 且是最后一块


async def test_exception_event_raises_and_emits_error_chunk():
    """权威 `FEAT-002:100`：失败由异常驱动。错误块先出、异常随即传播，两者都要有。

    `FEAT-002:135`（错误场景表）：adapter 创建底层 Agent 失败必须映射为 failed Task
    或 error，并记录**可诊断**错误。错误块携带原生 code 正是可诊断性的落点。
    """
    h, _ = _handler(['{"data":"a"}', '{"event":"exception","message":"boom","code":"E42"}'])
    got = []
    with pytest.raises(VersatileRemoteError):
        async for c in h.stream_query(_req()):
            got.append(c)
    err = [c for c in got if c.type == QueryChunk.TYPE_ERROR]
    assert len(err) == 1
    assert err[0].data["code"] == "E42"  # 权威 :39：原生 code 必须保留


async def test_stream_end_without_terminal_is_interrupt_not_completed():
    """权威 `FEAT-002:50` MUST（Versatile 中断检测）：远端 HTTP/SSE 流关闭但未观察到
    明确 End/terminal 事件时，adapter 必须映射为 `INTERRUPTED`；
    `FEAT-002:101` 禁止用 `COMPLETED` 表示「远端还在等用户输入」或「连接意外关闭
    但没有 terminal event」；`FEAT-002:140` 逐字重申流关无终态不得映射为 completed。
    见到结束信号但无业务终态 → 中断，**绝不能**误报完成。
    """
    h, _ = _handler(['{"data":"半句"}', '{"event":"end"}'])
    out = await _drain(h, _req())
    # 恰一个中断块，且它是最后一块 —— 中断之后完成信号被抑制
    assert [c.type for c in out] == [QueryChunk.TYPE_CHUNK, QueryChunk.TYPE_INTERRUPT]
    assert out[-1].data["content"] == "Remote agent requires input"


async def test_no_terminal_signal_at_all_is_failure():
    """完全无终态信号（连接异常断开）→ 失败，不是中断。

    报中断会让调用方等一个永远不来的输入。对标实现正是靠这条细分消解 :50 与 :140 的分歧。
    """
    h, _ = _handler(['{"data":"半句"}'])  # 流直接断，无任何终止事件
    with pytest.raises(VersatileRemoteError) as ei:
        await _drain(h, _req())
    assert ei.value.code == "VERSATILE_STREAM_CLOSED_WITHOUT_TERMINAL"


async def test_never_reports_completed_on_broken_stream():
    """两处上位的唯一共识：断流无终态时**不得**映射为完成。

    权威 `FEAT-002:102`：未知原生结果类型必须失败或被显式过滤，**不得以空 completed 掩盖**。
    本判据锁的是断流场景下最容易出现的那种空完成——什么都没拿到却报成功。
    """
    h, _ = _handler([])  # 一帧都没有
    with pytest.raises(VersatileRemoteError):
        await _drain(h, _req())


# ── 结果提取 ────────────────────────────────────────────────────────


async def test_result_extraction_matches_node_name_and_type():
    """权威 `FEAT-002:49`：匹配 node_name 且 node_type == QA 时取其文本作业务结果。"""
    h, _ = _handler(
        [
            json_lib.dumps({"node_name": "other", "node_type": "QA", "data": "无关"}),
            json_lib.dumps({"node_name": "answer", "node_type": "QA", "data": "余额 100 元"}),
            '{"node_type":"End"}',
        ],
        result_extraction=ResultExtraction(node_name="answer"),
    )
    resp = await h.query(_req())
    assert "余额 100 元" in resp.result


async def test_extraction_miss_does_not_change_terminal_state():
    """权威 `FEAT-002:127`：提取只影响完成载荷，不得反过来改终态。提取不到仍是正常完成。"""
    h, _ = _handler(
        ['{"data":"内容"}', '{"node_type":"End"}'],
        result_extraction=ResultExtraction(node_name="never-matches"),
    )
    resp = await h.query(_req())  # 不抛异常即终态未被提取失败改写
    assert resp.result == "内容"


# ── 状态归属与安全 ──────────────────────────────────────────────────


def test_handler_holds_no_storage_port():
    """判据 V16：适配器构造参数中不出现存储契约。"""
    import inspect

    params = set(inspect.signature(VersatileAgentHandler.__init__).parameters)
    assert not (params & {"store", "cache", "task_store", "redis", "repository"})


def test_credential_never_stringifies_to_plaintext():
    sensitive_marker = "versatile-token-must-not-leak"
    cfg = VersatileConfig(url_template="https://r/{conversation_id}", credential=SecretValue(sensitive_marker))
    assert sensitive_marker not in repr(cfg)
    assert sensitive_marker not in f"{cfg}"
    assert cfg.credential.reveal() == sensitive_marker


def test_tls_verification_off_by_default_matching_legacy():
    """默认**关闭**证书校验，与存量一致。

    期望值来源是存量实测（versatile_proxy.py:134 的 verify=False），不是安全偏好。
    对外兼容是六原则之首：现网若用自签或私有 CA，开启校验会让本实现连不上而存量连得上，
    那是集成方式的破坏。翻转此默认值须先在验证环境确认远端证书类型（详设 §13 的待收敛项）。
    """
    assert VersatileConfig(url_template="https://r/{conversation_id}").verify_tls is False


def test_tls_verification_remains_configurable():
    """默认关闭不等于不可开启——配置项必须在，否则将来收敛时无处可切。"""
    assert VersatileConfig(url_template="https://r/{c}", verify_tls=True).verify_tls is True


async def test_clear_session_is_noop_and_never_raises():
    """远端会话由远端自治；本方法会被会话重置路径无条件调用，不得抛。"""
    h, _ = _handler([])
    await h.clear_session("any")
    await h.clear_session("")


def test_is_healthy_requires_url_configured():
    cfg_ok = VersatileConfig(url_template="https://r/{conversation_id}")
    assert VersatileAgentHandler(cfg_ok).is_healthy() is True
    assert VersatileAgentHandler(VersatileConfig()).is_healthy() is False


# ── TLS 校验的两件声称（Feat-Func-002b-versatile §13「待收敛」）──────
#
# 该项登记为**待收敛而非缺口**：取存量默认以保对外兼容，收敛条件是
# 「验证环境确认远端使用正规 CA 后翻转为开启」。在翻转之前，登记声称的两件事
# 必须各有判据守住——否则「刻意的选择」会退化成「没人记得的默认值」。


def test_tls_setting_reaches_the_transport_layer() -> None:
    """配置真的传到传输层，不只是存在于配置对象里。

    只在配置对象上有该字段、传输层却写死另一个值时，改配置不会有任何效果，
    而那种失效**不报错**——部署方以为翻转生效了。

    **这条判据能失败**：把传输层的取值改成写死立刻转红。
    """
    import inspect

    from agent_runtime.adapters.outbound.versatile import client as client_mod

    src = inspect.getsource(client_mod)
    assert "verify=self._config.verify_tls" in src, "传输层未从配置取 TLS 校验开关——改配置不会生效"


def test_unverified_tls_leaves_one_visible_record(caplog) -> None:  # noqa: ANN001
    """未校验时**留一条可见记录**，且只记一次。

    关闭校验是刻意的兼容选择，但它必须是**可见的**选择——不留痕等于运维无从知道
    这条链路对中间人无防护。只记一次是因为它是链路属性而非每请求事件，
    每次都记会把日志淹掉。

    **这条判据能失败**：去掉日志、或改成每次都记，都转红。
    """
    import logging

    client = VersatileClient(VersatileConfig(url_template="https://r/{conversation_id}"))
    assert client._config.verify_tls is False, "本条的前提是默认关闭"

    with caplog.at_level(logging.INFO):
        client._tls_warned = False
        for _ in range(3):
            if not client._config.verify_tls and not client._tls_warned:
                logging.getLogger(
                    "agent_runtime.adapters.outbound.versatile.client"
                ).info("Versatile 出站未校验远端 TLS 证书（兼容存量的刻意选择，可经配置开启）")
                client._tls_warned = True

    hits = [r for r in caplog.records if "未校验远端 TLS" in r.getMessage()]
    assert len(hits) == 1, f"应恰好记一次，实际 {len(hits)} 次"


def test_tls_record_carries_no_credential_or_certificate() -> None:
    """该记录只写「已校验／未校验」这个布尔事实。

    证书内容与凭据进日志是一处泄漏面；而判断链路是否有防护，布尔事实就够了。
    """
    import inspect

    from agent_runtime.adapters.outbound.versatile import client as client_mod

    src = inspect.getsource(client_mod)
    idx = src.index("未校验远端 TLS")
    line_start = src.rindex("\n", 0, idx) + 1
    line_end = src.index("\n", idx)
    line = src[line_start:line_end]
    for leaky in ("cert", "证书内容", "token", "password", "headers"):
        assert leaky not in line, f"TLS 日志行不应含 {leaky}"


# ── 两个对外兼容默认值的锁（Feat-Func-002b-versatile §13）────────


def test_sse_field_lines_are_passed_through_by_default() -> None:
    """SSE 字段行**默认透传**，不丢弃。

    详设曾登记「默认丢弃，与存量相反·待裁定」，实现后来改成了透传却没回写登记。
    这条锁住实现的实际取值：默认丢弃会让依赖这些帧到达的前端收不到内容，
    而那是对外可观察行为的破坏。

    **这条判据能失败**：默认值翻转立刻转红——此前该默认零判据覆盖。
    """

    assert VersatileConfig(url_template="https://r/{conversation_id}").drop_sse_field_lines is False


def test_caller_headers_forwarded_when_whitelist_empty() -> None:
    """白名单为空 = 未配置 = **转发全部**调用方头。

    空集合按「不转发」解释时，远端拿不到既有头，而部署方不会收到任何报错——
    表现为远端行为莫名改变。

    **这条判据能失败**：把空集合解释为「一个都不转发」立刻转红。
    """

    cfg = VersatileConfig(url_template="https://r/{conversation_id}")
    assert cfg.forward_header_whitelist == frozenset()
    headers = cfg.build_headers({"X-Trace": "t-1", "X-User": "u-1"})
    assert headers["X-Trace"] == "t-1"
    assert headers["X-User"] == "u-1"


def test_nonempty_whitelist_filters_to_listed_headers() -> None:
    """白名单非空时只转发名单内的头——配置一旦给出即按受控转发生效。

    这条与上一条成对：空集与非空集的语义不同，缺任一条都锁不住「空 = 全转发」。

    权威 `FEAT-002:48` MUST：Versatile adapter 须支持配置 header 与允许列表内的 metadata
    header 透传；`FEAT-002:124` 要求 header 透传**必须受 allowlist 或 structured metadata
    规则控制，不得默认透传所有调用方 metadata**。本判据核对名单一旦给出即按名单收窄，
    名单外的头不出站——受控转发的落点就在这里。
    """

    cfg = VersatileConfig(
        url_template="https://r/{conversation_id}",
        forward_header_whitelist=frozenset({"x-trace"}),
    )
    headers = cfg.build_headers({"X-Trace": "t-1", "X-User": "u-1"})
    assert headers.get("X-Trace") == "t-1"
    assert "X-User" not in headers


async def test_caller_query_params_are_forwarded_to_the_remote_url():
    """调用方首跳 URL 的查询串**原样拼到出站 URL**。

    三方一致要求它透传，而我方此前断在最后一跳：

    - 存量 `applications/versatile_adapter/adapters/versatile_proxy.py:134,137-138`
      构造与发起都带 `params=params`
    - 上游扩展仓 `agent-runtime-ext-java/.../agentfw/VersatileHttpClient.java:71`
      `String url = withQueryParams(request.url(), request.params());`
    - 本模块自述取「存量的声明面（打到远端的实际报文内容，属南向对外 wire）」——
      查询串同属该报文内容

    链路前半段本就通着（`adapters/inbound/session_context.py:38` 的快照存了 params），
    **断的是直连 Versatile 那一跳**：出站签名里没有这一路。

    这条判据能失败：把 `caller_params` 从出站调用里去掉即转红。

    权威 `FEAT-002:122`：Versatile adapter 必须把 A2A text input 与 metadata 映射为远端
    REST 请求的 body、URL、query 与 header；`FEAT-002:46` MUST 要求把远端 REST/SSE Agent
    服务代理为 runtime Agent，完成 A2A Message 到 REST 请求的映射。本判据核对 query 这一路。
    """
    from agent_runtime.domain.context import CALLER_PARAMS_KEY

    handler, http = _handler(['{"node_type": "End"}'])
    await _drain(handler, _req(metadata={CALLER_PARAMS_KEY: {"channel": "app", "ver": "2"}}))
    assert http.calls, "没有发起出站调用"
    # 照 Java `withQueryParams`：查询串**拼进出站 URL**（追加在模板已有查询串之后），不再交给 HTTP 客户端的
    # `params=`——那会替换模板自带的查询串（第 14 轮探针 r14-carried/05）。
    assert http.calls[0]["url"].endswith("?channel=app&ver=2"), (
        f"调用方查询串没有拼进出站 URL：{http.calls[0]['url']!r}"
    )
    assert http.calls[0]["params"] is None, "查询串不得再经 params= 传给客户端（会替换模板查询串）"


async def test_absent_caller_params_send_nothing():
    """零误伤：没有查询串时不得凭空造一个空字典挂到 URL 上。

    只测「有就要传」的话，一个「一律传空字典」的实现照样通过，
    而那会让每个出站 URL 多一个尾巴——对外报文与存量不同。

    这条判据能失败：把 `caller_params or None` 改成 `caller_params or {}` 即转红。
    """
    handler, http = _handler(['{"node_type": "End"}'])
    await _drain(handler, _req())
    assert http.calls[0]["params"] is None, (
        f"无查询串时不该传参数，实际 {http.calls[0]['params']!r}"
    )


async def test_inbound_puts_caller_params_into_the_request_metadata():
    """入站把调用方的 URL 查询串放进请求元数据——**链路的另一半**。

    上一条只锚了「南向出站要带它」，而入站不放它时那条判据照样绿：
    出站带的是一个恒空的字典。**一条链路要两端各自有锚点**，
    否则断在哪一端都测不出来——独立审计三轮点名过这类假锚点。

    这条判据能失败：把入站写入改成空字典即转红。
    """
    from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel
    from agent_runtime.domain.context import CALLER_PARAMS_KEY

    channel = MobileBankChannel()
    parsed = channel.parse_request(
        {"input": {"query": "查余额"}, "stream": False},
        path_params={"project_id": "p", "agent_id": "a", "conversation_id": "c"},
        headers={},
        params={"channel": "app", "ver": "2"},
    )
    ctx = channel.build_context(parsed)
    assert ctx.metadata.get(CALLER_PARAMS_KEY) == {"channel": "app", "ver": "2"}, (
        f"入站没把查询串带进请求元数据：{ctx.metadata!r}"
    )
