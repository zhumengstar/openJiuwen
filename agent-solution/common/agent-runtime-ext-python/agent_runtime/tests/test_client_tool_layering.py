# coding: utf-8

"""端侧工具的分层边界判据（Feat-Func-009b §12.2 的两条结构判据）。

## 它守什么

**其一，端侧工具的领域类型不得渗进入站层与编排层**。这三个类型
（`ClientToolRequest`／`ClientToolOutcome`／`ClientToolStatus`）是**框架适配层
与端侧工具协作的内部形态**——它们描述的是「这一次工具调用长什么样」，
而不是任何对外契约。

一旦入站层或编排层引用它们，端侧工具这件事就从一个框架适配细节变成了
贯穿全栈的概念：改一次工具结果的表示，要动三层。

**其二，工具替身除投影与归一外无其他出边**。替身在框架侧冒充一个工具，
它的全部职责是「把调用投影出去、把回来的结果归一」。多一条出边就意味着
它在服务端做了本该由端侧做的事——而端侧工具的定义正是「服务端不执行」。

## 这两条为什么要机器守

它们是**结构约束**：不违反时看不出任何异常，违反时也不会有判据转红——
新增一处 import 或一个分支，功能照常，只是分层塌了一层。这类约束靠
代码评审守不住（评审看的是这次改动对不对，不是它跨了哪条线）。

**期望值来源**：两条都取自详设 §12.2 的判据表，其表述分别是
「三个领域类型在入站层与编排层零命中」与「除投影与归一外无其他出边」。

**这组判据必须能红**（已实跑，见各条的失败条件注释）。
"""
from __future__ import annotations

import ast
import pathlib

_REPO = pathlib.Path(__file__).resolve().parents[2]

#: 形态校验面允许穿到入站层的名字，**每个都要写明依据**。
#:
#: 这两个是 `clientTools` 元数据的解析与形态错误：形态不合法的调用在业务处理器启动之前
#: 由入站执行器判出，任务照上游落失败终态、原因进状态消息（上游 `ClientToolRail.parseVisibleTools`
#: 抛出后由 `A2AAgentExecutor.failAndDrain` 落失败；本侧 2026-08-16 自定的「回参数错误 -32602」
#: 由此改为照上游）。判形态放在入站，是为了对任何业务处理器都一视同仁——放进某个
#: 框架适配件，换一个处理器这道校验就不在了。详设 §1.2 P2 的例外段。
_FORM_CHECK_ALLOWED = {"parse_client_tool_view", "ToolViewMalformed"}


def _client_tool_execution_names() -> set[str]:
    """端侧工具**执行面**的领域名字：从领域模块实际导出的公开名机械枚举，减去形态校验面。

    **考核面按排除法定，不按枚举法定**：上一版写死三个类型名
    （`ClientToolRequest`／`ClientToolOutcome`／`ClientToolStatus`），
    于是后来新增的 `ClientToolView`／`ToolViewMalformed`／`parse_client_tool_view`
    天然在考核面之外——入站层引用了它们，这条判据照样全绿。
    独立评审实测点破了这一处。

    本仓已登记的通则：**凡「具备某特征才纳入」的考核面，都能靠不具备那个特征逃**。
    改法是反过来——默认全收，要豁免的逐个具名并写依据。
    """
    names: set[str] = set()
    for mod in ("client_tool.py", "client_tool_view.py"):
        path = _REPO / "agent_runtime" / "domain" / mod
        # **文件缺失即红，不静默跳过**：`continue` 会让考核面在改名或挪走文件时
        # 悄悄缩小，而读数上看不出来——同型逃逸口在 FEAT-027 的结算符号枚举里
        # 被独立复核点名过。本仓通则：凡「具备某特征才纳入」的考核面，
        # 都能靠不具备那个特征逃。
        assert path.is_file(), (
            f"端侧工具领域模块 {mod} 不存在——考核面会静默缩小。"
            "该件若已改名或挪走，请同步更新本函数的枚举源清单"
        )
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in tree.body:
            if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
                if not node.name.startswith("_"):
                    names.add(node.name)
    return names - _FORM_CHECK_ALLOWED


_CLIENT_TOOL_TYPES = tuple(sorted(_client_tool_execution_names()))

#: 不得引用上述类型的两层。
_FORBIDDEN_LAYERS = (
    _REPO / "agent_runtime" / "adapters" / "inbound",
    _REPO / "agent_runtime" / "application",
)


def _code_only(src: str) -> str:
    """剥掉注释与文档字符串后的源码文本。

    **保留其余字符串字面量**：`getattr(obj, "ClientToolStatus")` 这类动态取用是真耦合，
    剥掉它等于给耦合开了一条暗道。剥的只有两类**说明性文本**——注释与文档字符串。

    为什么必须剥：全文搜会把散文当依赖。实测命中过
    `agent_runtime/application/serve.py:455` 注释里的 Java 符号 `isClientToolResume`
    （含 `ClientTool` 子串），而那一行只是在讲对标实现怎么做，没有任何引用。
    本仓已登记过同型：全文搜某个词，命中的是自己文档串里的说明。
    """
    try:
        tree = ast.parse(src)
    except SyntaxError:
        return src                      # 解析不了就退回全文，宁可多红不可漏红
    doc_lines: set[int] = set()
    for node in ast.walk(tree):
        if not isinstance(node, (ast.Module, ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
            continue
        body = getattr(node, "body", None)
        if not body:
            continue
        first = body[0]
        if isinstance(first, ast.Expr) and isinstance(first.value, ast.Constant) \
                and isinstance(first.value.value, str):
            doc_lines.update(range(first.lineno, (first.end_lineno or first.lineno) + 1))
    kept = []
    for no, line in enumerate(src.splitlines(), 1):
        if no in doc_lines:
            continue
        kept.append(line.split("#", 1)[0])
    return "\n".join(kept)


def _sources(root: pathlib.Path):
    for p in sorted(root.rglob("*.py")):
        if "__pycache__" in p.parts:
            continue
        yield p, p.read_text(encoding="utf-8")


def test_client_tool_types_never_reach_the_inbound_or_application_layer():
    """三个领域类型在入站层与编排层零命中。

    **按名字搜而不是按 import 搜**：`from ... import *`、动态属性取用、
    字符串里的类型名，都不会出现在 import 语句里，而它们同样是耦合。
    但搜的是**剥掉注释与文档字符串之后**的代码——散文提到一个名字不构成依赖。

    **考核面是机械枚举出来的**（见 `_client_tool_execution_names`），不是写死的清单：
    写死时新增的类型天然逃逸，独立评审实测过这一处。

    失败条件（实测）：在 `adapters/inbound/` 任一文件里写一行
    `from agent_runtime.domain.client_tool import ClientToolStatus`，本条转红。
    """
    hits = []
    for layer in _FORBIDDEN_LAYERS:
        if not layer.is_dir():
            continue
        for path, src in _sources(layer):
            code = _code_only(src)
            for name in _CLIENT_TOOL_TYPES:
                if name in code:
                    hits.append(f"{path.relative_to(_REPO)} 引用了 {name}")

    assert not hits, (
        "端侧工具的领域类型渗进了入站层或编排层：\n  " + "\n  ".join(hits)
        + "\n改一次工具结果的表示就要动三层，那正是本判据要防的。"
    )


def test_the_tool_stand_in_has_no_outbound_edge_besides_projection_and_normalization():
    """工具替身除投影与归一外无其他出边。

    出边的判定面是**它调用了谁**：取 `ClientToolInvoker.invoke` 的全部调用
    表达式，逐个比对白名单。白名单只有三项——取当前会话、把请求投影出去
    （`session.interact`）、把回来的结果归一（`ClientToolOutcome.from_raw`
    与它的 `as_tool_result`），外加构造请求值对象本身。

    **不用「行数」或「分支数」这类代理指标**：那些与「有没有多做事」无关，
    加一行注释就会变。调用面才是「它做了什么」的直接读数。

    失败条件（实测）：在 `invoke` 里加一行调用（例如直接执行工具逻辑、
    或写一次日志以外的外部调用），本条转红并列出多出来的那个名字。
    """
    path = _REPO / "agent_runtime" / "adapters" / "outbound" / "agentcore" / "client_tool.py"
    tree = ast.parse(path.read_text(encoding="utf-8"))

    invoke = next(
        node for node in ast.walk(tree)
        if isinstance(node, ast.AsyncFunctionDef) and node.name == "invoke"
    )

    allowed = {
        "get_current_session",      # 取当前会话
        "ClientToolRequest",        # 构造请求值对象
        "to_projection",            # 投影
        "interact",                 # 把投影交出去并等结果
        "from_raw",                 # 归一
        "as_tool_result",           # 归一的呈现形态
        "dict",                     # 参数拷贝
    }
    called = set()
    for node in ast.walk(invoke):
        if not isinstance(node, ast.Call):
            continue
        fn = node.func
        if isinstance(fn, ast.Name):
            called.add(fn.id)
        elif isinstance(fn, ast.Attribute):
            # 日志不算出边。**这条豁免此前只写在上面的失败条件里、没落进实现**：
            # 文字写的是「日志以外的外部调用」，而实现把 `_logger.warning` 的
            # `warning` 也收进了集合，于是在替身里加一条可观测埋点就会误报。
            # 按**对象名**精确豁免，不把方法名并进白名单——并进白名单意味着
            # 任何对象的同名方法都能过，那才是真的放宽。
            if isinstance(fn.value, ast.Name) and fn.value.id == "_logger":
                continue
            called.add(fn.attr)

    extra = called - allowed
    assert not extra, (
        f"工具替身多出了出边：{sorted(extra)}。"
        "端侧工具的定义是「服务端不执行」——替身只该投影与归一。"
    )


def test_the_stand_in_never_raises_on_a_missing_session():
    """无会话上下文时返回不可用分类，**不抛出**。

    抛出会让一个本该由 Agent 看见的「工具不可用」变成一次执行失败，
    两者在 Task 状态上是不同的终态。

    这一条与上面两条同属结构面：它锁的是**异常不越过替身边界**。
    """
    src = (_REPO / "agent_runtime" / "adapters" / "outbound" / "agentcore"
           / "client_tool.py").read_text(encoding="utf-8")
    tree = ast.parse(src)
    invoke = next(
        node for node in ast.walk(tree)
        if isinstance(node, ast.AsyncFunctionDef) and node.name == "invoke"
    )

    raises = [n for n in ast.walk(invoke) if isinstance(n, ast.Raise)]
    assert not raises, "替身内不得抛出——异常应归一为不可用分类的工具结果。"
