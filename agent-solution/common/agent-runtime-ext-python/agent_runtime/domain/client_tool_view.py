# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""每次调用携带的端侧工具视图（`CL-653e3ecd9129`／`CL-cea22dc93321`）。

## 这是什么

一次调用里客户端声明「我这边现在有哪些工具可用」。它是**请求级**的事实，不是装配期
的配置：同一个 Agent 面对不同客户端、不同页面、不同插件状态，看到的工具面本就不同。

## 为什么放在领域层

视图是一个**值**——一次调用的工具面。它不知道自己从 HTTP 请求来、也不知道要存进
Redis 还是内存；解析入站报文是适配层的事，绑定到 Task 是编排层的事。本模块只定义
「工具视图是什么」与「什么样的视图不合法」，不导入任何适配层或框架类型。

## wire 形态取自上游

键名与解析规则逐项对齐 `agent-solution@common` 的
`common/agent-runtime-ext-java/.../external/ClientToolRail.java`：
`metadata["clientTools"]` 为数组，每项为对象，取 `name`（必填）、`description`、
`inputSchema`。**沿用上游键名不是随大流**——客户端已经按这个键在发，换个名字等于
让现有客户端的工具面静默变空，而没有任何东西会报错。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Any, Iterable, Mapping

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.interrupt_anchor import is_blank_text, string_value

#: 工具面在调用元数据里的键。取自上游 `ClientToolRail` 的 `CLIENT_TOOLS`。
CLIENT_TOOLS_KEY = "clientTools"


class ToolViewMalformed(ValueError):
    """客户端发来的工具面形态不合法。

    与内部错误分开是有意的：这一类该回客户端错误（是它发的东西不对），
    内部错误该回服务端错误。抛通用异常会让上层分不清这两者。
    """


class ToolNameConflict(ToolViewMalformed):
    """工具名冲突：客户端内部重名，或客户端工具与服务端工具重名。

    后者比前者更危险——它让执行链路把一个本该在服务端跑的调用投影给客户端
    （或反过来），**错的是执行位置，不是名字**。
    """


@dataclass(frozen=True)
class ClientTool:
    """工具面里的一项。三个字段与上游 `ToolInfo` 一一对应。"""

    name: str
    description: str = ""
    parameters: Mapping[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class ClientToolView:
    """一次调用的完整工具面。

    **不可变**：它是这一次调用的事实，执行链路读它、不改它。`tools` 用只读映射
    包一层，避免拿到引用后就地改写。
    """

    tools: Mapping[str, ClientTool] = field(default_factory=dict)

    def __post_init__(self) -> None:
        object.__setattr__(self, "tools", MappingProxyType(dict(self.tools)))

    def names(self) -> tuple[str, ...]:
        """按声明顺序返回工具名——顺序取自客户端的声明序，不排序。"""
        return tuple(self.tools)

    def get(self, name: str) -> ClientTool | None:
        return self.tools.get(name)

    def is_empty(self) -> bool:
        return not self.tools


def merge_tool_faces(
    server_tools: Iterable[str], view: ClientToolView
) -> tuple[str, ...]:
    """合并服务端工具面与本次调用的客户端工具面，**服务端在前、客户端追加在后**。

    次序取自上游 `ClientToolRail.beforeModelCall`：
    `merged = new ArrayList<>(current); merged.addAll(visibleTools)`。

    **次序不是风格问题**：客户端工具由调用方声明，插到前面等于让调用方影响部署方
    工具的相对优先级——模型选工具时受列表次序影响，那会让一次调用改变部署方的编排。

    抛 `ToolNameConflict`：客户端工具与已注册的服务端工具重名。这是**绑定期**那道，
    与解析期的视图内查重是两道不同的关——输入面不同（一个是本次视图内部，一个是
    视图与 Agent 实例已有的工具面），上游 `openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-adapters/agent-service-adapters-agentcore-ext/src/main/java/com/openjiuwen/service/adapters/agentcore/ext/external/ClientToolRail.java` 的 `parseVisibleTools` 与 `beforeModelCall` 各一道。
    """
    current = list(server_tools)
    shadowed = sorted(set(current) & set(view.names()))
    if shadowed:
        raise ToolNameConflict(
            f"客户端工具与服务端已注册工具重名：{'、'.join(shadowed)}——"
            "重名会让执行链路把调用投影到错误的执行位置"
        )
    return tuple(current) + view.names()


def parse_client_tool_view(
    request: ServeRequest,
    server_tool_names: Iterable[str] | None = None,
) -> ClientToolView:
    """从标准调用的元数据里解析工具视图。

    参数 server_tool_names：宿主声明的服务端工具名。**不传就不做遮蔽检查**——
        宿主没声明时臆造一份出来，会把合法调用judge成冲突。

    抛 `ToolViewMalformed`：非数组、项非对象、缺 name、name 为空白。
    抛 `ToolNameConflict`：客户端内部重名，或与服务端工具重名。
    """
    raw = (request.metadata or {}).get(CLIENT_TOOLS_KEY)
    if raw is None:
        return ClientToolView()
    # 拒绝文案逐字照上游 `ClientToolRail.parseVisibleTools` 与 `requireText`：执行器把异常原文放进失败
    # 状态消息（`A2AAgentExecutor.failAndDrain`），客户端按上游原文判别原因。名字照上游按 `isBlank`
    # 判空、判空后原值入视图（不去首尾空白）。
    if not isinstance(raw, list):
        raise ToolViewMalformed(f"{CLIENT_TOOLS_KEY} must be an array")

    tools: dict[str, ClientTool] = {}
    for item in raw:
        if not isinstance(item, dict):
            raise ToolViewMalformed(f"{CLIENT_TOOLS_KEY} entries must be objects")
        name = string_value(item.get("name"))
        if is_blank_text(name):
            raise ToolViewMalformed(f"{CLIENT_TOOLS_KEY}[].name must not be blank")
        if name in tools:
            raise ToolNameConflict(f"Duplicate client tool name: {name}")
        schema = item.get("inputSchema")
        if schema is not None and not isinstance(schema, dict):
            # 照上游 `copyStringMap(rawSchema, "inputSchema")`：在场但不是对象即拒收，不静默换成空对象。
            raise ToolViewMalformed("inputSchema must be an object")
        tools[name] = ClientTool(
            name=name,
            description=string_value(item.get("description")),
            parameters=dict(schema) if isinstance(schema, dict) else {},
        )

    view = ClientToolView(tools=tools)
    if server_tool_names:
        reject_server_tool_conflicts(view, server_tool_names)
    return view


def reject_server_tool_conflicts(view: ClientToolView, server_tool_names: Iterable[str]) -> None:
    """照上游 `ClientToolRail.installLocked`：按客户端声明顺序，遇到第一个与服务端工具重名的即拒绝。

    重名会让执行链路把调用投影到错误的执行位置。生产调用点是框架适配件的绑定期
    （`_AgentCoreRuntimeHandler._bind_client_tools`，推理型与工作流等处理器共用；服务端工具名取自实例能力管理器）。

    抛 `ToolNameConflict`：文案逐字照上游 `Client tool conflicts with server tool: <名>`。
    """
    server_names = set(server_tool_names)
    for name in view.names():
        if name in server_names:
            raise ToolNameConflict(f"Client tool conflicts with server tool: {name}")
