# coding: utf-8

"""会话请求头转发策略（Feat-Func-043b 详设 §4.7）。

入站 REST 请求头会进会话快照，出站时随第二个数据片段（``session_context``）发给
远端。本模块决定哪些请求头跟着走：

- ``sensitive-excluded``（缺省）：排除 6 个敏感头（按小写比较），其余保留。
  排除名单与上游核心仓 ``/v1/query`` 头表相同（详设判断 9）。
- ``none``：完全不带请求头。
- 已登记名（``register_session_header_mode``）：调登记的函数。存量全量透传由
  兼容补丁以 ``legacy-full`` 登记；本体只提供前两个模式，``legacy-full``
  缺省关、须显式启用并显式登记。
- 其余名字：``SessionHeaderModeConfigError``（E17 本体异常；装配层将其
  翻译为 ``ConfigError``，详设 §8）。

**快照本身不改**：过滤是纯函数，作用在每次出站读到的快照副本上
（详设 §4.7.1/§4.7.2）。
"""

from __future__ import annotations

from enum import Enum
from typing import Callable, Dict, Mapping, MutableMapping, Union

__all__ = [
    "SessionHeaderMode",
    "SessionHeaderModeConfigError",
    "filter_session_headers",
    "register_session_header_mode",
]


class SessionHeaderModeConfigError(ValueError):
    """会话请求头模式取值非法（E17 的本体异常）。

    **落在适配层而不是装配层的 ``ConfigError``**：本模块的过滤函数是 E17 的
    判定处，而适配层不得反向依赖装配层（依赖方向门禁）——与
    ``SkillHubConfigError`` 同一条先例（端口/适配层自持、继承 ``ValueError``
    与装配层配置错误同源）。装配函数（``validate_endpoints``）在本模式下把
    它翻译成装配层的 ``ConfigError``（详设 §8 E17，消息带配置项属性路径）；
    不经装配直接构造调用器的宿主拿到本异常。
    """


class SessionHeaderMode(str, Enum):
    """内置的两个出站会话请求头模式。"""

    SENSITIVE_EXCLUDED = "sensitive-excluded"
    NONE = "none"


#: 按小写比较剔除的 6 个敏感头（详设 §4.7 模式表；与上游核心仓排除名单相同）。
_SENSITIVE_HEADER_NAMES = frozenset(
    {
        "authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "proxy-authorization",
        "x-csrf-token",
    }
)

#: 内置模式名（不可被登记覆盖，见 register_session_header_mode）。
_BUILTIN_MODE_NAMES = frozenset(
    {SessionHeaderMode.SENSITIVE_EXCLUDED.value, SessionHeaderMode.NONE.value}
)


#: 兼容补丁登记的自定义模式（如 ``legacy-full`` 全量透传）。模块级登记表：
#: 补丁在装配之前登记，装配与出站共用同一份。
#:
#: 状态外置就地豁免，依据 L2-overview.md 的 `§2.3`：该节把 Session、Task 及其
#: 状态与输出、执行上下文划归 runtime 拥有，本表不属其中任何一类——表里登记的是
#: **兼容补丁的代码（函数）**，不是运行状态；各副本启动时由同一段补丁代码重新登记，
#: 内容一致、重启即重建，不需外置存储，故不违状态外置。
_REGISTERED_MODES: MutableMapping[str, Callable[[Mapping[str, str]], Dict[str, str]]] = {}


def register_session_header_mode(
    name: str,
    forward: Callable[[Mapping[str, str]], Dict[str, str]],
) -> None:
    """登记一个自定义模式（兼容补丁的入口）。

    同名重复登记 ``ValueError``——存量行为不能被后来的补丁悄悄改掉。
    与内置名（``sensitive-excluded`` / ``none``）重名同样拒绝：内置判定先于
    登记表，接受这类登记会让补丁以为改掉了内置模式、实际静默失效。
    """
    if name in _REGISTERED_MODES:
        raise ValueError(f"会话请求头模式 {name!r} 已登记")
    if name in _BUILTIN_MODE_NAMES:
        raise ValueError(f"会话请求头模式 {name!r} 是内置模式，不可登记覆盖")
    _REGISTERED_MODES[name] = forward


def filter_session_headers(
    headers: Mapping[str, str],
    mode: Union[SessionHeaderMode, str],
) -> Dict[str, str]:
    """按模式过滤出站会话请求头（纯函数，不改入参）。

    内置名用内置规则；已登记名调登记的函数；其余名字
    ``SessionHeaderModeConfigError``（E17 的本体异常；装配层将其翻译为
    ``ConfigError``，详设 §8）。
    """
    name = mode.value if isinstance(mode, SessionHeaderMode) else str(mode)
    if name == SessionHeaderMode.SENSITIVE_EXCLUDED.value:
        return {
            key: value
            for key, value in headers.items()
            if key.lower() not in _SENSITIVE_HEADER_NAMES
        }
    if name == SessionHeaderMode.NONE.value:
        return {}
    if name in _REGISTERED_MODES:
        return dict(_REGISTERED_MODES[name](headers))
    raise SessionHeaderModeConfigError(
        f"会话请求头模式取值未知：{name!r}——内置取值为 sensitive-excluded、none，"
        "其余须由兼容补丁在装配前经 register_session_header_mode 登记"
    )
