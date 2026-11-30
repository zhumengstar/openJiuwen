# coding: utf-8

"""总线不拥有工具请求、工具结果与 Task 权威状态（`FEAT-009:43`）。

## 它守的是什么

权威 `FEAT-009:43` 逐字写：「Gateway、IngressGateway、Event Bus 或 agent-bus
可以承载请求、响应或投影交付，但**不拥有**客户端工具请求、客户端工具结果或
Task 权威状态。」

「承载」与「拥有」的差别是这条 MUST 的全部内容：总线可以把一份投影送出去，
但那份投影必须是**从权威状态派生的副本**，不能是权威本身。
一旦总线侧自己维护了一份工具请求或 Task 状态，两处就会漂开——
而漂开时哪一边对，没有任何东西能判定。

## 为什么这条判据到今天才有

上一版详设把它登记为「不涉及：本版无总线接入面」。那个前提在 FEAT-017
落地之后失效了，而**豁免理由建立在「某特性不做」上时，那个特性一旦做了，
豁免就静默失效**——没有任何机器检查会发现。这条判据补的正是那个缺口。

## 判什么

三件事，各自对应权威点名的一样东西：

1. **总线侧零端侧工具概念**——不出现工具请求、工具结果的类型或字段名
2. **总线侧零 Task 权威状态写入**——不调任务存储的写方法
3. **投影是派生副本**——由任务存储落盘之后观察产生，不是总线自己造的

## 判法：按导入与调用面，不按字符串搜

搜字符串会把注释里的说明判成违规，那种噪声会让人把整道判据静音；
而按 AST 的导入面与调用面判，改名或换写法都逃不掉。
"""
from __future__ import annotations

import ast
import pathlib

#: 总线侧的产品代码——**不含判据**：判据里出现这些名字是正常的
#: （它要构造场景），而生产代码里出现才是主权越界。
_BUS_DIRS = (
    "domain/bus",
    "application/bus_consume.py",
    "adapters/inbound/bus",
    "adapters/outbound/bus",
)

#: 端侧工具的领域概念。**从领域模块的公开名机械取**，不写死清单——
#: 写死时新增一个类型就逃出考核面，本仓已登记过这个失败模式。
_CLIENT_TOOL_MODULES = ("domain/client_tool.py", "domain/client_tool_view.py")

#: 任务存储的写方法面。读方法不算——总线要查 Task 是正当的，
#: 权威禁的是「拥有」，不是「读」。
_TASK_WRITE_METHODS = frozenset({"save", "delete", "update", "put", "set_status"})


def _package() -> pathlib.Path:
    return pathlib.Path(__file__).resolve().parents[1]


def _bus_sources() -> list[tuple[str, str]]:
    """总线侧产品代码：（相对路径, 源码）。"""
    root = _package()
    out: list[tuple[str, str]] = []
    for entry in _BUS_DIRS:
        target = root / entry
        paths = (
            sorted(target.glob("*.py")) if target.is_dir()
            else ([target] if target.is_file() else [])
        )
        for p in paths:
            if "__pycache__" in str(p) or p.name == "__init__.py":
                continue
            out.append((str(p.relative_to(root)), p.read_text(encoding="utf-8")))
    assert out, "总线侧一个模块都没扫到——考核面为空时本判据恒过"
    return out


def _client_tool_public_names() -> set[str]:
    """端侧工具领域模块导出的全部公开名。"""
    root = _package()
    names: set[str] = set()
    for rel in _CLIENT_TOOL_MODULES:
        p = root / rel
        if not p.is_file():
            continue
        tree = ast.parse(p.read_text(encoding="utf-8"))
        for node in tree.body:
            if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
                if not node.name.startswith("_"):
                    names.add(node.name)
            elif isinstance(node, ast.Assign):
                for t in node.targets:
                    if isinstance(t, ast.Name) and not t.id.startswith("_"):
                        names.add(t.id)
    assert names, "端侧工具领域模块一个公开名都没有——考核面为空"
    return names


def test_the_bus_side_never_names_client_tool_types() -> None:
    """总线侧的产品代码里**零处**引用端侧工具的领域名（`FEAT-009:43`）。

    **考核面按排除法定**：机械枚举端侧工具领域模块的全部公开名，
    不写死几个类名——写死时新增一个类型就天然在考核面之外。

    **按导入面判而不是搜字符串**：注释里出现「端侧工具」四个字是正常的
    （本文件自己就有），而 `from ...client_tool import X` 才是主权越界。
    """
    forbidden = _client_tool_public_names()
    hits: list[str] = []
    for rel, src in _bus_sources():
        tree = ast.parse(src)
        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom) and node.module:
                # `from 包 import client_tool_xxx` 导入的子模块名不在 module 里，导入名一并看
                if "client_tool" in node.module or any("client_tool" in a.name for a in node.names):
                    hits.append(f"{rel}:{node.lineno}  from {node.module} import ...")
                    continue
            if isinstance(node, ast.Name) and node.id in forbidden:
                hits.append(f"{rel}:{node.lineno}  {node.id}")
    assert not hits, (
        "总线侧引用了端侧工具的领域名——权威禁止总线拥有工具请求与结果：\n  "
        + "\n  ".join(hits[:10])
    )


def test_the_bus_side_never_writes_task_authoritative_state() -> None:
    """总线侧**不写** Task 权威状态（`FEAT-009:43`）。

    **读不禁、写才禁**：总线要查 Task 是正当的（查询类事件正是那么做的），
    权威禁的是「拥有」。判定落在任务存储的写方法面上。

    **状态投影不违反这条**：它由任务存储落盘之后观察产生
    （`agent_runtime/adapters/outbound/bus/task_projector.py` 的 `ProjectingTaskStore.save`
    先落盘再观察），是权威状态的派生副本，不是权威本身。
    那个包装件在 `outbound/bus` 下，它调 `inner.save` 是转发不是自己写——
    故本判据只看直接调用 `task_store.save(...)` 这类形态。
    """
    hits: list[str] = []
    for rel, src in _bus_sources():
        tree = ast.parse(src)
        for node in ast.walk(tree):
            if not isinstance(node, ast.Call):
                continue
            fn = node.func
            if not isinstance(fn, ast.Attribute) or fn.attr not in _TASK_WRITE_METHODS:
                continue
            # 接收者名里带 task_store / tasks 的才算写 Task 状态；
            # `self._inner.save` 是包装件的转发，`self._admission.save` 是准入记录。
            recv = fn.value
            recv_name = ""
            while isinstance(recv, ast.Attribute):
                recv_name = recv.attr
                recv = recv.value
            if "task_store" in recv_name or recv_name == "tasks":
                hits.append(f"{rel}:{node.lineno}  {recv_name}.{fn.attr}(...)")
    assert not hits, (
        "总线侧直接写了 Task 权威状态——权威只许它承载交付，不许拥有：\n  "
        + "\n  ".join(hits[:10])
    )


def test_the_projection_is_derived_after_the_store_write() -> None:
    """状态投影是**落盘之后**派生的副本，不是总线自己造的权威（`FEAT-009:43`）。

    顺序反过来时投影就成了另一个权威来源：投影已发而 Task 还没落盘，
    调用方拿着投影里的标识去查会查不到——那时两边谁对没有东西能判定。

    本条按包装件的调用顺序判：`save` 里必须先 `await inner.save(...)`、后调观察者。
    """
    src = (_package() / "adapters/outbound/bus/task_projector.py").read_text(encoding="utf-8")
    tree = ast.parse(src)

    save_fn = next(
        (
            n for n in ast.walk(tree)
            if isinstance(n, ast.AsyncFunctionDef) and n.name == "save"
        ),
        None,
    )
    assert save_fn is not None, "包装件没有 save 方法——形态变了，本判据要跟着改"

    order: list[str] = []
    for node in ast.walk(save_fn):
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
            if node.func.attr == "save":
                order.append("store")
            elif node.func.attr in {"_observer", "observe"}:
                order.append("observe")
        if isinstance(node, ast.Await) and isinstance(node.value, ast.Call):
            fn = node.value.func
            if isinstance(fn, ast.Name) or (
                isinstance(fn, ast.Attribute) and "observer" in str(fn.attr)
            ):
                order.append("observe")

    assert "store" in order, "落盘调用不在 save 里——投影可能先于落盘发出"
    if "observe" in order:
        assert order.index("store") < order.index("observe"), (
            f"观察发生在落盘之前——投影会先于 Task 出现：{order}"
        )
