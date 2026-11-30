# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""FEAT-001 webhook 终态回调：config store 持久化/信任校验 + sender 终态过滤/allowlist（venv）。

依赖 a2a-sdk（类型）+ fakeredis（RuntimeRedisClient）+ fake httpx client。裸环境自动跳。
对外 webhook 契约（终态过滤/body/headers/稳定 ID/payloadRef）按存量逐字节核。
"""
from __future__ import annotations

import asyncio
import logging

import pytest

pytest.importorskip("a2a")
pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    TASK_STATE_WORKING,
    Task,
    TaskPushNotificationConfig,
    TaskStatus,
    TaskStatusUpdateEvent,
)
from a2a.utils.errors import InvalidParamsError  # noqa: E402

from agent_runtime.adapters.inbound.a2a.webhook import (  # noqa: E402
    RedisPushNotificationConfigStore,
    TrustedWebhookSender,
    WebhookSettings,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import (
    StandaloneRuntimeRedisClient,  # noqa: E402
)
from agent_runtime.tests._non_https_fixtures import FTP_CALLBACK_URL
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_113_7


def _run(coro):
    return asyncio.run(coro)


def _settings(**kw):
    kw.setdefault("enabled", True)
    kw.setdefault("allowed_hosts", ["peer.internal"])
    kw.setdefault("allowed_schemes", ["https"])
    return WebhookSettings(**kw)


def _store(settings=None):
    cache = StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis())
    return RedisPushNotificationConfigStore(cache, settings=settings or _settings())


def _cfg(url="https://peer.internal/cb", cid="c1", token=""):
    return TaskPushNotificationConfig(id=cid, url=url, token=token)


class _FakeResp:
    def raise_for_status(self):
        pass


class _FakeHttpx:
    def __init__(self, fail=False):
        self.calls = []
        self._fail = fail

    async def post(self, url, json, headers):
        self.calls.append({"url": url, "json": json, "headers": headers})
        if self._fail:
            raise RuntimeError("connection refused")
        return _FakeResp()


# ── config store ──────────────────────────────────────────────────────────
def test_set_get_roundtrip():
    async def run():
        store = _store()
        await store.set_info("t1", _cfg(), None)
        return await store.get_info("t1", None)

    configs = _run(run())
    assert len(configs) == 1
    assert configs[0].url == "https://peer.internal/cb"


def test_set_info_accepts_a_public_host_outside_the_allowlist():
    """不在受信任主机清单内的主机，只要解析到的全是公网地址即受理。

    照上游 `A2aPushNotificationCallbackUrlPolicy.callbackUri`：清单只是越过非公网拒绝的
    放行通道，不在清单内本身不是拒绝理由。目标用公网地址字面量，解析原样返回、不出网。

    **这条判据能失败**：把「不在清单内即拒」加进校验，本例立刻转红。
    """
    url = f"https://{TEST_NET_IP_113_7}/cb"

    async def run():
        store = _store()
        await store.set_info("t1", _cfg(url=url), None)
        return await store.get_info("t1", None)

    configs = _run(run())
    assert configs and configs[0].url == url, f"公网回调目标被拒了：{configs}"


def test_set_info_rejects_a_url_whose_scheme_is_not_http_or_https():
    """协议不是 http/https 即拒——这一条权威保留，且是形态判定不是信任判定。

    权威
    `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:175`
    的错误场景 `callback URL invalid`：URL 不是绝对 URI、scheme 不是 http / https
    或 host 为空时，必须拒绝内联 callback 配置。

    **这条判据能失败**：去掉协议判定即转红。
    """
    async def run():
        await _store().set_info("t1", _cfg(url=FTP_CALLBACK_URL), None)

    #: 注册受理侧回协议库的参数错误（`-32602`，上游 `validateCallbackUrl` 同）。
    with pytest.raises(InvalidParamsError):
        _run(run())


def test_set_info_rejects_a_url_without_a_host():
    """主机为空即拒——权威三项形态判据里的另一项。

    **这条判据能失败**：去掉主机判定即转红。
    """
    async def run():
        await _store().set_info("t1", _cfg(url="https:///cb"), None)

    #: 注册受理侧回协议库的参数错误（`-32602`，上游 `validateCallbackUrl` 同）。
    with pytest.raises(InvalidParamsError):
        _run(run())


def test_delete_info_removes():
    async def run():
        store = _store()
        await store.set_info("t1", _cfg(), None)
        await store.delete_info("t1", None)
        return await store.get_info("t1", None)

    assert _run(run()) == []


# ── sender ────────────────────────────────────────────────────────────────
def _completed_event():
    return Task(id="t1", status=TaskStatus(state=TASK_STATE_COMPLETED))


def _completed_status_event():
    """**生产路径上真正被投递的那种事件**。

    协议库把流上的原始事件原样交给发送器
    （`.venv/lib/python3.12/site-packages/a2a/server/tasks/push_notification_sender.py:10`
    的 `PushNotificationEvent = Task | TaskStatusUpdateEvent | TaskArtifactUpdateEvent`），
    而我方执行器产的终态事件恒是 `TaskStatusUpdateEvent`
    （`agent_runtime/adapters/inbound/a2a/executor.py` 补终态那一处）。

    本文件其余判据喂的是 `Task`——它天生带 `id`，于是「发出去的到底是不是 Task」
    这件事在那些判据里没有区分力。实测：变异「投射退回原样事件」在 `Task` 替身下
    **不转红**。凡断言回调报文形态的判据，替身必须是这一种。
    """

    return TaskStatusUpdateEvent(
        task_id="t1", context_id="c1", status=TaskStatus(state=TASK_STATE_COMPLETED)
    )


def test_terminal_state_posts_with_stable_id():
    """终态回调用标准信封投递，通知标识稳定。

    权威 `FEAT-001:132` MUST：投递失败不得回滚或改变任务终态，实现可重试
    同一通知但**须保持通知标识稳定**；`FEAT-001:78` 要求回调报文复用同步
    调用的结果表面，不另造回调专用信封。

    另据 `FEAT-001:57` MUST（HTTP callback 传输）：runtime-to-runtime 的异步完成通知
    以 **HTTP POST 到固定 callback receiver** 为事实要求。本判据核对投递确实是一次
    HTTP POST、打到配置的地址、并带上协议约定的通知标识与令牌头。
    """
    async def run():
        settings = _settings()
        store = _store(settings)
        await store.set_info("t1", _cfg(token="tok9"), None)
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, store, settings=settings)
        await sender.send_notification("t1", _completed_event())
        return http

    http = _run(run())
    assert len(http.calls) == 1
    call = http.calls[0]
    assert call["url"] == "https://peer.internal/cb"
    assert call["headers"]["X-A2A-Notification-Id"] == "t1:TASK_STATE_COMPLETED"
    assert call["headers"]["X-A2A-Notification-Token"] == "tok9"
    # **回调体复用 `SendMessage` 的 JSON-RPC response/result 表面**（权威
    # `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:78`）。
    # 上一版断言的是顶层 `taskId` / `state` 两个**自造字段**——它们正是权威
    # `:47` 与 `:121` 明禁的「为 callback 单独发明的强制字段」。
    body = call["json"]
    assert body["jsonrpc"] == "2.0"
    assert body["result"]["task"]["id"] == "t1"
    assert body["result"]["task"]["status"]["state"] == "TASK_STATE_COMPLETED"
    assert "taskId" not in body and "state" not in body and "event" not in body, (
        f"回调体里仍有为 callback 发明的顶层字段：{sorted(body)}"
    )


def test_non_terminal_state_does_not_post():
    """中间态一次投递都不发生。

    权威 `FEAT-001:47` MUST（callback 触发范围）：callback **只在** Task 进入结果性状态时
    触发；submitted、working、progress、artifact update 等中间态不得作为当前版本的
    callback 主路径。

    另据 `FEAT-001:129`：callback 只在 Task 进入**结果性状态之后**触发。
    本判据从反面锁住这条边界：结果性状态尚未到达时，投递一次都不发生。
    """
    async def run():
        settings = _settings()
        store = _store(settings)
        await store.set_info("t1", _cfg(), None)
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, store, settings=settings)
        working = TaskStatusUpdateEvent(
            task_id="t1", status=TaskStatus(state=TASK_STATE_WORKING)
        )
        await sender.send_notification("t1", working)
        return http

    assert _run(run()).calls == []


def test_no_config_no_post():
    async def run():
        settings = _settings()
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, _store(settings), settings=settings)
        await sender.send_notification("t1", _completed_event())
        return http

    assert _run(run()).calls == []


def test_delivery_failure_swallowed(caplog):
    """投递失败被吞在通知侧，不回写任务终态，**且留下可观察的失败事实**。

    权威 `FEAT-001:174` MUST 并列两个动作：投递失败**不得改变任务终态**，
    **须保留可观察的投递失败事实**并允许按稳定标识重试。终态与投递状态是两件事——
    把投递失败写回终态，调用方会以为任务本身失败了。

    **两个动作都要有考核面**：上一版只断言了第一个，注释写着「失败只记日志」而
    那句话零考核——变异实测（删掉那行 `_logger.warning`）**零红**。
    这与 FEAT-027 的残缺标签日志是同一种形态：权威把日志与另一个动作并列时，
    它就是必做动作，不是诊断装饰。

    **失败事实要能定位到是哪一次投递**：只记「投递失败了」而不带任务标识，
    运维拿它查不出是谁——那样的日志存在与否对排查没有差别。
    """

    async def run():
        settings = _settings()
        store = _store(settings)
        await store.set_info("t1", _cfg(), None)
        http = _FakeHttpx(fail=True)
        sender = TrustedWebhookSender(http, store, settings=settings)
        await sender.send_notification("t1", _completed_event())
        return http

    with caplog.at_level(logging.WARNING):
        http = _run(run())

    assert len(http.calls) == 1  # 尝试投递了但失败被吞
    warned = [r.message for r in caplog.records if r.levelno >= logging.WARNING]
    assert warned, "投递失败没留下任何可观察事实（FEAT-001:174 的两个动作只做了一个）"
    assert any("t1" in m for m in warned), (
        f"失败日志里没有任务标识，运维查不出是哪一次投递：{warned}"
    )


def test_the_callback_result_carries_a_task_not_a_status_event():
    """`result.task` 里放的必须是 **Task 表面**，带 `id`。

    ## 修前放的是状态更新事件

    协议库交给发送器的是流上的原始事件
    （`.venv/lib/python3.12/site-packages/a2a/server/tasks/push_notification_sender.py:10`
    的三选一），而我方执行器的终态事件恒是 `TaskStatusUpdateEvent`——
    它的键面是 `taskId` / `contextId` / `status`，**没有 `id`**。
    发送侧直接 `MessageToDict(event)` 就把它当 Task 放进了 `result.task`。

    权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:78`
    是 MUST：「必须复用 `SendMessage` 的 JSON-RPC response/result 表面：
    **以 A2A Task/Message 表达** taskId、状态、结果或错误」。

    实测后果：上游 Java 的回调接收控制器
    （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/controller/a2a/A2aPushNotificationCallbackController.java:127`）
    判 `parsed.id()` 为空即抛 `"callback result.task.id is required"` → 400，
    **我方发给上游 runtime 的终态回调被整条拒收**。

    **这条判据能失败**：把投射退回 `MessageToDict(event)` 立刻转红。
    """
    async def run():
        settings = _settings()
        store = _store(settings)
        await store.set_info("t1", _cfg(), None)
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, store, settings=settings)
        await sender.send_notification("t1", _completed_status_event())
        return http.calls[0]["json"]

    task = _run(run())["result"]["task"]

    assert "id" in task, (
        f"`result.task` 缺 `id`——上游接收端会 400 拒收整条回调：{sorted(task)}"
    )
    assert task["id"] == "t1", f"任务标识不对：{task['id']!r}"
    assert "taskId" not in task, (
        f"`result.task` 里出现了 `taskId`——那是状态更新事件的键面，不是 Task：{sorted(task)}"
    )
    assert task.get("status", {}).get("state") == "TASK_STATE_COMPLETED", (
        f"终态没带上：{task.get('status')!r}"
    )


@pytest.mark.parametrize("as_task", [False, True], ids=["status-event", "task"])
def test_protobuf_numbers_in_the_callback_body_stay_doubles_like_upstream(as_task):
    """推送回调报文里 protobuf 结构值的数字保持双精度，与上游 Java 保留浮点表示一致。"""
    event = _completed_status_event()
    event.status.message.metadata.update({"_interrupt": {"index": 3, "ratio": 0.5}})
    if as_task:
        task = Task(id="t1", context_id="c1")
        task.status.CopyFrom(event.status)
        event = task

    async def run():
        settings = _settings()
        store = _store(settings)
        await store.set_info("t1", _cfg(), None)
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, store, settings=settings)
        await sender.send_notification("t1", event)
        return http.calls[0]["json"]

    carried = _run(run())["result"]["task"]["status"]["message"]["metadata"]["_interrupt"]
    assert isinstance(carried["index"], float) and carried["index"] == 3.0, carried
    assert carried["ratio"] == 0.5, carried


def test_large_payload_uses_standard_task_reference():
    """超限载荷退化为标准任务引用，不自造字段。

    权威 `FEAT-001:49` MUST：文件类、多模态类、大正文或超出承载策略的结果，
    须沿用同步调用结果里的标准引用形态——自造引用字段会让调用方
    按两套规则解析同一个回调。

    另据 `FEAT-001:131`：超过回调承载策略的结果必须沿用协议可表达的 artifact、
    file/data part、metadata 或 Task 查询引用，**不为 callback 单独定义强制字段**。
    本判据核对超限时退化为标准 Task 引用，且报文里没有为回调自造的顶层字段。
    """
    async def run():
        settings = _settings(max_inline_bytes=10)  # 强制超限
        store = _store(settings)
        await store.set_info("t1", _cfg(), None)
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, store, settings=settings)
        await sender.send_notification("t1", _completed_event())
        return http.calls[0]["json"]

    body = _run(run())
    # **大载荷走标准的 Task 查询引用，不发明字段**（权威 `FEAT-001:49` MUST：
    # 「必须沿用 `SendMessage` result 中 SDK/A2A 可表达的 artifact、file/data part、
    # metadata 或 Task 查询引用，**不得为 callback 单独发明强制字段**」）。
    #
    # **上一版这条判据断言的正是它自己所属详设禁止的那个字段**：
    # 详设 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-001b-standardized-agent-service-entrypoint.md:1535`
    # 写着「载荷中**无自定义结果字段**……这条判据必须能失败——为回调新增任何结果字段即红」，
    # 而同文 `:1569` 把验证物指向的就是这条用例。**判据与验证物互为反面，
    # 于是那条 MUST 在判据层面等于无人看守。**
    assert "payloadRef" not in body, "`payloadRef` 是自造字段，权威明禁"
    assert body["jsonrpc"] == "2.0"
    assert body["result"]["task"] == {
        "id": "t1", "status": {"state": "TASK_STATE_COMPLETED"}
    }, f"超限时应退化为标准 Task 引用（标识 + 状态），实际 {body['result']!r}"


def test_our_sender_and_receiver_meet_on_the_contract_path():
    """我方发送侧与接收侧经**契约路径**相接，不靠退化兜底。

    接收侧 `agent_runtime/adapters/inbound/a2a/push_receiver.py` 的 `_extract_task_id`
    首选 `result.task.id`（对齐上游 Java 的回调控制器 `A2aPushNotificationCallbackController`
    的 `callbackTask`：取 `result` 的 `task` 成员，缺失即判请求非法），
    末尾才有 `body["taskId"]` 兜底，并在文档里明写「两种退化形态一并容纳，
    但**它们不是契约**」。

    上一版我方发出的报文里根本没有 `result`，**自己的两端只能走那条非契约兜底**——
    独立审计点名。同样的形态错配也出现在
    `agent_runtime/adapters/outbound/remote/batch_runner.py` 的 `_payload_digest`
    （先下钻 `result.task.status.state`，对我方自己的报文全部走退化分支）。

    这条判据能失败：把回调体改回 `{"taskId", "state", "event"}` 那套，
    接收侧取到的就不再来自 `result.task.id`，本例转红。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import _extract_task_id

    async def run():
        settings = _settings()
        store = _store(settings)
        await store.set_info("t1", _cfg(), None)
        http = _FakeHttpx()
        sender = TrustedWebhookSender(http, store, settings=settings)
        await sender.send_notification("t1", _completed_event())
        return http.calls[0]["json"]

    body = _run(run())
    # 去掉退化兜底那一路之后仍要取得到——这才叫「走契约路径」
    contract_only = {"jsonrpc": body["jsonrpc"], "result": body["result"]}
    assert _extract_task_id(contract_only) == "t1", (
        f"接收侧无法从契约路径取到任务标识：{contract_only!r}"
    )


def test_passing_a_host_allowlist_does_not_warn_that_it_is_inert(caplog) -> None:
    """宿主传入受信任主机清单时**不再告警「不参与判定」**：清单现在参与判定。

    清单照上游 `A2AProperties.callbackAllowedHosts` 恢复为放行通道（见 `validate_callback_url`），
    旧告警说它「不参与任何判定」，留着就是一条与行为相反的日志。

    **这条判据能失败**：把旧告警加回去，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.adapters.inbound.a2a.webhook"):
        settings = WebhookSettings(enabled=True, allowed_hosts=["callbacks.corp.example"])

    assert settings.allowed_hosts == ["callbacks.corp.example"]
    assert not [r for r in caplog.records if "allowed_hosts" in r.getMessage()], (
        "传入主机清单时仍告警它不生效"
    )


def test_not_passing_an_allowlist_stays_silent(caplog) -> None:
    """不传清单时**不告警**——否则每个正常装配都会刷出一条无关警告。

    与上一条一起把行为夹住：只锁「传了要告警」时，把告警写成无条件输出也能过，
    而那会让日志里长期漂着一条对绝大多数部署毫无意义的警告，真正的告警反被淹没。

    **这条判据能失败**：把告警改成无条件输出，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.adapters.inbound.a2a.webhook"):
        WebhookSettings(enabled=True)

    assert not [r for r in caplog.records if "allowed_hosts" in r.getMessage()], (
        "没传清单却告警了"
    )
