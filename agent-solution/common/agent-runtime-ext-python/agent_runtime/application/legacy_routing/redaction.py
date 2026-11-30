# coding: utf-8

"""结构化数据的递归脱敏：落日志前把凭据类字段的值换掉。

## 为什么按键名而不是按值

值没有可靠特征——令牌可以长得像普通字符串。键名是调用方自己写的，
它知道那一项是什么。**代价是键名拼错就漏脱敏**，故键名集合要覆盖常见写法
（连字符与下划线、带不带前缀）。

## 只换值，不删键

删键会让日志里看不出「这里本来有个凭据」，排查时无从判断是没传还是被脱掉了。

## 应用自定义脱敏规则（金融场景）

默认基线（`SENSITIVE_KEYS` 全掩码）覆盖通用凭据字段。金融客户按业务场景还有自己的
敏感字段（卡号、证件号、手机号等）与自己的掩码口径（如卡号留前 4 后 4，而非整段换掉）。
`RedactionPolicy` 提供两处扩展：**追加敏感键**与**自定义掩码规则**；不传策略时行为与
基线逐字一致（`RedactionPolicy()` 的键集恰为 `SENSITIVE_KEYS`、掩码恰为 `MASK`）。

**策略由调用方逐次传入，本模块不持任何进程级可变状态**（`mask_sensitive_fields(payload, policy=…)`）。
runtime 自身不调用本函数——它是留给宿主日志处置用的工具（宿主拥有日志 handler，见宿主义务
H-OBS-1）；宿主在自己的落日志处按自带策略调用即可。**刻意不设进程级 `set_policy` 全局**：
那会成为进程内的第二份权威状态，违背状态外置（六原则第六条）——多副本/重启后各副本口径可能不同，
且静默。规则本体由应用提供（部分掩码等需代码表达）。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Callable, Optional

#: 命中即脱敏的键名（小写比较）。**覆盖同一含义的多种写法**。
SENSITIVE_KEYS = frozenset(
    {
        "api_key",
        "apikey",
        "token",
        "access_token",
        "refresh_token",
        "password",
        "secret",
        "authorization",
        "cust-token",
    }
)

#: 脱敏后的占位值，与存量一致。
MASK = "***"

#: 自定义掩码规则：入参为命中的键名（小写）与其原值，返回掩码后的字符串。
#: 返回 ``None`` 表示本规则不接管该字段，交回默认全掩码（``MASK``）。
#: 规则本身**不得抛异常**——脱敏发生在落日志前，抛异常会连带把日志本身弄没。
Masker = Callable[[str, object], Optional[str]]


@dataclass(frozen=True)
class RedactionPolicy:
    """脱敏策略：默认基线之上，应用可追加敏感键与自定义掩码规则。

    ``RedactionPolicy()``（默认实例）与存量基线逐字等价：键集恰为 ``SENSITIVE_KEYS``、
    掩码恰为 ``MASK``。故不注入策略的部署行为一字不变。

    - ``extra_keys``：追加的敏感键，与基线并集；大小写不敏感（内部转小写比较）。
    - ``maskers``：自定义掩码规则，**按序**尝试；第一个返回非 ``None`` 的接管该字段，
      都不接管则回落 ``MASK``。规则只对**已判定为敏感**的字段生效——它决定「怎么掩」，
      不决定「掩不掩」；要让某字段被掩，其键名须在基线或 ``extra_keys`` 里。
    """

    extra_keys: frozenset = field(default_factory=frozenset)
    maskers: tuple[Masker, ...] = ()

    def sensitive_keys(self) -> frozenset:
        """基线键集与追加键集的并集（全部小写）。"""
        if not self.extra_keys:
            return SENSITIVE_KEYS
        return SENSITIVE_KEYS | frozenset(str(k).lower() for k in self.extra_keys)

    def mask_value(self, key_lower: str, value: object) -> str:
        """对一个已判定为敏感的字段取掩码值：自定义规则优先，回落 ``MASK``。"""
        for masker in self.maskers:
            try:
                masked = masker(key_lower, value)
            except Exception:  # noqa: BLE001  规则不得连累日志本身
                masked = None
            if masked is not None:
                return masked
        return MASK


#: 默认策略 == 存量基线。
DEFAULT_POLICY = RedactionPolicy()


def mask_sensitive_fields(payload: object, *, policy: Optional[RedactionPolicy] = None) -> object:
    """递归脱敏字典与列表。**其它类型原样返回**——标量本身不带键名，无从判定。

    ``policy`` 缺省即基线（``DEFAULT_POLICY``），行为与存量逐字一致；调用方传自带
    ``RedactionPolicy`` 即启用追加键与自定义掩码。**本模块不持进程级状态**，策略逐次显式传入。
    """
    pol = policy if policy is not None else DEFAULT_POLICY
    keys = pol.sensitive_keys()

    def _walk(node: object) -> object:
        if isinstance(node, dict):
            return {
                key: (
                    pol.mask_value(key.lower(), value)
                    if isinstance(key, str) and key.lower() in keys
                    else _walk(value)
                )
                for key, value in node.items()
            }
        if isinstance(node, list):
            return [_walk(item) for item in node]
        return node

    return _walk(payload)
