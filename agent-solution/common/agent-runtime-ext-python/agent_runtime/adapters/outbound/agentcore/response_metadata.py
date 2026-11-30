# coding: utf-8

"""响应元数据提供者协议（Feat-Func-001b §2.3.1 / §4.1）。

宿主实现、只被 agentcore 处理器消费的可注入协议：处理器在成功终态向提供者取值、校验并发出尾帧；
两个可选钩子让宿主在执行前（续跑期间）与收尾各自拿到一次时机。

## 为什么在适配层而不是 `ports/`

先例是 `CallbackAuthorizer`（入站适配层内、宿主实现的协议）。放进 `ports/` 会触发端口门禁
对「协议无实现」的空挂判定，而宿主实现不在本仓。本文件不得 import 其他适配器；
`session` 标注为 `object`（上游是 `Object`），不抹掉类型检查，也避免协议若挪进端口层时的裸 `Any`。

## 实现者义务（§2.3.1）

只读取 `session` 与 `request`、不修改；不依赖会话标识去查全局对象（按当前请求取值）；
轻量且不抛——它在每个成功的请求上被调用（含不导出元数据的入口）。
"""
from __future__ import annotations

from typing import Any, Awaitable, Mapping, Protocol, Union, runtime_checkable

from agent_runtime.domain.context import ServeRequest


@runtime_checkable
class ResponseMetadataProvider(Protocol):
    """成功终态取值：映射；空映射表示本次不导出。同步或协程均可，处理器遇到可等待对象就等待。"""

    def response_metadata(
        self, session: object, request: ServeRequest
    ) -> Union[Mapping[str, Any], Awaitable[Mapping[str, Any]]]:
        """返回本次请求的响应元数据（键为字符串的映射）；空映射表示本次不导出。"""
        ...


@runtime_checkable
class ResponseMetadataSessionHook(Protocol):
    """可选执行前钩子：处理器在 try 体首行、结果流迭代之前调用一次。"""

    def on_session_ready(
        self, session: object, request: ServeRequest
    ) -> Union[None, Awaitable[None]]:
        """会话已建好、**调用 runner 取原生结果流之前**调用（照上游 `runnerSession` 先建会话环境，
        见处理器 `_AgentCoreRuntimeHandler` 执行前钩子处的说明）；宿主在此把 `request.remote_response_metadata`
        放进自选载体（上下文变量等），供 Rail 与 Skill 在续跑中读取。抛出使本次请求失败，runner 一次都不调用。
        """
        ...


@runtime_checkable
class ResponseMetadataRequestDone(Protocol):
    """可选收尾钩子：处理器在 `finally` 里调用一次（只要 `on_session_ready` 已被调用）。"""

    def on_request_done(
        self, session: object, request: ServeRequest
    ) -> Union[None, Awaitable[None]]:
        """收尾时机；宿主在此复位执行前钩子设置的载体令牌。抛出只记日志、不上抛，
        以免掩盖请求本身的结果。

        **经聚合入口的提前关闭收尾在调用方上下文、复位成立**（详设 §2.3.1 现行文字）；
        消费方裸 break 且不显式关闭的仍由终结器另起任务，跨任务复位可能失败——
        载体带请求标识并在读取时核对，不依赖复位清除。
        """
        ...
