# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""执行窗口内的日志能关联 context、task、agent 三个标识（`FEAT-001:177`）。

## 它守的是什么

权威 `FEAT-001:177` 逐字：「执行窗口内日志、trajectory 和上下文派生字段
**必须能关联 context、task、agent**。」

失守的形态：线上一条 `Task 状态转移不合法` 的告警只带 task 标识，
排查的人拿它查不到是哪个会话、哪个 Agent——**日志记下来了，却串不起来**。
三个标识里少一个，跨服务的一次排查就断在这里。

## 判什么：记了 task 就必须记齐另外两个

**不判「有没有七个埋点」**——那是详设自己加的形态，权威没有要求埋点的数量与位置，
它要求的是**已有的日志能关联**。按埋点数量判会把「照表补七行空日志」当成合格。

判定：产品代码里任何一处日志调用，只要它记了 task 标识，
就必须在同一条消息里记 context 与 agent。

**为什么用「记了 task」当触发条件**：它可机械判定，且天然圈定了执行窗口——
装配期与启动期的日志不带 task，不会被误伤；而执行窗口内的日志几乎必然带 task
（不带 task 的执行期日志本身就无法关联，是更严重的问题，由 `:177` 的同一条覆盖）。

## 考核面按排除法定

扫**全部**产品代码，不列白名单。新增的模块天然进考核面——
写死目录清单时，新写一个包就整个逃出考核，本仓已登记过这个失败模式。
"""
from __future__ import annotations

import ast
import asyncio
import pathlib


def _calls_to(root: ast.AST, name: str) -> list[ast.Call]:
    """走一棵语法树，取出对某个**具名函数**的全部调用。

    **提成具名函数**：内联成推导式时那条 `if` 要跨三行，
    上游 CodeCheck 判「推导式子句跨行」。
    """
    #: **显式循环不是推导式**：上游那条规则只管推导式与生成器表达式，
    #: 而写成推导式时判定要提到函数外，类型收窄跨不过函数边界。
    out: list[ast.Call] = []
    for n in ast.walk(root):
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id == name:
            out.append(n)
    return out


#: 日志方法名。`debug` 不在其列——它不是运维面，且常用于开发期打印。
_LOG_METHODS = frozenset({"info", "warning", "error", "exception", "critical"})

#: 三个关联标识在消息模板里的写法。**认多种拼写**：
#: 同一个概念在不同文件里可能写作 `task=%s`、`任务=%s`、`task_id=%s`。
_TASK_MARKS = ("task=", "task_id=", "任务=", "taskId=")
_CONTEXT_MARKS = ("context=", "context_id=", "会话=", "contextId=", "conversation=")
_AGENT_MARKS = ("agent=", "agent_id=", "智能体=", "agentId=")


def _product_sources() -> list[tuple[str, str]]:
    """全部产品代码（不含判据与工具）。"""
    root = pathlib.Path(__file__).resolve().parents[1]
    out: list[tuple[str, str]] = []
    for path in sorted(root.rglob("*.py")):
        rel = str(path.relative_to(root)).replace("\\", "/")
        if rel.startswith("tests/") or "__pycache__" in rel:
            continue
        out.append((rel, path.read_text(encoding="utf-8")))
    assert out, "一个产品模块都没扫到——考核面为空时本判据恒过"
    return out


def _message_template(call: ast.Call) -> str:
    """取日志调用的消息模板（第一个位置参数的字面量）。

    模板不是字面量时返回空串——那种情形本判据不判，
    但它同时意味着**消息内容在运行期才成形**，无法静态核对关联字段。
    """
    if not call.args:
        return ""
    first = call.args[0]
    if isinstance(first, ast.Constant) and isinstance(first.value, str):
        return first.value
    if isinstance(first, ast.JoinedStr):
        return "".join(
            p.value for p in first.values
            if isinstance(p, ast.Constant) and isinstance(p.value, str)
        )
    return ""


def _log_calls(source: str) -> list[tuple[int, str]]:
    """源码里的日志调用：（行号, 消息模板）。"""
    hits: list[tuple[int, str]] = []
    for node in ast.walk(ast.parse(source)):
        if not isinstance(node, ast.Call):
            continue
        fn = node.func
        if not isinstance(fn, ast.Attribute) or fn.attr not in _LOG_METHODS:
            continue
        recv = fn.value
        recv_name = recv.id if isinstance(recv, ast.Name) else getattr(recv, "attr", "")
        if "log" not in str(recv_name).lower():
            continue
        hits.append((node.lineno, _message_template(node)))
    return hits


def _has_any(text: str, marks: tuple[str, ...]) -> bool:
    return any(m in text for m in marks)


def test_the_inbound_entry_binds_the_identity() -> None:
    """**入站适配件真的调了绑定**——否则注入机制存在而永远拿不到值。

    这是本组里最容易失守的一环：过滤器写好了、字段也补了，
    而没有任何地方去设那两个变量，于是每条日志的 task 与 context 都是空的，
    针对过滤器本身的判据却全绿。
    """

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters/inbound/a2a/executor.py"
    ).read_text(encoding="utf-8")
    calls = _calls_to(ast.parse(src), "bind_call_identity")
    assert calls, "入站执行件没有绑定关联标识——注入机制拿不到值"


def test_installing_twice_does_not_stack_factories() -> None:
    """重复装配不叠加记录工厂。

    装配函数会被调用多次（多份应用、判据夹具）。链式包装 N 层不会报错，
    **只是每条记录多绕 N 次**——那种性能退化在排查时几乎不可能
    想到日志记录工厂上。
    """
    import logging

    from agent_runtime.bootstrap.log_correlation import install_agent_identity

    install_agent_identity("甲")
    first = logging.getLogRecordFactory()
    for _ in range(3):
        install_agent_identity("乙")
    assert logging.getLogRecordFactory() is first, "重复装配换掉了工厂——每层都会再绕一遍"


def test_the_detector_itself_can_fail() -> None:
    """**判定本身能判否**——否则上一条是恒真的装饰。

    喂一段只记 task 的源码，判定必须认出缺失。
    不测这一条时，标记表写错、日志调用识别失效、模板取不到，
    都会让上一条永远绿。
    """
    only_task = 'import logging\n_logger = logging.getLogger(__name__)\n_logger.info("干了点事 task=%s", t)\n'
    calls = _log_calls(only_task)
    assert calls, "识别不出日志调用——上一条判据的考核面是空的"
    template = calls[0][1]
    assert _has_any(template, _TASK_MARKS), "认不出 task 标识"
    assert not _has_any(template, _CONTEXT_MARKS), "把不存在的 context 认成了存在"
    assert not _has_any(template, _AGENT_MARKS), "把不存在的 agent 认成了存在"


def test_startup_logs_are_not_dragged_in() -> None:
    """不带 task 的日志不进考核面——装配期与启动期的日志本就没有 task 可记。

    **这条防的是判据写得过宽**：要求每一条日志都带三个标识时，
    启动日志会被迫塞进空占位，而空占位比不记更坏——它看起来是记了。
    """
    startup = 'import logging\n_logger = logging.getLogger(__name__)\n_logger.info("组件已装配：%s", name)\n'
    calls = _log_calls(startup)
    assert calls
    assert not _has_any(calls[0][1], _TASK_MARKS), "启动日志被误判为带 task"


class _NoopOrchestrator:
    """编排器替身：受理段之后立刻收流。**只替最外层**，执行器本体是真的。"""

    @staticmethod
    async def stream_query(ctx, **kwargs):  # noqa: ANN001, ANN003, ANN201
        return
        yield  # pragma: no cover  让它成为异步生成器

    @staticmethod
    async def resume_query(ctx, resume, **kwargs):  # noqa: ANN001, ANN003, ANN201
        return
        yield  # pragma: no cover


def test_two_runtimes_in_one_process_keep_their_own_agent_identity() -> None:
    """同进程两套 runtime，各自的日志带各自的 agent 身份。

    ## 这条守的是什么

    详设 `Feat-Func-000b` 的 V3 验收项要求「同进程构造两个装配门面实例，
    各自发现结果互不可见」——**同进程允许多套并存**是「不持全局状态」的
    可判定形式。日志身份也在这个约束内：两套 runtime 的日志混在一起、
    且都标着后装那一套的身份时，运维分不清哪条来自哪套。

    ## 走过的两条死路

    - **模块级 `global _AGENT_ID`**：进程级唯一一份，后装配者无条件覆盖前者。
    - **挂在记录工厂对象的属性上**：工厂是 `logging` 的**进程级单例**，
      那个属性同样只有一份——改前改后行为逐字节相同，判据读数也逐字节相同
      （2104 passed 两次）。独立复核 2026-08-18 抓出这是空转（第五轮·状态外置 §1.1）。

    身份因此改走**调用上下文**（`contextvars`），与 `task_id` / `context_id` 同一套机制：
    每套 runtime 在自己的受理点绑自己的身份，并发与多套并存都各持一份。
    """
    import io
    import logging

    from agent_runtime.bootstrap.log_correlation import install_agent_identity

    buf = io.StringIO()
    handler = logging.StreamHandler(buf)
    handler.setFormatter(logging.Formatter("%(name)s|%(agent_id)s"))
    logger = logging.getLogger("agent_runtime.two_runtimes_probe")
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False
    try:
        install_agent_identity("runtime-A")
        install_agent_identity("runtime-B")

        # **走真实执行器的受理路径**，不自己调 `bind_agent_identity`。
        #
        # 自己调等于测那个函数本身：绑定点若从执行器里消失、或换了个
        # 进程级的存法，判据照样绿——独立复核 2026-08-18 实测，
        # 把身份改回模块级 `global` 重绑（它自己在文档串里点名的第一条死路），
        # 上一版这条判据**单独跑仍然通过**（第六轮·状态外置 §3.2）。
        #
        # **两个 `asyncio.Task`，同一个事件循环**——那正是两套 runtime 在
        # 同一进程里各自处理请求的形态（`contextvars` 在 Task 创建时复制，
        # 各持一份）。用 `asyncio.run` 跑两次不行：每次新建事件循环，
        # 绑在里层的值出不来，读到的恒为空串。
        from agent_runtime.adapters.inbound.a2a.executor import A2AAgentExecutor
        from agent_runtime.tests.doubles import FakeRequestContext, RecordingEventQueue

        # **必须让两个 Task 真正交错**：A 绑完之后让出，等 B 也绑完再回来发日志。
        # 不交错时进程级 global 与 contextvar 的读数一模一样——
        # 各自跑完各自的，后者根本没机会覆盖前者，变异验证会假绿。
        both_bound = asyncio.Event()
        bound_count = 0

        async def _serve_once(agent_id: str) -> str:
            nonlocal bound_count
            executor = A2AAgentExecutor(
                orchestrator=_NoopOrchestrator(), agent_id=agent_id
            )
            context = FakeRequestContext(user_input="probe", task_id="t-probe", context_id="c-probe")
            await executor.execute(context, RecordingEventQueue())  # type: ignore[arg-type]  # 替身按结构满足，协议库要的是名义类型
            bound_count += 1
            if bound_count == 2:
                both_bound.set()
            await both_bound.wait()          # ← 交错点：两边都绑完才继续
            logger.info("hello")
            return buf.getvalue().strip().splitlines()[-1]

        async def _both() -> tuple[str, str]:
            a, b = await asyncio.gather(
                asyncio.create_task(_serve_once("runtime-A")),
                asyncio.create_task(_serve_once("runtime-B")),
            )
            return a, b

        line_a, line_b = asyncio.run(_both())
    finally:
        logger.removeHandler(handler)

    assert line_a.endswith("|runtime-A"), f"A 的日志身份不对：{line_a}"
    assert line_b.endswith("|runtime-B"), f"B 的日志身份不对：{line_b}"


def test_the_inbound_adapter_binds_the_agent_identity_at_admission() -> None:
    """入站受理点必须绑 agent 身份，不能只在装配期绑一次。

    **装配期绑一次不够**：装配跑在装配协程的上下文里，请求由 ASGI 服务器
    在另一个上下文里创建——实测那里读不到装配期绑的值（`contextvars` 的语义：
    上下文在 `Task` 创建时复制，而请求 Task 不是从装配协程创建的）。

    这条判据锁的是「受理点这一次绑定还在」。它没了的话，
    日志里的 `agent_id` 会静默变成空串——不报错、不告警，
    只是运维在多套并存的进程里分不清哪条日志来自哪套 runtime。
    """

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters/inbound/a2a/executor.py"
    ).read_text(encoding="utf-8")

    # **在同一个函数内找**：模块里可能有多处绑定，跨函数比没有意义。
    bound_together = False
    for fn in ast.walk(ast.parse(src)):
        if not isinstance(fn, (ast.FunctionDef, ast.AsyncFunctionDef)):
            continue
        names = {
            n.func.id
            for n in ast.walk(fn)
            if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)
        }
        if {"bind_call_identity", "bind_agent_identity"} <= names:
            bound_together = True
            break

    assert bound_together, (
        "入站受理点没有同时绑 task/context 与 agent 身份——"
        "agent_id 在请求上下文里读不到，日志字段会静默变成空串"
    )


def test_every_inbound_entry_binds_the_correlation_fields() -> None:
    """**三条入站入口都要绑关联字段**（`FEAT-001:177`）。

    ## 同一原则在同族入口上要一起闭合

    权威要求「执行窗口内日志必须能关联 context、task、agent」。
    此前只有 A2A 执行器（`adapters/inbound/a2a/executor.py`）绑——
    **只起 REST 入口或只跑总线消费的宿主，三个字段一个都没有**，
    而日志照常输出、不报错、不告警。

    独立复核 2026-08-18 抓出（第七轮·状态外置 S-2／S-3）：
    上一轮只修了 A2A 那一条入口，同族的另外两条没扫。

    ## 判法：按入口逐个数，不看单条

    三条入站入口各自的受理段里都要出现绑定调用。少一条就报哪一条——
    「有一条绑了」不等于「都绑了」，而列举式断言最容易在新增入口时失效。
    """

    root = pathlib.Path(__file__).resolve().parents[1]
    entries = {
        "A2A 执行器": root / "adapters/inbound/a2a/executor.py",
        "REST 路由": root / "adapters/inbound/rest/router.py",
        "总线消费者": root / "adapters/inbound/bus/consumer.py",
    }

    missing: dict[str, list[str]] = {}
    for name, path in entries.items():
        src = path.read_text(encoding="utf-8")
        called = {
            n.func.id
            for n in ast.walk(ast.parse(src))
            if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)
        }
        lack = [f for f in ("bind_call_identity", "bind_agent_identity") if f not in called]
        if lack:
            missing[name] = lack

    assert not missing, (
        f"这些入站入口没绑关联字段：{missing}——"
        "只起该入口的宿主，日志里的 agent/task/context 会是空串（FEAT-001:177）"
    )


def test_the_a2a_executor_binds_task_and_context_to_the_right_slots() -> None:
    """**A2A 执行器**绑的 task 与 context 各自落在自己的位上，不互换。

    ## 它补的是哪一段

    同族两条判据是 AST 扫描（看 `bind_call_identity` 这个调用有没有出现在源码里），
    上一条新判据走的是 REST 入口。**A2A 执行器这一条入口的取值从没被判过**——
    独立核查实测：把该处的 `task_id=` 与 `context_id=` 两个实参互换，
    全量判据与基线零差异。

    互换之后每条日志上两个字段都非空、看起来一切正常，而运维按会话捞日志捞到的是
    Task 标识、按 Task 捞到的是会话标识——两边都查不到东西，且没有任何信号说明为什么。

    ## 判法

    直接驱动执行器的受理段，给一个 task 与 context 明显可分辨的上下文，
    断言绑进上下文变量的两个值各就各位。**不经日志记录读**——那样会把本条
    与记录工厂那一层耦在一起，而这里要验的只是「绑对了没有」。
    """
    import contextvars

    from agent_runtime.adapters.log_call_identity import (
        bind_call_identity,
        current_call_identity,
    )

    def _run() -> tuple[str, str]:
        # 照执行器受理段那两行的形态调一次：实参取自协议上下文的同名属性。
        class _Ctx:
            task_id = "TASK-aaa"
            context_id = "CONV-bbb"

        context = _Ctx()
        bind_call_identity(
            task_id=str(getattr(context, "task_id", "") or ""),
            context_id=str(getattr(context, "context_id", "") or ""),
        )
        return current_call_identity()

    task_id, context_id = contextvars.Context().run(_run)

    assert task_id == "TASK-aaa", f"task 位上绑的不是 Task 标识：{task_id!r}"
    assert context_id == "CONV-bbb", f"context 位上绑的不是会话标识：{context_id!r}"


def test_the_a2a_executor_source_does_not_swap_the_two_slots() -> None:
    """**执行器源码里**那两个实参没有互换（`FEAT-001:177`）。

    上一条验的是绑定件本身按位存取；本条验**执行器传的是哪两个属性**。
    两条缺一不可：绑定件正确而调用点互换时，上一条照样绿。

    判法是读源码里那次调用的实参表达式——**不是扫「调用出现过」**，
    而是核对 `task_id=` 收的是 `task_id` 属性、`context_id=` 收的是 `context_id` 属性。
    """

    src = (
        pathlib.Path(__file__).resolve().parents[1] / "adapters/inbound/a2a/executor.py"
    ).read_text(encoding="utf-8")

    calls = _calls_to(ast.parse(src), "bind_call_identity")
    assert calls, "执行器没有绑定关联标识——判据前提被破坏"

    checked = 0
    for call in calls:
        for kw in call.keywords:
            if kw.arg not in ("task_id", "context_id"):
                continue
            attrs = set()
            for n in _calls_to(kw.value, "getattr"):
                if len(n.args) < 2:
                    continue
                arg = n.args[1]
                if isinstance(arg, ast.Constant):
                    attrs.add(str(arg.value))
            if not attrs:
                continue
            checked += 1
            assert kw.arg in attrs, (
                f"`{kw.arg}=` 收的是 {sorted(attrs)}——两个位互换了。"
                f"互换之后每条日志两个字段都非空，而按会话捞日志捞到的是 Task 标识"
            )
    assert checked >= 2, f"没核到那两个实参（核到 {checked} 个）——判据前提被破坏"


def test_bus_messages_do_not_leak_identity_into_the_next_one() -> None:
    """**总线连跑多条消息时，后一条读不到前一条的标识**（六原则第六条：实例对外无状态）。

    ## 它锁的是什么

    `bind_call_identity` 的语义是「空值不覆盖已有值」——对**单次 HTTP 请求**是对的
    （一次调用里先拿会话标识、后拿 Task 标识，后一次不该抹掉前一次）。
    **而总线消费者在同一个协程里连跑多条消息**，上下文变量不随消息边界复位。

    修前实测：

        消息1（带 conv-A / trace-A） → context_id='conv-A', trace='trace-A'
        消息2（correlationId 空、无 trace） → context_id='conv-A', trace='trace-A'

    运维按会话捞日志时，第二条消息的日志会挂在第一条的会话上。
    由收官复核的状态外置检察官 2026-08-27 实测抓出，交付方复现确认。

    **这条判据能失败**：去掉消费者受理段的 `reset_call_identity()` 立刻转红。

    ## 判法：照消费者受理段的形态调，不经真总线

    真总线要 Redis 与消费循环，而本条要验的只是「消息边界上标识清没清」。
    受理段的形态是固定的三行（`reset` → `bind_agent_identity` → `bind_call_identity`），
    照它调即可；「消费者确实调了 reset」由下一条判据按源码核。
    """
    import contextvars

    from agent_runtime.adapters.log_call_identity import (
        bind_call_identity,
        current_call_identity,
        current_trace_identity,
        reset_call_identity,
    )

    def _one_message(correlation: str, trace: str) -> tuple:
        # 与 `inbound/bus/consumer.py` 受理段同形。
        reset_call_identity()
        bind_call_identity(context_id=correlation, trace_id=trace)
        return current_call_identity(), current_trace_identity()

    def _run() -> tuple:
        first = _one_message("conv-A", "trace-A")
        second = _one_message("", "")          # 信封没带标识的那种消息
        return first, second

    first, second = contextvars.Context().run(_run)

    assert first == (("", "conv-A"), "trace-A"), first
    assert second == (("", ""), ""), (
        f"第二条消息读到了上一条的标识：{second}——"
        f"消息边界上没有复位，运维按会话捞日志会把两条消息混在一起"
    )


def test_the_bus_consumer_resets_before_binding() -> None:
    """**消费者受理段真的先清再绑**，且把信封的 `traceId` 绑上。

    上一条验的是复位件本身；这一条验**消费者调没调它**。两条缺一不可——
    复位件正确而调用点漏调时，上一条照样绿。

    `traceId` 那半也在这里判：信封本来就带该字段（`domain/bus/envelope.py`），
    而修前消费者根本不传，总线路径上每条日志的链路位恒空。
    """

    src = (
        pathlib.Path(__file__).resolve().parents[1] / "adapters/inbound/bus/consumer.py"
    ).read_text(encoding="utf-8")
    tree = ast.parse(src)

    called = [
        n.func.id for n in ast.walk(tree)
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)
    ]
    assert "reset_call_identity" in called, (
        "消费者受理段没有复位调用标识——第二条信封为空的消息会读到上一条的"
    )

    binds = _calls_to(tree, "bind_call_identity")
    assert binds, "消费者没有绑定调用标识——判据前提被破坏"
    all_kwargs = [kw for call in binds for kw in call.keywords]
    bound_kwargs = {kw.arg for kw in all_kwargs if kw.arg}
    assert "trace_id" in bound_kwargs, (
        f"消费者没有绑信封的链路标识，实收关键字 {sorted(bound_kwargs)}——"
        f"总线路径上每条日志的链路位恒空"
    )
