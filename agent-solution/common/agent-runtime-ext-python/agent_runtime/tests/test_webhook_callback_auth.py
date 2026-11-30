# coding: utf-8

"""回调出站认证头（Feat-Func-043b §4.8，详设条目 DS-0c2fe020c94e，判据 C13）。

## 它防的是什么

- 推送投递件只发 ``X-A2A-Notification-Token``、不发 ``Authorization``——上游
  ``HttpPushNotificationSender`` 与权威测试计划 F1 的预期都是 ``Authorization``；
  只发协议令牌头的接收方依赖不能丢，故两头并发是加性的。
- ``token`` 空白而 ``authentication`` 不完整时拼出畸形头（如 ``Authorization:  ``）。
- 投递失败日志带异常文本——URL 里的凭据跟着进日志。

## 期望值来源

详设 ``Feat-Func-043b`` §4.8 头表（``token`` 非空白则 ``Bearer <token>`` 并保留
``X-A2A-Notification-Token``、``token`` 优先；否则 ``authentication`` 的 scheme 与
credentials 均非空才发 ``<scheme> <credentials>``、scheme 忽略大小写等于 Bearer 时
统一写成 ``Bearer``；其余照发）与「凭据不进日志：只记目标主机与异常类名」；E18
（字段不全不报错、不加 Authorization）。
"""

from __future__ import annotations

import asyncio
import logging

import pytest

pytest.importorskip("a2a")
from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_COMPLETED,
    AuthenticationInfo,
    TaskPushNotificationConfig,
    TaskStatus,
    TaskStatusUpdateEvent,
)

from agent_runtime.adapters.inbound.a2a.webhook import (  # noqa: E402
    TrustedWebhookSender,
    WebhookSettings,
)

_SENTINEL = "SENTINEL-CB-CRED-41fa"


def _settings() -> WebhookSettings:
    return WebhookSettings(enabled=True, allowed_hosts=["peer.internal"], allowed_schemes=["https"])


def _cfg(token: str = "", scheme: str = "", credentials: str = "") -> TaskPushNotificationConfig:
    return TaskPushNotificationConfig(
        id="c1",
        url="https://peer.internal/cb",
        token=token,
        **(
            {"authentication": AuthenticationInfo(scheme=scheme, credentials=credentials)}
            if scheme or credentials
            else {}
        ),
    )


def _completed_event() -> TaskStatusUpdateEvent:
    return TaskStatusUpdateEvent(task_id="t1", status=TaskStatus(state=TASK_STATE_COMPLETED))


class _FakeResp:
    def raise_for_status(self) -> None:
        pass


class _FakeHttpx:
    def __init__(self, fail_with: Exception | None = None):
        self.calls: list[dict] = []
        self._fail_with = fail_with

    async def post(self, url, json, headers):
        self.calls.append({"url": url, "json": json, "headers": headers})
        if self._fail_with is not None:
            raise self._fail_with
        return _FakeResp()


class _FakeStore:
    def __init__(self, configs: list):
        self._configs = configs

    async def get_info(self, task_id: str, context=None):
        return list(self._configs)


def _send(cfg: TaskPushNotificationConfig, fail_with: Exception | None = None):
    http = _FakeHttpx(fail_with=fail_with)
    sender = TrustedWebhookSender(http, _FakeStore([cfg]), settings=_settings())
    asyncio.run(sender.send_notification("t1", _completed_event()))
    return http


# ── 头表（详设 §4.8） ─────────────────────────────────────────


def test_authentication_fields_are_strings_framework_premise() -> None:
    """框架前提（§12.7）：AuthenticationInfo 的 scheme/credentials 是 str。

    若是 enum，``_auth_headers`` 的 ``scheme.lower()`` 会在运行期炸，而按字符串
    构造的判据恰好掩盖。前提一变，本条当场红。
    """
    auth = AuthenticationInfo(scheme="Basic", credentials="x")
    assert isinstance(auth.scheme, str)
    assert isinstance(auth.credentials, str)
    default = AuthenticationInfo()
    assert isinstance(default.scheme, str)
    assert isinstance(default.credentials, str)


def test_token_non_blank_sends_bearer_and_keeps_protocol_token() -> None:
    """token 非空白：Authorization: Bearer <token>；另保留 X-A2A-Notification-Token。"""
    http = _send(_cfg(token="tok9"))
    headers = http.calls[0]["headers"]
    assert headers["Authorization"] == "Bearer tok9"
    assert headers["X-A2A-Notification-Token"] == "tok9"
    assert headers["X-A2A-Notification-Id"] == "t1:TASK_STATE_COMPLETED"


def test_token_takes_priority_over_authentication() -> None:
    """token 非空白时 authentication 被忽略（token 优先，上游同）。"""
    http = _send(_cfg(token="tok9", scheme="Basic", credentials="ignored"))
    headers = http.calls[0]["headers"]
    assert headers["Authorization"] == "Bearer tok9"
    assert "X-A2A-Notification-Token" in headers
    assert "ignored" not in str(headers)


def test_blank_token_with_full_authentication_sends_scheme_credentials() -> None:
    """token 空白、scheme 与 credentials 均非空：Authorization: <scheme> <credentials>。"""
    http = _send(_cfg(token="", scheme="Basic", credentials="dXNlcjpwY3c="))
    headers = http.calls[0]["headers"]
    assert headers["Authorization"] == "Basic dXNlcjpwY3c="
    assert "X-A2A-Notification-Token" not in headers


def test_lowercase_bearer_scheme_is_normalized() -> None:
    """scheme 忽略大小写等于 Bearer 时统一写成 Bearer。"""
    http = _send(_cfg(token="", scheme="bearer", credentials="abc"))
    assert http.calls[0]["headers"]["Authorization"] == "Bearer abc"
    http = _send(_cfg(token="", scheme="BEARER", credentials="abc"))
    assert http.calls[0]["headers"]["Authorization"] == "Bearer abc"


@pytest.mark.parametrize(
    ("token", "scheme", "credentials", "why"),
    [
        ("", "Basic", "", "只有 scheme"),
        ("", "", "abc", "只有 credentials"),
        ("", "", "", "authentication 缺失"),
        ("   ", "", "", "token 是空白串且无 authentication"),
    ],
    ids=["scheme-only", "credentials-only", "no-auth", "blank-token"],
)
def test_incomplete_authentication_adds_no_authorization(
    token: str, scheme: str, credentials: str, why: str
) -> None:
    """E18：字段不全不加 Authorization，其余照发（不报错、照投）。"""
    http = _send(_cfg(token=token, scheme=scheme, credentials=credentials))
    assert len(http.calls) == 1
    headers = http.calls[0]["headers"]
    assert "Authorization" not in headers
    assert "X-A2A-Notification-Token" not in headers
    assert headers["X-A2A-Notification-Id"] == "t1:TASK_STATE_COMPLETED"
    del why


def test_token_is_treated_by_whiteness_not_truthiness() -> None:
    """非空白判定：单空格不算 token（拼出 'Bearer   ' 的畸形头不允许存在）。"""
    http = _send(_cfg(token="  ", scheme="Basic", credentials="xy"))
    assert http.calls[0]["headers"].get("Authorization") == "Basic xy"


# ── 凭据不进日志 ──────────────────────────────────────────────


def test_delivery_failure_log_carries_exception_object_along_current(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """投递失败日志沿现行、带异常对象（§4.8，照上游 log.warn(…, e)）：

    异常文本（可能含 URL）入日志；凭据不进异常是应用责任（详设 §13 登记
    疑似上游缺陷待报）。
    """
    boom = RuntimeError(f"connect to https://peer.internal/cb?token={_SENTINEL} failed")
    with caplog.at_level(logging.ERROR, logger="agent_runtime.adapters.inbound.a2a.webhook"):
        _send(_cfg(token="tok9"), fail_with=boom)
    records = [r for r in caplog.records if r.levelno >= logging.ERROR]
    assert records, "投递失败没有记日志——唯一线索丢了"
    joined = "\n".join(r.getMessage() for r in records)
    assert str(boom) in joined  # 沿现行：异常对象入日志（含异常文本）
    assert "peer.internal" in joined
    assert "RuntimeError" in joined


def test_credentials_headers_never_logged_on_failure(caplog: pytest.LogCaptureFixture) -> None:
    """请求头不入失败日志：异常对象照记（沿现行），但 Authorization 头值不入日志。"""
    boom = RuntimeError("post failed")
    with caplog.at_level(logging.ERROR, logger="agent_runtime.adapters.inbound.a2a.webhook"):
        _send(_cfg(token="", scheme="Basic", credentials=_SENTINEL), fail_with=boom)
    joined = "\n".join(r.getMessage() for r in caplog.records if r.levelno >= logging.ERROR)
    assert _SENTINEL not in joined  # 头值不在异常文本里，也不应被单独记入日志


def test_t95_push_callback_url_embedded_credentials_is_refused_before_delivery(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """T95：推送配置的回调 URL 内嵌凭据（https://user:SENTINEL@receiver.example/hook）→ 投递前即拒、不发请求。

    照上游 `A2aPushNotificationCallbackUrlPolicy.hasValidComponents`（带用户信息即不合法）与
    `HttpPushNotificationSender.deliver`（不合法记一条拒绝、不发送）。此前本用例假定这类 URL
    会被投递、只断言失败日志带异常对象；带用户信息的目标现在到不了发送那一步，
    凭据随投递异常原文进日志的路径也就不存在了。
    """
    sentinel = "SENTINEL-T95"
    url = f"https://user:{sentinel}@receiver.example/hook"
    cfg = TaskPushNotificationConfig(
        id="c95",
        url=url,
        token="",
        authentication=AuthenticationInfo(scheme="Basic", credentials="unused"),
    )
    with caplog.at_level(logging.WARNING, logger="agent_runtime.adapters.inbound.a2a.webhook"):
        http = _send(cfg, fail_with=RuntimeError(f"connection to {url} refused"))
    assert http.calls == [], f"内嵌凭据的回调目标被投递了：{http.calls}"
    joined = "\n".join(r.getMessage() for r in caplog.records)
    assert "拒绝投递" in joined
    assert sentinel not in joined
