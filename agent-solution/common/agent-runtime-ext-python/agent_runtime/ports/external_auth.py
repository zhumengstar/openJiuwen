# coding: utf-8

"""外部出站认证扩展端口（Feat-Func-043b 详设 §2.3.1）。

宿主把「凭据在哪、怎么取」放在端口外：实现 ``ExternalAuthenticator`` 并挂到配置
``extensions.external_authenticator.impl`` 名下。本篇只声明契约——不规定凭据怎么
产生、缓存在哪、失败后重试不重试。

两个方向的边界：

- 本端口只描述「拿凭据」。A2A 的取材料时机（首调与重发前各取一次）、材料怎么落到
  请求上、哪个目标取哪个场景，都是本篇（适配层）的职责，不进契约。
- ``AuthMaterial.extensions`` 是扩展与本篇之间的私有交换：本字段不发送、不入日志，
  本篇据它选择目标客户端。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Any, Awaitable, Mapping, Optional, Protocol, Union

__all__ = [
    "AuthMaterial",
    "ExternalAuthenticator",
    "ExternalAuthenticationError",
    "ExternalTargetRef",
]


@dataclass(frozen=True)
class ExternalTargetRef:
    """认证扩展的输入：凭据呈递给谁、用什么场景名。

    四个字段全部非空。``url`` 是 Card 选出的调用地址（见详设 §4.2）：目标换了服务
    地址，凭据可能跟着换，扩展据这个字段判断。
    """

    adapter_type: str
    target_id: str
    url: str
    credential_scene: str

    def __post_init__(self) -> None:
        for name in ("adapter_type", "target_id", "url", "credential_scene"):
            if not str(getattr(self, name)).strip():
                raise ValueError(f"ExternalTargetRef.{name} 必须非空")


@dataclass(frozen=True)
class AuthMaterial:
    """一次取到的认证材料。

    ``headers``、``query_params`` 与 ``extensions`` 构造期各自校验并**复制成只读快照**
    （``MappingProxyType``，照上游 Java ``AuthMaterial`` 构造器的 ``Map.copyOf``）——扩展事后
    改它自己返回的原映射，已取得的材料不变；反过来谁拿到已缓存的材料也改不动它，不会在
    缓存复用期间换掉 Host／Authorization、绕过取材料时的保留头校验。
    ``extensions`` 不发送、不入日志。

    字符串表示恒为掩码 ``AuthMaterial(***)``（详设 C10）：凭据经 repr/str/format/
    日志插值四条路径都出不来。

    显式不可哈希：材料不作为字典键或集合元素使用，两个「看起来相等」的材料不该
    被静默判同；置 ``__hash__ = None`` 让误用当场失败而不是拼出一个靠映射顺序的哈希。
    沿革见台账 NAR-0694。
    """

    headers: Mapping[str, str] = field(default_factory=dict)
    query_params: Mapping[str, str] = field(default_factory=dict)
    #: 扩展与本篇之间的私有交换。允许显式 ``None``——照上游把 null 映射归一成空映射；
    #: 类型写映射（契约面仍然只读映射），运行期对 None 归一。
    extensions: Mapping[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        for name in ("headers", "query_params"):
            mapping = getattr(self, name)
            if not isinstance(mapping, Mapping):
                raise TypeError(f"AuthMaterial.{name} 必须是键值映射，实得 {type(mapping).__name__}")
            for key, value in mapping.items():
                if not isinstance(key, str) or not isinstance(value, str):
                    raise TypeError(
                        f"AuthMaterial.{name} 的键与值必须都是字符串"
                    )
            object.__setattr__(self, name, MappingProxyType(dict(mapping)))
        # ``extensions`` 照上游把 null 归一成空映射：返回 ``AuthMaterial(extensions=None)``
        # 的认证扩展须继续可用，拒收会让它在取材料阶段失败、整次委派归成远端不可用。
        # 非映射的实得值仍当场拒。沿革见台账 NAR-0695。
        extensions = self.extensions
        if extensions is None:
            extensions = {}
        if not isinstance(extensions, Mapping):
            raise TypeError(f"AuthMaterial.extensions 必须是键值映射，实得 {type(extensions).__name__}")
        object.__setattr__(self, "extensions", MappingProxyType(dict(extensions)))

    def is_empty(self) -> bool:
        """headers 与 query_params 都为空即空材料（extensions 不计）。

        空材料等价匿名调用：本篇不为其建受保护客户端、不打「已带凭据」的提示。
        """
        return not self.headers and not self.query_params

    @staticmethod
    def none() -> "AuthMaterial":
        """匿名材料：空材料的标准取法。"""
        return AuthMaterial()

    #: 掩码是常量：不随材料内容变长，也不带任何字段（与 SecretValue 同一手法）。
    _MASKED = "AuthMaterial(***)"

    def __repr__(self) -> str:
        return self._MASKED

    def __str__(self) -> str:
        return self._MASKED

    def __format__(self, spec: str) -> str:
        # 覆盖 f"{material}"、f"{material:>20}" 等格式化路径；spec 不参与，
        # 以免宽度填充泄露长度。
        del spec
        return self._MASKED

    __hash__ = None  # type: ignore[assignment]  # 显式不可哈希（类文档）


class ExternalAuthenticationError(Exception):
    """扩展取不到凭据时建议使用的异常类型。

    扩展抛的任何异常都按同类处理（详设 §4.2）：本篇把它归入 ``auth_failed/
    extension_error`` 并给出固定文案。
    """


class ExternalAuthenticator(Protocol):
    """外部出站认证扩展。

    ``authenticate`` 可以是同步函数或协程函数：返回可等待对象时本篇会等待（详设
    §2.3.1 返回类型声明）。返回 ``None`` 或空材料即匿名调用。
    """

    def authenticate(
        self,
        target: ExternalTargetRef,
    ) -> Union[Optional[AuthMaterial], Awaitable[Optional[AuthMaterial]]]:
        ...
