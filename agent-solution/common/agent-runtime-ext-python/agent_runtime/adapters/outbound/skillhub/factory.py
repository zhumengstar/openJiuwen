# coding: utf-8

"""装配工厂 build_skill_hub_coordinator（Feat-Func-005b §6.3、§10.2）。

## 四类装配错误在此抛出，一个都不拖到运行期

| 情形 | 为什么必须在装配期 |
|---|---|
| 缺地址、缺落盘目录 | 拖到首次下载才报时，错误形态是地址解析失败或写盘失败，运维要从一条底层异常反推出「没配」 |
| 认证方式取值非法 | 同上，且非法取值会静默走成另一条鉴权分支 |
| 扩展点指定了但没发现 | **静默回落到内建实现**会让部署方以为自己的实现在跑，那种错误要到 skill 集合不对时才被发现 |
| 密文非空但解不开 | 降级为匿名会让 Agent 带着一个与部署方意图不符的 skill 集合进入就绪，而没有任何一处会报错 |

**可达性与目录可写性刻意不在装配期校验**：装配期探测会让 runtime 的启动依赖 Skill Hub
的就绪，而部署顺序通常不保证这一点；且上位明确要求取材类失败不得阻塞就绪——
装配期探测会把它变成阻塞。二者都在首次使用时以可降级的形态失败。

## 解密器与扩展点发现都是**注入**的，不在本模块里解析

本模块落在适配层，而扩展点发现与凭据解密的实现都在基座（组合根）——**适配层不得反向
依赖基座**（依赖方向门禁按这条判）。故本模块收「已发现的条目序列」与「解密器对象」
两个入参，由组合根去拿。这也让判据不必真的装一个适配件包才能验装配逻辑。

**不注入解密器时按明文取用**：runtime 不提供解密能力，密钥管理是宿主的事——
这与本仓基座的内建透传解密实现同语义。

## 移交实现同样是**必填入参**，本模块不跨包去构造它

详设 §3.3 把「Skill Hub 子包导入框架子包」列为禁止依赖：两个出站子包互导会让
「换 Hub 不动框架适配、换框架不动 Hub 客户端」这条失效。本模块虽是组合位置，
但它落在 Skill Hub 子包里，同样受这条约束——组合两个子包的活儿归组合根。

**做成必填而不是「不给就用默认」**：默认值会把那条跨包依赖藏回来；必填则忘了给的
调用点在静态检查与首次调用时就报，不会拖到第一次请求移交才发现。
"""
from __future__ import annotations

import logging
from typing import Optional, Sequence

from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.openjiuwen import OpenJiuwenSkillHubProvider
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import (
    SkillHubConfig,
    SkillHubConfigError,
    SkillHubProvider,
    SkillMaterialInstaller,
)

_logger = logging.getLogger(__name__)

#: Skill Hub 访问实现的扩展点名。部署方把自己的实现注册到该点即可被按名选中。
SKILL_HUB_PROVIDER_EXTENSION_POINT = "skill_hub_provider"

#: 配置节名。**错误消息里的属性路径由它拼出来**，不各处手写——手写的那些会在改节名时
#: 各自留在原地，而它们正是运维唯一的线索。
_SECTION = "skill_hub"

#: 合法的认证方式取值。两者**互斥**：默认 Hub 在同时收到两种凭证时按匿名处理。
_AUTH_TYPES = ("bearer", "system-token")

#: 解密场景标识，传给解密器供其选密钥。
_DECRYPT_SCENE = "skill_hub"


def build_skill_hub_coordinator(
    config: SkillHubConfig,
    *,
    installer: SkillMaterialInstaller,
    decryptor: Optional[object] = None,
    discovered: Optional[Sequence[object]] = None,
) -> Optional[SkillHubCoordinator]:
    """按配置装出协调器；**未启用时返回空**。

    参数 config：`skill_hub` 配置节。
    参数 decryptor：凭据解密实现（有 `decrypt(ciphertext, *, scene)` 方法）。
        不传即按明文取用。
    参数 discovered：该扩展点下已发现的条目（各有 `name` 与 `loader`）。
        不传即只有内建实现可用。
    参数 installer：材料移交实现。**必填**——本模块不跨包构造它，理由见模块头。
    返回：协调器；`enabled` 为假时返回空——调用方据此**不套装饰层**，
        对象图与没有本特性时逐字相同。
    抛出：`SkillHubConfigError`，四类装配错误各带配置项的属性路径。
    """
    if not config.enabled:
        # **未启用时连其余配置项都不校验**：没装配的东西不该因为配歪了而拦住启动。
        _logger.info("Skill Hub 未启用，整条链路不装配")
        return None

    _require(config.endpoint, "endpoint", "Skill Hub 服务地址")
    _require(config.local_dir, "local_dir", "材料落盘目录")
    _check_auth_type(config.auth_type)

    provider = _resolve_provider(config.provider, discovered)
    token = _decrypt(config.encrypted_token, decryptor)

    auth_state = "已提供" if token else "未提供"  # 先算再进日志，理由见协调器同处
    _logger.info(
        "Skill Hub 装配完成：实现=%s 认证方式=%s 凭据=%s",
        config.provider or "内建实现", config.auth_type, auth_state,
    )
    return SkillHubCoordinator(
        provider=provider,
        installer=installer,
        config=config,
        token=token,
    )


# ── 四类装配错误 ────────────────────────────────────────────────────────


def _require(value: str, field: str, what: str) -> None:
    if not (value or "").strip():
        raise SkillHubConfigError(
            f"{_SECTION}.enabled 为真时 {_SECTION}.{field} 必填，当前为空（{what}）"
        )


def _check_auth_type(auth_type: str) -> None:
    if (auth_type or "").strip().lower() not in _AUTH_TYPES:
        raise SkillHubConfigError(
            f"{_SECTION}.auth_type 的取值 {auth_type!r} 不合法，"
            f"支持：{'、'.join(_AUTH_TYPES)}"
        )


def _resolve_provider(
    name: str, discovered: Optional[Sequence[object]]
) -> SkillHubProvider:
    """按名解析访问实现；**名字留空才用内建实现**。

    指定了名字却没发现时抛出，并列出已发现的实现名——不列的话运维无从改对。
    **绝不静默回落到内建实现**。
    """
    wanted = (name or "").strip()
    if not wanted:
        return OpenJiuwenSkillHubProvider()

    entries = list(discovered or [])
    for entry in entries:
        if getattr(entry, "name", "") != wanted:
            continue
        loader = getattr(entry, "loader", None)
        if not callable(loader):
            raise SkillHubConfigError(
                f"{_SECTION}.provider 指定的实现 {wanted!r} 没有加载入口——"
                f"它的包元数据声明不完整"
            )
        try:
            loaded = loader()
        except Exception as exc:  # noqa: BLE001  装不上要说清是哪个、为什么
            raise SkillHubConfigError(
                f"{_SECTION}.provider 指定的实现 {wanted!r} 加载失败："
                f"{type(exc).__name__}"
            ) from exc
        return _instantiate(loaded, wanted)

    raise SkillHubConfigError(
        f"{_SECTION}.provider 指定了实现 {wanted!r}，但扩展点 "
        f"{SKILL_HUB_PROVIDER_EXTENSION_POINT!r} 下找不到它。"
        f"已发现：{sorted(str(getattr(e, 'name', '')) for e in entries) or '（空）'}"
    )


def _instantiate(loaded: object, name: str) -> SkillHubProvider:
    """把加载结果化为实例。**是类就实例化，否则原样返回**。

    适配件作者「指向类」与「指向实例」两种写法都常见，强制一种会让另一种在使用时才炸。
    与本仓基座的扩展点加载同法。
    """
    if not isinstance(loaded, type):
        return loaded  # type: ignore[return-value]
    try:
        return loaded()  # type: ignore[return-value]
    except Exception as exc:  # noqa: BLE001  同上
        raise SkillHubConfigError(
            f"{_SECTION}.provider 指定的实现 {name!r} 实例化失败：{type(exc).__name__}"
        ) from exc


def _decrypt(ciphertext: SecretValue, decryptor: Optional[object]) -> SecretValue:
    """装配期解密一次，产出以掩码类型承载的明文凭据。

    **空密文即匿名访问，连解密器都不调**：留空与「配了但解不开」是两种情形——
    前者是宿主明确表示配置里没有密文，后者是宿主装了但装错了，二者不可合并处置。

    **解密失败抛出，且消息不含密文、不含解密器自己的消息**：解密器的异常消息很可能
    把密文原样带出来（判据里就造了这么一个），转出去等于把密文写进了启动日志。
    """
    if not ciphertext:
        return SecretValue("")
    decrypt = getattr(decryptor, "decrypt", None)
    if not callable(decrypt):
        # 不注入解密器即按明文取用——runtime 不提供解密能力，密钥管理是宿主的事。
        return ciphertext
    try:
        plaintext = decrypt(ciphertext.reveal(), scene=_DECRYPT_SCENE)
    except Exception as exc:  # noqa: BLE001  见文档字符串
        raise SkillHubConfigError(
            f"{_SECTION}.encrypted_token 解密失败（解密器抛出 {type(exc).__name__}）。"
            f"配了密文却解不开等同于凭据配置态无效，不降级为匿名访问"
        ) from None  # 断开因果链：原异常的消息里可能夹带密文
    return SecretValue.of(plaintext)


__all__ = ["SKILL_HUB_PROVIDER_EXTENSION_POINT", "build_skill_hub_coordinator"]
