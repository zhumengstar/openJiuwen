# coding: utf-8

"""托管入口的目录、选路与错误投射（Feat-Func-037b §4.4，入口适配层）。

对照上游 `hosting.HostedRuntimeCatalog`（发布后只读的目录）与
`hosting.HostedIngressResolver`（目录的薄包装，只做校验与默认选择）。

## 判定次序（§4.4.2，与上游一致）

名字合法性（非法抛 `SelectionError(400, "HOSTED_AGENT_INVALID", "Invalid agent ID")`）
→ 目录是否已发布且未关闭（否则 `(503, "AGENT_NOT_READY", "Agent is not ready")`）
→ 是否已登记（否则 `(404, "HOSTED_AGENT_NOT_FOUND", "Unknown agent")`）。

合法性由 `HostedIngressResolver` 做、目录类只负责后两步：非法名遇到未就绪的
目录仍答非法，不答未就绪（上游由入口薄包装先校验合法性）。

## 选路只有五个来源（§4.4.5）

A2A 路径变量、定向回调路径变量、轨迹查询的 `agentId`、活跃任务查询的
`agentId`、（标准 REST 落地后的）请求体 `agent_id`。`params.metadata`、
`message.metadata`、请求体其余字段、对 POST 的 URL 查询没有任何读取代码——
自报内容「失效」的实现方式是不读取。本模块不含那些读取。
"""

from __future__ import annotations

from typing import Any, Optional, Sequence

from a2a.server.routes.agent_card_routes import agent_card_to_dict
from starlette.responses import JSONResponse
from starlette.routing import Route

from agent_runtime.ports.hosting import HostedAgentDefinitions, is_valid_agent_id

#: 实例清单端点（§4.4.1）。
HOSTED_AGENT_LIST_PATH = "/a2a/agents"
#: 实例 Card 发现端点（§4.4.1）。
HOSTED_INSTANCE_CARD_PATH = "/a2a/agents/{agent_id}/.well-known/agent-card.json"
#: 进程级默认 Card 发现端点：三条（§4.4.1；站点根两条沿用旧模式路径）。
HOSTED_DEFAULT_CARD_PATHS = (
    "/a2a/.well-known/agent-card.json",
    "/.well-known/agent-card.json",
    "/.well-known/agent.json",
)


class SelectionError(Exception):
    """选路失败的统一投射载体（§2.3.2）。

    `reason` 取值全集：`HOSTED_AGENT_INVALID`、`HOSTED_AGENT_NOT_FOUND`、
    `AGENT_NOT_READY`。JSON-RPC 路径把同样的三态投射成 200 加错误码
    （`-32602`／`-32602`／HTTP 503 加 `type: error`），Card 与清单投射成
    400／404／503 加 `reason`——两种形态在上游并存，照上游（§13 登记）。
    """

    def __init__(self, status: int, reason: str, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.reason = reason
        self.message = message


class HostedCatalog:
    """发布后只读的实例目录（§2.3.2）。

    只在生命周期协程里单写（`publish` 一次、`close` 一次）；请求期只读。
    唯一的可变点是目录状态（未发布、已发布、已关闭）——请求读取一次后持有
    引用，不在请求中途重读（§4.4.8）。
    """

    def __init__(self, definitions: HostedAgentDefinitions) -> None:
        self._definitions = definitions
        #: 注册 ID → 实例，按登记顺序。未发布为 `None`。
        self._published: Optional[dict[str, Any]] = None
        self._closed = False

    @property
    def is_published(self) -> bool:
        """已发布且未关闭（端点就绪判定的读法）。"""
        return self._published is not None

    @property
    def is_closed(self) -> bool:
        """是否已关闭（生命周期已走过关停；再次进入据此判为空操作，C17）。"""
        return self._closed

    def publish(self, instances: Sequence[Any]) -> None:
        """发布全部实例（生命周期启动期，恰好一次）。

        数量或身份与声明不符 → `RuntimeError`（§2.3.2）；重复发布同。
        读者永远看不到装了一半的目录。
        """
        if self._published is not None or self._closed:
            raise RuntimeError("Hosted runtime catalog cannot be republished")
        entries = self._definitions.entries
        if len(instances) != len(entries):
            raise RuntimeError("Hosted runtime catalog is incomplete")
        snapshot: dict[str, Any] = {}
        for entry, instance in zip(entries, instances, strict=True):
            if entry.agent_id != instance.agent_id or entry.handler is not instance.handler:
                raise RuntimeError("Hosted assembly does not match registered handler identity")
            snapshot[instance.agent_id] = instance
        self._published = snapshot

    def close(self) -> None:
        """关闭目录（生命周期关停期）：此后一切解析答未就绪。"""
        self._closed = True
        self._published = None

    def resolve(self, agent_id: Optional[str]) -> Any:
        """解析已发布目标；缺省取默认实例（§2.3.2）。

        本方法只做就绪判定与登记判定——名字合法性在 `HostedIngressResolver`。
        """
        if self._published is None:
            raise SelectionError(503, "AGENT_NOT_READY", "Agent is not ready")
        wanted = self._definitions.default_agent_id if agent_id is None else agent_id
        instance = self._published.get(wanted)
        if instance is None:
            raise SelectionError(404, "HOSTED_AGENT_NOT_FOUND", "Unknown agent")
        return instance

    def instances(self) -> list[str]:
        """登记顺序的注册 ID 列表（实例清单响应的 `agents`）。"""
        if self._published is None:
            raise SelectionError(503, "AGENT_NOT_READY", "Agent is not ready")
        return list(self._published)

    def default_agent_id(self) -> str:
        """默认实例的注册 ID（先过就绪判定）。"""
        if self._published is None:
            raise SelectionError(503, "AGENT_NOT_READY", "Agent is not ready")
        return self._definitions.default_agent_id


class HostedIngressResolver:
    """目录的薄包装：先判名字合法性，再交给目录（§2.3.2）。"""

    def __init__(self, catalog: HostedCatalog) -> None:
        self._catalog = catalog

    def resolve_or_default(self, agent_id: Optional[str]) -> Any:
        """路径变量选路：缺省或 `None` 取默认实例。"""
        if agent_id is not None and not is_valid_agent_id(agent_id):
            raise SelectionError(400, "HOSTED_AGENT_INVALID", "Invalid agent ID")
        return self._catalog.resolve(agent_id)


# ── 路由工厂（§4.4.1；全部由应用根显式注册，无挂载子应用）─────────────


def _selection_error_response(exc: SelectionError) -> JSONResponse:
    """Card 与清单的选路错误体：在原错误结构（`type`、`error`）上增 `reason`。"""
    return JSONResponse(
        status_code=exc.status,
        content={"type": "error", "error": exc.message, "reason": exc.reason},
    )


def hosted_agent_list_route(catalog: HostedCatalog) -> Route:
    """`GET /a2a/agents`：实例清单（体 `{"agents": [...], "defaultAgent": "..."}`）。

    先读目录再读默认名，两次都读已发布快照（§4.4.3）；未发布或已关闭为 503
    加 `reason: AGENT_NOT_READY`。旧模式不注册这条路由（404）。
    """

    async def _serve(request: Any) -> JSONResponse:
        try:
            agents = catalog.instances()
            default = catalog.default_agent_id()
        except SelectionError as exc:
            return _selection_error_response(exc)
        return JSONResponse({"agents": agents, "defaultAgent": default})

    return Route(HOSTED_AGENT_LIST_PATH, _serve, methods=["GET"])


def hosted_instance_card_route(card_factory: Any, resolver: HostedIngressResolver) -> Route:
    """`GET /a2a/agents/{agent_id}/.well-known/agent-card.json`：实例 Card。

    非法名 400、未知名 404、未就绪 503，体带 `reason`（T56）；地址视图按
    本次请求的基地址现算（T54）。
    """

    async def _serve(request: Any) -> JSONResponse:
        agent_id = request.path_params.get("agent_id")
        try:
            resolver.resolve_or_default(agent_id)
        except SelectionError as exc:
            return _selection_error_response(exc)
        card = card_factory.card(agent_id, _request_base_url(request), is_default_entry=False)
        return JSONResponse(agent_card_to_dict(card))

    return Route(HOSTED_INSTANCE_CARD_PATH, _serve, methods=["GET"])


def hosted_default_card_routes(card_factory: Any, resolver: HostedIngressResolver) -> list[Route]:
    """进程级默认 Card 的三条发现端点（§4.4.1）。

    内容取默认实例，地址是默认入口形态（与旧模式一致，T52）：配了公开地址
    是 `<公开地址><json-rpc-path>/`，未配是请求推导的站点基址加尾斜杠。
    """

    async def _serve(request: Any) -> JSONResponse:
        try:
            default = resolver.resolve_or_default(None)
        except SelectionError as exc:
            return _selection_error_response(exc)
        card = card_factory.card(
            default.agent_id, _request_base_url(request), is_default_entry=True
        )
        return JSONResponse(agent_card_to_dict(card))

    return [Route(path, _serve, methods=["GET"]) for path in HOSTED_DEFAULT_CARD_PATHS]


def _request_base_url(request: Any) -> str:
    """请求推导的站点基地址（§4.4.3：与旧模式同规则，端口总是显式写出）。

    托管入口不挂子应用、全部路由在应用根，基地址就是请求的
    `scheme://host:port`——旧模式的挂载前缀在这里不存在（入口自持路径）。
    反向代理后须由宿主开启转发头处理（同旧模式的前提）。
    """
    port = request.url.port or (443 if request.url.scheme == "https" else 80)
    host = request.url.hostname or ""
    # IPv6 字面量要带方括号，否则拼出的地址语法无效（C23）。
    if ":" in host:
        host = f"[{host}]"
    # **带上部署前缀**（ASGI `root_path`，宿主带路径前缀挂载或反向代理时由服务器给出；照 Java
    # `AgentCardController.hostedCard` 取上下文路径；C23）：丢掉它，发现后的调用就离开了实际服务路径。
    root_path = (request.scope.get("root_path") or "").rstrip("/")
    return f"{request.url.scheme}://{host}:{port}{root_path}"


__all__ = [
    "HOSTED_AGENT_LIST_PATH",
    "HOSTED_DEFAULT_CARD_PATHS",
    "HOSTED_INSTANCE_CARD_PATH",
    "HostedCatalog",
    "HostedIngressResolver",
    "SelectionError",
    "hosted_agent_list_route",
    "hosted_default_card_routes",
    "hosted_instance_card_route",
]
