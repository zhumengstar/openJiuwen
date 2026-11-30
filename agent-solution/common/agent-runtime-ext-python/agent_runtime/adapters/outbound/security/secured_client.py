# coding: utf-8
"""协议库客户端的惰性代理（Feat-Func-043b §2.3.1/§4.3.3/§4.4）。

``SecuredA2AClient`` 构造时即持有目标的配置与 Card（调用方读它们判断是否流式；
与创建真实客户端所用的是同一个对象，不读协议库工厂的私有配置），
四个方法与协议库客户端同名方法签名一致，参数与返回原样转发。

首次使用准备的状态机（§4.3.3）：未准备 →（加锁）准备中 → 就绪（缓存真实客户端）；
任一步失败或取消 → 未准备（丢弃本次创建的协议库客户端、不关闭、释放锁、不缓存
任何东西、异常继续上抛）；安全件 ``aclose`` 后之后的调用抛
``client_build/closed``。准备次序是契约（§4.4）：①启动期选定实际调用地址
（``SecuredTarget.client`` 已完成）②首次使用调认证扩展（每个目标每进程最多成功
调用一次，失败不计）③材料检查 ④建协议库客户端（拦截器随 M4b 装入）。
"""

from __future__ import annotations

import inspect
import logging
import ssl
from typing import TYPE_CHECKING, Any, AsyncIterator, Optional

import httpx

if TYPE_CHECKING:  # 仅类型标注用（运行时由 SecuredTarget.client 构造，避免循环）
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: E402
        SecuredTarget,
    )

from agent_runtime.ports.external_auth import (
    ExternalTargetRef,
)
from agent_runtime.ports.outbound_security import (
    OutboundSecurityError,
    note_tls_failure,
)

logger = logging.getLogger(__name__)

__all__ = ["SecuredA2AClient"]

_CREDENTIAL_SCENE = "remote_auth_token"
_ADAPTER_TYPE = "A2A"

#: 瞬时类 ssl 异常：不作握手失败识别（T63：无注记）。
_TRANSIENT_SSL_ERRORS: tuple[type, ...] = (
    ssl.SSLEOFError,
    ssl.SSLZeroReturnError,
    ssl.SSLWantReadError,
    ssl.SSLWantWriteError,
    ssl.SSLSyscallError,
)

#: 链上无 ssl 痕迹时只提示（不识别）的传输类故障（详设 §4.6.1 表第三行）。
_TRANSPORT_HINT_ERRORS: tuple[type, ...] = (
    httpx.ReadError,
    httpx.WriteError,
    httpx.RemoteProtocolError,
)


def _walk_exception_chain(exc: BaseException) -> list[BaseException]:
    """沿 ``__cause__`` 与 ``__context__`` 两个方向展开异常链（忽略
    ``__suppress_context__``——隐藏的上下文也要走，握手期 ``ssl.SSLError`` 只挂在
    被隐藏的 ``__context__`` 上，沿 ``__cause__`` 找不到）；visited 集防环。"""
    seen: set[int] = set()
    order: list[BaseException] = []
    stack = [exc]
    while stack:
        current = stack.pop()
        if id(current) in seen:
            continue
        seen.add(id(current))
        order.append(current)
        if current.__cause__ is not None:
            stack.append(current.__cause__)
        if current.__context__ is not None:
            stack.append(current.__context__)
    return order


class _AnnotatedStream:
    """流式结果的薄包装（详设 §4.6.1 流式注记）：协议库的 ``subscribe`` 与
    ``send_message`` 都返回异步迭代器，失败在 ``__anext__`` 浮现；包装先识别打
    注记再上抛原异常，不包异常、不改类型、不改 ``__cause__``。"""

    def __init__(self, inner: AsyncIterator[Any], note: Any) -> None:
        self._inner = inner
        self._note = note

    def __aiter__(self) -> "_AnnotatedStream":
        return self

    async def __anext__(self) -> Any:
        try:
            return await self._inner.__anext__()
        except BaseException as exc:
            self._note(exc)
            raise

    async def aclose(self) -> None:
        aclose = getattr(self._inner, "aclose", None)
        if callable(aclose):
            await aclose()


def _build_interceptors(material: Any) -> list[Any]:
    """材料为 None（匿名）时不装认证头拦截器（§4.3.2 协议库客户端行）。

    能走到这里的非 None 材料，headers 必非空：空材料在取材料处已由
    ``AuthMaterial.is_empty()`` 归一为 None（``_ensure`` 第②步），带
    query_params 的材料则由 ``_check_material`` 拒在建客户端之前。因此这里只判
    None，不再重复判 headers——那半条在本路径上不可达。沿革见台账 NAR-0407。
    """
    if material is None:
        return []
    from agent_runtime.adapters.outbound.security.auth_interceptor import (  # noqa: PLC0415
        AuthHeaderInterceptor,
    )

    return [AuthHeaderInterceptor(material.headers)]


def _actual_client_address(real: Any) -> Optional[str]:
    """尽力读协议库客户端实际使用的地址（读私有属性链，读不到跳过——详设
    §4.3.2：核对读不到不报错，不一致才拒）。"""
    transport = getattr(real, "_transport", None)
    url = getattr(transport, "url", None)
    return url if isinstance(url, str) and url else None


from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: E402
    _check_material,
    _closed,
)


class SecuredA2AClient:
    """协议库客户端的惰性代理。

    构造时即持有目标的配置与 Card——与创建真实客户端所用的是同一个对象，不读协议库工厂的私有配置。
    """

    def __init__(self, target: SecuredTarget) -> None:
        self._target = target
        #: 与创建真实客户端所用的是同一对象（§4.3.3）。
        self.config = target.config
        self.card = target.card
        #: 惰性创建出的协议库客户端；未创建时为 ``None``。
        self.real: Optional[Any] = None

    # ── TLS 失败注记（§4.6.1；仅带目标 TLS 的目标；只加属性、不改异常） ──

    def _note_tls_failure(self, exc: BaseException) -> None:
        """对带目标 TLS 目标上的传输类失败打可诊断注记（识别规则 §4.6.1：
        两阶段——先找非瞬时 ``ssl.SSLError`` 记已识别；没有再看传输类故障记
        未识别；否则无注记）。属性写入幂等，异常原样上抛。"""
        if not self._target.has_tls:
            return
        chain = _walk_exception_chain(exc)
        if any(
            isinstance(e, ssl.SSLError) and not isinstance(e, _TRANSIENT_SSL_ERRORS)
            for e in chain
        ):
            note_tls_failure(exc, recognized=True)
            return
        if any(isinstance(e, _TRANSPORT_HINT_ERRORS) for e in chain):
            note_tls_failure(exc, recognized=False)

    # ── 首次使用准备（§4.3.3 状态机；失败不缓存，下次重新准备） ──

    async def _ensure(self) -> Any:
        # 关闭检查先于「已缓存即返回」（§4.3.3 表末行「任意 | aclose」、E16）：已就绪的
        # 代理在 aclose 之后同样抛 client_build/closed，不再拿缓存的协议库客户端去调——
        # 带目标 TLS 的会落到已关闭的专属客户端上，只走共享客户端的则照常发出。
        # 锁内再判一次：排在准备锁上的调用醒来时，安全件可能已在等待期间关闭。
        if self._target.security.closed:
            raise _closed(self._target.target_id)
        if self.real is not None:
            return self.real
        async with self._target.lock:
            if self._target.security.closed:
                raise _closed(self._target.target_id)
            if self.real is not None:
                return self.real
            try:
                material = self._target.material
                if material is None and self._target.authenticator is not None:
                    # ② 调用认证扩展：参数含 Card 选出的实际调用地址（§4.4）；
                    # 返回 None 或空材料即匿名。扩展异常包成
                    # auth_failed/extension_error（原异常为 __cause__）；取消
                    # （CancelledError 是 BaseException 不是 Exception）不被包。
                    try:
                        result = self._target.authenticator.authenticate(
                            ExternalTargetRef(
                                _ADAPTER_TYPE,
                                self._target.target_id,
                                self._target.address,
                                _CREDENTIAL_SCENE,
                            )
                        )
                        if inspect.isawaitable(result):
                            result = await result
                    except Exception as exc:  # noqa: BLE001  取消不被包
                        if isinstance(exc, OutboundSecurityError):
                            raise
                        raise OutboundSecurityError(
                            "auth_failed",
                            "auth_failed/extension_error",
                            self._target.target_id,
                            "认证扩展抛出异常",
                        ) from exc
                    if result is not None and result.is_empty():
                        result = None
                    if result is not None:
                        _check_material(result, self._target.target_id)
                    self._target.material = result
                    material = result
                # ④ 创建协议库客户端：有材料（非 None）时装认证头拦截器（§4.3.2）；
                # 创建异常包成 client_build/create_failed（原异常为 __cause__）
                try:
                    real = self._target.factory.create(
                        self._target.card, interceptors=_build_interceptors(material)
                    )
                except Exception as exc:  # noqa: BLE001  取消不被包（BaseException）
                    if isinstance(exc, OutboundSecurityError):
                        raise
                    raise OutboundSecurityError(
                        "client_build",
                        "client_build/create_failed",
                        self._target.target_id,
                        "协议库客户端创建失败",
                    ) from exc
                # 创建后尽力读实际地址核对（读不到跳过；不一致即拒、丢弃、不关闭）
                actual = _actual_client_address(real)
                if actual is not None and actual != self._target.address:
                    self.real = None
                    raise OutboundSecurityError(
                        "client_build",
                        "client_build/address_mismatch",
                        self._target.target_id,
                        "协议库实际选出的地址与本件选出的地址不一致",
                    )
                self.real = real
                # 客户端就绪 DEBUG（§9.1）：目标标识、认证头个数、共享或专属
                logger.debug(
                    "目标 %s：客户端就绪，认证头 %d 个，%s客户端",
                    self._target.target_id,
                    len(material.headers) if material is not None else 0,
                    "专属" if self._target.has_tls else "共享",
                )
                return real
            except BaseException as exc:
                # 任一步失败或取消：丢弃本次创建的协议库客户端（不关闭）、
                # 不缓存任何东西、释放锁（async with 保证）、异常继续上抛。
                # 准备失败 WARNING（§9.1，带异常对象；消息不含 str(异常)）收敛在
                # 这一个 except，不双记。
                if isinstance(exc, OutboundSecurityError):
                    logger.warning(
                        "目标 %s：安全准备失败（kind=%s，code=%s）",
                        self._target.target_id,
                        exc.kind,
                        exc.code,
                        exc_info=True,
                    )
                self.real = None
                raise

    # ── 四个转发方法（与协议库客户端同名，参数与返回原样转发） ──

    # 协议库形态：send_message/subscribe 是异步生成器方法（普通调用返回异步迭代器，
    # 不可 await）；get_task/cancel_task 是协程方法（调用方 await）。代理保持同一
    # 鸭子形态，存量调用点（``async for ... in client.send_message(req)``）不改。

    def send_message(self, request: Any, *, context: Any = None) -> Any:
        """返回异步迭代器；首个 ``__anext__`` 才做安全准备（首次使用语义）。"""

        async def _gen():
            real = await self._ensure()
            iterator = real.send_message(request, context=context)
            if self._target.has_tls:
                # 流式注记（§4.6.1）：失败在 __anext__ 浮现；仅带目标 TLS 才包装
                iterator = _AnnotatedStream(iterator, self._note_tls_failure)
            async for ev in iterator:
                yield ev

        return _gen()

    def subscribe(self, request: Any, *, context: Any = None) -> Any:
        async def _gen():
            real = await self._ensure()
            iterator = real.subscribe(request, context=context)
            if self._target.has_tls:
                iterator = _AnnotatedStream(iterator, self._note_tls_failure)
            async for ev in iterator:
                yield ev

        return _gen()

    async def get_task(self, request: Any, *, context: Any = None) -> Any:
        real = await self._ensure()
        try:
            return await real.get_task(request, context=context)
        except BaseException as exc:
            self._note_tls_failure(exc)
            raise

    async def cancel_task(self, request: Any, *, context: Any = None) -> Any:
        real = await self._ensure()
        try:
            return await real.cancel_task(request, context=context)
        except BaseException as exc:
            self._note_tls_failure(exc)
            raise


