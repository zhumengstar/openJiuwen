# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""口令不入日志的机制判据（Feat-Func-003b §12.1 判据八、Feat-Func-000b §12 的 V10）。

本篇锁两半，缺一半都不算落实上位规格的「密码日志脱敏」这条 MUST：

- **其一 · 字符串化恒为掩码** —— 配置对象经任何路径字符串化都不含口令原值
- **其二 · 装配日志不含口令字段** —— 启动策略日志里连「口令已配置」这类布尔摘要都不打

第二半单列，因为掩码只保证「打出来是掩码」，不保证「不该打的字段没被打」。
上位规格 §5.1.5 要求日志不得输出口令、密文、令牌、密钥、证书内容或集成方私有的鉴权材料——
掩码解决前者，日志字段的选取解决后者。

期望值来源是 Feat-Func-000b §12 的判据 V10 原文（独立事实源），不是被测代码算出来的。

**这组用例必须能红**：把 factory.py 里 ``encrypted_password`` 的类型换回裸 ``str``，
test_config_repr / test_config_fstring / test_traceback 三条立刻失败。曾经的实现正是裸
``str`` + 一句「不入日志」的注释，四条泄露路径全部敞开。
"""
from __future__ import annotations

import traceback

import pytest

from agent_runtime.adapters.outbound.cache_redis.factory import (
    CacheConfig,
    ClusterConfig,
    StandaloneConfig,
)
from agent_runtime.ports.secret import SecretValue

_SENSITIVE_MARKER = "s3cr3t-P@ssw0rd-must-never-appear"


def _standalone() -> StandaloneConfig:
    return StandaloneConfig(
        host="redis.internal", encrypted_password=SecretValue(_SENSITIVE_MARKER)
    )


# ── 四条真实泄露路径，逐条锁 ───────────────────────────────────────────


def test_config_repr_has_no_plaintext():
    """路径一：repr(config) —— dataclass 默认展开全部字段。"""
    assert _SENSITIVE_MARKER not in repr(_standalone())
    assert _SENSITIVE_MARKER not in repr(CacheConfig(standalone=_standalone()))


def test_config_fstring_has_no_plaintext():
    """路径二：f-string 插值，含直接取字段那种写法（field(repr=False) 挡不住这条）。"""
    cfg = _standalone()
    assert _SENSITIVE_MARKER not in f"连接失败：{cfg}"
    assert _SENSITIVE_MARKER not in f"{cfg.encrypted_password}"
    assert _SENSITIVE_MARKER not in f"{cfg.encrypted_password:>40}"
    assert _SENSITIVE_MARKER not in "{}".format(cfg.encrypted_password)
    assert _SENSITIVE_MARKER not in str(cfg.encrypted_password)


def test_traceback_has_no_plaintext():
    """路径三：异常回显把 locals 里的配置对象打进 traceback。

    权威 `FEAT-003:136` MUST：**配置错误、连接失败与适配失败的日志同样须脱敏**。
    这条容易被漏——正常路径的打印都遮蔽了，异常路径却把整个配置对象塞进回溯，
    而故障时刻恰恰是日志最可能被外发的时刻。
    """
    cfg = _standalone()
    try:
        raise RuntimeError(f"Redis 装配失败：{cfg}")
    except RuntimeError:
        assert _SENSITIVE_MARKER not in traceback.format_exc()


def test_cluster_config_same_guarantee():
    """路径四：集群配置同样保证（两个配置类容易改一个漏一个）。"""
    cfg = ClusterConfig(nodes=["h:6379"], encrypted_password=SecretValue(_SENSITIVE_MARKER))
    assert _SENSITIVE_MARKER not in repr(cfg)
    assert _SENSITIVE_MARKER not in f"{cfg}"


# ── 真实风险场景：调用方传裸 str ──────────────────────────────────────
# 类型标注只在静态检查生效，运行时拦不住。配置加载器从 YAML/环境变量读出来的就是 str，
# 若配置类不归一，SecretValue 就退化成「调用方配合才生效」的约定。以下三条锁住归一化。


def test_raw_str_password_is_normalized_standalone():
    cfg = StandaloneConfig(encrypted_password=_SENSITIVE_MARKER)  # type: ignore[arg-type]
    assert isinstance(cfg.encrypted_password, SecretValue)
    assert _SENSITIVE_MARKER not in repr(cfg)
    assert _SENSITIVE_MARKER not in f"{cfg}"
    assert cfg.encrypted_password.reveal() == _SENSITIVE_MARKER  # 归一不得丢值


def test_raw_str_password_is_normalized_cluster():
    cfg = ClusterConfig(nodes=["h:6379"], encrypted_password=_SENSITIVE_MARKER)  # type: ignore[arg-type]
    assert isinstance(cfg.encrypted_password, SecretValue)
    assert _SENSITIVE_MARKER not in repr(cfg)
    assert cfg.encrypted_password.reveal() == _SENSITIVE_MARKER


def test_raw_str_password_not_in_nested_config_repr():
    """嵌套一层后仍不泄露——CacheConfig 展开 standalone/cluster 两个子对象。"""
    cfg = CacheConfig(
        standalone=StandaloneConfig(encrypted_password=_SENSITIVE_MARKER),  # type: ignore[arg-type]
        cluster=ClusterConfig(nodes=["h:6379"], encrypted_password=_SENSITIVE_MARKER),  # type: ignore[arg-type]
    )
    assert _SENSITIVE_MARKER not in repr(cfg)
    assert _SENSITIVE_MARKER not in f"装配失败：{cfg}"


# ── SecretValue 自身的契约 ────────────────────────────────────────────


def test_reveal_is_the_only_way_out():
    """原值只经 reveal() 取出——这个方法名让审计范围可 grep；字符串化的各条路径一律拿不到原值。"""
    secret = SecretValue(_SENSITIVE_MARKER)
    assert secret.reveal() == _SENSITIVE_MARKER
    for path, text in {
        "str": str(secret),
        "repr": repr(secret),
        "format": format(secret, ">80"),
        "%s": "%s" % (secret,),
        "str.format": "{}".format(secret),
    }.items():
        assert _SENSITIVE_MARKER not in text, f"{path} 取到了原值"


def test_empty_secret_is_falsy():
    """空口令为假值，调用方可 `if secret:` 判断而无需先 reveal，少一处原值出现。"""
    assert not SecretValue("")
    assert not SecretValue()
    assert SecretValue("x")


def test_default_config_password_is_empty_secret():
    """未配口令时是空 SecretValue，不是 None——调用方无需判 None。"""
    cfg = StandaloneConfig()
    assert isinstance(cfg.encrypted_password, SecretValue)
    assert not cfg.encrypted_password
    assert cfg.encrypted_password.reveal() == ""


def test_secret_is_immutable():
    with pytest.raises(AttributeError):
        SecretValue("x")._value = "y"  # type: ignore[attr-defined]


def test_equality_and_hash():
    """可比较、可作字典键——配置对象的 __eq__ 依赖字段可比较。"""
    assert SecretValue("a") == SecretValue("a")
    assert SecretValue("a") != SecretValue("b")
    assert len({SecretValue("a"), SecretValue("a"), SecretValue("b")}) == 2
    assert StandaloneConfig() == StandaloneConfig()


def test_of_normalizes_str_and_none():
    assert SecretValue.of(None).reveal() == ""
    assert SecretValue.of("x").reveal() == "x"
    assert SecretValue.of(SecretValue("x")).reveal() == "x"


# ── 其二 · 装配日志不含任何口令相关字段 ──────────────────────────


def test_assembly_log_carries_no_password_field(caplog) -> None:
    """启动策略日志里不出现口令原值，也不出现「口令已配置」这类摘要。

    期望值来源：上位规格 §2「密码日志脱敏」这条 MUST 与 §5.1.5 的禁止清单；
    上游同级详设 §6.2 的「启动日志不得包含」四项。**不由被测代码推出**。

    **为什么连布尔摘要也不打**：它无排障价值——运维要确认的是「当前生效的接入形态与
    实现类型」，而不是「有没有配口令」；而任何与口令沾边的字段出现在日志里，都会诱导
    后来者往上加更多。这一条是设计选择，写在详设 §9.1。

    **这条判据能失败**：在装配日志里加一个口令相关字段（哪怕只是「已配置/未配置」）
    立刻转红。
    """
    import logging

    from agent_runtime.adapters.outbound.cache_redis.factory import build_cache_store

    class _StubClient:
        """最小客户端替身——装配只需要它存在，不需要它能连上。"""

    config = CacheConfig(standalone=_standalone())
    with caplog.at_level(logging.INFO):
        build_cache_store(config, client=_StubClient())

    logged = "\n".join(record.getMessage() for record in caplog.records)

    assert logged, "装配未产生任何日志——启动策略日志是上位规格的 MUST，判据失效须修判据"
    assert _SENSITIVE_MARKER not in logged, "装配日志出现口令原值"
    for forbidden in ("password", "口令", "密码", "secret", "凭据"):
        assert forbidden not in logged.lower() if forbidden.isascii() else forbidden not in logged, (
            f"装配日志出现口令相关字段「{forbidden}」——"
            "连布尔摘要也不应打，理由见详设 §9.1"
        )
    # 反向确认：该记的确实记了，否则上面全过只是因为日志是空的
    assert "endpoint_type=standalone" in logged
    assert "StandaloneRuntimeRedisClient" in logged
