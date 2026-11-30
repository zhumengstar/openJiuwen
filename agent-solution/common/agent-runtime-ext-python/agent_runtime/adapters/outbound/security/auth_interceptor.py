# coding: utf-8
"""认证头拦截器（Feat-Func-043b §4.3.2，出站适配层）。

``AuthHeaderInterceptor`` 实现协议库的调用拦截器接口（``before``、``after`` 两个协程方法）：
``before`` 把固定头并入该次调用的上下文参数（``ClientCallContext.service_parameters``）——**并入一
份拷贝再换进 ``args.context``，不改调用方传入的上下文对象**（原地改写会改调用方对象），
调用方没传上下文时自建；协议库的 HTTP 传输层再把它们写成请求头——普通、流式、订阅、查询、
取消都经过这一处。

拦截器随协议库客户端创建时装入，**只作用于该协议库客户端的调用**：不写进共享客户端上的其他目标，
不写进 Card 拉取，不设默认头。固定头在首次调用时一次取得，之后不再调用认证扩展。
沿革见台账 NAR-0400。
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Mapping

from a2a.client.interceptors import AfterArgs, BeforeArgs, ClientCallInterceptor

if TYPE_CHECKING:  # 仅类型标注用
    from a2a.client.client import ClientCallContext  # noqa: TC002

__all__ = ["AuthHeaderInterceptor"]


class AuthHeaderInterceptor(ClientCallInterceptor):
    """固定认证头：首次调用取得一次，之后每个请求注入同一组，进程期内不刷新。"""

    def __init__(self, headers: Mapping[str, str]) -> None:
        # 头名/头值合法性（保留头名单、CR/LF/NUL、非空）在材料检查处已拦
        # （§4.4 步 ③）；这里只做原样持有。
        #: 注入到每个请求上的固定头（只读语义：构造后不再改）。
        self.headers: dict[str, str] = {str(k): str(v) for k, v in dict(headers).items()}

    async def before(self, args: BeforeArgs) -> None:
        if not self.headers:
            return
        from a2a.client.client import ClientCallContext  # noqa: PLC0415  a2a-sdk 绑定隔离在适配层

        ctx: ClientCallContext | None = args.context
        if ctx is None:
            ctx = ClientCallContext()
        else:
            # 拷贝式：调用方对象不变（详设 §4.3.2 拦截器行）。沿革见台账 NAR-0401。
            ctx = ctx.model_copy()
        params = dict(ctx.service_parameters or {})
        params.update(self.headers)
        ctx.service_parameters = params
        args.context = ctx

    async def after(self, args: AfterArgs) -> None:  # noqa: ARG002  无收尾动作
        return None
