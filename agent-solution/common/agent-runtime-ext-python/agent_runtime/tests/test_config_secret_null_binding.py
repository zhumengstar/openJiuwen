# coding: utf-8

"""机密字段在 YAML 里只写键不写值时绑成「未配置」，不绑成字面量 `"None"`——判到凭据的出口。

## 缺陷

配置加载器把声明为字符串的标量改由同一套文本写法转换（空值写成空串），机密字段那一支
却仍是 `SecretValue(str(value))`：YAML 里 `encrypted_token:`、`encrypted_password:` 这类
只写键不写值的写法绑成字面量 `"None"`，一个看似配了的非空凭据。经真实加载器实测：

| 配置 | 此前 | 出口上的后果 |
|---|---|---|
| Skill Hub `encrypted_token:` | 绑成 `"None"` | 请求带 `Authorization: Bearer None` 出站，而不是匿名访问 |
| 状态缓存 `middleware.standalone.encrypted_password:` | 绑成 `"None"` | Redis 客户端拿到口令 `None` |
| 状态缓存 `middleware.cluster.encrypted_password:` | 绑成 `"None"` | 集群客户端拿到口令 `None` |

## 期望值来源（不由被测代码推出）

- 上游 Java 扩展 `SkillHubMiddlewareAutoConfiguration.decrypt`：密文为空（`null` 或空串）即
  返回空串，按匿名访问处理；Spring 的 YAML 读取把只写键不写值写成空串。
- 上游 Java 核心 `RedisConnectionAssembler.buildRedisUrl`：口令为空或空白即不带口令。
- 本仓机密类型的契约：空串视为「未配置」（`SecretValue` 的类文档）。

## 出口

Skill Hub 的出口是发往 Hub 的认证请求头（由 `OpenJiuwenSkillHubProvider._auth_headers` 构造，
其文档写明那是凭据取原值的唯一调用点）：判据经访问实现的公开入口 `start`、`download` 取一次清单，
读 HTTP 客户端替身实际收到的请求头；状态缓存的出口是交给 Redis 客户端构造函数的 `password`，
判据替掉的只有客户端类本身，配置从文件经加载器、装配函数、工厂一路走真实代码。
"""

from __future__ import annotations

import asyncio
import os
from pathlib import Path

import pytest

from agent_runtime.adapters.outbound.skillhub.factory import _decrypt
from agent_runtime.adapters.outbound.skillhub.openjiuwen import OpenJiuwenSkillHubProvider
from agent_runtime.bootstrap.cache_wiring import build_cache_if_configured
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.ports.skill_hub import SkillHubConfig

#: 参考宿主绑 Skill Hub 配置用的环境变量前缀（`deploy/host_app.py` 的同名常量）。
_SKILL_HUB_ENV_PREFIX = "OPENJIUWEN__SERVICE__SKILL_HUB"


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    """加载器始终读环境变量：判据只认本条写下的配置文件。"""
    for name in list(os.environ):
        if name.startswith(("OPENJIUWEN__", "RUNTIME__", "REDIS_")):
            monkeypatch.delenv(name)


def _file(tmp_path: Path, text: str) -> tuple[ConfigSource, ...]:
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(SourceKind.FILE, str(path)),)


# ── Skill Hub：空令牌即匿名 ──────────────────────────────────────


class _EmptyListResponse:
    """清单接口的一页空结果（统一信封，`items` 为空即翻页终止）。"""

    status_code = 200

    @staticmethod
    def json() -> dict:
        return {"code": 200, "message": "ok", "data": {"items": [], "total": 0}}


class _HeaderRecordingClient:
    """Skill Hub HTTP 客户端的替身：记下每次 GET 实际带出的请求头，回一页空清单。"""

    def __init__(self) -> None:
        self.sent_headers: list[dict] = []

    async def get(self, url, headers=None, timeout=None):
        self.sent_headers.append(dict(headers or {}))
        return _EmptyListResponse()


@pytest.mark.parametrize(
    ("token_line", "expected_headers"),
    [
        ("encrypted_token:\n", {}),
        (
            "encrypted_token: tok-1\n",
            {"Authorization": "Bearer tok-1", "X-OAuth-Provider": "gitcode"},
        ),
    ],
    ids=["key-without-value", "configured-token"],
)
def test_an_empty_skill_hub_token_goes_out_anonymously(tmp_path, token_line, expected_headers):
    """只写键不写值的令牌：认证请求头一个都不带（匿名访问）；配了值的照常带上。

    配置文件取参考宿主判据里的平铺形态，绑定调用与参考宿主相同。

    怎样才会失败：机密字段按 `str()` 转换，空值绑成 `"None"`，第一组带着
    `Bearer None` 出站，本条转红。
    """
    config = ConfigLoader(env_prefix=_SKILL_HUB_ENV_PREFIX).load(
        SkillHubConfig,
        sources=_file(
            tmp_path,
            "enabled: true\nendpoint: https://hub.invalid\n"
            f"local_dir: {tmp_path / 'skills'}\n" + token_line,
        ),
    )
    token = _decrypt(config.encrypted_token, None)
    client = _HeaderRecordingClient()
    provider = OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: client)

    async def list_once() -> None:
        await provider.start(config, token)
        try:
            await provider.download(config, token)
        finally:
            await provider.stop()

    asyncio.run(list_once())

    assert client.sent_headers == [expected_headers]


# ── 状态缓存：空口令即不带口令 ────────────────────────────────────


class _RecordingClient:
    """Redis 客户端类的替身：只记下构造参数，不连接。"""

    calls: list = []

    def __init__(self, *args, **kwargs):
        type(self).calls.append(kwargs)


@pytest.fixture
def redis_clients(monkeypatch: pytest.MonkeyPatch) -> list:
    """替掉工厂构造的两种 Redis 客户端类，返回它们收到的构造参数。"""
    import redis.asyncio  # noqa: PLC0415
    import redis.asyncio.cluster  # noqa: PLC0415

    calls: list = []
    recorder = type("_Recorder", (_RecordingClient,), {"calls": calls})
    monkeypatch.setattr(redis.asyncio, "Redis", recorder)
    monkeypatch.setattr(redis.asyncio.cluster, "RedisCluster", recorder)
    return calls


_STANDALONE = (
    "openjiuwen:\n  service:\n    middleware:\n      endpoint_type: standalone\n"
    "      standalone:\n        host: 127.0.0.1\n        port: 6379\n"
)
_CLUSTER = (
    "openjiuwen:\n  service:\n    middleware:\n      endpoint_type: cluster\n"
    "      cluster:\n        nodes:\n          - 127.0.0.1:7000\n"
)


@pytest.mark.parametrize(
    ("section", "password_line", "expected"),
    [
        (_STANDALONE, "        encrypted_password:\n", None),
        (_STANDALONE, "        encrypted_password: s3cret\n", "s3cret"),
        (_CLUSTER, "        encrypted_password:\n", None),
        (_CLUSTER, "        encrypted_password: s3cret\n", "s3cret"),
    ],
    ids=[
        "standalone-key-without-value",
        "standalone-configured",
        "cluster-key-without-value",
        "cluster-configured",
    ],
)
def test_an_empty_cache_password_reaches_redis_as_no_password(
    tmp_path, redis_clients, section, password_line, expected
):
    """只写键不写值的口令：Redis 客户端拿到的是「不带口令」（`None`）；配了值的照常传入。

    怎样才会失败：机密字段按 `str()` 转换，空值绑成 `"None"`，两组空值都把
    `"None"` 当口令交给客户端，本条转红。
    """
    build_cache_if_configured(_file(tmp_path, section + password_line))

    assert len(redis_clients) == 1, redis_clients
    assert redis_clients[0]["password"] == expected
