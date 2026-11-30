# coding: utf-8
# fixture 参数同名是 pytest 的注入约定；解密器替身按契约签名 decrypt(self, ...) 定义，
# 不读实例不构成缺陷（与 test_sensitive_points 同一处置）。
# pylint: disable=redefined-outer-name,add-staticmethod-or-classmethod-decorator,protected-access

"""状态缓存口令经注入的 CredentialDecryptor 解密后再连接（Feat-Func-000b §4.4 K11 接线）。

## 判什么

配置里的 `encrypted_password` 是**密文**。装配 Redis 客户端时，工厂调注入的解密器把它解成
明文再交给传输层；未注入解密器即透传（宿主写的就是明文）。空口令不解密、不带口令。
单机与集群两路一致。解密时按 `REDIS_PASSWORD` 场景告知解密器。

## 期望值从哪来（不由被测代码推出）

- 解密结果由测试自带的假解密器**定义**（`"PLAIN::" + 密文`），是独立事实源，不是 SUT 算的。
- 场景标识 `redis_password` 对齐上游 `CredentialSceneType.REDIS_PASSWORD`（详设 §4.4 场景表「存储口令」）。
- 透传语义对齐 `PassthroughDecryptor`：宿主未配解密器时配置值原样用（详设 §13：runtime 不自持解密能力）。

## 怎样会失败

去掉工厂对解密器的调用、直接把密文当口令传给客户端：解密两条转红；把透传实现改成也变换值：
透传条转红；空口令仍去调解密器：空口令条转红。
"""
from __future__ import annotations

import secrets

import pytest

from agent_runtime.adapters.outbound.cache_redis.factory import (
    CacheConfig,
    ClusterConfig,
    StandaloneConfig,
    build_cache_store,
)


class _RecordingClient:
    calls: list = []

    def __init__(self, *args, **kwargs):
        type(self).calls.append(kwargs)


@pytest.fixture
def redis_password(monkeypatch: pytest.MonkeyPatch):
    """替掉两种 Redis 客户端类，回读工厂交给它们的 `password`。"""
    import redis.asyncio  # noqa: PLC0415
    import redis.asyncio.cluster  # noqa: PLC0415

    calls: list = []
    recorder = type("_Rec", (_RecordingClient,), {"calls": calls})
    monkeypatch.setattr(redis.asyncio, "Redis", recorder)
    monkeypatch.setattr(redis.asyncio.cluster, "RedisCluster", recorder)
    return calls


class _RecordingDecryptor:
    """假解密器：把密文变换成可识别的明文，并记下每次调用的场景。"""

    def __init__(self) -> None:
        self.scenes: list = []

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        self.scenes.append(scene)
        return "PLAIN::" + ciphertext


def test_injected_decryptor_decrypts_standalone_password(redis_password):
    dec = _RecordingDecryptor()
    cipher = "CIPHER"
    build_cache_store(
        CacheConfig(endpoint_type="standalone",
                    standalone=StandaloneConfig(host="h", encrypted_password=cipher)),
        decryptor=dec,
    )
    assert redis_password[-1]["password"] == "PLAIN::CIPHER"


def test_injected_decryptor_decrypts_cluster_password(redis_password):
    dec = _RecordingDecryptor()
    cipher = "CIPHER"
    build_cache_store(
        CacheConfig(endpoint_type="cluster",
                    cluster=ClusterConfig(nodes=["h:6379"], encrypted_password=cipher)),
        decryptor=dec,
    )
    assert redis_password[-1]["password"] == "PLAIN::CIPHER"


def test_decryptor_is_called_with_redis_password_scene(redis_password):
    dec = _RecordingDecryptor()
    cipher = "CIPHER"
    build_cache_store(
        CacheConfig(standalone=StandaloneConfig(encrypted_password=cipher)),
        decryptor=dec,
    )
    assert dec.scenes == ["redis_password"]


def test_passthrough_when_no_decryptor_keeps_config_value(redis_password):
    # 不注入解密器：宿主写的就是明文，原样传入
    plaintext = secrets.token_hex(8)
    build_cache_store(
        CacheConfig(standalone=StandaloneConfig(encrypted_password=plaintext)),
        decryptor=None,
    )
    assert redis_password[-1]["password"] == plaintext


def test_empty_password_sends_none_and_skips_decrypt(redis_password):
    dec = _RecordingDecryptor()
    build_cache_store(
        CacheConfig(standalone=StandaloneConfig(encrypted_password="")),
        decryptor=dec,
    )
    assert redis_password[-1]["password"] is None
    assert dec.scenes == []  # 空口令不去调解密器


def test_cache_wiring_threads_the_resolved_decryptor_to_the_client(redis_password, monkeypatch, tmp_path):
    """接线判据：`build_cache_if_configured` 解析出的解密器真穿到工厂、作用到连接口令上。

    去掉 `cache_wiring` 里 `build_cache_store(config, decryptor=decryptor)` 的 `decryptor=` 转发，
    本条转红（客户端会拿到密文 CIPHER 而非解密后的 PLAIN::CIPHER）。
    """
    import agent_runtime.bootstrap.cache_wiring as cw  # noqa: PLC0415
    from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind  # noqa: PLC0415

    class _Dec:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            return "PLAIN::" + ciphertext if scene == "redis_password" else ciphertext

    monkeypatch.setattr(cw, "resolve_credential_decryptor", lambda config: _Dec())
    yaml = (
        "openjiuwen:\n  service:\n    middleware:\n      endpoint_type: standalone\n"
        "      standalone:\n        host: 127.0.0.1\n        port: 6379\n"
        "        encrypted_password: CIPHER\n"
    )
    path = tmp_path / "runtime.yaml"
    path.write_text(yaml, encoding="utf-8")
    cw.build_cache_if_configured((ConfigSource(SourceKind.FILE, str(path)),))
    assert redis_password[-1]["password"] == "PLAIN::CIPHER", (
        f"cache_wiring 没把解析出的解密器穿到工厂：{redis_password[-1]['password']!r}"
    )


def test_decrypt_failure_does_not_leak_ciphertext_to_the_raised_error(redis_password):
    """解密器抛异常（消息夹带密文）：向上抛的错误、以及**整段 traceback**，都不含密文、不含解密器原消息
    （详设 Feat-Func-000b §4.4.1「凭据解密错误只带字段路径与场景标识、不带密文」）。

    判整段 traceback 而非仅异常消息：真正的泄漏路径是链式回溯的「During handling of the above exception」
    把 `__context__` 里带密文的原异常打进日志——`raise ... from None` 挡的正是这一层。仅断言消息不含密文
    分辨不出 `from None` 在不在（消息本就只拼类名+场景）。
    """
    import traceback as _tb  # noqa: PLC0415

    secret_cipher = "TOPSECRETCIPHER0xDEAD"

    class _LeakyDecryptor:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            raise RuntimeError(f"backend rejected ciphertext={ciphertext}")  # 原消息带密文

    with pytest.raises(Exception) as ei:  # noqa: PT011
        build_cache_store(
            CacheConfig(standalone=StandaloneConfig(encrypted_password=secret_cipher)),
            decryptor=_LeakyDecryptor(),
        )
    full = "".join(_tb.format_exception(type(ei.value), ei.value, ei.value.__traceback__))
    assert secret_cipher not in full, f"密文泄进了整段 traceback：{full!r}"
    assert "backend rejected" not in full, f"解密器原消息泄进了整段 traceback：{full!r}"
    # from None 断了因果链：__cause__ 为 None 且 __context__ 被抑制（否则原异常连同密文随回溯出现）
    assert ei.value.__cause__ is None
    assert ei.value.__suppress_context__ is True


def test_reference_host_session_store_threads_decryptor_to_cluster_client(redis_password, monkeypatch):
    """参考宿主的共享会话存储：集群路径的 Redis 口令经注入的解密器解密后再连接。

    对齐上游 `RedisConnectionAssembler`「所有 Redis 连接都解密」——`_build_session_store`
    在 `create_a2a_app` 之外，协议侧口令由 `cache_wiring` 解密，共享会话侧若不解密就成了
    同一宿主两套口令语义。这条锁「同一个解密器也穿到了共享会话存储的集群客户端」。

    去掉 `_build_session_store` 集群路径 `build_cache_store(config, decryptor=decryptor)` 的
    `decryptor=` 转发：本条转红（集群客户端拿到密文 CIPHER 而非解密后的 PLAIN::CIPHER）。
    """
    import importlib  # noqa: PLC0415
    import sys  # noqa: PLC0415
    from pathlib import Path  # noqa: PLC0415

    deploy = Path(__file__).resolve().parents[2] / "deploy"
    if str(deploy) not in sys.path:
        sys.path.append(str(deploy))
    monkeypatch.setenv("RUNTIME_REDIS_NODES", "h:6379")
    monkeypatch.setenv("RUNTIME_REDIS_PASSWORD", "CIPHER")
    monkeypatch.delenv("RUNTIME_REDIS_URL", raising=False)
    monkeypatch.delenv("OPENJIUWEN__SERVICE__CONFIG_FILE", raising=False)

    sys.modules.pop("host_app", None)
    host_app = importlib.import_module("host_app")
    try:
        host_app._build_session_store(decryptor=_RecordingDecryptor())
    finally:
        sys.modules.pop("host_app", None)

    assert redis_password[-1]["password"] == "PLAIN::CIPHER", (
        f"参考宿主集群路径没把解密器穿到工厂：{redis_password[-1]['password']!r}"
    )


def test_reference_host_legacy_env_standalone_threads_decryptor(redis_password, monkeypatch):
    """存量 `.env` 单机回退路径：`REDIS_PASSWORD` 经环境桥归一成 `encrypted_password`（可分离
    字段），交给工厂时随注入的解密器解密再连接（对齐上游 `buildRedisUrl` 先解密再拼串）。

    去掉 `_build_session_store` 单机分支 `build_cache_store(config, decryptor=decryptor)` 的
    `decryptor=` 转发，本条转红（客户端拿到密文 CIPHER 而非解密后的 PLAIN::CIPHER）——独立
    复看实测：此前这条拼 URL、口令内联，配了密文+解密器时共享会话快照静默写不进（REST 仍 200）。
    """
    import importlib  # noqa: PLC0415
    import sys  # noqa: PLC0415
    from pathlib import Path  # noqa: PLC0415

    deploy = Path(__file__).resolve().parents[2] / "deploy"
    if str(deploy) not in sys.path:
        sys.path.append(str(deploy))
    for k in ("RUNTIME_REDIS_URL", "RUNTIME_REDIS_NODES", "RUNTIME_REDIS_PASSWORD"):
        monkeypatch.delenv(k, raising=False)
    monkeypatch.setenv("REDIS_HOST", "127.0.0.1")
    monkeypatch.setenv("REDIS_PASSWORD", "CIPHER")
    monkeypatch.delenv("OPENJIUWEN__SERVICE__CONFIG_FILE", raising=False)

    sys.modules.pop("host_app", None)
    host_app = importlib.import_module("host_app")
    try:
        host_app._build_session_store(decryptor=_RecordingDecryptor())
    finally:
        sys.modules.pop("host_app", None)

    assert redis_password[-1]["password"] == "PLAIN::CIPHER", (
        f"存量 .env 单机回退没把解密器穿到工厂：{redis_password[-1]['password']!r}"
    )


class _BlankDecryptor:
    """假解密器：把任何密文解成全空白明文（三个空格）。"""

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        return "   "


def test_decrypt_result_all_blank_password_sends_no_auth(redis_password):
    """解密结果为全空白：对齐上游 `RedisConnectionAssembler` / `RedisJedisClientFactory`
    的 `isBlank()`——三个空格视同无口令，`password=None`、不发 AUTH。

    去掉工厂 `_connection_password` 结果处理里的 `.strip()`（改回 `plaintext or None`），本条转红：
    仅判空串会把空白明文当口令发出去，最终认证报文与 Java 不同。
    """
    cipher = "CIPHER"
    build_cache_store(
        CacheConfig(standalone=StandaloneConfig(encrypted_password=cipher)),
        decryptor=_BlankDecryptor(),
    )
    assert redis_password[-1]["password"] is None


def test_decrypt_result_non_blank_password_is_not_trimmed(redis_password):
    """解出的口令非空白但带首尾空白：对齐 Java isBlank——判空用 isBlank、发送用**原值**，不裁剪。
    把 `_blank_to_none` 的「非空白原样返回」改成 strip 后返回，本条转红（客户端会拿到 'p@ss' 而非 '  p@ss  '）。
    """
    class _PaddedDecryptor:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            return "  p@ss  "

    cipher = "CIPHER"
    build_cache_store(
        CacheConfig(standalone=StandaloneConfig(encrypted_password=cipher)),
        decryptor=_PaddedDecryptor(),
    )
    assert redis_password[-1]["password"] == "  p@ss  "


def test_passthrough_blank_password_sends_no_auth(redis_password):
    """透传分支（未注入解密器）口令全空白：同样按 isBlank 归一为无口令、不发 AUTH。
    去掉透传分支的 `_blank_to_none`（改回 `return cipher`），本条转红（客户端会拿到 '   ' 而非 None）。
    """
    build_cache_store(
        CacheConfig(standalone=StandaloneConfig(encrypted_password=" " * 3)),
        decryptor=None,
    )
    assert redis_password[-1]["password"] is None


def test_java_non_whitespace_codepoints_not_treated_as_blank(redis_password):
    """Python `str.isspace()` 认作空白、Java `Character.isWhitespace` 不认的**全部四个**码点
    （U+0085 NEL、U+00A0/U+2007/U+202F 不间断空格）作口令：Java 照发，本侧按 isBlank 对齐、
    不当空口令丢。去掉 `_blank_to_none` 里 `_JAVA_NON_WS` 的排除（退回纯 `isspace`），本条转红
    （这些码点被 Python `isspace` 当空白、口令被丢为 None）。
    """
    for cp in ("\u0085", " ", " ", " "):
        build_cache_store(
            CacheConfig(standalone=StandaloneConfig(encrypted_password=cp)),
            decryptor=None,
        )
        assert redis_password[-1]["password"] == cp, f"码点 U+{ord(cp):04X} 被误当空口令"
