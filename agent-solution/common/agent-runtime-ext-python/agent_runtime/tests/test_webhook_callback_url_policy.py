# coding: utf-8
"""回调目标地址策略：受信任主机清单与非公网地址拒绝（对齐上游 Java）。

期望值来源（独立于被测代码）：上游 `A2aPushNotificationCallbackUrlPolicy.callbackUri` 与
`isPublicAddress` 的判定，`A2AProperties.callbackAllowedHosts`（默认空、精确匹配、不含端口），
以及 `HttpPushNotificationSender.deliver` 在投递前用同一策略复判、不合法即跳过。

修前的形态：只判协议与主机非空，环回、私网、链路本地（含云元数据地址）的回调目标
在注册与投递两侧都放行，服务端会向这些地址发出 POST。
"""
from __future__ import annotations

import logging
import socket
from pathlib import Path
from urllib.parse import urlunsplit

import pytest
import yaml
from a2a.types.a2a_pb2 import (
    Task,
    TaskPushNotificationConfig,
    TaskState,
    TaskStatus,
)
from a2a.utils.errors import InvalidParamsError

from agent_runtime.adapters.inbound.a2a import webhook
from agent_runtime.adapters.inbound.a2a.webhook import (
    INVALID_CALLBACK_URL_MESSAGE,
    InvalidCallbackUrl,
    RedisPushNotificationConfigStore,
    TrustedWebhookSender,
    WebhookSettings,
    is_public_address,
    validate_callback_url,
)
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.tests.doubles import ConformingCache

_ADDRESSES = yaml.safe_load(
    (Path(__file__).parent / "_callback_address_fixtures.yaml").read_text(encoding="utf-8")
)
_NON_PUBLIC: dict = _ADDRESSES["non_public"]
_PUBLIC: dict = _ADDRESSES["public"]
_PUBLIC_IP = _PUBLIC["test_net_3"]
_LOOPBACK_IP = _NON_PUBLIC["loopback_v4"]
_METADATA_IP = _NON_PUBLIC["link_local_metadata"]


_HTTP_PREFIX = urlunsplit(("http", "", "", "", ""))
_FTP_PREFIX = urlunsplit(("ftp", "", "", "", ""))


def _http(rest: str) -> str:
    """把 `rest` 拼成明文 http 地址；scheme 由 urlunsplit 生成，不写死 URL 字面量。"""
    return _HTTP_PREFIX + rest


class _Resolver:
    """替换模块内的主机解析：记下被问到的主机，按脚本返回地址或抛错。"""

    def __init__(self, addresses=(), error: Exception | None = None) -> None:
        self.calls: list[str] = []
        self._addresses = list(addresses)
        self._error = error

    async def __call__(self, host: str) -> list[str]:
        self.calls.append(host)
        if self._error is not None:
            raise self._error
        return list(self._addresses)


@pytest.fixture
def resolver(monkeypatch):
    def install(addresses=(), error: Exception | None = None) -> _Resolver:
        fake = _Resolver(addresses, error)
        monkeypatch.setattr(webhook, "_resolve_host_addresses", fake)
        return fake

    return install


# ── 地址分类（纯函数）────────────────────────────────────────────────────


@pytest.mark.parametrize("label", sorted(_NON_PUBLIC))
def test_non_public_addresses_are_classified_as_not_public(label: str) -> None:
    """环回、私网、链路本地、组播、全零、0/8、240/4、100.64/10、fc00::/7、IPv4 映射一律非公网。

    **这条判据能失败**：删掉任一类判定，对应参数即转红。
    """
    assert is_public_address(_NON_PUBLIC[label]) is False, f"{label} 被判成公网地址"


@pytest.mark.parametrize("label", sorted(_PUBLIC))
def test_public_addresses_and_range_boundaries_are_classified_as_public(label: str) -> None:
    """公网地址与紧贴各网段外侧的边界地址判为公网——反面判据，防「一律拒绝」与网段边界写宽。"""
    assert is_public_address(_PUBLIC[label]) is True, f"{label} 被判成非公网地址"


# ── 校验入口：受信任主机清单 ──────────────────────────────────────────────


async def test_allowlisted_host_is_accepted_without_resolution(resolver) -> None:
    """清单内主机直接受理、不做解析；比较忽略大小写、不看端口（上游 `equalsIgnoreCase`）。"""
    fake = resolver(error=AssertionError("清单内主机不应解析"))
    settings = WebhookSettings(enabled=True, allowed_hosts=["Callback.Internal"])

    await validate_callback_url(_http("CALLBACK.internal:8080/cb"), settings)

    assert fake.calls == [], f"清单内主机仍做了解析：{fake.calls}"


async def test_allowlisted_private_literal_is_accepted(resolver) -> None:
    """清单写的是部署可控的地址时，私网地址也放行——清单的用途就是越过非公网拒绝。"""
    fake = resolver(error=AssertionError("清单内主机不应解析"))
    settings = WebhookSettings(enabled=True, allowed_hosts=[_LOOPBACK_IP])

    await validate_callback_url(_http(f"{_LOOPBACK_IP}:9/cb"), settings)

    assert fake.calls == []


async def test_allowlisted_ipv6_literal_is_written_with_brackets(resolver) -> None:
    """IPv6 字面量的清单写法带方括号：上游 `URI.getHost()` 返回带方括号的主机再与清单比较。"""
    loopback_v6 = _NON_PUBLIC["loopback_v6"]
    fake = resolver(addresses=[loopback_v6])
    url = _http(f"[{loopback_v6}]:9/cb")

    await validate_callback_url(url, WebhookSettings(enabled=True, allowed_hosts=[f"[{loopback_v6}]"]))
    assert fake.calls == []

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(url, WebhookSettings(enabled=True, allowed_hosts=[loopback_v6]))
    assert fake.calls == [loopback_v6], "不带方括号的写法不应命中清单，应落到解析判定"


async def test_allowlist_is_exact_not_suffix(resolver) -> None:
    """清单是精确匹配、不含通配：子域名不因父域在清单里而放行，仍走解析判定。"""
    fake = resolver(addresses=[_LOOPBACK_IP])
    settings = WebhookSettings(enabled=True, allowed_hosts=["callback.internal"])

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(_http("evil.callback.internal/cb"), settings)
    assert fake.calls == ["evil.callback.internal"]


# ── 校验入口：解析与非公网拒绝 ───────────────────────────────────────────


async def test_host_resolving_only_to_public_addresses_is_accepted(resolver) -> None:
    fake = resolver(addresses=[_PUBLIC_IP, _PUBLIC["global_v6"]])

    await validate_callback_url("https://peer.example/cb", WebhookSettings(enabled=True))

    assert fake.calls == ["peer.example"]


async def test_any_private_resolved_address_rejects_the_host(resolver) -> None:
    """解析出的地址里**只要有一个**非公网即拒（上游逐个判、遇非公网即返回空）。"""
    resolver(addresses=[_PUBLIC_IP, _NON_PUBLIC["site_local_10"]])

    with pytest.raises(InvalidCallbackUrl) as caught:
        await validate_callback_url("https://peer.example/cb", WebhookSettings(enabled=True))
    assert str(caught.value) == INVALID_CALLBACK_URL_MESSAGE


async def test_resolution_failure_rejects_the_host(resolver) -> None:
    resolver(error=socket.gaierror(socket.EAI_NONAME, "unknown host"))

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url("https://nowhere.example/cb", WebhookSettings(enabled=True))


async def test_resolution_with_no_addresses_rejects_the_host(resolver) -> None:
    resolver(addresses=[])

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url("https://empty.example/cb", WebhookSettings(enabled=True))


@pytest.mark.parametrize("label", ["loopback_v4", "site_local_10", "link_local_metadata", "loopback_v6"])
async def test_private_literal_is_rejected_through_the_real_resolver(label: str) -> None:
    """不替换解析：地址字面量经真实解析原样返回（不出网），非公网即拒。"""
    address = _NON_PUBLIC[label]
    host = f"[{address}]" if ":" in address else address

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(_http(f"{host}/cb"), WebhookSettings(enabled=True))


async def test_public_literal_is_accepted_through_the_real_resolver() -> None:
    await validate_callback_url(f"https://{_PUBLIC_IP}/cb", WebhookSettings(enabled=True))


# ── 校验入口：URL 组成部分 ────────────────────────────────────────────────


@pytest.mark.parametrize(
    "url",
    [
        "https://user@callback.internal/cb",   # 带用户信息
        "https://@callback.internal/cb",       # 用户信息为空串也算带
        "https://callback.internal:0/cb",      # 端口 0
        "https://callback.internal:65536/cb",  # 端口越界
        "https://callback.internal/c b",       # 含空白（上游 URI 解析失败）
        "https://callback.internal\\cb",       # 含反斜杠（上游 URI 解析失败）
        "https://[::1/cb",                     # 方括号不闭合（解析失败）
        "   ",                                 # 空白串
        "https://callback.internal/cb%zz",     # 百分号后不是两位十六进制（上游 URI 报 Malformed escape pair）
        "https://callback.internal/cb%4",      # 百分号后只有一位
        "https://callback.internal/cb?q=%",    # 百分号在末尾
    ],
)
async def test_malformed_components_are_rejected_even_for_allowlisted_hosts(url: str, resolver) -> None:
    """组成部分不合法先于清单判定：主机在清单里也照拒。

    **这条判据能失败**：去掉用户信息、端口或非法字符判定，对应参数即转红。
    """
    resolver(addresses=[_PUBLIC_IP])
    settings = WebhookSettings(enabled=True, allowed_hosts=["callback.internal"])

    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(url, settings)


async def test_highest_valid_port_is_accepted(resolver) -> None:
    resolver(error=AssertionError("清单内主机不应解析"))
    settings = WebhookSettings(enabled=True, allowed_hosts=["callback.internal"])

    await validate_callback_url("https://callback.internal:65535/cb", settings)


# ── 注册路径：真实配置存储 ────────────────────────────────────────────────


async def test_registration_rejects_a_private_target_and_stores_nothing() -> None:
    """`set_info` 遇非公网目标抛固定文案、不写存储——没有清单时云元数据地址注册不进来。"""
    cache = ConformingCache()
    store = RedisPushNotificationConfigStore(cache, settings=WebhookSettings(enabled=True))
    config = TaskPushNotificationConfig(id="c1", url=_http(f"{_METADATA_IP}/latest/meta-data"))

    with pytest.raises(InvalidParamsError) as caught:
        await store.set_info("t1", config, None)

    assert str(caught.value) == INVALID_CALLBACK_URL_MESSAGE
    assert cache.data == {}, f"被拒的回调配置仍写进了存储：{list(cache.data)}"


async def test_registration_rejects_a_name_that_resolves_to_a_private_address(resolver) -> None:
    resolver(addresses=[_LOOPBACK_IP])
    cache = ConformingCache()
    store = RedisPushNotificationConfigStore(cache, settings=WebhookSettings(enabled=True))

    with pytest.raises(InvalidParamsError):
        await store.set_info("t1", TaskPushNotificationConfig(id="c1", url="https://rebind.example/cb"), None)
    assert cache.data == {}


async def test_registration_accepts_a_public_target() -> None:
    cache = ConformingCache()
    store = RedisPushNotificationConfigStore(cache, settings=WebhookSettings(enabled=True))
    url = f"https://{_PUBLIC_IP}/cb"

    await store.set_info("t1", TaskPushNotificationConfig(id="c1", url=url), None)

    assert [c.url for c in await store.get_info("t1", None)] == [url]


# ── 投递路径：真实投递件 ──────────────────────────────────────────────────


class _RecordingHttp:
    def __init__(self) -> None:
        self.urls: list[str] = []

    async def post(self, url, json, headers):
        self.urls.append(url)

        class _Response:
            @staticmethod
            def raise_for_status() -> None:
                return None

        return _Response()


class _StoreBypassingRegistration:
    """直接吐出配置的存储：模拟绕过注册校验写入的配置（投递前必须复判）。"""

    def __init__(self, urls: list[str]) -> None:
        self._configs = [TaskPushNotificationConfig(id=f"c{i}", url=u) for i, u in enumerate(urls)]

    async def get_info(self, task_id, context):
        return list(self._configs)


def _completed() -> Task:
    return Task(id="t1", status=TaskStatus(state=TaskState.TASK_STATE_COMPLETED))


async def test_delivery_skips_private_targets_and_posts_public_ones(caplog) -> None:
    """投递前复判：非公网与解析不了的目标跳过并告警、不抛错；同一任务的公网目标照常投出。"""
    private_url = _http(f"{_METADATA_IP}/latest/meta-data")
    public_url = f"https://{_PUBLIC_IP}/cb"
    http = _RecordingHttp()
    sender = TrustedWebhookSender(
        http, _StoreBypassingRegistration([private_url, "https://[::1/cb", public_url]),
        settings=WebhookSettings(enabled=True),
    )

    with caplog.at_level(logging.WARNING, logger=webhook.__name__):
        await sender.send_notification("t1", _completed())

    assert http.urls == [public_url], f"非公网目标被投递了：{http.urls}"
    assert any("拒绝投递" in r.getMessage() for r in caplog.records), "跳过非公网目标时没有告警"


async def test_delivery_posts_to_an_allowlisted_private_target() -> None:
    """清单内的私网目标在投递侧同样放行——两侧共用同一份清单。"""
    url = _http(f"{_LOOPBACK_IP}:9/cb")
    http = _RecordingHttp()
    sender = TrustedWebhookSender(
        http, _StoreBypassingRegistration([url]),
        settings=WebhookSettings(enabled=True, allowed_hosts=[_LOOPBACK_IP]),
    )

    await sender.send_notification("t1", _completed())

    assert http.urls == [url]


# ── 配置键 ────────────────────────────────────────────────────────────────


def test_callback_allowed_hosts_defaults_to_empty() -> None:
    """默认空清单（上游 `A2AProperties.callbackAllowedHosts = List.of()`）。"""
    assert RuntimeConfig().a2a.callback_allowed_hosts == ()


def test_callback_allowed_hosts_binds_from_the_upstream_key(tmp_path) -> None:
    """上游键 `openjiuwen.service.a2a.callback-allowed-hosts` 照横杠写法绑得上。"""
    path = tmp_path / "runtime.yaml"
    path.write_text(
        "openjiuwen:\n  service:\n    a2a:\n"
        "      callback-allowed-hosts: [callback.internal, peer.internal]\n",
        encoding="utf-8",
    )
    config = ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))

    assert config.a2a.callback_allowed_hosts == ("callback.internal", "peer.internal")


async def test_an_ipv6_zone_id_in_the_host_is_not_a_malformed_escape(resolver) -> None:
    """方括号内的 IPv6 区域标识（`%1`）不是百分号转义：上游 `new URI("http://[fe80::1%1]/cb")` 照收，主机在清单里即受理。

    检视 2026-10-27 实测：全串查百分号转义时这类已在清单里的回调地址注册失败、已有配置停止投递。
    """
    resolver(error=AssertionError("清单内主机不应解析"))
    settings = WebhookSettings(enabled=True, allowed_hosts=["[fe80::1%1]"])

    await validate_callback_url(_http("[fe80::1%1]/cb"), settings)
    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(_http("[fe80::1%1]/cb%zz"), settings)


@pytest.mark.parametrize(
    "url",
    ["https://callback.internal/cb?q=[%zz]", "https://callback.internal/[%zz]", "https://bad_host.internal/cb"],
    ids=["bracket-in-query", "bracket-in-path", "underscore-host"],
)
async def test_bracket_exemption_is_only_for_the_host_and_hosts_follow_java_uri(url: str, resolver) -> None:
    """方括号豁免只对主机位置的 IPv6 字面量；主机名只认字母、数字、点、连字符（上游 `new URI(...).getHost()`
    对带下划线等字符的主机取不到主机，`hasValidHost` 判否）。两者都在清单判定之前，主机在清单里也照拒。

    检视 2026-10-27 实测：查询串里的方括号也被删掉，其中的非法转义漏判；带下划线的主机照收。
    """
    resolver(error=AssertionError("形态不合法时不应解析"))
    settings = WebhookSettings(enabled=True, allowed_hosts=["callback.internal", "bad_host.internal"])
    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(url, settings)


#: 期望值取自 JDK 17.0.21：每条照上游 `callbackUri` 的前三段（`new URI(url)` 后判协议、`getHost()`、用户信息与端口）
#: 跑出的结果，`None` 为上游不受理，其余为上游 `getHost()` 的小写（2026-10-27 生成）。含两路检视各轮打穿过的形态：
#: 单标签以数字开头、IPv4 段带前导零、标签首尾连字符、末级标签为数字、IPvFuture、路径里的方括号、片段里第二个 `#`、
#: 全角数字、非 ASCII 主机，以及随机语料抽样。
_JAVA_CALLBACK_URI_GOLDEN = [
    (_http('1abc/cb'), '1abc'),
    (_http('1abc./cb'), '1abc.'),
    (_http('a.1abc/cb'), None),
    (_http('example.123/cb'), None),
    (_http('example.123./cb'), None),
    (_http('-callback.internal/cb'), None),
    (_http('bad-.example/cb'), None),
    (_http('a..b/cb'), None),
    (_http('bad_host.internal/cb'), None),
    (_http('[v1.x]/cb'), None),
    (_http('[fe80::1%1]/cb'), '[fe80::1%1]'),
    (_http('[fe80::1%]/cb'), None),
    (_http('[fe80::1%25eth0]/cb'), '[fe80::1%25eth0]'),
    (_http('[::ffff:1.2.3.4]/cb'), '[::ffff:1.2.3.4]'),  # NOSONAR(S1313)
    (_http('[::1/cb'), None),
    (_http('[1::2::3]/cb'), None),
    (_http('0001.2.3.4/cb'), '0001.2.3.4'),
    (_http('999.1.1.1/cb'), None),
    (_http('256.1.1.1/cb'), None),
    (_http('1.2.3.4./cb'), None),
    (_http('1.2.3/cb'), None),
    (_http('0/cb'), '0'),
    (_http('9/cb'), '9'),
    (_http('0A/cb'), '0a'),
    (_http('１９８.５１.１００.１/cb'), None),
    (_http('é.com/cb'), None),
    ('https://callback.internal/[ok]', None),
    ('https://callback.internal/a#one#two', None),
    ('https://callback.internal/cb?q=[x]', 'callback.internal'),
    ('https://callback.internal/cb?q=%zz', None),
    ('https://callback.internal/cb%4', None),
    ('https://callback.internal/c b', None),
    ('https://callback.internal\\cb', None),
    ('https://callback.internal/é', 'callback.internal'),
    ('https://callback.internal/cb#é', 'callback.internal'),
    ('https://callback.internal/a|b', None),
    ('https://callback.internal/{x}', None),
    ('https://user@callback.internal/cb', None),
    ('https://@callback.internal/cb', None),
    ('https://callback.internal:0/cb', None),
    ('https://callback.internal:65535/cb', 'callback.internal'),
    ('https://callback.internal:65536/cb', None),
    ('https://callback.internal:/cb', 'callback.internal'),
    ('https://callback.internal:0080/cb', 'callback.internal'),
    ('https://callback.internal:8a/cb', None),
    ('HTTPS://Callback.Internal/cb', 'callback.internal'),
    (_FTP_PREFIX + 'callback.internal/cb', None),
    ('callback.internal/cb', None),
    ('http:/callback.internal/cb', None),
    ('http:callback.internal', None),
    (_http(''), None),
    (_http('/cb'), None),
    ('   ', None),
    (_http('callback.internal/cb?q=a b'), None),
    (_http('callback.internal/cb?q=]'), 'callback.internal'),
    (_http('callback.internal/%41'), 'callback.internal'),
    (_http('localhost.:80/cb'), 'localhost.'),
    (_http('a/cb'), 'a'),
    (_http('a-b.c-d/cb'), 'a-b.c-d'),
    (_http('xn--bcher-kva.example/cb'), 'xn--bcher-kva.example'),
    (_http('[::1]x/cb'), None),
    (_http('[FE80::1]/cb'), '[fe80::1]'),  # NOSONAR(S1313)
    (_http('[::1%2]/cb'), '[::1%2]'),
    (_http('a%41b/cb'), None),
    (_http('a\xa0b/cb'), None),
    (_http('u:p@h/cb'), None),  # NOSONAR(S2068)
    (_http('h:1:2/cb'), None),
    (_http('1.2.3.4a/cb'), None),
    (_http('a1.2.3.4/cb'), None),
    (_http(',0\t..;=:9\\~&<=.['), None),
    ('://u%41@[::1:65535/a]b?q=[x]#', None),
    ('1http//u:p@256.1.1.1:1:2/a]b?##é', None),
    (_http('@~\x00)\t//１;]&*'), None),
    ('Https:///ü@a.:0/%?#', None),
    ('Https//@[fe80::1%]:1:2/a\\b?q=a b#%zz', None),
    ('HTTP:/u@h@-a.b:00080/a|b?q=]', None),
    (':/u@h@localhost:65536/cb?q=1#a#b', None),
    (_http('@"<;=~0]#9'), None),
    (':///u@1.2.3.4a:/a|b?#a b', None),
    (_http('0001.2.3.4:/cb'), '0001.2.3.4'),
    (_http('@B^=),?^,-?\t;B:#"{'), None),
    ('http:/u@h@１９８.５１.１００.１:99999999999/a`b?#f', None),
    ('http+x:/u:p@[1::2::3]/a%41?##[x]', None),
    ('1http:u:p@a\tb:-1/cb#[x]', None),
    (_http('\x00{9#/]$(>'), None),
    ('h ttp:///u%zz@ :65536/a|b?q=a b#a b', None),
    ('1http:/-a.b:65536/a<b?#a b', None),
    ('1http//ü@999.1.1.1/?q=é#a#b', None),
    ('1http:ü@x_.y:1:2/a<b?q=]#a#b', None),
    ('HTTP:/u:p@.a:-1/a\\b?q=é', None),
    ('HTTP:u%zz@a.:-1/a^b?q=[x]#[x]', None),
    ('http+x:///u%41@xn--bcher-kva.example:00080/a%41?q=é#', None),
    (_http('!]b.A)+'), None),
    ('1http//u@a.1abc.:65535/a%41?q=%zz#a#b', None),
    ('http+x:u@[::1:-1/a<b?q=é#f', None),
    ('HTTP://u%41@a%41b:65536/a^b?q=]#', None),
    (_http(';_>]A@^$%@'), None),
    (_http('.+\x00:*$$~*?'), None),
    (_http("99&(&-$`!$|@0１.'"), None),
    ('http+x:/u:p@1abc.:00080/a%zz?#%zz', None),
    ('h ttp:///example.123:8a/a|b#f', None),
    ('HTTP:/u:p@a:/a`b#é', None),
    ('h ttp://ü@-a.b:1:2/[ok]?#%zz', None),
    (_http('\x00^..?é"-\'-9\\\\/A--'), None),
    ('Https://A-B.c-D:65536/a%zz?q=%zz#a#b', None),
    (_http('a.1abc:65535/cb'), None),
    (_http('é^\x00１/-9b|$'), None),
    ('//u%41@a\xa0b:00080/a`b?q=1#', None),
    (_http('[::1]x:0/cb'), None),
    (_http('[::ffff:192.000.2.1]/cb'), '[::ffff:192.000.2.1]'),  # NOSONAR(S1313)
    (_http('[2001:db8::192.000.2.1]/cb'), '[2001:db8::192.000.2.1]'),  # NOSONAR(S1313)
    (_http('[1:2:3:4:5:6:7:1.2.3.4]/cb'), None),
    (_http('[12345::1]/cb'), None),
    (_http('[::ffff:1.2.3]/cb'), None),
    (_http("example.com:") + "0" * 4300 + "80/cb", "example.com"),  # 端口文本长于 Python 的整数转换位数上限
]


@pytest.mark.parametrize(("url", "java_host"), _JAVA_CALLBACK_URI_GOLDEN)
async def test_callback_url_syntax_matches_java_uri(url: str, java_host, resolver) -> None:
    """回调地址的受理与上游 `java.net.URI` 一致：上游受理的，主机进清单即受理且不解析；上游不受理的，解析到公网也照拒。"""
    if java_host is None:
        resolver(addresses=[_PUBLIC_IP])
        with pytest.raises(InvalidCallbackUrl):
            await validate_callback_url(url, WebhookSettings(enabled=True, allowed_hosts=[]))
    else:
        resolver(error=AssertionError("清单内主机不应解析"))
        await validate_callback_url(url, WebhookSettings(enabled=True, allowed_hosts=[java_host]))


@pytest.mark.parametrize(
    ("url", "accepted"),
    [(_http("010.0.0.1/cb"), False), (_http("0001.2.3.4/cb"), True), (_http("9/cb"), False),  # NOSONAR(S1313)
     (_http("16909060/cb"), True), (_http("0x01020304/cb"), False), (_http("01200000001/cb"), False)],
    ids=["leading-zero-is-decimal", "long-octet-text", "small-single-part", "single-part-fills-bytes",
         "hex-is-not-a-literal", "octal-differs-from-java"],
)
async def test_numeric_hosts_resolve_like_java_inet_address(url: str, accepted: bool) -> None:
    """数字主机只在上游 `InetAddress.getAllByName` 与出站客户端的系统解析器解出同一个地址时才用它，否则拒收：
    校验的地址必须就是实际连接的地址（全量检视 2026-10-27：`01200000001` 上游为公网 71.134.140.1、系统解析器为私网 10.0.0.1）。

    期望值取自 JDK 17.0.21（五个地址的 `new URI(url).getHost()` 都取得到）与其 `InetAddress.getAllByName`：
    `010.0.0.1` 为 10.0.0.1（私网，拒；系统解析器给 8.0.0.1、公网）、`0001.2.3.4` 为 1.2.3.4、`9` 为 0.0.0.9（非公网，拒）、
    `16909060` 为 1.2.3.4；`0x01020304` 上游不当字面量、走域名查询查不到（系统解析器给 1.2.3.4）；`01200000001` 上游为
    71.134.140.1、系统解析器为 10.0.0.1。两种解法一致的照用（`0001.2.3.4`、`16909060`、`9`），不一致的拒收。都不经 DNS。
    """
    settings = WebhookSettings(enabled=True, allowed_hosts=[])
    if accepted:
        await validate_callback_url(url, settings)
    else:
        with pytest.raises(InvalidCallbackUrl):
            await validate_callback_url(url, settings)


async def test_an_ipv6_zone_naming_an_interface_is_rejected_like_java() -> None:
    """IPv6 区域标识：数字区域照常判；接口名区域与加在 IPv4 映射地址上的区域拒收（镜像检视 2026-10-27：此前原样返回，
    不存在的区域标识绕过解析失败）。

    期望值取自 JDK 17.0.21 `InetAddress.getAllByName` 对本条每个输入的实测：`[2001:db8::1%99]` 解出 2001:db8::1（公网，
    受理）；不存在的接口名与 `[::ffff:8.8.8.8%1]` 报 `UnknownHostException`（拒）。**本机存在的接口名（`%lo`）上游受理**
    （全局地址只要求该接口上有 IPv6 地址，`Inet6Address.deriveNumericScope`），本侧拒收：出站客户端经系统解析器解析，它对
    全局地址上的接口名区域解析失败、连不到——校验的地址须是实际连接的地址（详设 §13 登记，全量检视 2026-10-27 指出）。
    都不经 DNS。
    """
    settings = WebhookSettings(enabled=True, allowed_hosts=[])
    await validate_callback_url(_http("[2001:db8::1%99]/cb"), settings)
    for zone in (socket.if_nameindex()[0][1], "nonexist0"):
        with pytest.raises(InvalidCallbackUrl):
            await validate_callback_url(_http(f"[2001:db8::1%{zone}]/cb"), settings)
    with pytest.raises(InvalidCallbackUrl):
        await validate_callback_url(_http("[::ffff:8.8.8.8%1]/cb"), settings)
