# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""装配工厂的判据（Feat-Func-005b §6.3 的校验时机表、§10.2 的凭据生命周期）。

覆盖详设 §12.2 的 T-16（装配缺项）、T-17（扩展点未发现）、T-18（解密失败阻断）、
T-19（未启用零影响），以及 §12.1 的 V12（解密失败阻断且消息不含密文）、
V13（装配四检）、V14 的装配一侧、V3（实现可替换）。

**期望值来源是独立事实源**：四项装配期校验及其失败形态取自详设 §6.3 的「加载与校验
时机」表；「不静默回落到内建实现」取自 §6.2 的 `provider` 一行；「解密失败不降级为
匿名」取自 §10.2 末段与上游同级详设 §4.11 的同名裁定。

**这组判据必须能红**：把任一项校验去掉、把扩展点未发现改成回落内建实现、
或把解密失败改成降级为匿名，对应判据立刻失败。
"""
from __future__ import annotations

from pathlib import Path

import pytest

from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.factory import (
    SKILL_HUB_PROVIDER_EXTENSION_POINT,
    build_skill_hub_coordinator,
)
from agent_runtime.adapters.outbound.skillhub.openjiuwen import OpenJiuwenSkillHubProvider
from agent_runtime.ports.skill_hub import (
    SkillDownloadReport,
    SkillHubConfig,
    SkillHubConfigError,
)

_CIPHER = "AAAA-ciphertext-must-never-appear-in-any-message"


class FakeEntry:
    """已发现的扩展条目替身：一个名字加一个加载入口。"""

    def __init__(self, name: str, loaded: object) -> None:
        self.name = name
        self.extension_point = SKILL_HUB_PROVIDER_EXTENSION_POINT
        self._loaded = loaded

    def loader(self) -> object:
        return self._loaded


class CustomProvider:
    """部署方注入的自定义实现。

    **方法体不写成省略号**：本组判据只验装配把它接上了没有，从不调它；但省略号体
    在类型检查下是「声明了返回类型却什么都不返回」，而那正是本仓端口契约门禁要抓的
    那种空挂形态。给一个诚实的最小实现，比留一个看起来像实现的空壳好。
    """

    @staticmethod
    async def start(config, token) -> None:
        return None

    @staticmethod
    async def download(config, token) -> SkillDownloadReport:
        return SkillDownloadReport(entries=(), complete=True)

    @staticmethod
    async def verify(skill_path: Path) -> bool:
        return False  # 没下载过任何东西，就不该对任何路径说通过

    @staticmethod
    async def stop() -> None:
        return None


class RecordingDecryptor:
    def __init__(self, plaintext: str = "decrypted-token") -> None:
        self._plaintext = plaintext
        self.seen: list[str] = []

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        self.seen.append(ciphertext)
        return self._plaintext


class ExplodingDecryptor:
    @staticmethod
    def decrypt(ciphertext: str, *, scene: str = "") -> str:
        # 消息里刻意夹带密文：判据要验工厂**不会把它转出去**。
        raise ValueError(f"密钥不匹配，无法解密 {ciphertext}")


class NoopInstaller:
    """移交实现替身。本组判据只验装配把它接上了没有，从不调它。"""

    @staticmethod
    async def install(agent: object, entries) -> None:
        return None


def _build(config: SkillHubConfig, **kwargs):
    """按必填面调装配工厂。移交实现由调用方给出——本组用替身，生产由组合根给。"""
    kwargs.setdefault("installer", NoopInstaller())
    return build_skill_hub_coordinator(config, **kwargs)


def _config(tmp_path: Path, **kwargs) -> SkillHubConfig:
    base = dict(enabled=True, endpoint="https://hub.invalid", local_dir=str(tmp_path))
    base.update(kwargs)
    return SkillHubConfig(**base)  # type: ignore[arg-type]


# ── T-19／V14 未启用零影响 ──────────────────────────────────────────────


def test_t19_disabled_assembles_nothing(tmp_path):
    """`enabled` 为假：**返回空，整条链路不装配**（T-19、V14）。

    这是「未配置本特性时行为与没有本特性时逐字相同」这条承诺的起点：
    没有协调器，装饰层也就不会被套上（装饰层那侧另有判据）。
    """
    assert _build(SkillHubConfig()) is None
    assert _build(_config(tmp_path, enabled=False)) is None


def test_disabled_does_not_even_validate_the_rest(tmp_path):
    """未启用时**连其余配置项都不校验**——没装配的东西不该因为配歪了而拦住启动。"""
    config = SkillHubConfig(enabled=False, endpoint="", local_dir="", auth_type="乱填的值")

    assert _build(config) is None


# ── V13 装配四检 ────────────────────────────────────────────────────────


def test_t16_missing_endpoint_fails_at_assembly_naming_the_property(tmp_path):
    """缺地址：装配期失败，消息含该配置项的属性路径（T-16）。

    **延后到首次下载才报错时**，错误形态是地址解析失败，运维要从一条底层异常反推出
    「没配地址」。

    `FEAT-005:50` 要求连接配置面能表达 endpoint；本判据从反面锁它——配置面若不承载
    endpoint，这一条就无从在装配期指名它缺失。
    """
    with pytest.raises(SkillHubConfigError) as caught:
        _build(_config(tmp_path, endpoint=""))

    assert "skill_hub.endpoint" in str(caught.value)


def test_missing_local_dir_fails_at_assembly_naming_the_property(tmp_path):
    """缺落盘目录：装配期失败并指名——没有落盘位置就没有下载。"""
    with pytest.raises(SkillHubConfigError) as caught:
        _build(_config(tmp_path, local_dir=""))

    assert "skill_hub.local_dir" in str(caught.value)


def test_unknown_auth_type_fails_at_assembly_listing_the_supported_values(tmp_path):
    """认证方式取值非法：装配期失败，并**列出支持的取值**。"""
    with pytest.raises(SkillHubConfigError) as caught:
        _build(_config(tmp_path, auth_type="basic"))

    message = str(caught.value)
    assert "skill_hub.auth_type" in message
    assert "bearer" in message and "system-token" in message


@pytest.mark.parametrize("auth_type", ["bearer", "system-token", "BEARER", "System-Token"])
def test_both_legal_auth_types_are_accepted_case_insensitively(tmp_path, auth_type):
    """两条鉴权分支**均保留**，且取值判定不区分大小写。"""
    assert _build(_config(tmp_path, auth_type=auth_type)) is not None


def test_t17_unknown_provider_fails_at_assembly_listing_what_was_discovered(tmp_path):
    """扩展点未发现：装配期失败，消息列出已发现的实现名（T-17）。

    **不静默回落到内建实现**：静默回落会让部署方以为自己的实现在跑，而实际跑的是
    内建实现——那种错误要到 skill 集合不对时才被发现。
    """
    discovered = [FakeEntry("customer-hub", CustomProvider)]

    with pytest.raises(SkillHubConfigError) as caught:
        _build(
            _config(tmp_path, provider="typo-hub"), discovered=discovered
        )

    message = str(caught.value)
    assert "skill_hub.provider" in message
    assert "typo-hub" in message
    assert "customer-hub" in message  # 已发现的实现名要列出来，否则运维无从改对


def test_no_discovered_extension_at_all_still_names_the_configured_one(tmp_path):
    """一个实现都没发现时同样失败，并说清配的是哪个名字。"""
    with pytest.raises(SkillHubConfigError) as caught:
        _build(_config(tmp_path, provider="customer-hub"), discovered=[])

    assert "customer-hub" in str(caught.value)


# ── V3 实现可替换 ───────────────────────────────────────────────────────


def test_empty_provider_name_uses_the_built_in_implementation(tmp_path):
    """扩展点名留空即用内建实现（`FEAT-005:36`：当前版本必须提供对接 openJiuwen 的默认实现）。"""
    coordinator = _build(_config(tmp_path))

    assert isinstance(coordinator, SkillHubCoordinator)
    assert isinstance(coordinator._provider, OpenJiuwenSkillHubProvider)  # type: ignore[attr-defined]


def test_v3_named_provider_takes_over_hub_access(tmp_path):
    """按名解析到的自定义实现**整体接管** Hub 访问，内建实现不再参与（V3）。

    三条上位要求的同一个落点：`FEAT-005:35`（SPI 必须可替换，且替换不动 Agent 业务
    代码）、`FEAT-005:52`（入口面必须允许替换 Hub 访问实现）、`FEAT-005:149`（SPI
    必须是可替换的访问边界）。判据的判法是替换后内建实现在对象图里不再出现——
    「整体接管」而非「并存」，正是这三条要的那条边界。
    """
    discovered = [FakeEntry("customer-hub", CustomProvider)]

    coordinator = _build(
        _config(tmp_path, provider="customer-hub"), discovered=discovered
    )

    assert isinstance(coordinator._provider, CustomProvider)  # type: ignore[attr-defined]


def test_an_already_built_instance_from_the_extension_point_is_used_as_is(tmp_path):
    """扩展点指向的是已就绪的对象时原样采用，不再实例化一次。

    适配件作者「指向类」与「指向实例」两种写法都常见，强制一种会让另一种在使用时才炸。
    """
    instance = CustomProvider()
    discovered = [FakeEntry("customer-hub", instance)]

    coordinator = _build(
        _config(tmp_path, provider="customer-hub"), discovered=discovered
    )

    assert coordinator._provider is instance  # type: ignore[attr-defined]


# ── V12／T-18 凭据 ──────────────────────────────────────────────────────


def test_ciphertext_is_decrypted_at_assembly_and_carried_as_a_masked_value(tmp_path):
    """密文在**装配期**解密一次，随后以掩码类型承载（§10.2 的生命周期表）。

    这是 `FEAT-005:33`「连接凭据由 runtime 部署配置持有」的落点：凭据的唯一来源是
    runtime 侧的连接配置对象，解密发生在装配期，Agent 侧不经手也拿不到它。
    """
    decryptor = RecordingDecryptor("the-real-token")

    coordinator = _build(
        _config(tmp_path, encrypted_token=_CIPHER), decryptor=decryptor
    )

    assert decryptor.seen == [_CIPHER]
    token = coordinator._token  # type: ignore[attr-defined]
    assert token.reveal() == "the-real-token"
    assert _CIPHER not in repr(token) and "the-real-token" not in repr(token)


def test_t18_decryption_failure_blocks_assembly_and_leaks_no_ciphertext(tmp_path):
    """解密失败：装配期抛出，**消息不含密文、不含解密细节**（T-18、V12）。

    配了密文却解不开，说明凭据配置态无效，等价于认证阶段失败。
    """
    with pytest.raises(SkillHubConfigError) as caught:
        _build(
            _config(tmp_path, encrypted_token=_CIPHER), decryptor=ExplodingDecryptor()
        )

    message = str(caught.value)
    assert "skill_hub.encrypted_token" in message
    assert _CIPHER not in message
    assert "密钥不匹配" not in message  # 解密器自己的消息也不转出去


def test_v12_decryption_failure_does_not_fall_back_to_anonymous(tmp_path):
    """解密失败**不降级为匿名**。

    降级为空凭据走匿名访问时，Agent 会带着一个**与部署方意图不符**的 skill 集合
    进入就绪，而没有任何一处会报错。
    """
    with pytest.raises(SkillHubConfigError):
        _build(
            _config(tmp_path, encrypted_token=_CIPHER), decryptor=ExplodingDecryptor()
        )


def test_empty_ciphertext_means_anonymous_and_never_calls_the_decryptor(tmp_path):
    """密文为空即匿名访问：不调解密器，凭据为空值。

    留空与「配了但解不开」是两种情形：前者是宿主明确表示配置里没有密文，
    后者是宿主装了但装错了。二者不可合并处置。
    """
    decryptor = RecordingDecryptor()

    coordinator = _build(_config(tmp_path), decryptor=decryptor)

    assert decryptor.seen == []
    assert bool(coordinator._token) is False  # type: ignore[attr-defined]


def test_without_a_decryptor_the_configured_value_is_taken_as_plaintext(tmp_path):
    """不注入解密器时按明文取用——**runtime 不提供解密能力**，密钥管理是宿主的事。

    这与本仓既有的内建透传解密实现同语义：宿主经自有解密能力实现同名契约并注入即可。
    """
    coordinator = _build(_config(tmp_path, encrypted_token="plain"))

    assert coordinator._token.reveal() == "plain"  # type: ignore[attr-defined]


# ── 装出来的东西是完整的 ────────────────────────────────────────────────


def test_the_installer_must_be_supplied_by_the_caller(tmp_path):
    """移交实现**由调用方给出，本模块不跨包去构造它**。

    详设 §3.3 把「Skill Hub 子包导入框架子包」列为禁止依赖：两个出站子包互导会让
    「换 Hub 不动框架适配、换框架不动 Hub 客户端」这条失效。装配工厂虽然是组合位置，
    但它落在 Skill Hub 子包里，同样受这条约束。

    **做成必填而不是「不给就用默认」**：默认值会把这条跨包依赖藏回来；必填则忘了给
    的调用点在静态检查与首次调用时就报，不会拖到第一次请求移交才发现。
    """
    #: **用 `*args` 展开调用**：直接写少参数的字面调用会被静态检查判「缺必填参数」，
    #: 而这条判据要的正是「少给就抛」这个运行期行为。展开后语义不变、静态检查不再插手。
    args = (_config(tmp_path),)
    with pytest.raises(TypeError):
        build_skill_hub_coordinator(*args)


def test_skillhub_package_never_imports_the_framework_subpackage():
    """Skill Hub 子包**一个文件都不导入框架子包**（详设 §3.3 的禁止依赖表）。

    与同层横向依赖门禁同源，在判据里再锁一次的理由：门禁读的是全仓扫描结果，
    而这一条是本子包自己的契约，改坏它时应当在本组判据里当场转红。
    """
    import pathlib

    package = pathlib.Path(build_skill_hub_coordinator.__module__.replace(".", "/")).parent
    root = pathlib.Path(__file__).resolve().parents[2]
    offenders = [
        str(p.relative_to(root))
        for p in (root / package).glob("*.py")
        if "outbound.agentcore" in p.read_text(encoding="utf-8")
    ]

    assert not offenders, f"Skill Hub 子包导入了框架子包：{offenders}"


def test_endpoint_and_local_dir_are_not_probed_at_assembly(tmp_path):
    """**可达性与目录可写性不在装配期校验**（§6.3 末两段）。

    装配期探测会让 runtime 的启动依赖 Skill Hub 的就绪，而部署顺序通常不保证这一点；
    且上位明确要求取材类失败不得阻塞就绪——装配期探测会把它变成阻塞。
    """
    unwritable = tmp_path / "尚未挂载" / "skills"

    coordinator = _build(
        _config(tmp_path, endpoint="https://完全不可达.invalid", local_dir=str(unwritable))
    )

    assert coordinator is not None
    assert not unwritable.exists()  # 装配期一个目录都没建
