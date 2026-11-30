# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access,redefined-outer-name


"""安全与对外承诺压在单点上的位置，逐点锁住。

## 为什么单独立一组

这些位置的共同点：**改一个字符就出事，而全套判据零告警**。它们不是「某个函数的
行为对不对」，而是「某个取值或某个比较符承载着一条安全边界或一条对外承诺」。

三处由敏感点门禁扫出——那道门禁实际改产品代码、跑判据、看转不转红，
不转红即报「这个位置没有任何判据守着」。本组就是补上那些判据。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.inbound.a2a.push_receiver import (
    DEFAULT_DEDUPE_TTL_S,
    PushCallbackReceiver,
)
from agent_runtime.adapters.inbound.a2a.webhook import WebhookSettings
from agent_runtime.tests._non_https_fixtures import FTP_HOOK_URL, FTP_SCHEME
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_113_7
from agent_runtime.tests.doubles import (
    AllowAllAuthorizer,
    ConformingCache,
    ConformingHandler,
)


def _receiver(
    trust=None, *, cache: ConformingCache | None = None
) -> PushCallbackReceiver:
    """建一个接收器。

    `trust` 参数保留但不再传给接收器——按请求头判定来源的机制已整套撤销
    （请求头由调用方自报，两个方向都失效）。保留形参只为让既有调用点不必逐个改；
    **接收器已不接受该参数**，传什么都不影响行为。
    """
    from agent_runtime.application.serve import ServeOrchestrator

    return PushCallbackReceiver(
        ServeOrchestrator(ConformingHandler(), batch_runner=None),
        cache if cache is not None else ConformingCache(),
        authorizer=AllowAllAuthorizer(),
    )


# ── 一 · 投递目标的形态判定 ──────────────────────────────────

# **原「受信来源比对必须是精确相等」一组已撤销**：它锁的是受信任主机清单，
# 而权威 2026-08-10 版明写「只校验 URL 是带非空 host 的绝对 http / https URI，
# 不提供 trusted-host 之类的策略」，上游实现亦无 allowlist。
# 守一条已被取消的规则，守住的是我方与权威的偏离。
# 形态判定那三项由本文件下方的两组参数化判据承担。


def test_authorized_callback_is_accepted_at_receiver() -> None:
    """鉴权通过的回调照常受理——反面判据，不可省。

    只验「该拒的拒了」的话，一个拒绝一切的实现同样能通过所有那些判据，
    而它会让全部回调进不来——运维侧看起来只是「对端没发过来」。

    **这条判据改写过**：它原本验「受信来源名本身放行」，而按请求头判定来源的机制
    已整套撤销（请求头由调用方自报，不构成约束）。守的不变量从「来源匹配即放行」
    换成「鉴权通过即受理」。
    """
    receiver = _receiver(WebhookSettings(enabled=True, allowed_hosts=["hooks.internal"]))
    result = asyncio.run(
        receiver.receive(
            {"X-A2A-Notification-Id": "n-ok", "Origin": "https://hooks.internal"},
            {"taskId": "t-1"},
        )
    )
    assert result["status"] == "accepted", f"受信来源被误拒：{result}"


# ── 二 · 判重键存活期须长于重试跨度 ──────────────────────────

#: 同一通知的最大重试跨度。取值依据：投递方按指数退避重试，跨度以天计；
#: 判重键短于它，迟到的重试会被当成新通知重复回灌——而回灌有副作用、非天然幂等。
_MAX_RETRY_SPAN_S = 24 * 3600


def test_dedupe_ttl_outlives_retry_span() -> None:
    """判重键的存活期长于同一通知的最大重试跨度。

    存活期短于重试跨度时，迟到的重试会被当成**新通知**——判重表里已经没有它了。
    回灌有副作用、非天然幂等，重复回灌会把一份结果应用两次。

    **这条判据能失败**：把默认存活期调到重试跨度以下即转红。实测确证过：
    此前该取值没有任何判据守着，改成 60 秒全套零告警。
    """
    assert DEFAULT_DEDUPE_TTL_S > _MAX_RETRY_SPAN_S, (
        f"判重键存活期 {DEFAULT_DEDUPE_TTL_S} 秒不长于重试跨度 {_MAX_RETRY_SPAN_S} 秒——"
        "迟到的重试会被当成新通知重复回灌"
    )


def test_dedupe_ttl_is_actually_applied_on_write() -> None:
    """该存活期**真的被用在写入上**，不只是一个没人读的常量。

    只断言取值的话，写入处改用别的值这条判据照样绿。
    """
    # **持有具体替身再取痕迹**：接收器把它按端口类型持有，而生存期记录是替身的
    # 观测面、不在端口上。从端口取会让静态检查报「端口没有这个成员」——那是对的。
    cache = ConformingCache()
    receiver = _receiver(
        WebhookSettings(enabled=True, allowed_hosts=["hooks.internal"]), cache=cache
    )
    asyncio.run(
        receiver.receive(
            {"X-A2A-Notification-Id": "n-ttl", "Origin": "https://hooks.internal"},
            {"taskId": "t-1"},
        )
    )
    # **观察的是写入那一刻携带的存活期，不是结束时还剩什么**。
    # 本夹具的编排件不回灌（`batch_runner=None`），于是占位随后被
    # 幂等回滚释放掉（对齐上游的 `removeIfMatch`）——读结束态会读到空，
    # 而那与「写入没带存活期」是两回事。`ops` 记的是调用痕迹，删不掉。
    writes = [op for op in cache.ops if op.startswith("setnx:") and "push-notify" in op]
    assert writes, f"判重写入根本没发生：{cache.ops}"
    written = [ttl for key, ttl in cache.ttl_at_write if "push-notify" in key]
    assert written == [DEFAULT_DEDUPE_TTL_S], (
        f"写入携带的存活期与默认值不符：{written}（写入痕迹：{writes}）"
    )


# ── 三 · 并发预算须真的约束并发 ──────────────────────────────


@pytest.mark.anyio
async def test_concurrency_budget_actually_caps_inflight() -> None:
    """同时在途的远端调用数不超过并发预算。

    预算若不约束实际并发，一个批次会**一次性打满下游**。对外表现只是「快」——
    压垮下游之前没有任何信号，而那时故障出在别人家。

    **这条判据能失败**：把信号量改成按别的值构造即转红。实测确证过：
    改成一个大数后全套判据零告警，本条是补上的那道守护。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
    from agent_runtime.domain.remote.delegation import (
        OUTCOME_COMPLETED,
        MemberOutcome,
        RemoteDelegation,
    )

    budget = 2
    inflight = 0
    peak = 0

    async def _caller(delegation, member_context_id, cancel_signal=None):  # noqa: ANN001
        nonlocal inflight, peak
        inflight += 1
        peak = max(peak, inflight)
        await asyncio.sleep(0)  # 让出，制造真实交错
        inflight -= 1
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_COMPLETED, content="ok"
        )

    executor = RemoteBatchExecutor(_caller, concurrency=budget, queue_limit=64)
    await executor.run_batch(
        [RemoteDelegation(tool_call_id=f"tc-{i}", agent_id=f"a{i}") for i in range(12)]
    )
    assert peak <= budget, f"同时在途 {peak} 个，超过并发预算 {budget}"
    assert peak > 1, "并发预算未被利用（退化为串行），本判据验不到约束是否生效"


# ── 五 · 投递侧的两道信任边界 ────────────────────────────────


async def test_the_rejection_message_does_not_echo_the_target_url() -> None:
    """拒绝文案**不回显调用方传的 URL**。

    权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:51`
    把回调目标策略定为只校 URL 形态；同文 `:175` 的错误场景 `callback URL invalid`
    规定拒绝条件。**拒绝要发生，但错误面不做信息泄露渠道**——该文案经协议库转成对外
    错误响应，回显内容会进入对方的日志与告警链路，而 URL 的 path/query 可能带令牌。

    **这条判据能失败**：把 URL 拼进文案（例如 `f"...：{url}"`）即转红。
    """
    from agent_runtime.adapters.inbound.a2a.webhook import (
        INVALID_CALLBACK_URL_MESSAGE,
        InvalidCallbackUrl,
        validate_callback_url,
    )

    secret = "hooks.example.invalid/cb?token=SUPER-SECRET"
    with pytest.raises(InvalidCallbackUrl) as caught:
        await validate_callback_url(f"{FTP_SCHEME}{secret}", WebhookSettings(enabled=True))

    text = str(caught.value)
    assert "SUPER-SECRET" not in text, f"令牌随错误文案外泄了：{text!r}"
    assert "hooks.example.invalid" not in text, f"目标主机被回显了：{text!r}"
    assert "{" not in INVALID_CALLBACK_URL_MESSAGE, (
        f"文案里留了占位符，说明它准备拼入运行期值：{INVALID_CALLBACK_URL_MESSAGE!r}"
    )


@pytest.mark.parametrize(
    "target",
    [
        FTP_HOOK_URL,                  # 非 http/https 协议
        "file:///etc/passwd",          # 非网络协议
        "https:///hook",               # 主机为空
        "not-a-url",                   # 非绝对 URI
    ],
)
async def test_callback_urls_with_a_bad_shape_are_refused(target: str) -> None:
    """URL 形态不合法的投递目标一律拒绝。

    权威 2026-08-10 版的错误场景 `callback URL invalid`，判据逐字是「不是绝对 URI、
    scheme 不是 http / https 或 host 为空」。上游 URL 策略类的判定同形。

    受信任主机清单与非公网地址拒绝另见 `test_webhook_callback_url_policy.py`。

    **这条判据能失败**：去掉协议判定或主机判定，对应参数即转红。
    """
    from agent_runtime.adapters.inbound.a2a.webhook import (
        InvalidCallbackUrl,
        validate_callback_url,
    )

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(target, WebhookSettings(enabled=True))


@pytest.mark.parametrize(
    "target",
    [
        "https://hooks.internal/hook",                # 主机在受信任清单内
        "https://any-peer.example:8080/cb?token=x",   # 清单内主机不限端口
        f"https://{TEST_NET_IP_113_7}/cb",            # 不在清单内、地址字面量是公网地址
    ],
)
async def test_callback_urls_with_a_valid_shape_are_allowed(target: str) -> None:
    """形态合法、且主机在受信任清单内或只解析到公网地址即放行——反面判据，防「拒绝一切」。

    第三个参数不在清单内：不在清单内本身不是拒绝理由（上游 `callbackUri` 同），
    地址字面量经真实解析原样返回、不出网。
    """
    from agent_runtime.adapters.inbound.a2a.webhook import validate_callback_url

    settings = WebhookSettings(enabled=True, allowed_hosts=["hooks.internal", "any-peer.example"])
    await validate_callback_url(target, settings)


@pytest.mark.anyio
async def test_delivery_revalidates_target_before_sending() -> None:
    """投递前**再校验一次**目标，不信任注册时校验过这件事。

    注册路径可能被绕过（配置直写、存储被改、注册与投递之间清单收紧）。
    投递前不再校验，就等于把安全边界押在「写入时一定校验过」这个假设上。

    **这条判据能失败**：去掉投递前的二次校验即转红——届时未受信目标真的会收到报文。
    """
    from agent_runtime.adapters.inbound.a2a.webhook import TrustedWebhookSender

    sent: list[str] = []

    class _Client:
        @staticmethod
        async def post(url, **kwargs):  # noqa: ANN001,ANN003,ANN201
            sent.append(url)

            class _R:
                status_code = 200

            return _R()

    class _Store:
        """绕过注册校验的存储：直接吐出一个未受信目标。"""

        @staticmethod
        async def get_info(task_id, context):  # noqa: ANN001,ANN201
            class _Config:
                # 产品直接读这两个字段（见投递循环）——替身按同一取值面构造。
                #
                # **URL 用 `file://` 而非「未受信任主机」**：受信任清单已随权威取消，
                # 那样的 URL 现在形态合法、会走到投递、本判据失去锚点。
                url = "file:///etc/passwd"
                token = ""

            return [_Config()]

    sender = TrustedWebhookSender(
        _Client(), _Store(),
        settings=WebhookSettings(enabled=True),
    )

    # **用真实事件类型**：终态判定按协议类型做，自造的鸭子对象会在第一步就被判非终态——
    # 那样这条判据根本走不到投递，变异时也不会转红。实测踩过一次。
    from a2a.types import TaskStatusUpdateEvent
    from a2a.types.a2a_pb2 import TASK_STATE_COMPLETED

    event = TaskStatusUpdateEvent()
    # 用具名常量而非裸数字——与产品代码的终态集合同源。
    event.status.state = TASK_STATE_COMPLETED
    await sender.send_notification("task-1", event)
    assert sent == [], f"未受信目标收到了任务报文：{sent}"


# ── 六 · 来源解析的取值顺序与失效方向 ─────────────────────────
def test_dedupe_ttl_has_no_ambient_override() -> None:
    """判重存活期**不接受环境变量一类的外部覆盖**。

    常量本身有判据守着，但若加一个环境覆盖分支，运维改一个变量就能把它降到几十秒——
    而判据仍然全绿。安全相关的取值要么写死、要么经装配参数显式传入（可被判据覆盖），
    不能从进程环境里悄悄读。

    **这条判据能失败**：构造函数改成从环境变量读即转红。
    """
    import inspect
    import os

    from agent_runtime.adapters.inbound.a2a import push_receiver

    source = inspect.getsource(push_receiver.PushCallbackReceiver.__init__)
    assert "environ" not in source and "getenv" not in source, (
        "判重存活期或其它构造参数从进程环境读取——运维改一个变量即绕过判据"
    )
    os.environ["A2A_DEDUPE_TTL_S"] = "60"
    try:
        receiver = _receiver(WebhookSettings(enabled=False))
        assert receiver._ttl_s == DEFAULT_DEDUPE_TTL_S, (  # noqa: SLF001
            f"存活期被环境变量覆盖为 {receiver._ttl_s}"  # noqa: SLF001
        )
    finally:
        os.environ.pop("A2A_DEDUPE_TTL_S", None)


def test_bounded_constants_stay_within_sane_range() -> None:
    """几个「上限/生存期」常量保持在合理量级。

    它们各自承载一条约束：推送配置的存活期决定长任务的终态通知投不投得出；
    翻页止损决定一次回调会不会退化成长任务；内联上限决定多大的报文会被直接塞进回调体。
    改大或改小都不报错——**没有任何行为会立刻出错，出错时离改动很远**。

    **这条判据能失败**：任一常量改出量级即转红。
    """
    from agent_runtime.adapters.inbound.a2a import webhook as webhook_mod
    from agent_runtime.adapters.outbound.remote import batch_runner as batch_mod

    # 推送配置的存活期**不再是本模块的独立常量**——它取 `TaskStoreTTL`，与 Task 快照同源
    #（理由见 `adapters/inbound/a2a/webhook.py` 的类文档与台账 H-1）。
    #
    # 本条原先断言 `600 <= _TTL_SECONDS <= 86400`。**那个上限与本判据自述的理由自相矛盾**：
    # 上面写着「推送配置的存活期决定长任务的终态通知投不投得出」，而 Task 快照活 604800 秒时，
    # 配置活 86400 秒照样投不出——上限 86400 是随手定的量级护栏，不是从那条理由推出来的。
    # 改的是取值不是理由：**「不短于 Task」这条真正的约束由
    # `agent_runtime/tests/test_push_config_outlives_task.py` 守**，本条只留量级护栏，
    # 两条各守一件事、不重复。
    config_ttl = webhook_mod.TaskStoreTTL().ttl_s
    assert 600 <= config_ttl <= 30 * 86400, (
        f"推送配置存活期 {config_ttl} 秒超出合理量级（低于 10 分钟或高于 30 天）"
    )
    assert 100 <= batch_mod._MAX_SHADOW_SCAN <= 100_000, (  # noqa: SLF001
        f"翻页止损 {batch_mod._MAX_SHADOW_SCAN} 超出合理量级——"  # noqa: SLF001
        "过大等于没有止损，过小会让正常批次认领不到"
    )
    assert 4096 <= WebhookSettings().max_inline_bytes <= 1_048_576, (
        f"内联载荷上限 {WebhookSettings().max_inline_bytes} 超出合理量级"
    )


def test_todolist_key_prefix_is_namespaced() -> None:
    """待办清单的键前缀带属主命名空间，且与其它键面不冲突。

    键空间隔离是契约：同族的任务键、判重键都有判据守着，唯独这条没有。
    前缀改成与别人相同，两类数据会在同一个键空间里互相覆盖。

    **这条判据能失败**：前缀改成其它键面的前缀即转红。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import DEFAULT_DEDUPE_KEY_PREFIX
    from agent_runtime.adapters.inbound.a2a.task_store import _KEY_PREFIX as TASK_PREFIX
    from agent_runtime.application.todolist_seam import DEFAULT_TODOLIST_KEY_PREFIX

    prefixes = [TASK_PREFIX, DEFAULT_DEDUPE_KEY_PREFIX, DEFAULT_TODOLIST_KEY_PREFIX]
    assert len(set(prefixes)) == len(prefixes), f"键前缀相同，键空间会互相覆盖：{prefixes}"
    for other in (TASK_PREFIX, DEFAULT_DEDUPE_KEY_PREFIX):
        assert not DEFAULT_TODOLIST_KEY_PREFIX.startswith(other), (
            f"待办键前缀 {DEFAULT_TODOLIST_KEY_PREFIX!r} 落在 {other!r} 的键空间内"
        )


# ── 八 · 容量与次数上限：直接断言取值范围 ────────────────────


def test_capacity_and_retry_bounds_stay_finite() -> None:
    """早到回调容量与重订阅次数保持在有限且合理的量级。

    **这两条不能靠「改了看判据红不红」来守**：把它们改大不会让判据转红，而是让
    判据集根本跑不完——独立验证实测到单个进程涨到数十 G。失效形态是资源耗尽，
    不是断言失败，所以变异式的守护对它们无效，只能直接断言取值范围。

    各自承载的约束：早到回调表是无界增长的唯一闸门（回调可能永远等不到它的批次）；
    重订阅次数决定断流后重试多久放弃——改大等于永不放弃。

    **这条判据能失败**：任一上限改出量级即转红。
    """
    from agent_runtime.adapters.outbound.remote import batch_runner as batch_mod
    from agent_runtime.adapters.outbound.remote import resilient_stream as stream_mod

    assert 16 <= batch_mod._EARLY_CALLBACK_CAPACITY <= 10_000, (  # noqa: SLF001
        f"早到回调容量 {batch_mod._EARLY_CALLBACK_CAPACITY} 超出合理量级——"  # noqa: SLF001
        "过大等于无界增长，过小会丢掉正常的早到回调"
    )
    assert 1 <= stream_mod.DEFAULT_MAX_RESUBSCRIBES <= 10, (
        f"重订阅次数上限 {stream_mod.DEFAULT_MAX_RESUBSCRIBES} 超出合理量级——"
        "过大等于永不放弃，断流后会一直重试"
    )
