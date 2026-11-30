# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""每次调用携带的端侧工具视图，承接并绑定到当前 Task（`FEAT-009:32`／`:135`）。

## 它守什么

权威 `FEAT-009:32` MUST：runtime 必须能从标准 client invocation 中接收当前 ToolView
或等价客户端能力视图，并把它绑定到当前服务端 Task 的执行上下文；`FEAT-009:135` 是同一
能力在下游约束节的重述——**视图要作为执行上下文的一部分交给 Agent 执行链路**。

**为什么这条不能靠装配期解决**：装配期装进去的工具面对所有客户端是同一份，而端侧工具
本就随用户、页面、插件、会话状态变化。同一个 Agent 面对两个客户端时看到的工具必须不同，
否则它会去调一个对方根本没有的工具。

## 三件配套（详设 §13 定的，缺一不可）

1. **请求级工具面隔离**——两个并发请求各持各的视图，互不可见
2. **工具名冲突检查**——客户端内部重名、以及客户端工具与服务端工具重名，都要拒绝
3. **工具面写序**——合并次序：服务端工具在前、客户端工具追加在后

第三件的形态由权威与上游共同定死。详设 §5.3 曾把它推导成「先写视图、后推进状态」的
持久化写序，那条推导的前提（视图会被持久化）与**同一份详设 §5**「本特性不新建任何键」
及权威 `FEAT-009:82`「服务端不应缓存客户端长期工具视图」直接冲突，故不采信；上游
`ClientToolRail.beforeModelCall` 的 `merged = new ArrayList<>(current); merged.addAll(visibleTools)`
才是真实存在的那条写序约束。

## wire 形态取自上游，不是我发明的

键名与解析规则逐项对齐 `agent-solution@common` 的 `ClientToolRail.java`：
`metadata["clientTools"]` 是数组，每项是对象，取 `name`（必填）、`description`、
`inputSchema`。非数组、项非对象、缺 name、重名——上游各抛一种错，我方逐条对齐语义。

**这组判据必须能红**（已实跑，见各条的失败条件注释）。
"""
from __future__ import annotations

from typing import Any

import pytest

from agent_runtime.domain.client_tool_view import (
    ToolNameConflict,
    ToolViewMalformed,
    parse_client_tool_view,
)
from agent_runtime.domain.context import ServeRequest


def _req(tools) -> ServeRequest:
    return ServeRequest(conversation_id="c-1", metadata={"clientTools": tools})


# ── 承接：从标准调用里读出视图 ──────────────────────────────


def test_the_view_is_read_from_the_standard_invocation_metadata():
    """视图取自 `metadata["clientTools"]`——**键名与上游一致**。

    上游 `ClientToolRail.java` 的 `CLIENT_TOOLS = "clientTools"`，从
    `request.getMetadata()` 读。我方沿用同一个键，不另造名字：客户端已经在
    按这个键发，换名字等于让现有客户端的工具面静默变空。

    失败条件（实测）：把解析读的键改成别的名字，本条转红。
    """
    view = parse_client_tool_view(
        _req([{"name": "read_file", "description": "读文件", "inputSchema": {"type": "object"}}])
    )

    assert view.names() == ("read_file",)
    assert view.get("read_file").description == "读文件"
    assert view.get("read_file").parameters == {"type": "object"}


def test_a_request_without_the_key_yields_an_empty_view_not_an_error():
    """没带工具面的调用得到空视图，**不是错误**。

    绝大多数调用不带端侧工具。把「没带」当错误会让所有普通调用失败——
    上游对 `rawTools == null` 同样返回空列表。
    """
    assert parse_client_tool_view(ServeRequest(conversation_id="c-1")).is_empty()
    assert parse_client_tool_view(_req(None)).is_empty()


def test_description_and_schema_are_optional():
    """只有 `name` 是必填——上游 `description` 与 `inputSchema` 缺省各为空串与空表。"""
    view = parse_client_tool_view(_req([{"name": "ping"}]))

    assert view.get("ping").description == ""
    assert view.get("ping").parameters == {}


# ── 配套一：请求级隔离 ────────────────────────────────────


def test_two_requests_hold_independent_views():
    """两个请求各持各的视图——**这是本能力存在的理由**。

    若视图是进程级的，第二个客户端的工具面会盖掉第一个的，Agent 就会
    向 A 客户端请求一个只有 B 才有的工具。

    失败条件（实测）：把视图改成模块级单例，本条转红。
    """
    a = parse_client_tool_view(_req([{"name": "tool_a"}]))
    b = parse_client_tool_view(_req([{"name": "tool_b"}]))

    assert a.names() == ("tool_a",)
    assert b.names() == ("tool_b",)
    assert a.get("tool_b") is None


def test_the_view_is_immutable_once_parsed():
    """视图解析后不可变——它是这一次调用的事实，不该被执行链路改写。"""
    view = parse_client_tool_view(_req([{"name": "t"}]))

    # **锁具体类型而不是裸 Exception**：只读映射的就地写入抛 `TypeError`。
    # 断言裸 Exception 会让「换成一个抛别的错的实现」也照样通过。
    with pytest.raises(TypeError):
        view.tools["t"] = None  # type: ignore[index]


# ── 配套二：工具名冲突检查 ────────────────────────────────


def test_duplicate_client_tool_names_are_rejected():
    """客户端内部重名即拒——上游 `names.add(name)` 失败即抛。

    重名会让「按名字找工具」这件事变得不确定：两个同名工具，调哪个都说得通，
    而客户端那边只有一个会响应。

    失败条件（实测）：去掉重名检查，本条转红。
    """
    with pytest.raises(ToolNameConflict) as e:
        parse_client_tool_view(_req([{"name": "dup"}, {"name": "dup"}]))

    assert "dup" in str(e.value)


def test_a_client_tool_may_not_shadow_a_server_tool():
    """客户端工具不得与服务端工具重名——上游 `serverToolNames.contains` 那道。

    重名时执行链路会把一个本该在服务端跑的调用投影给客户端（或反过来），
    而两者的**执行位置**完全不同——这不是命名洁癖，是执行位置的错配。

    失败条件（实测）：不传服务端工具名、或去掉该检查，本条转红。
    """
    view_source = _req([{"name": "search"}])

    with pytest.raises(ToolNameConflict) as e:
        parse_client_tool_view(view_source, server_tool_names={"search", "calc"})

    assert "search" in str(e.value)


def test_server_tool_names_not_supplied_means_no_shadow_check():
    """不传服务端工具名时只做客户端内部查重——宿主未声明就不臆造一份。"""
    view = parse_client_tool_view(_req([{"name": "search"}]))
    assert view.names() == ("search",)


# ── 形态校验：逐条对齐上游抛错的那几种 ────────────────────


@pytest.mark.parametrize(
    "bad, why",
    [
        ({"clientTools": [["not", "a", "dict"]]}, "项非对象"),
        ({"clientTools": [{"description": "无名"}]}, "缺 name"),
        ({"clientTools": [{"name": ""}]}, "name 为空串"),
        ({"clientTools": [{"name": "   "}]}, "name 全空白"),
    ],
)
def test_malformed_tool_views_are_rejected_with_a_typed_error(bad, why):
    """四种畸形形态逐条拒绝，且**抛的是本领域的错误类型**。

    抛通用异常会让上层分不清「客户端发来的东西不对」与「我方内部出错」——
    前者该回客户端错误，后者该回服务端错误。

    失败条件（实测）：任一校验分支去掉，对应那一发转红。
    """
    with pytest.raises(ToolViewMalformed):
        parse_client_tool_view(ServeRequest(conversation_id="c-1", metadata=bad))


def test_a_non_array_tool_view_is_rejected_as_such_not_as_a_bad_entry():
    """非数组要报**非数组**，不能报成「某一项不对」。

    **这一条是变异验证逼出来的**：起初它与上面四种合写在一个参数化里，只断言
    「抛了 `ToolViewMalformed`」。去掉非数组校验那发变异**存活**——字符串是可迭代的，
    `"not-a-list"` 会落进逐项循环，每个字符不是 dict，于是转到「项非对象」那条分支
    照样抛同一个类型。判据看起来红不了，实则那道防线根本没被测到。

    这是本仓记录在案的**假锚点**形态：变异后转到了另一个阻断分支。断言错误消息的
    内容才能把两条分支分开。

    失败条件（实测）：去掉 `isinstance(raw, list)` 那道，本条转红——消息会变成
    「每一项必须是对象」。
    """
    with pytest.raises(ToolViewMalformed) as e:
        parse_client_tool_view(ServeRequest(conversation_id="c-1", metadata={"clientTools": "not-a-list"}))

    assert str(e.value) == "clientTools must be an array", f"报错报成了别的分支：{e.value}"


# ── 配套三：工具面合并次序 ────────────────────────────────


def test_server_tools_come_first_and_client_tools_are_appended():
    """合并次序：**服务端工具在前、客户端工具追加在后**。

    次序取自上游 `ClientToolRail.beforeModelCall`：
    `merged = new ArrayList<>(current); merged.addAll(visibleTools)`。

    **次序不是风格问题**：模型选工具时受列表次序影响，把调用方声明的工具插到前面
    等于让一次调用改变部署方工具的相对优先级。

    失败条件（实测）：把两段拼接顺序对调，本条转红。
    """
    from agent_runtime.domain.client_tool_view import merge_tool_faces

    view = parse_client_tool_view(_req([{"name": "c1"}, {"name": "c2"}]))

    assert merge_tool_faces(["s1", "s2"], view) == ("s1", "s2", "c1", "c2")


def test_merging_rejects_a_client_tool_that_shadows_a_registered_server_tool():
    """绑定期那道冲突检查——与解析期的视图内查重是**两道不同的关**。

    输入面不同：解析期查的是本次视图内部有没有重名（上游 `openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-adapters/agent-service-adapters-agentcore-ext/src/main/java/com/openjiuwen/service/adapters/agentcore/ext/external/ClientToolRail.java:207`），
    绑定期查的是视图与 Agent 实例**已注册**的工具面有没有重名（上游 `:110`）。
    只做前者，一个与服务端工具同名的客户端工具照样能进来。

    失败条件（实测）：去掉合并时的重名判断，本条转红。
    """
    from agent_runtime.domain.client_tool_view import merge_tool_faces

    view = parse_client_tool_view(_req([{"name": "search"}]))

    with pytest.raises(ToolNameConflict) as e:
        merge_tool_faces(["search", "calc"], view)

    assert "search" in str(e.value)


def test_an_empty_view_leaves_the_server_face_untouched():
    """空视图不改变服务端工具面——绝大多数调用不带工具面，不该被这条路径影响。"""
    from agent_runtime.domain.client_tool_view import merge_tool_faces

    empty = parse_client_tool_view(ServeRequest(conversation_id="c-1"))

    assert merge_tool_faces(["s1"], empty) == ("s1",)


def test_the_domain_layer_holds_no_storage_port():
    """领域层不引入任何存储端口——视图不落存储这件事要在结构上可核。

    **判的是代码而不是全文**：初版用全文 `in` 搜关键词，被自己文档串里的一句
    「不知道要存进 Redis 还是内存」命中，判据自己红了。散文里出现一个词不构成依赖，
    而**判据把散文当依赖，就会逼着后来者去改文档而不是改代码**——那是最坏的一种误报。

    改判 AST：取全部 import 与属性访问，逐个比对禁用名。这样文档怎么写都不影响读数。

    失败条件（实测）：在本模块加一行 `from agent_runtime.ports.state import StatePort`，
    本条转红。
    """
    import ast
    import pathlib

    src = (pathlib.Path(__file__).resolve().parents[1] / "domain" / "client_tool_view.py").read_text(
        encoding="utf-8"
    )
    tree = ast.parse(src)

    seen: set[str] = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            seen.update(a.name for a in node.names)
        elif isinstance(node, ast.ImportFrom):
            seen.add(node.module or "")
            seen.update(a.name for a in node.names)
        elif isinstance(node, ast.Attribute):
            seen.add(node.attr)
        elif isinstance(node, ast.Name):
            seen.add(node.id)

    forbidden = {"StatePort", "TaskStore", "redis", "Redis", "cache_port", "CachePort"}
    hit = sorted(seen & forbidden)
    assert not hit, (
        f"领域层出现了存储端口 {hit}——权威 FEAT-009:82 明写不缓存客户端工具视图"
    )


# ── 交给执行链路：`FEAT-009:135` 那一条 ───────────────────


class TestViewEntryObservability:
    """工具视图进入的可观测埋点（`FEAT-009:129` 点名的第一项）。

    权威列的七项事实里，「ToolView 进入」是唯一一项发生在**执行链路之前**的——
    其余六项（请求响应、Task 挂起、continuation 接收、校验、恢复、失败）都在链路内，
    各自有既有埋点。缺了这一项，「客户端到底声明了哪些工具」在链路上没有任何痕迹，
    而排查「模型为什么没调那个端侧工具」时，第一个要问的就是它。
    """

    def test_binding_logs_the_incoming_view(self, caplog) -> None:  # noqa: ANN001
        """TC-009-VE1 绑定工具视图时记录一条可观测埋点，含会话标识与工具名。

        **这条能失败**：把绑定入口的埋点删掉即转红。
        """
        import asyncio
        import logging

        from agent_runtime.adapters.outbound.agentcore.client_tool import (
            bind_client_tool_view,
        )
        from agent_runtime.domain.client_tool_view import ClientTool, ClientToolView

        class _Manager:
            """替身照框架的真实形态写：注册与注销都是可等待的。"""

            registered: Any = None

            async def register_rail(self, rail, target) -> None:  # noqa: ANN001
                self.registered = rail

            @staticmethod
            async def unregister_rail(rail, target) -> None:  # noqa: ANN001
                ...

        class _Target:
            def __init__(self) -> None:
                self.callback_manager = _Manager()

        view = ClientToolView(tools={"readCurrentPage": ClientTool(name="readCurrentPage")})
        with caplog.at_level(logging.INFO):
            asyncio.run(
                bind_client_tool_view(_Target(), view, conversation_id="conv-42")
            )
        text = " ".join(r.getMessage() for r in caplog.records)
        assert "conv-42" in text, f"埋点里没有会话标识：{text!r}"
        assert "readCurrentPage" in text, f"埋点里没有工具名：{text!r}"


@pytest.mark.parametrize(
    ("client_tools", "error", "message"),
    [
        ("x", ToolViewMalformed, "clientTools must be an array"),
        (["x"], ToolViewMalformed, "clientTools entries must be objects"),
        ([{"name": " "}], ToolViewMalformed, "clientTools[].name must not be blank"),
        ([{"name": "a"}, {"name": "a"}], ToolNameConflict, "Duplicate client tool name: a"),
    ],
    ids=["not-an-array", "entry-not-an-object", "blank-name", "duplicate-name"],
)
def test_malformed_tool_views_are_rejected_with_the_upstream_text(client_tools, error, message):
    """拒绝文案逐字照上游 `ClientToolRail.parseVisibleTools` 与 `requireText`：执行器把异常原文放进失败
    状态消息，客户端按上游原文判别原因（2026-09-25 镜像评审实测：此前为中文自拟文案）。
    """
    with pytest.raises(error) as e:
        parse_client_tool_view(ServeRequest(conversation_id="c-1", metadata={"clientTools": client_tools}))

    assert str(e.value) == message


def test_a_tool_name_is_kept_as_given_and_the_first_server_conflict_is_reported():
    """名字判空后照上游原值入视图、不去首尾空白；与服务端工具重名时照上游 `installLocked` 按声明
    顺序报第一个冲突的名字。
    """
    view = parse_client_tool_view(
        ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": " a "}]})
    )
    assert list(view.tools) == [" a "]

    with pytest.raises(ToolNameConflict) as e:
        parse_client_tool_view(
            ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": "z"}, {"name": "b"}]}),
            server_tool_names=["b", "z"],
        )
    assert str(e.value) == "Client tool conflicts with server tool: z"


@pytest.mark.parametrize(
    ("raw_name", "kept_as"),
    [(5, "5.0"), (1.5, "1.5"), (True, "true"), (["x", 1], "[x, 1.0]"), ({"k": 1}, "{k=1.0}"),
     # 项目支持的 Java 17 Double.toString 实测值；不能以 19 起的最短表示替代
     (8626572710076981, "8.626572710076981E15"), (12345678, "1.2345678E7"), (0.0001, "1.0E-4"),
     (5e-324, "4.9E-324"), (float("nan"), "NaN"), (float("-inf"), "-Infinity"),
     # 先按 17 位有效数字取整再取最短串会改掉尾数或进位出错（覆盖检视实测旧写法得 -1.2345678900000001E7、10.0E22）
     (-12345678.9, "-1.23456789E7"), (1e23, "9.999999999999999E22")],
    ids=["integer", "decimal", "boolean", "array", "object",
         "large-integer", "above-fixed-range", "below-fixed-range", "min-value", "nan", "negative-infinity",
         "negative-above-fixed-range", "carry-into-exponent"],
)
def test_a_non_string_tool_name_is_taken_as_its_text_like_upstream(raw_name, kept_as):
    """照上游 `ClientToolRail.stringValue`（`String.valueOf`，元数据经 Gson 解析、数字为双精度）：非字符串
    名字按 Java 写法转成文本受理，不判空白拒收（2026-09-25 镜像评审实测：此前归空串后以
    「clientTools[].name must not be blank」拒收；覆盖检视实测 Java 的数字与容器写法）。
    """
    view = parse_client_tool_view(
        ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": raw_name}]})
    )
    assert list(view.tools) == [kept_as]


def test_a_non_string_description_is_taken_as_its_text_like_upstream():
    """说明字段与名字同走上游 `stringValue`：数字按 Java 写法转成文本（2026-09-25 覆盖检视：此前无判据钉住）。"""
    view = parse_client_tool_view(
        ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": "a", "description": 5}]})
    )
    assert view.tools["a"].description == "5.0"


def test_an_input_schema_that_is_not_an_object_is_rejected_like_upstream():
    """照上游 `copyStringMap(rawSchema, "inputSchema")`：在场但不是对象即拒收，文案逐字照上游
    （2026-09-25 镜像评审实测：此前静默换成空对象、任务照常完成）。
    """
    with pytest.raises(ToolViewMalformed) as e:
        parse_client_tool_view(
            ServeRequest(conversation_id="c-1", metadata={"clientTools": [{"name": "a", "inputSchema": "x"}]})
        )
    assert str(e.value) == "inputSchema must be an object"
