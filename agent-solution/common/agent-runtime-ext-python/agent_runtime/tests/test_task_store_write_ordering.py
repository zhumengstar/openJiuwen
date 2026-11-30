# coding: utf-8

"""事件对客户端可见之前，TaskStore 已经更新（`FEAT-001:158`）。

## 它守的是什么

权威 `FEAT-001:158` 逐字：「事件必须在对客户端可见前或以等价一致性顺序更新
TaskStore，使 `GetTask` 返回**不早于**已确认可见事件的 Task 快照。」

失守的形态很具体：客户端在流上收到 `COMPLETED` 帧，立刻发 `GetTask`，
而那一刻 TaskStore 里还是 `WORKING`——**同一个客户端从两条路径读到互相矛盾的状态**。
它不报错、不抛异常，只在时序窄窗里现形，而现场此时已经没了。

## 顺序由协议库保证，判据钉的就是它

本 runtime 不自己排这个序：协议库的 `ResultAggregator.consume_and_emit`
先 `await self.task_manager.process(event)`（内含 `task_store.save`），
后 `yield event`（交给客户端）。

**所以这条判据钉的是一个第三方库的内部顺序**——这正是它存在的理由：
协议库升级时那两行一旦对调，本 runtime 的对外一致性立刻失守，
而我方代码一个字都没改、任何针对我方代码的判据都不会红。

## 判法：按 AST 的语句顺序，不按字符串搜

搜 `"process"` 与 `"yield"` 谁在前只能比字符位置，注释里出现同名词就会误判。
按 AST 取异步循环体内的语句序列，判 `process` 调用出现在 `yield` 之前。
"""
from __future__ import annotations

import ast
import pathlib


def _active_task_source() -> str:
    """取本实现**真正经过**的那个模块的源码。

    **判据必须钉在实现走的那条链上**：装配用的 `DefaultRequestHandler`
    实为 `DefaultRequestHandlerV2`（`a2a/server/request_handlers/__init__.py`
    的别名），而 V2 对 `ResultAggregator` / `consume_and_emit` 零引用——
    那是 v1 的东西。

    上一版判据读的正是 v1 的语法树：**无论 V2 的顺序怎么改都不会红**。
    独立复核 2026-08-18 抓出（001b F-02）。
    """
    import a2a.server.agent_execution.active_task as mod

    return pathlib.Path(mod.__file__).read_text(encoding="utf-8")


def _store_write_precedes_subscriber_fanout(source: str) -> bool:
    """判「落盘」是否排在「分发给订阅者」之前。

    **落盘**：`task_manager.process(...)`（内含 `task_store.save`）。
    **可见**：`_event_queue_subscribers.enqueue_event(...)`——事件由此离开
    runtime 进入订阅者那一侧。

    按语句行号比，不按 `ast.walk` 的访问顺序比——后者依赖遍历层序，
    形态微调就可能给出反的答案。
    """
    tree = ast.parse(source)

    # **必须在同一个函数内比**：`enqueue_event` 在这个模块里有四处，
    # 分属不同路径（订阅建立、重放、分发）。跨函数比行号没有意义——
    # 那样比出来的先后与执行顺序无关。
    for fn in ast.walk(tree):
        if not isinstance(fn, (ast.FunctionDef, ast.AsyncFunctionDef)):
            continue
        process_at: int | None = None
        fanout_at: int | None = None
        for node in ast.walk(fn):
            if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Attribute):
                continue
            if node.func.attr == "process" and process_at is None:
                process_at = node.lineno
            if node.func.attr == "enqueue_event" and fanout_at is None:
                fanout_at = node.lineno
        if process_at is not None and fanout_at is not None:
            return process_at < fanout_at
    # 两者从不同处于同一函数：本判据的形态假设不再成立，交由调用方判为否，
    # 报错文案会指出「协议库形态变了」——那时要重新核对链路，而不是放行。
    return False


def test_the_store_is_written_before_the_event_reaches_subscribers() -> None:
    """协议库先落盘、后把事件分发给订阅者（`FEAT-001:158`）。

    **这条钉的是第三方库的内部顺序**：协议库升级时那两处一旦对调，
    客户端就能在收到 `COMPLETED` 帧之后 `GetTask` 读到 `WORKING`——
    而我方代码一个字都没改，任何针对我方代码的判据都不会红。

    **钉的是本实现真正经过的类**（`agent_execution/active_task.py`），
    不是 v1 的 `ResultAggregator`——上一版钉错了对象，
    V2 的顺序怎么改都不会红。
    """
    assert _store_write_precedes_subscriber_fanout(_active_task_source()), (
        "协议库不再先落盘后分发——客户端可能读到早于已见事件的 Task 快照，"
        "违反 FEAT-001:158"
    )


def test_the_ordering_check_itself_can_fail() -> None:
    """**判定函数本身能判否**——否则上一条是恒真的装饰。

    喂一段顺序相反的源码（先分发、后落盘），判定必须返回否。
    """
    reversed_source = (
        "async def run(self):\n"
        "    await self._event_queue_subscribers.enqueue_event(event)\n"
        "    await self._task_manager.process(event)\n"
    )
    assert not _store_write_precedes_subscriber_fanout(reversed_source), (
        "顺序相反的源码被判成合格——判定逻辑失效，上一条判据是恒真的"
    )


def test_our_own_projecting_store_writes_before_it_observes() -> None:
    """我方的投影包装件同样先落盘、后观察。

    协议库那条管的是标准入口，本条管的是我方在其外侧加的观察层——
    两处顺序都对，`GetTask` 才在两条路径上都不早于已见事件。
    """
    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters/outbound/bus/task_projector.py"
    ).read_text(encoding="utf-8")
    fn = next(
        (
            n for n in ast.walk(ast.parse(src))
            if isinstance(n, ast.AsyncFunctionDef) and n.name == "save"
        ),
        None,
    )
    assert fn is not None, "投影包装件没有 save——形态变了，本判据要跟着改"

    order: list[str] = []
    for stmt in fn.body:
        for inner in ast.walk(stmt):
            if isinstance(inner, ast.Call) and isinstance(inner.func, ast.Attribute):
                if inner.func.attr == "save":
                    order.append("store")
                elif "observ" in inner.func.attr:
                    order.append("observe")
    if "store" in order and "observe" in order:
        assert order.index("store") < order.index("observe"), (
            f"观察排在落盘之前——投影会先于 Task 出现：{order}"
        )
