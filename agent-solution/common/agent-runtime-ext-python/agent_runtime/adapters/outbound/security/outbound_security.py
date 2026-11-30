# coding: utf-8
"""受保护目标装配（Feat-Func-043b §2.3.1/§4.3/§4.4，出站适配层）。

``OutboundSecurity``：端点 ``involves`` 判断、``register_target``（启动初始化
钩子里同步调用：材料合并 → 安全上下文（E06–E08/E20/E21）→ 专属 httpx 客户端
与它的协议库工厂/配置）、``aclose``（直接关闭专属 httpx 客户端；任何路径都不
调用协议库客户端的关闭——它会连带关掉传入的 httpx 客户端，在共享客户端上等于
关掉宿主的客户端）。

``SecuredTarget.client(card)``：启动期选定实际调用地址（``select_jsonrpc_interface``
＋地址形态检查＋E24）并建惰性代理。``SecuredA2AClient`` 持有 ``_config`` 与
``_card``（调用方读它们判断是否流式），四个方法与协议库客户端同名方法签名一致，
参数与返回原样转发。首次使用准备的状态机（§4.3.3）：未准备 →（加锁）准备中 →
就绪（缓存真实客户端）；任一步失败或取消 → 未准备（丢弃本次创建的协议库客户端、
不关闭、释放锁、不缓存任何东西）；``aclose`` 后之后的调用抛 ``client_build/closed``。
准备次序是契约（§4.4）：①启动期选地址 ②首次使用调认证扩展（每个目标每进程最多
成功调用一次，失败不计）③材料检查 ④建协议库客户端。
"""

from __future__ import annotations

import asyncio
import logging
import re
from typing import TYPE_CHECKING, Any, Callable, Mapping, Optional
from urllib.parse import urlparse, urlsplit

if TYPE_CHECKING:  # 仅类型标注用（运行时在 client() 内惰性导入，避免循环）
    from agent_runtime.adapters.outbound.security.secured_client import (  # noqa: E402
        SecuredA2AClient,
    )

from agent_runtime.adapters.http_fields import is_valid_header_name, is_valid_header_value
from agent_runtime.adapters.outbound.security.interface_select import (
    select_jsonrpc_interface,
)
from agent_runtime.adapters.outbound.security.tls_material import resolve_tls_material
from agent_runtime.ports.external_auth import (
    AuthMaterial,
    ExternalAuthenticator,
)
from agent_runtime.ports.outbound_security import (
    CredentialDecryptor,
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
)

logger = logging.getLogger(__name__)

__all__ = ["OutboundSecurity", "SecuredTarget"]

#: ``client_options`` 禁用键（§6.3② E25）：这些参数专属客户端在构造时按设计
#: 固定/继承，宿主给连接池、代理等其余参数用。
_FORBIDDEN_CLIENT_OPTION_KEYS = frozenset(
    {
        "verify",
        "cert",
        "headers",
        "event_hooks",
        "timeout",
        "auth",
        "follow_redirects",
        "transport",
        "mounts",
    }
)

#: 保留协议头（小写比较）：扩展不得返回这些头（详设 §4.3.2 拦截器行：名单含
#: traceparent/tracestate——链路头钩子在请求构造之后执行，会覆盖同名头）。
_RESERVED_HEADER_NAMES = frozenset(
    {
        "host",
        "content-length",
        "content-type",
        "transfer-encoding",
        "a2a-version",
        "a2a-extensions",
        "traceparent",
        "tracestate",
    }
)

_CREDENTIAL_SCENE = "remote_auth_token"
_ADAPTER_TYPE = "A2A"


def _check_material(material: AuthMaterial, target_id: str) -> None:
    """材料检查（§4.4 步 ③，扩展调用之后、任何业务请求之前）。"""
    if material.query_params:
        raise OutboundSecurityError(
            "auth_unsupported",
            "auth_unsupported/query_params",
            target_id,
            "认证扩展返回了查询参数材料，本篇不支持把凭据放进 URL",
        )
    for name, value in material.headers.items():
        if not name.strip():
            raise _header_invalid(target_id, "头名为空")
        # 按 RFC 9110 判（不只回车换行空字符）：其余控制字符同样会在发送期被 h11 拒绝，
        # 而那条异常文案带完整头值，经日志打印即让令牌原文进运行日志（§2.3.1、§9.1）。
        if not is_valid_header_name(name) or not is_valid_header_value(value):
            raise _header_invalid(target_id, "头名或头值含非法字符或首尾空白")
        if name.lower() in _RESERVED_HEADER_NAMES:
            raise _header_invalid(target_id, f"头名属保留协议头：{name}")


def _header_invalid(target_id: str, reason: str) -> OutboundSecurityError:
    return OutboundSecurityError("auth_failed", "auth_failed/header_invalid", target_id, reason)


#: 地址里不允许出现的空白/控制字符：首尾空白由 ``url != url.strip()`` 挡，内嵌的（含制表、
#: 换行、空字符）在这里挡——它们在 httpx 的实际请求行里会被转发库拒或截断，形态不可判。
_WHITESPACE_OR_CONTROL = re.compile(r"[\s\x00-\x1f\x7f]")


def _is_absolute_http(url: str) -> bool:
    """绝对的 http/https 地址：scheme 与 netloc 都非空。

    只判前缀会让 ``https://`` 这类**没有主机部分的地址**穿过绝对地址与 TLS 两条检查：
    随后请求会改投到别的来源，甚至让本该走 TLS 的目标降成明文（``https://`` 与 ``http://``
    都能过）。按 ``urlsplit`` 判 scheme + netloc，另要求没有用户名口令以外的主机名（空 netloc
    判否）。沿革见台账 NAR-0402。
    """
    # **首尾空白与内嵌控制字符一律拒**：`urlsplit` 自己会 `lstrip` 空白，于是
    # ``" https://intended.invalid/rpc"`` 能判成绝对地址，而下游拿的是**未处理的原串**——
    # httpx 视其为相对地址，拼到客户端自己的 base_url 上，认证头随之发往另一个来源。
    # 判的是原串，不是解析后的结果。沿革见台账 NAR-0403。
    if not isinstance(url, str) or url != url.strip() or _WHITESPACE_OR_CONTROL.search(url):
        return False
    try:
        parts = urlsplit(url)
    except ValueError:
        # 畸形地址（如 ``//[`` 的 IPv6 字面量）会让 ``urlsplit`` 自己抛 ValueError。
        # 放它出去等于让畸形 Card 绕开统一错误转换：调用方拿到的是裸 ValueError，
        # 不是 ``no_interface/invalid_interface_url``。沿革见台账 NAR-0404。
        return False
    return parts.scheme in ("http", "https") and bool(parts.netloc) and bool(parts.hostname)


def _closed(target_id: str) -> OutboundSecurityError:
    return OutboundSecurityError(
        "client_build", "client_build/closed", target_id, "安全件已关闭，之后的调用不再可用"
    )


class SecuredTarget:
    """一个被接管端点（带启用的目标 TLS）的受保护视图。"""

    def __init__(
        self,
        *,
        target_id: str,
        has_tls: bool,
        discovery_client: Any,
        factory: Any,
        config: Any,
        authenticator: Optional[ExternalAuthenticator],
        security: "OutboundSecurity",
        dedicated_client: Any,
    ) -> None:
        self.target_id = target_id
        self.has_tls = has_tls
        #: 恒为共享客户端：Card 发现保持现有路径（§4.1 判断 12）。
        self.discovery_client = discovery_client
        self.factory = factory
        self.config = config
        self.authenticator = authenticator
        self.security = security
        self.dedicated_client = dedicated_client
        self.lock = asyncio.Lock()
        self.material: Optional[AuthMaterial] = None  # 成功取到后缓存（每目标每进程一次）
        #: 绑卡时才可知的两项（``bind_card`` 写入）：Card 选出的实际调用地址与 Card 本体。
        #: Card 选出的实际调用地址。**没选出来时是空串、不是 None**：`client()` 在
        #: 赋值之前就按「空串或非绝对地址」拒了，故有客户端时它必然非空（类型也照此）。
        self.address: str = ""
        self.card: Optional[Any] = None

    async def fetch_card(self) -> Optional[Any]:
        """经共享客户端拉 Card（协议库的 Card 解析器，与 ``create_from_url`` 同一

        发现路径；拉不到返回 ``None``，目标降级不可用，不冒充可用）。
        """
        from a2a.client import A2ACardResolver  # noqa: PLC0415  a2a-sdk 绑定隔离在适配层

        url = self.security.target_urls.get(self.target_id, "")
        if not url:
            return None
        resolver = A2ACardResolver(self.discovery_client, url)
        try:
            return await resolver.get_agent_card()
        except Exception as exc:  # noqa: BLE001  发现失败沿现有降级语义（目录标记不可用）
            # **日志记异常原文**（详设 §2.3.1、§4.3.1 分支②，照上游 `A2AAgentCardDiscovery` 记
            # `getMessage()`）：不记就成了启动后静默不可用，运行日志里找不到原因。协议库的异常
            # 原文自带 Card 地址，随原文进日志，与上游同一形态（§9.1 的例外，§13 登记）。
            logger.warning("受保护目标 Card 拉取失败，目标标记不可用：target=%s error=%s", self.target_id, exc)
            return None

    def client(self, card: Any) -> "SecuredA2AClient":
        """启动期：选定实际调用地址（§4.4 步 ①）并建惰性代理。

        无兼容接口 → ``no_interface/no_compatible``；地址空串或非绝对
        http/https → ``no_interface/invalid_interface_url``；带目标 TLS 而选出
        地址非 https → ``tls_config/http_target``（E24，Card 内容不可信，不能
        让它把 mTLS 目标降成明文）。
        """
        address = select_jsonrpc_interface(card)
        if address is None:
            raise OutboundSecurityError(
                "no_interface",
                "no_interface/no_compatible",
                self.target_id,
                "Card 里没有可用的 JSONRPC 接口",
            )
        if not address or not _is_absolute_http(address):
            raise OutboundSecurityError(
                "no_interface",
                "no_interface/invalid_interface_url",
                self.target_id,
                f"Card 选出的调用地址不是绝对的 http/https 地址：{address!r}",
            )
        if self.has_tls and not address.startswith("https://"):
            raise OutboundSecurityError(
                "tls_config",
                "tls_config/http_target",
                self.target_id,
                "带目标 TLS 的目标，Card 选出的调用地址须为 https",
            )
        # Card 与配置端点不同源（§9.1，启动期；全部被接管目标；来源只记协议、
        # 主机、端口）：runtime 把凭据随 Card 地址发出，不替扩展决定（§4.5）。
        discovery = self.security.target_urls.get(self.target_id, "")
        discovery_origin = _origin_of(discovery)
        address_origin = _origin_of(address)
        if discovery_origin and address_origin and discovery_origin != address_origin:
            logger.warning(
                "目标 %s：Card 声明地址来源与配置端点来源不同（Card %s，配置 %s），"
                "认证凭据将随 Card 地址发出，认证扩展应核对 target.url",
                self.target_id,
                address_origin,
                discovery_origin,
            )
        # 认证头可能经 http 明文发出（§9.1，启动期；材料是否非空到首次调用
        # 才知道，启动期不判断）
        if self.authenticator is not None and urlsplit(address).scheme == "http":
            logger.warning(
                "目标 %s：选出的实际调用地址为 http，若扩展返回非空材料，认证头将明文发出",
                self.target_id,
            )
        self.address = address
        self.card = card
        from agent_runtime.adapters.outbound.security.secured_client import (  # noqa: PLC0415
            SecuredA2AClient,
        )

        return SecuredA2AClient(self)


def _origin_of(url: str) -> str:
    """来源：只取协议、主机、端口（§9.1：日志不记完整 URL）。解析不出主机时为空串。"""
    parts = urlparse(url)
    if not parts.hostname:
        return ""
    origin = f"{parts.scheme}://{parts.hostname}"
    if parts.port is not None:
        origin = f"{origin}:{parts.port}"
    return origin


class OutboundSecurity:
    """出站安全件（§2.3.1）。装配层构造，宿主在关停钩子里调 ``aclose``。"""

    def __init__(
        self,
        *,
        global_tls: Optional[GlobalTlsSettings] = None,
        authenticator: Optional[ExternalAuthenticator] = None,
        decryptor: Optional[CredentialDecryptor] = None,
        client_options: Optional[Mapping[str, Any]] = None,
    ) -> None:
        if client_options:
            forbidden = _FORBIDDEN_CLIENT_OPTION_KEYS.intersection(client_options)
            if forbidden:
                raise TypeError(
                    "client_options 不得包含专属客户端固定/继承的参数："
                    + ", ".join(sorted(forbidden))
                )
        self.global_tls = global_tls or GlobalTlsSettings()
        #: 出站认证扩展（构造依赖，属对外接口）；None 表示未注入。
        self.authenticator = authenticator
        #: 凭据解密扩展（构造依赖，属对外接口）；None 表示未注入。
        self.decryptor = decryptor
        #: 透传给 httpx.AsyncClient 的其余参数（构造依赖，属对外接口）。
        self.client_options = dict(client_options) if client_options else {}
        self._dedicated_clients: list[Any] = []
        self.closed = False
        self.targets: dict[str, SecuredTarget] = {}
        self.target_urls: dict[str, str] = {}

    def involves(self, tls: Optional[TlsSettings]) -> bool:
        """端点是否被本安全件接管：带启用的目标 TLS，**或已注入认证扩展**

        （§4.3.1：注入了认证扩展时所有端点都被接管，认证头经调用拦截器写入、
        沿用共享客户端）。
        """
        if self.authenticator is not None:
            return True
        return bool(tls is not None and getattr(tls, "enabled", False))

    def register_target(
        self,
        *,
        target_id: str,
        url: str,
        tls: Optional[TlsSettings],
        shared_client: Any,
        shared_factory: Any,
        shared_config: Any,
        make_factory: Callable[[Any], tuple[Any, Any]],
    ) -> Optional[SecuredTarget]:
        """启动初始化钩子里同步调用（§4.3.1）。

        未被接管（``involves`` 假：无启用目标 TLS 且未注入认证扩展）→ 返回
        ``None``（完全沿现有路径）。被接管两路：带目标 TLS → 合并材料（重算
        ``resolve_tls_material``——纯函数，配置层面的检查已在同步装配阶段由
        ``validate_endpoints`` 做过）、构造安全上下文（E06–E08/E20/E21，失败即
        抛）、建专属 httpx 客户端（超时与请求钩子继承共享客户端、
        ``follow_redirects`` 固定 False、不继承默认头/认证/cookies/传输件/挂载点）
        与它的协议库工厂/配置；只注入认证扩展（无目标 TLS）→ 不建专属客户端，
        协议库工厂/配置用共享的。**不调用认证扩展**（首次使用才调）。
        """
        if not self.involves(tls):
            return None
        if self.closed:
            raise _closed(target_id)

        has_tls = bool(getattr(tls, "enabled", False))
        material = None
        if has_tls:
            from agent_runtime.adapters.outbound.security.ssl_context import (  # noqa: PLC0415
                build_ssl_context,
            )

            material = resolve_tls_material(target_id, tls, self.global_tls)
            if material is None:
                # involves 为真（enabled）时 resolve 必返回材料；到这里说明材料检查
                # 被绕过——按 E22 同族处理，不静默
                raise OutboundSecurityError(
                    "tls_config",
                    "tls_config/security_missing",
                    target_id,
                    "端点启用目标 TLS 但安全件未取得材料",
                )
            ctx = build_ssl_context(target_id, material, self.decryptor)

            import httpx  # noqa: PLC0415  适配层第三方依赖，惰性导入

            dedicated = httpx.AsyncClient(
                verify=ctx,
                timeout=shared_client.timeout,
                # 请求钩子随浅拷贝到位（宿主与装配层装的钩子）：专属客户端对 Card
                # 拉取与调用的超时行为与共享客户端相同（§4.3.2）
                event_hooks={
                    name: list(hooks) for name, hooks in shared_client.event_hooks.items()
                },
                follow_redirects=False,  # 固定：不跟随重定向（§4.3.2）
                **self.client_options,
            )
            self._dedicated_clients.append(dedicated)
            factory, config = make_factory(dedicated)
        else:
            # 只注入认证扩展的目标（无目标 TLS）：不建专属客户端，
            # 沿用共享客户端与它的协议库工厂/配置（§4.3.2）
            dedicated = None
            factory, config = shared_factory, shared_config

        # 重定向告警（§4.3.2 重定向行）：共享客户端开了 follow_redirects 且
        # 注入了认证扩展——扩展返回非空材料时，非 Authorization 的认证头会随
        # 跨来源重定向带到别的来源（httpx 只剥 Authorization）；材料是否非空
        # 到首次调用才知道，所以按启动期可知的条件在登记时记。
        if self.authenticator is not None and bool(
            getattr(shared_client, "follow_redirects", False)
        ):
            logger.warning(
                "目标 %s：共享客户端开启了 follow_redirects 且注入了认证扩展，"
                "若扩展返回非空材料，非 Authorization 的认证头会随跨来源重定向带到别的来源",
                target_id,
            )

        # 目标被接管 INFO（§9.1）：目标标识、是否启用目标 TLS、协议范围、是否带
        # 客户端证书、信任库类型、是否注入认证扩展。
        if has_tls and material is not None:
            protocols = ", ".join(material.enabled_protocols)
            has_client_cert = bool(material.key_store_location)
            trust_type = material.trust_store_type if material.trust_store_location else "—"
        else:
            protocols = "—"
            has_client_cert = False
            trust_type = "—"
        logger.info(
            "目标 %s 被接管：目标 TLS %s，协议范围 %s，客户端证书 %s，"
            "信任库类型 %s，认证扩展注入 %s",
            target_id,
            "启用" if has_tls else "未启用",
            protocols,
            "有" if has_client_cert else "无",
            trust_type,
            "是" if self.authenticator is not None else "否",
        )
        # verify-hostname=false 随材料生效（照上游 Java 两路：JDK
        # `setEndpointIdentificationAlgorithm(null)`、OkHttp `hostnameVerifier` 恒真）。
        # 证书链校验不受该开关影响，启动记一条警告。沿革见台账 NAR-0405。
        if has_tls and material is not None and not material.verify_hostname:
            logger.warning(
                "目标 %s：verify-hostname=false，主机名校验已关闭（证书链校验仍开启）",
                target_id,
            )

        self.target_urls[target_id] = url
        target = SecuredTarget(
            target_id=target_id,
            has_tls=has_tls,
            discovery_client=shared_client,
            factory=factory,
            config=config,
            authenticator=self.authenticator,
            security=self,
            dedicated_client=dedicated,
        )
        self.targets[target_id] = target
        return target

    async def aclose(self) -> None:
        """关闭全部专属 httpx 客户端（与宿主关共享客户端同时）。

        任何路径都不调用协议库客户端的关闭：它会连带关掉传入的 httpx 客户端，
        在共享客户端上等于关掉宿主的客户端。

        **逐个关闭、单个失败不中断其余**（照上游 `A2ARemoteAgentClient.shutdown`）：先摘下登记、
        置关闭，再逐个关闭，关闭异常只记一条只含异常类型名的警告；否则其余专属客户端不关、
        `closed` 停在假，后续调用落到半关的客户端上。沿革见台账 NAR-0406。
        """
        clients = list(self._dedicated_clients)
        self._dedicated_clients.clear()
        self.closed = True
        for client in clients:
            try:
                await client.aclose()
            except Exception as exc:  # noqa: BLE001  照上游：关闭失败只记警告，不中断其余
                logger.warning("关闭专属出站客户端失败：errorType=%s", type(exc).__name__)
