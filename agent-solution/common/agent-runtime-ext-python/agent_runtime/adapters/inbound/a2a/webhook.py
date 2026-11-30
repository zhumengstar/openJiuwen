# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""runtime-to-runtime webhook 终态回调（FEAT-001 §4.5）。

实现 a2a-sdk 的 PushNotificationConfigStore + PushNotificationSender 契约（鸭型满足），
runtime 增量语义（与 SDK 默认发送器的差异即 FEAT-001 要求）：
- **仅终态触发**：COMPLETED/FAILED/CANCELED/REJECTED 才发；中间态/artifact/token 流不经 webhook。
- **稳定通知 ID** `{task_id}:{state}`：重试不变，接收方按 header X-A2A-Notification-Id 幂等去重。
- **大载荷引用**：正文超 `max_inline_bytes` 时 `result.task` 收缩为标识与状态（Task 查询引用），接收方回查补齐。
- **回调目标地址策略**：注册(set_info)与投递前共用 `validate_callback_url`，照上游
  `A2aPushNotificationCallbackUrlPolicy`：URL 组成部分合法（绝对 URI、协议为 http/https、
  主机非空、无用户信息、端口不为 0 且不越界）；主机精确命中受信任主机清单即受理、不解析；
  否则解析出的全部地址都须是公网地址，任一为环回、私网、链路本地等非公网地址即拒。
- **失败语义**：投递失败只记日志，不回滚、不改 Task 终态。

配置持久化经 `RuntimeRedisClient` bytes 端口（对内重写：不裸依赖 redis，key `a2a:push_config:{task_id}`
为内部细节）。请求体复用 `SendMessage` 的 JSON-RPC result 表面（见 `_build_body`）；存量没有对应的
发送件，无兼容义务。a2a-sdk 绑定隔离本层。
沿革见台账 NAR-0078。
"""
from __future__ import annotations

import asyncio
import base64
import ipaddress
import json
import logging
import socket
from typing import Any, List, Optional, Sequence
from urllib.parse import urlsplit

from a2a.types.a2a_pb2 import (
    TASK_STATE_CANCELED,
    TASK_STATE_COMPLETED,
    TASK_STATE_FAILED,
    TASK_STATE_REJECTED,
    Task,
    TaskPushNotificationConfig,
    TaskState,
    TaskStatusUpdateEvent,
)
from a2a.utils.errors import InvalidParamsError
from google.protobuf.json_format import MessageToDict

from agent_runtime.adapters.a2a_wire import (
    RESPONSE_METADATA_META_KEY as _RESPONSE_METADATA_META_KEY,
)
from agent_runtime.adapters.call_context import system_call_context
from agent_runtime.adapters.http_fields import is_valid_header_name, is_valid_header_value
from agent_runtime.adapters.inbound.a2a import java_uri
from agent_runtime.adapters.inbound.a2a.task_store import TaskStoreTTL
from agent_runtime.ports.cache import RuntimeRedisClient


def _task_surface_of(event: Any, *, task_id: str) -> dict:
    """把投递事件投射成 **A2A Task 表面**。

    ## 为什么不能直接 `MessageToDict(event)`

    协议库交给发送器的是流上的原始事件，三种之一
    （`.venv/lib/python3.12/site-packages/a2a/server/tasks/push_notification_sender.py`
    的 `PushNotificationEvent = Task | TaskStatusUpdateEvent | TaskArtifactUpdateEvent`），
    而我方执行器的终态事件恒是 `TaskStatusUpdateEvent`。它的键面是
    `taskId` / `contextId` / `status`——**没有 `id`**。

    权威 `CL-4127b0964930` 是 MUST：「必须复用 `SendMessage` 的 JSON-RPC response/result 表面：
    **以 A2A Task/Message 表达** taskId、状态、结果或错误」。一个状态更新事件不是 Task。

    上游 Java 的回调接收控制器（`A2aPushNotificationCallbackController.handleValidatedCallback`）
    判 `parsed.id()` 为空即抛 `"callback result.task.id is required"` → 400：直接投射事件，
    **我方发给上游 runtime 的终态回调会被整条拒收**，而权威把 runtime-to-runtime
    回调列为 MUST（同一份权威特性文档的 `CL-6a9743bb32f9`）。

    ## 事件已经是 Task 时原样投射

    协议库在某些路径上直接投递 Task 对象，那时它本就带 `id`，不必重建。

    ## 上游两侧自相矛盾，本函数不跟随任何一侧

    上游的发送端把 Task 直接放在 `result`（同目录 `HttpPushNotificationSender.java` 的 `deliver`
    的 `Map.of("jsonrpc","2.0","result", task, …)`），而它自己的接收端要求 `result.task`。
    两侧对不上。本函数只依权威——放进 `result.task` 的必须是一个 Task 表面；
    层级沿用我方既定形态（接收侧两种都容纳，见 `push_receiver._extract_task_id`）。
    沿革见台账 NAR-0079。
    """
    if isinstance(event, Task):
        return dict(MessageToDict(event))
    surface = MessageToDict(event)
    task = Task(
        id=task_id or str(surface.get("taskId") or ""),
        context_id=str(surface.get("contextId") or ""),
    )
    status = getattr(event, "status", None)
    if status is not None:
        task.status.CopyFrom(status)
    # 响应元数据保留键（Feat-Func-001b §4.3）：完成态且事件带保留键时，把该键写进回调表面
    # 的 `metadata`——协议库交给发送器的是原始事件，只复制标识与状态会丢掉元数据。
    # 大载荷分支（`_build_body` 超内联上限把表面收缩为标识与状态）不在此处、不带元数据，
    # 调用方需要时经 `GetTask` 回取。沿革见台账 NAR-0080。
    event_metadata = surface.get("metadata")
    if (
        status is not None
        and status.state == TASK_STATE_COMPLETED
        and isinstance(event_metadata, dict)
    ):
        if _RESPONSE_METADATA_META_KEY in event_metadata:
            task.metadata.update({_RESPONSE_METADATA_META_KEY: event_metadata[_RESPONSE_METADATA_META_KEY]})
    return dict(MessageToDict(task))


# `TaskStoreTTL` 是**同包导入，取的是同一份存活期配置**：配置是 Task 的附属物，
# 两侧各写一份常量时，谁都不知道自己比对方短——修前正是这个形态（1800 对 604800）。

_logger = logging.getLogger(__name__)

_TERMINAL_STATES = frozenset(
    {TASK_STATE_COMPLETED, TASK_STATE_FAILED, TASK_STATE_CANCELED, TASK_STATE_REJECTED}
)
_KEY_TEMPLATE = "a2a:push_config:{task_id}"


class WebhookSettings:
    """webhook 部署配置。默认关闭——未配置时不声明 pushNotifications、行为与升级前一致。

    `allowed_hosts` 是**受信任回调主机清单**，对应上游 `A2AProperties.callbackAllowedHosts`
    （配置键 `openjiuwen.service.a2a.callback-allowed-hosts`，落在 `A2AConfig.callback_allowed_hosts`，
    由宿主取出传入）：默认空；按主机名精确匹配、忽略大小写、不含通配、不限端口；命中即越过
    非公网地址拒绝（见 `validate_callback_url`）。只应写部署可控的主机。

    `allowed_schemes` 不参与判定：协议恒为 http/https，与上游同，入参保留只为不破坏既有装配。
    权威 `CL-d3fb32b6d4f1` 删掉了「固定 callback receiver path」这项 YAML 配置要求。
    """

    def __init__(
        self,
        *,
        enabled: bool = False,
        allowed_hosts: Optional[List[str]] = None,
        allowed_schemes: Optional[List[str]] = None,
        max_inline_bytes: int = 65536,
    ) -> None:
        self.enabled = enabled
        #: 受信任回调主机清单（注册与投递两侧共用这一份）。
        self.allowed_hosts = list(allowed_hosts) if allowed_hosts is not None else []
        self.allowed_schemes = allowed_schemes if allowed_schemes is not None else ["https", "http"]
        self.max_inline_bytes = max_inline_bytes


class InvalidCallbackUrl(ValueError):
    """回调目标不合法（URL 组成部分不合法或指向非公网地址）：拒绝注册/拒绝投递，不得静默受理。

    **保留「不静默受理」这条**：静默受理会让调用方以为配好了，而通知永远投不出去。
    上游同样在入站即抛（`A2aPushNotificationCallbackUrlPolicy.validateCallbackUrl`
    抛 `InvalidParamsError`），出站侧则记一条拒绝原因（`HttpPushNotificationSender`）。
    """


#: 目标 URL 不合法时对外的固定文案。**不含任何配置值**。
#:
#: **错误响应不做信息泄露渠道**——调用方需要知道「这个地址不被接受」，
#: 不需要知道服务端据什么判的。异常消息若拼进部署配置（如受信任主机清单）并经协议库
#: 转成对外错误响应，任意调用方一次调用就能把它枚举出来。沿革见台账 NAR-0082。
#: 文案逐字取上游 `A2aPushNotificationCallbackUrlPolicy.validateCallbackUrl`。
INVALID_CALLBACK_URL_MESSAGE = "Invalid params: invalid push notification callbackUrl"


async def validate_callback_url(url: str, settings: WebhookSettings) -> None:
    """校验回调目标：组成部分合法，且主机在受信任清单内或只解析到公网地址。

    ## 判定次序（照上游 `A2aPushNotificationCallbackUrlPolicy.callbackUri`）

    1. 组成部分（`_callback_host`）：非空白、可解析、协议为 http/https、主机非空、
       无用户信息、端口不为 0 且不越界；任一不满足即拒。
    2. 主机精确命中 `settings.allowed_hosts`（忽略大小写、不看端口）即受理，**不做解析**。
    3. 否则解析主机的全部地址：解析失败或无地址即拒；**任一**地址非公网（`is_public_address`）即拒。

    注册（`set_info`）与投递（`send_notification`）共用本函数，与上游入站校验、出站
    `HttpPushNotificationSender` 复判共用同一份策略同形。解析经事件循环的线程池，不阻塞循环。

    ## 与权威特性文档的出入

    权威 `CL-cb36c02f9f62` 写「只校验 URL 是带非空 host 的绝对 http / https URI，不提供
    trusted-host、allowlist 或 registry 校验」；上游实现另有受信任主机清单
    （`A2AProperties.callbackAllowedHosts`）与非公网地址拒绝（`isPublicAddress`）。
    权威文档与上游实现矛盾时遵从上游实现，本函数照上游做。

    ## 残余风险

    校验与出站客户端各解析一次，DNS 重绑定在两次解析之间仍可换址；上游注释同样写明
    这一点要靠部署侧的出站访问控制兜住，本函数不重复实现。

    ## 对外文案不含判断依据

    对外文案固定为 `INVALID_CALLBACK_URL_MESSAGE`，拒绝原因只进日志、且只记主机名——
    错误响应不做信息泄露渠道，URL 的路径与查询串可能带令牌。沿革见台账 NAR-0083。
    """
    host = _callback_host(url)
    if host is None:
        _logger.warning("回调目标 URL 不合法（协议、主机、用户信息、端口或字符不满足要求）")
        raise InvalidCallbackUrl(INVALID_CALLBACK_URL_MESSAGE)
    if _is_allowed_host(host, settings.allowed_hosts):
        return
    try:
        addresses = await _resolve_host_addresses(host[1:-1] if host.startswith("[") else host)
    except (OSError, ValueError) as exc:  # 解析失败为 OSError；主机名编码失败的 UnicodeError 属 ValueError
        _logger.warning("回调目标主机解析失败：host=%s（%s）", host, type(exc).__name__)
        raise InvalidCallbackUrl(INVALID_CALLBACK_URL_MESSAGE) from exc
    if not addresses:
        _logger.warning("回调目标主机没有解析到地址：host=%s", host)
        raise InvalidCallbackUrl(INVALID_CALLBACK_URL_MESSAGE)
    if not all(is_public_address(address) for address in addresses):
        _logger.warning("回调目标主机解析到非公网地址且不在受信任主机清单内：host=%s", host)
        raise InvalidCallbackUrl(INVALID_CALLBACK_URL_MESSAGE)


def _callback_host(url: str) -> Optional[str]:
    """照上游 `callbackUri` 的前三段（协议、主机、组成部分）判，合法时返回上游 `getHost()`（小写；IPv6 带方括号与
    区域标识），否则返回 `None`。

    语法照搬 `java.net.URI` 的解析器（见 `java_uri`）：`hasValidScheme` 要求绝对 URI、协议为 http 或 https；
    `hasValidHost` 要求取得到非空主机（服务器地址解析失败、退为注册名地址时取不到）；`hasValidComponents` 要求不带
    用户信息、端口不为 0 且不超过 65535。
    """
    if url is None or java_uri.is_blank(url):
        return None
    try:
        uri = java_uri.parse(url)
    except ValueError:
        return None
    if uri.scheme is None or uri.scheme.lower() not in ("http", "https"):
        return None
    if uri.host is None or java_uri.is_blank(uri.host):
        return None
    if uri.user_info is not None or uri.port == 0 or uri.port > 65535:
        return None
    return uri.host.lower()


def _is_allowed_host(host: str, allowed_hosts: Sequence[str]) -> bool:
    """主机是否精确命中受信任清单（上游 `allowedHosts.stream().anyMatch(uri.getHost()::equalsIgnoreCase)`）。

    `host` 即上游 `getHost()` 的小写：IPv6 字面量带方括号，清单写法与上游一致。
    """
    return any(host == str(entry).lower() for entry in allowed_hosts)


def _host_for_log(url: str) -> str:
    """日志用的主机名；URL 本身解析不了时记空串，拒投分支不因记日志再抛错。"""
    try:
        return urlsplit(url).hostname or ""
    except ValueError:
        return ""


async def _resolve_host_addresses(host: str) -> List[str]:
    """解析主机的全部地址（对应上游 `InetAddress.getAllByName`）。

    `host` 不带方括号（调用方去掉 `getHost()` 给 IPv6 字面量加的方括号）。

    - IPv6 字面量走系统解析器，与出站客户端同一个（镜像检视 2026-10-27：原样返回会让不存在的区域标识绕过解析失败判定）。
      它对全局地址上的接口名区域解析失败，这里随之拒收——上游在该接口有 IPv6 地址时受理（JDK 17.0.21 实测
      `[2001:db8::1%lo]`），出站客户端同样解不了，属详设 §13 登记的有意差异；对链路本地地址照解（非公网，照拒）；
      加在 IPv4 映射地址上的区域它照解而上游不认（JDK 17.0.21 实测 `::ffff:10.0.0.1%1` 报 `UnknownHostException`），
      这一种在此拒收；
    - 数字主机（上游 `IPAddressUtil.textToNumericFormatV4` 当地址字面量的，或系统解析器 `inet_aton` 当地址的）：两种解法
      得到**同一个地址**才用它，否则拒收。上游按十进制解（`010.0.0.1` 是 10.0.0.1），出站客户端经系统解析器按八进制、
      十六进制解（同一串是 8.0.0.1）；只照上游解会让校验的地址与实际连接的地址不是同一个——`01200000001` 校验为公网
      71.134.140.1、实际连私网 10.0.0.1（全量检视 2026-10-27 实测）。上游受理而这里拒收的是这类写法与上面全局地址上的接口名区域（详设 §13）；
    - 其余按域名解析，与出站客户端同一个解析器。
    """
    if ":" in host:
        address, _, zone = host.partition("%")
        if zone and _is_ipv4_mapped(address):
            raise OSError(f"IPv6 区域标识加在 IPv4 映射地址上，上游解析即拒：{host}")
    else:
        java_literal, system_literal = _java_ipv4_literal(host), _system_ipv4_literal(host)
        if java_literal is not None or system_literal is not None:
            if java_literal is None or java_literal != system_literal:
                raise OSError(f"上游与出站客户端对数字主机解出不同的地址：{host}")
            return [java_literal]
    infos = await asyncio.get_running_loop().getaddrinfo(host, None, type=socket.SOCK_STREAM)
    return [str(info[4][0]) for info in infos]


def _is_ipv4_mapped(address: str) -> bool:
    """IPv6 字面量是不是 IPv4 映射地址（`::ffff:a.b.c.d`）；系统解析器也认不出的写法按不是处理（它随后解析失败）。"""
    try:
        return ipaddress.IPv6Address(address).ipv4_mapped is not None
    except ValueError:
        return False


def _system_ipv4_literal(host: str) -> Optional[str]:
    """系统解析器（`inet_aton`，出站客户端解析数字主机时用的就是它）把主机当 IPv4 地址时的点分十进制，否则 `None`。"""
    try:
        return socket.inet_ntoa(socket.inet_aton(host))
    except OSError:
        return None


def _java_ipv4_literal(host: str) -> Optional[str]:
    """上游 `IPAddressUtil.textToNumericFormatV4`：合法时返回点分十进制，否则返回 `None`。"""
    if not host or len(host) > 15:
        return None
    octets: List[int] = []
    value, fresh = 0, True
    for ch in host:
        if ch == ".":
            if fresh or value > 0xFF or len(octets) == 3:
                return None
            octets.append(value)
            value, fresh = 0, True
        elif "0" <= ch <= "9":
            value, fresh = value * 10 + int(ch), False
        else:
            return None
    if fresh or value >= 1 << ((4 - len(octets)) * 8):
        return None
    return ".".join(str(b) for b in (*octets, *value.to_bytes(4 - len(octets), "big")))


def is_public_address(address: str) -> bool:
    """判一个地址字面量是否公网地址（纯函数，不解析；照上游 `isPublicAddress`）。

    非公网：任意本地、环回、站点本地（IPv4 10/8、172.16/12、192.168/16，IPv6 fec0::/10）、
    链路本地（169.254/16、fe80::/10）、组播；IPv4 另含 0/8、240/4、100.64/10 共享地址段，
    IPv6 另含 fc00::/7 唯一本地段。IPv4 映射的 IPv6 地址按其 IPv4 地址判（上游解析时即
    转成 IPv4 地址）。不是地址字面量的输入判为非公网。
    """
    try:
        ip = ipaddress.ip_address(address.split("%", 1)[0])  # 去掉 IPv6 区域标识
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    if isinstance(ip, ipaddress.IPv4Address):
        return _is_public_ipv4(ip.packed)
    return _is_public_ipv6(ip.packed)


def _is_public_ipv4(octets: bytes) -> bool:
    first, second = octets[0], octets[1]
    if first in (0, 10, 127):  # 0/8（含任意本地地址）、站点本地 10/8、环回 127/8
        return False
    if first == 172 and 16 <= second <= 31:  # 站点本地 172.16/12
        return False
    if (first, second) in ((192, 168), (169, 254)):  # 站点本地 192.168/16、链路本地 169.254/16
        return False
    if first == 100 and 64 <= second <= 127:  # 共享地址段 100.64/10（含云厂商元数据地址）
        return False
    if 224 <= first <= 239:  # 组播 224/4
        return False
    return first < 240  # 保留段 240/4


def _is_public_ipv6(octets: bytes) -> bool:
    first, second = octets[0], octets[1]
    if not any(octets[:15]) and octets[15] in (0, 1):  # 任意本地 `::` 与环回 `::1`
        return False
    if first == 0xFF:  # 组播 ff00::/8
        return False
    if first == 0xFE and (second & 0xC0) in (0x80, 0xC0):  # 链路本地 fe80::/10、站点本地 fec0::/10
        return False
    return (first & 0xFE) != 0xFC  # 唯一本地 fc00::/7


class RedisPushNotificationConfigStore:
    """a2a-sdk PushNotificationConfigStore 实现（消费 RuntimeRedisClient；注册即信任校验）。

    ## 存活期与 Task 快照同源

    配置的存活期取 `TaskStoreTTL`——**与 Task 快照由同一份配置算出**（两处各调 `build_task_store_ttl`），
    不是碰巧相等的两个常量。权威 `Technical-AF/docs/develop/02-features/`CL-f0ddc470b6e4``
    逐字要求「同步创建并关联**本次 Task** 的 callback 配置」：配置是那个 Task 的附属物，
    它活得比 Task 短就意味着 Task 还在而通知投不出去。

    修前是硬编码 1800 秒，与 Task 快照的 604800 差 336 倍。后果不是「晚一点收到」，
    而是**永久收不到**：挂起超过 30 分钟的任务到达终态时 `get_info` 返回空，
    投递路径直接返回，客户端永远等不到通知。

    **对齐常量不够，必须同源**：`TaskStoreTTL` 是可配置的，宿主调低 Task 存活期时，
    两个各自写死的常量会重新错开。传同一个对象才让「配置不短于 Task」成为结构性事实。
    """

    def __init__(
        self,
        cache: RuntimeRedisClient,
        *,
        settings: WebhookSettings,
        # 写法与同包的 `RedisTaskStore.__init__` 一致（可选 + 内部兜底），
        # 不在默认值位置构造对象。
        ttl: Optional[TaskStoreTTL] = None,
    ) -> None:
        self._cache = cache
        self._settings = settings
        #: **与 Task 存储共用一份**：宿主同时给两侧传同一个对象即可保持同步。
        self._ttl = ttl if ttl is not None else TaskStoreTTL()

    async def set_info(
        self, task_id: str, notification_config: TaskPushNotificationConfig, context: Any
    ) -> None:
        """注册 push config；**空 url = 未请求注册，no-op**。

        a2a-sdk 在每条 SendMessage 上都会调本方法：它的存在性判空
        `params.configuration and params.configuration.task_push_notification_config`
        对 protobuf 子消息恒为真（proto 子消息未定义 `__bool__`），故即便请求根本没带
        push config 也会带着一个**全空**的 config 调进来。若在此无条件做信任校验，
        空 scheme 会被判未受信任并抛错——**注入 webhook store 就会打挂全部普通消息**。
        因此以"有无 url"判断是否真有注册意图：无 url 则无处可投，不是安全事件，静默略过；
        有 url 才做目标校验（`validate_callback_url`；不合法仍然拒绝，不静默受理）。
        """
        if not notification_config.url:
            return  # 未携带 push config 的普通消息路径
        try:
            await validate_callback_url(notification_config.url, self._settings)
        except InvalidCallbackUrl as exc:
            #: **注册受理侧回协议库的参数错误**（上游 `validateCallbackUrl` 抛 `InvalidParamsError`）：本方法由协议库的
            #: 请求处理器调用，协议库按异常的确切类型查错误码，查不到即译成 `-32603` 内部错误，参数错误的分类就丢了
            #: （镜像检视 2026-10-27 实测）。投递侧不经协议库，照旧按 `InvalidCallbackUrl` 跳过并记告警。
            raise InvalidParamsError(INVALID_CALLBACK_URL_MESSAGE) from exc
        key = _KEY_TEMPLATE.format(task_id=task_id)
        mapping = await self._load(key)
        config_id = notification_config.id or "default"
        mapping[config_id] = base64.b64encode(
            notification_config.SerializeToString()
        ).decode("ascii")
        await self._cache.set(key, json.dumps(mapping).encode("utf-8"), ttl_s=self._ttl.ttl_s)

    async def get_info(self, task_id: str, context: Any) -> List[TaskPushNotificationConfig]:
        mapping = await self._load(_KEY_TEMPLATE.format(task_id=task_id))
        configs: List[TaskPushNotificationConfig] = []
        for raw in mapping.values():
            config = TaskPushNotificationConfig()
            config.ParseFromString(base64.b64decode(raw))
            configs.append(config)
        return configs

    async def delete_info(
        self, task_id: str, context: Any, config_id: Optional[str] = None
    ) -> None:
        key = _KEY_TEMPLATE.format(task_id=task_id)
        if config_id is None:
            await self._cache.delete(key)
            return
        mapping = await self._load(key)
        mapping.pop(config_id, None)
        if mapping:
            await self._cache.set(key, json.dumps(mapping).encode("utf-8"), ttl_s=self._ttl.ttl_s)
        else:
            await self._cache.delete(key)

    async def _load(self, key: str) -> dict:
        raw = await self._cache.get(key)
        return json.loads(raw.decode("utf-8")) if raw else {}


#: JSON-RPC 版本号。回调体复用 `SendMessage` 的 response 表面（权威 `CL-e0883421dcc7`）。
_JSONRPC_VERSION = "2.0"


class TrustedWebhookSender:
    """a2a-sdk PushNotificationSender 实现：仅终态触发 + allowlist 二次校验 + 稳定 ID。"""

    def __init__(
        self, httpx_client: Any, config_store: Any, *,
        settings: WebhookSettings, call_context: Any = None,
    ) -> None:
        # **调用上下文由构造期接收，与协议库的推送发送器同形**（其构造签名第三参即是，
        # 文档写明「本次推送在哪个上下文下产生」）。默认未认证形态；开了认证的宿主须注入
        # 自己的——配置由请求链路以真实属主写入，属主不一致时这里读到空配置、直接返回，
        # 终态推送投递整条断且**没有任何错误信号**。沿革见台账 NAR-0084。
        self._client = httpx_client
        self._store = config_store
        self._settings = settings
        self._call_context = call_context if call_context is not None else system_call_context()

    async def send_notification(self, task_id: str, event: Any) -> None:
        state = self._terminal_state(event)
        if state is None:
            return  # 仅结果性状态触发（中间态/artifact/token 流不经 webhook）
        configs = await self._store.get_info(task_id, self._call_context)
        if not configs:
            return
        body = self._build_body(task_id, state, event)
        notification_id = f"{task_id}:{TaskState.Name(state)}"
        for config in configs:
            url = config.url
            try:
                await validate_callback_url(url, self._settings)
            except InvalidCallbackUrl as exc:
                # 边界事件·告警：拒投是安全动作，静默拒绝会让接收方无从查"为何没收到"。
                # 只记主机名，不记完整 URL——path/query 可能带 token。
                #
                # **出站侧复用同一份校验**，与上游同形：其 URL 策略类的注释逐字写
                # 「入站校验与出站投递共用」。两侧各写一份判定，改一处漏一处，
                # 而漏的那一侧会让绕过注册路径写入的配置照样投出去。
                _logger.warning(
                    "webhook 目标 URL 不合法，拒绝投递：task=%s host=%s（%s）",
                    task_id, _host_for_log(url), exc,
                )
                continue  # 拒绝投递到不合法目标（防绕过注册路径的写入）
            try:
                headers = {"X-A2A-Notification-Id": notification_id}
                headers.update(self._auth_headers(config))
                response = await self._client.post(url, json=body, headers=headers)
                response.raise_for_status()
            except Exception as exc:  # noqa: BLE001  投递失败不外泄、不回滚终态（可按稳定 ID 重试）
                # 边界事件·可诊断错误：投递失败不改 Task 终态，日志是唯一线索。
                # 记稳定通知 ID 便于与接收方对账；body 含消息载荷，不入日志。
                #
                # **日志沿现行、带异常对象**（Feat-Func-043b §4.8，照上游
                # `HttpPushNotificationSender.deliver` 的 `log.warn(…, e)`）：回调 URL
                # 内嵌凭据时可能随异常原文进日志——规格把凭据不进异常列为应用责任，
                # 详设 §13 登记为疑似上游缺陷待报。
                _logger.error(
                    "webhook 投递失败：notification_id=%s host=%s（%s: %s）",
                    notification_id, _host_for_log(url),
                    type(exc).__name__, exc,
                )
                continue

    @staticmethod
    def _auth_headers(config: TaskPushNotificationConfig) -> dict:
        """出站认证头（Feat-Func-043b §4.8，判据 C13；对齐上游
        ``HttpPushNotificationSender``，两处加性差异登记 §13）。

        - ``token`` 非空白：``Authorization: Bearer <token>``，并保留协议定义的
          ``X-A2A-Notification-Token``（加性：依赖协议头的接收方不失效）；
          ``authentication`` 被忽略（token 优先，上游同）。
        - ``token`` 空白且 ``authentication`` 的 scheme 与 credentials 均非空：
          ``Authorization: <scheme> <credentials>``；scheme 忽略大小写等于
          ``Bearer`` 时统一写成 ``Bearer``。
        - 其余：不加 ``Authorization``，其余照发（E18，不报错）。
        """
        token = config.token
        if token and token.strip():
            if not is_valid_header_value(token):
                # 不合法就不发：发送期 h11 拒绝时异常文案带完整头值，会让令牌原文进日志（C13）。
                _logger.warning("回调认证字段不合法（令牌含控制字符或首尾空白），不发认证头")
                return {}
            return {
                "Authorization": f"Bearer {token}",
                "X-A2A-Notification-Token": token,
            }
        authentication = config.authentication
        scheme = authentication.scheme
        credentials = authentication.credentials
        if scheme and credentials:
            if not is_valid_header_name(scheme) or not is_valid_header_value(credentials):
                _logger.warning("回调认证字段不合法（方案名或凭据含非法字符），不发认证头")
                return {}
            if scheme.lower() == "bearer":
                scheme = "Bearer"
            return {"Authorization": f"{scheme} {credentials}"}
        return {}

    @staticmethod
    def _terminal_state(event: Any) -> Optional[int]:
        if isinstance(event, (Task, TaskStatusUpdateEvent)):
            state = event.status.state
            if state in _TERMINAL_STATES:
                return int(state)
        return None

    def _build_body(self, task_id: str, state: int, event: Any) -> dict:
        """回调请求体：**复用 `SendMessage` 的 JSON-RPC response/result 表面**。

        ## 权威三条，逐条对应

        - `CL-e0883421dcc7`「**必须复用 `SendMessage` 的 JSON-RPC response/result 表面**：
          以 A2A Task/Message 表达 taskId、状态、结果或错误。notification id、鉴权、投递时间
          等通知元数据优先走 HTTP header……**不作为 body 顶层强制字段**」
        - 同文的 `CL-cb36c02f9f62`（MUST）大载荷「必须沿用 `SendMessage` result 中 SDK/A2A 可
          表达的 artifact、file/data part、metadata 或 Task 查询引用，**不得为 callback 单独
          发明强制字段**」
        - 同文的 `CL-dcbfa53e0a80`「**不为 callback 单独定义强制字段**」

        所以请求体带 `jsonrpc` 与 `result` 键、Task 放在 `result.task`，不自造 `event`、
        `payloadRef` 之类的字段。这里没有存量兼容义务：权威 AS-IS `openJiuwen/agent-runtime`
        没有对应的发送件。我方接收侧（`push_receiver._extract_task_id`）首选 `result.task.id`，
        与本形态直接相接，不靠它的非契约兜底。

        ## 通知标识仍然带，但不是顶层强制字段

        它同时走 HTTP 头（见 `send_notification` 的 `notification_id`），body 里保留一份是我方
        详设的既定形态：「两处同时携带且必须一致……**若只发 SDK 原样载荷，投递到 Java 实现的
        runtime 会被判为缺通知标识而拒收**」。上面第一条说的是「优先走 header、不作为顶层
        **强制**字段」，与「header 与 body 各带一份且一致」不冲突。沿革见台账 NAR-0085。
        """
        task_surface = _task_surface_of(event, task_id=task_id)
        body: dict = {
            "jsonrpc": _JSONRPC_VERSION,
            # 任务对象在 `result.task` 里，**不是 `result` 本身**——我方接收侧与
            # 上游 Java 的回调控制器都按这一层取（见 `push_receiver._extract_task_id`）。
            "result": {"task": task_surface},
            "notificationId": f"{task_id}:{TaskState.Name(state)}",
        }
        encoded = json.dumps(body, ensure_ascii=False).encode("utf-8")
        if len(encoded) > self._settings.max_inline_bytes:
            # 超限一律收缩为标识与状态（权威 FEAT-001 的「Task 查询引用」），
            # 不论超限因答案本身还是因元数据。接收方认领后回查补齐（§4.3）。
            body["result"] = {
                "task": {
                    "id": task_surface.get("id") or task_id,
                    "status": {"state": TaskState.Name(state)},
                }
            }
        return body
