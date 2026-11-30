# coding: utf-8

"""远端编排**能不能被部署方打开**，以及异步装配与同步组合根的接缝。

## 这一组补的是哪个盲区

FEAT-004 的机件与判据都在，而特性审计给出的有效覆盖是 0/11——扣在
**配置到生效两端都断**：配置根没有声明端点的地方；参考宿主不构造批次执行器。
既有判据测的是执行器、调用器、目录各自的行为，**没有一条问过
「部署方写一份配置之后，这条链路会不会真的接起来」**。

第三处断点是一条结构性接缝：装配点必须异步（启动期逐个端点拉卡片，
是网络往返），而组合根是同步的（构造期就要求执行器就位）。
本组把「同步构件 + 异步初始化钩子」这个形态钉住，
并钉住**没挂钩子时必须报可诊断的错**——静默退化的表现是「远端一直不可达」，
那会把排查方向指向网络。
"""
from __future__ import annotations

import asyncio
import dataclasses

import pytest

from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import (
    A2AConfig,
    RemoteEndpointConfig,
    RemoteInvocationConfig,
    RuntimeConfig,
)
from agent_runtime.bootstrap.remote_wiring import (
    RemoteWiringNotInitialized,
    _DeferredRemoteCaller,
    build_remote_batch_runner_with_init,
)


class _FakeStore:
    async def get(self, *_a, **_k):
        return None

    async def save(self, *_a, **_k):
        return None

    async def delete(self, *_a, **_k):  # noqa: ANN002, ANN003, ANN201
        return None


def _task_factory():
    return object()


def _with_endpoints(*endpoints) -> RuntimeConfig:
    ri = RemoteInvocationConfig(endpoints=tuple(endpoints))
    return dataclasses.replace(RuntimeConfig(), a2a=A2AConfig(remote_invocation=ri))


def test_a_deployer_can_declare_endpoints_in_a_config_file(tmp_path) -> None:
    """配置文件里声明的端点清单真的会被解析成序列。

    怎样才会失败：配置根里没有 `endpoints` 这一项（改动之前就是这样）即红——
    那时部署方**没有任何地方**可以声明远端端点。
    """
    path = tmp_path / "runtime.yaml"
    path.write_text("""
openjiuwen:
  service:
    a2a:
      remote_invocation:
        endpoints:
          - agent_id: analyst
            url: http://127.0.0.1:19001
            timeout_s: 60
          - agent_id: writer
            url: http://127.0.0.1:19002
""", encoding="utf-8")
    cfg = ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))
    eps = cfg.a2a.remote_invocation.endpoints
    assert [e.agent_id for e in eps] == ["analyst", "writer"]
    assert eps[0].timeout_s == pytest.approx(60.0)
    # 没写超时的那条取详设 §6.2 的存量默认值 1800，不是 0、也不是上游值。
    assert eps[1].timeout_s == pytest.approx(1800.0)


def test_no_endpoints_means_nothing_is_constructed() -> None:
    """不配端点时**不构造**，而不是造一个空目录的执行器。

    造一个空的会把「未装配即报错」变成「装配了但永远查不到目标」——
    前者一眼能看出是装配问题，后者会让人去查网络（详设 §3.4.6 第三条硬约束）。

    怎样才会失败：无条件构造即红。
    """
    runner, init = build_remote_batch_runner_with_init(
        RuntimeConfig(), httpx_client=object(),
        task_store=_FakeStore(), task_factory=_task_factory,
    )
    assert runner is None and init is None


def test_the_runner_is_available_synchronously_and_the_hook_is_separate() -> None:
    """配了端点时，构件**同步就拿得到**，异步的那一半单独交出来。

    这正是接缝所在：组合根在构造期就要求执行器就位，而拉卡片是网络往返。
    两样一起返回，宿主把第二样挂进 `init_hooks`。

    怎样才会失败：把整个装配做成 async（构造期拿不到构件）即红。
    """
    cfg = _with_endpoints(RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"))
    runner, init = build_remote_batch_runner_with_init(
        cfg, httpx_client=object(), task_store=_FakeStore(), task_factory=_task_factory,
    )
    assert runner is not None, "构件必须在同步路径上就拿得到"
    assert init is not None and asyncio.iscoroutinefunction(init), "初始化那一半必须是异步钩子"


def test_calling_before_the_hook_ran_says_the_hook_was_not_hung() -> None:
    """钩子没跑就发生委派时，报的错要**指向装配**，不是指向网络。

    没挂钩子的静默表现是「远端一直不可达」——那会让人去查网络、查端点、查证书，
    而真正的原因是宿主漏挂了一行（详设 §3.4.6 第一条硬约束）。

    怎样才会失败：占位件静默返回空流即红。
    """
    deferred = _DeferredRemoteCaller()
    assert deferred.bound is False
    with pytest.raises(RemoteWiringNotInitialized) as exc:
        deferred.call("analyst", "hi")
    assert "init_hooks" in str(exc.value), "错误信息里必须点名宿主该挂哪里"


def test_after_the_hook_binds_calls_go_through() -> None:
    """钩子跑完之后，调用如常穿到真正的协调件上。

    怎样才会失败：回填之后仍然抛、或仍然走占位分支即红。
    """
    class _Real:
        def __init__(self):
            self.seen = []

        def call(self, agent_id, message, **kw):
            self.seen.append((agent_id, message, kw))
            return "stream"

    deferred = _DeferredRemoteCaller()
    real = _Real()
    deferred.bind(real)
    assert deferred.bound is True
    assert deferred.call("analyst", "hi", context_id="c1") == "stream"
    assert real.seen == [("analyst", "hi", {"context_id": "c1"})]


def test_the_reference_host_builds_nothing_when_no_endpoints_are_configured() -> None:
    """参考宿主在不配端点时**一件都不造**，行为与改动之前逐字一致。

    这一条守的是对外兼容：远端编排是按配置打开的能力，
    没配的部署不该因为这次改动多出任何构造动作。

    怎样才会失败：宿主无条件构造即红。
    """
    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    runner, init, close = _build_remote_orchestration(RuntimeConfig(), _FakeStore(), None)
    assert runner is None and init is None and close is None


# ── 寻址来源：权威 2026-09-09 新增的 MUST ──────────────────────────────────
# 「runtime 接入下游 A2A Agent 的目标寻址支持两种来源：基于配置的静态 agent card
# list，或经 FEAT-015 DiscoverAgentCards 动态拉取」，并要求「必须提供配置项控制
# 静态/动态发现两种方式」。**动态那一半本版未实现**，这几条守的是
# 「未实现要拒跑，不要静默按静态走」——静默退化的表现是「配了动态发现却只连得上
# 配置里那几个」，部署方会以为发现在工作。


def test_the_addressing_source_defaults_to_static() -> None:
    """不配寻址来源时按静态走，行为与这一项引入前逐字一致。

    怎样才会失败：把默认改成 dynamic（那会让既有部署直接拒跑）即红。
    """
    assert RemoteInvocationConfig().discovery == "static"


def test_dynamic_discovery_refuses_instead_of_falling_back_to_static() -> None:
    """配了动态发现时**拒跑**，不静默按静态走。

    怎样才会失败：忽略这一项、照静态跑即红。那种形态下部署方拿到的是
    一个「看起来配好了」的运行时，而它只连得上配置里那几个端点。
    """
    cfg = dataclasses.replace(
        RuntimeConfig(),
        a2a=A2AConfig(remote_invocation=RemoteInvocationConfig(
            discovery="dynamic",
            endpoints=(RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"),),
        )),
    )
    with pytest.raises(NotImplementedError) as exc:
        build_remote_batch_runner_with_init(
            cfg, httpx_client=object(), task_store=_FakeStore(), task_factory=_task_factory,
        )
    assert "static" in str(exc.value), "错误信息里要给出可行的走法"


def test_placeholder_endpoints_are_not_treated_as_duplicates() -> None:
    """名称与地址都空的占位项不算重名，多留几行也照常接受。

    配置文件里留空占位是常见形态（内容被注释掉、或模板留白）。把它们当成
    「都叫空字符串」而拒绝启动，等于因为一行留白拒绝整个部署；这两项本就由
    端点那层的成对性校验管（只填一半才报错）。

    怎样才会失败：去掉查重里那道跳过、让空名称也进集合即红——
    第二个占位项会被判成重名。
    """
    cfg = RemoteInvocationConfig(endpoints=(
        RemoteEndpointConfig(),
        RemoteEndpointConfig(),
        RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"),
    ))
    assert len(cfg.endpoints) == 3, "占位项不该被查重吃掉"


def test_two_endpoints_with_the_same_name_are_refused() -> None:
    """清单里两项同名当场拒绝，不静默覆盖。

    名称是本地目录键：同名的第二项会在建目录时盖掉第一项，而覆盖不报错。
    部署方看到的是「配了三个端点，只有两个调得到」，被吃掉的那个既不在日志里
    也不在错误里——**静默覆盖比拒绝启动难查得多**。

    期望值来源：社区评审 2026-09-18 在本 MR 上点名这一项
    （「重复 agent_id 都会被接受……目录键被覆盖」）。

    怎样才会失败：去掉那道查重、让后一项覆盖前一项即红。
    """
    with pytest.raises(ValueError) as exc:
        RemoteInvocationConfig(endpoints=(
            RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"),
            RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19002"),
        ))
    assert "analyst" in str(exc.value), "报错要点名是哪个名称重了，否则部署方得自己找"


def test_endpoints_with_distinct_names_are_accepted() -> None:
    """不同名的多项照常接受——查重不能误伤正常清单。

    怎样才会失败：把查重写成「多于一项就拒」即红。
    """
    cfg = RemoteInvocationConfig(endpoints=(
        RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"),
        RemoteEndpointConfig(agent_id="planner", url="http://127.0.0.1:19002"),
    ))
    assert len(cfg.endpoints) == 2


def test_an_unknown_addressing_source_is_refused_too() -> None:
    """既不是 static 也不是 dynamic 的值同样拒跑，不给默认。

    给默认会让错配（拼写错、旧值）静默地按静态跑。

    怎样才会失败：把未知值当 static 处理即红。
    """
    cfg = dataclasses.replace(
        RuntimeConfig(),
        a2a=A2AConfig(remote_invocation=RemoteInvocationConfig(
            discovery="staitc",
            endpoints=(RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"),),
        )),
    )
    with pytest.raises(ValueError):
        build_remote_batch_runner_with_init(
            cfg, httpx_client=object(), task_store=_FakeStore(), task_factory=_task_factory,
        )


# ── 部署方看得到的那一层：参考宿主 ──────────────────────────────────
# 下面三条守的是**宿主入口与装配函数给出同一个结果**。
# 社区评审 2026-09-18 指出：正文声称「配成 dynamic 时装配期拒跑并给出可诊断信息」，
# 而部署方经宿主进来时看到的是静默不装——宿主自己先判了「没配端点就不装」，
# 位置排在拒跑规则之前。此前的判据全部打在装配函数上，宿主级只有一条，
# 而它只覆盖「静态 + 空端点」这个两层恰好一致的情形。


def _host_config(discovery: str, *, with_endpoint: bool = True):
    """宿主入口要的配置：寻址来源可换，端点默认写一条。"""
    endpoints = (
        (RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:19001"),)
        if with_endpoint else ()
    )
    return dataclasses.replace(
        RuntimeConfig(),
        a2a=A2AConfig(remote_invocation=RemoteInvocationConfig(
            discovery=discovery, endpoints=endpoints,
        )),
    )


def test_the_reference_host_refuses_dynamic_discovery_instead_of_building_nothing() -> None:
    """配成动态发现时，**宿主入口**同样拒跑，而不是静默返回两个空。

    **端点故意不写**：这正是逃逸的那个组合。装配函数先判寻址来源，宿主先判端点，
    于是同一份配置在两条路径上结果相反——部署方拿到的是「什么都没装」，
    而正文声称的是「装配期拒跑并给出可诊断信息」。

    怎样才会失败：把宿主里的取值校验挪回端点判断之后即红。
    """
    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    with pytest.raises(NotImplementedError) as exc:
        _build_remote_orchestration(
            _host_config("dynamic", with_endpoint=False), _FakeStore(), None,
        )
    assert "static" in str(exc.value), "错误信息里要给出可行的走法"


def test_the_reference_host_refuses_an_unknown_addressing_source_as_well() -> None:
    """拼错的寻址取值在宿主入口上同样拒跑。

    **这一支社区评审没有提**，是复现时补查出来的同类——只按评审给的那个点修，
    会把它留在原地。

    怎样才会失败：宿主吞掉取值错误、返回空即红。
    """
    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    with pytest.raises(ValueError):
        _build_remote_orchestration(
            _host_config("staitc", with_endpoint=False), _FakeStore(), None,
        )


def test_the_host_hands_out_a_close_path_for_the_client_it_opened(monkeypatch) -> None:
    """宿主开的 HTTP 客户端必须带着关闭路径交出来，且那条路径真的关得掉。

    此前文档串写着「生命周期归本宿主」，而宿主一个关停钩子都没交出去，
    连接到进程退出都不会被主动关闭。**注释声称了所有权，代码没兑现。**

    怎样才会失败：不交出关停钩子，或交出的钩子没真调客户端的关闭方法，两者都红。
    """
    import httpx  # noqa: PLC0415

    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    opened: list = []
    real_cls = httpx.AsyncClient

    class _Recording(real_cls):  # type: ignore[misc,valid-type]
        def __init__(self, *args, **kwargs) -> None:
            super().__init__(*args, **kwargs)
            opened.append(self)

    monkeypatch.setattr(httpx, "AsyncClient", _Recording)
    runner, init, close = _build_remote_orchestration(_host_config("static"), _FakeStore(), None)
    assert runner is not None and init is not None
    assert close is not None, "开了客户端就要把关闭路径一起交出来"
    assert opened and not opened[0].is_closed, "装配完时客户端应当还开着"
    asyncio.run(close())
    assert opened[0].is_closed, "关停钩子必须真的关掉宿主自己开的那个客户端"


# ── 新增对外配置项的输入校验 ────────────────────────────────────────
# 社区评审 2026-09-18 的第三条：新增的对外配置项没有任何输入校验。
# 整个运行期配置模块此前都没有校验，那是存量通例；但新增对外配置项时照抄这个通例，
# 等于把一类可诊断的失败推迟成运行期的怪现象。


def test_an_endpoint_written_only_half_way_is_refused() -> None:
    """只写名称不写地址（或反过来）当场判错，不留到第一次委派。

    怎样才会失败：接受半条端点即红——那条目录项永远选不中，
    而失败会以「连不上」的形态出现在第一次委派时，排查方向指向网络。
    """
    with pytest.raises(ValueError):
        RemoteEndpointConfig(agent_id="analyst")
    with pytest.raises(ValueError):
        RemoteEndpointConfig(url="http://127.0.0.1:19001")


def test_a_non_positive_timeout_is_refused() -> None:
    """超时秒数必须为正数。

    怎样才会失败：接受 0 或负数即红——每一次下游调用会立即超时，
    而那个表现与「远端不可达」在日志上分不出来。
    """
    for bad in (0, -1.5):
        with pytest.raises(ValueError):
            RemoteEndpointConfig(
                agent_id="analyst", url="http://127.0.0.1:19001", timeout_s=bad,
            )


def test_an_empty_forward_key_is_refused() -> None:
    """受控转发白名单里不许出现空键。

    怎样才会失败：接受空键即红——它匹配不到任何入站键，写它多半是配置写漏了。
    """
    with pytest.raises(ValueError):
        RemoteEndpointConfig(
            agent_id="analyst", url="http://127.0.0.1:19001",
            forward_metadata_keys=("", "tenant"),
        )


def test_the_all_default_endpoint_stays_constructible() -> None:
    """全默认的实例仍然合法——它表达的是「这一段没配」。

    **反向保护**：校验若把默认实例也拒了，配置加载器与既有判据会当场崩，
    而那种红看起来像是本次改动引入的回归。

    怎样才会失败：给校验加上「名称不得为空」这类无条件要求即红。
    """
    assert RemoteEndpointConfig().agent_id == ""
    assert RemoteInvocationConfig().endpoints == ()


def test_awaiting_the_init_hook_completes_even_when_no_endpoint_answers() -> None:
    """初始化钩子被 await 之后照常完成——**端点一个都拉不到卡片也不整体抛错**。

    详设 §3.4.6 第二条硬约束：端点全部拉不到卡片时构件仍然存在、逐个目标降级。
    整体不构造会把「一个端点配错」放大成「远端能力整体消失」，
    而那两种故障的排查路径完全不同。

    **端点指向本机 1 号端口**：不会有人监听，连接当场被拒，所以这条判据不依赖网络；
    也刻意避开回归用的容器端口段（那些在 18090 以上），免得它随别人跑不跑回归而飘。

    怎样才会失败：钩子里拉不到卡片时让异常冒出去即红。
    """
    import httpx  # noqa: PLC0415

    cfg = dataclasses.replace(
        RuntimeConfig(),
        a2a=A2AConfig(remote_invocation=RemoteInvocationConfig(
            endpoints=(RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:1"),),
        )),
    )
    client = httpx.AsyncClient()
    try:
        runner, init = build_remote_batch_runner_with_init(
            cfg, httpx_client=client, task_store=_FakeStore(), task_factory=_task_factory,
        )
        assert runner is not None and init is not None
        asyncio.run(init())
    finally:
        asyncio.run(client.aclose())


def test_the_host_builds_nothing_when_the_http_client_library_is_missing(monkeypatch) -> None:
    """装不上 HTTP 客户端库时，宿主不装远端编排，交出三个空。

    这一支此前没有任何判据碰过。**它不是不可测**：把该模块在模块表里置空，
    函数里那句延迟 import 就会当场抛导入错误（本解释器上实测如此）。

    怎样才会失败：去掉这一支、让导入错误冒出去即红——那样部署方会在启动期
    拿到一个与配置无关的导入错误，而配置里明明只是声明了远端端点。
    """
    import sys  # noqa: PLC0415

    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    monkeypatch.setitem(sys.modules, "httpx", None)
    runner, init, close = _build_remote_orchestration(_host_config("static"), _FakeStore(), None)
    assert runner is None and init is None and close is None


# ── 全占位的端点清单等于「没配」 ────────────────────────────────────
# 社区评审 2026-09-18 的第三条建议引出的边界，2026-09-20 实测复现后补这一组。
# 复现读数：端点清单写成 `(RemoteEndpointConfig(),)`——一条既没名称也没地址的
# 默认条目——装配层照样装出批次执行器并开了 HTTP 客户端，而目录里那唯一一项的
# 键与地址都是空串，永远选不中。


def test_an_all_placeholder_endpoint_list_counts_as_not_configured() -> None:
    """一条全默认的端点条目表达的是「这一段没配」，装配层不得当成「配了一个」。

    配置类自己的说明写着 `RemoteEndpointConfig()` 是「这一段没配」；而判「配没配」
    的地方若只看元组长度，同一个对象就在配置层是「没配」、在装配层是「配了一个」，
    两处决定互相打架。后果正是详设 §3.4.6 第三条硬约束点名要防的那种——
    **装配了但永远查不到目标**，它与「未装配即报错」的排查路径完全不同。

    怎样才会失败：把逐条过滤去掉、退回只看元组长度即红。
    """
    runner, init = build_remote_batch_runner_with_init(
        _with_endpoints(RemoteEndpointConfig()),
        httpx_client=object(),
        task_store=_FakeStore(),
        task_factory=_task_factory,
    )
    assert runner is None and init is None


def test_resolution_returns_only_the_endpoints_that_were_actually_written() -> None:
    """解析结果里只剩真写了的那些端点，占位条目不出现在清单里。

    **与上一条不是重复**：上一条判「全是占位时不装」，这一条判「混着写时滤得准」。
    只判前者时，把过滤写成「整张清单只要有占位就当没配」也能变绿。

    怎样才会失败：不过滤即红（清单里会多出一条空名条目）。
    """
    from agent_runtime.bootstrap.remote_wiring import (  # noqa: PLC0415
        resolve_remote_invocation,
    )

    _discovery, endpoints = resolve_remote_invocation(_with_endpoints(
        RemoteEndpointConfig(),
        RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:1"),
    ))
    assert tuple(e.agent_id for e in endpoints) == ("analyst",)


def test_a_real_endpoint_beside_a_placeholder_still_gets_wired() -> None:
    """占位条目旁边有一条真端点时照装不误——过滤不得把整张清单否掉。

    **反向保护**：把过滤写成「清单里只要有占位条目就当没配」，上面两条里的第一条
    照样绿，而那会让一份写了三条、其中一条留空的配置整体失效——
    部署方看到的是「远端能力整体消失」，而他只是有一段没填。

    怎样才会失败：把逐条过滤改成整张否掉即红。
    """
    import httpx  # noqa: PLC0415

    client = httpx.AsyncClient()
    try:
        runner, init = build_remote_batch_runner_with_init(
            _with_endpoints(
                RemoteEndpointConfig(),
                RemoteEndpointConfig(agent_id="analyst", url="http://127.0.0.1:1"),
            ),
            httpx_client=client,
            task_store=_FakeStore(),
            task_factory=_task_factory,
        )
        assert runner is not None and init is not None
    finally:
        asyncio.run(client.aclose())


def test_the_reference_host_opens_no_client_for_an_all_placeholder_list(monkeypatch) -> None:
    """宿主对全占位清单同样什么都不装，**且一个 HTTP 客户端都不开**。

    只判返回三个空不够：这条缺陷真正的代价是那个被开出来、又永远用不上的连接池。
    故本条直接数客户端构造次数，不看返回值。

    怎样才会失败：把过滤去掉即红——宿主会实打实开出一个客户端来。
    """
    import httpx  # noqa: PLC0415

    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    opened: list = []
    real_cls = httpx.AsyncClient

    class _Recording(real_cls):  # type: ignore[misc,valid-type]
        def __init__(self, *args, **kwargs) -> None:
            super().__init__(*args, **kwargs)
            opened.append(self)

    monkeypatch.setattr(httpx, "AsyncClient", _Recording)
    cfg = dataclasses.replace(
        RuntimeConfig(),
        a2a=A2AConfig(remote_invocation=RemoteInvocationConfig(
            endpoints=(RemoteEndpointConfig(),),
        )),
    )
    runner, init, close = _build_remote_orchestration(cfg, _FakeStore(), None)
    assert (runner, init, close) == (None, None, None)
    assert not opened, f"全占位清单不该让宿主开出 HTTP 客户端，实际开了 {len(opened)} 个"


# ── 装配半途失败时，宿主开的客户端要还回去 ──────────────────────────
# 2026-09-20 实测复现：令装配函数抛错，已建出客户端 1 个、已关闭 0 个。
# 异常传出去是对的，带着一个没人关的连接池传出去不是。


def _raise_on_build(monkeypatch, exc: BaseException) -> list:
    """让装配函数抛错，并把宿主开出来的客户端记下来。返回那个记录表。"""
    import httpx  # noqa: PLC0415

    from agent_runtime.bootstrap import remote_wiring  # noqa: PLC0415

    opened: list = []
    real_cls = httpx.AsyncClient

    class _Recording(real_cls):  # type: ignore[misc,valid-type]
        def __init__(self, *args, **kwargs) -> None:
            super().__init__(*args, **kwargs)
            opened.append(self)

    def _boom(*_a, **_k):
        raise exc

    monkeypatch.setattr(httpx, "AsyncClient", _Recording)
    monkeypatch.setattr(remote_wiring, "build_remote_batch_runner_with_init", _boom)
    return opened


def test_the_host_returns_the_client_it_opened_when_assembly_fails(monkeypatch) -> None:
    """装配半途抛错时，宿主把自己刚开的客户端还回去，异常照常传出。

    装配层会在装配期拒收对外视图包装的存储，那是刻意的当场失败；但此前那种失败会把
    刚开的客户端一起丢下，没有任何关闭路径走到。

    **两件都要判**：关掉了，以及异常仍然传得出去。只判前者时，把异常吞掉改成返回三个空
    同样能变绿，而那会把一个可诊断的装配错误变成「看起来没配远端」。

    怎样才会失败：去掉那一层 try 即红；把 `raise` 吞掉也红。
    """
    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    opened = _raise_on_build(monkeypatch, RuntimeError("装配期拒收（模拟）"))
    with pytest.raises(RuntimeError):
        _build_remote_orchestration(_host_config("static"), _FakeStore(), None)
    assert opened, "宿主一个客户端都没开，本条无从判起"
    assert all(c.is_closed for c in opened), (
        f"装配失败后客户端没被关：开了 {len(opened)} 个、关了 "
        f"{sum(1 for c in opened if c.is_closed)} 个")


def test_the_client_is_returned_even_when_assembly_fails_inside_a_running_loop(
    monkeypatch,
) -> None:
    """已经在事件循环里装配、且装配抛错时，客户端同样被还回去。

    **这一支单独判**：组合根是同步的，而关闭是协程，所以归还分两支写——
    没有在跑的循环时自己起一个，已经在循环里时交给循环。上一条只走到第一支。
    只写第一支时，这一条会以 `asyncio.run() cannot be called from a running event loop`
    变红，**而那个错误会盖掉真正的装配错误**，把可诊断的失败换成看不懂的失败。

    怎样才会失败：把分支判断去掉、无条件 `asyncio.run` 即红。
    """
    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    opened = _raise_on_build(monkeypatch, RuntimeError("装配期拒收（模拟）"))

    async def _scenario() -> None:
        with pytest.raises(RuntimeError):
            _build_remote_orchestration(_host_config("static"), _FakeStore(), None)
        # 交给循环的那个关闭任务要有机会跑完，否则这里读到的必然是「还没关」
        await asyncio.sleep(0.05)

    asyncio.run(_scenario())
    assert opened, "宿主一个客户端都没开，本条无从判起"
    assert all(c.is_closed for c in opened), (
        f"在事件循环里装配失败后客户端没被关：开了 {len(opened)} 个、关了 "
        f"{sum(1 for c in opened if c.is_closed)} 个")


def test_the_southbound_probe_returns_the_client_it_opened(monkeypatch) -> None:
    """南向探针跑完，把它自己建的那个客户端关掉。

    **为什么连探针也判**：它与宿主装配那处属同一类。2026-09-20 全仓扫过一遍
    （275 个生产文件为分母），这一类共 3 处。探针是一次性进程、退出即回收，
    实际代价接近零；判它的理由不是它危险，而是**这一类要整体清零**——
    留一处红，为这一类新立的门禁在本仓开局就是红的，而恒红的门禁人人学会跳过。

    怎样才会失败：去掉探针里那段 `finally` 即红。
    """
    from agent_runtime.adapters.outbound.versatile.client import (  # noqa: PLC0415
        VersatileClient,
    )
    from deploy import southbound_probe  # noqa: PLC0415

    closed: list = []
    real_aclose = VersatileClient.aclose

    async def _recording(self) -> None:
        closed.append(self)
        await real_aclose(self)

    monkeypatch.setattr(VersatileClient, "aclose", _recording)
    asyncio.run(southbound_probe.drive_once())
    assert closed, "探针建的客户端一次都没被关——它自己的 stream() 明写着关闭归调用方"


# ── 参考宿主远端调用客户端的读超时：不得先于端点调用超时触发 ─────────────────────────


def test_the_reference_host_read_timeout_never_fires_before_an_endpoint_call_timeout(monkeypatch) -> None:
    """宿主开的远端调用客户端：远端调用请求的读超时不得短于任何一个端点的调用超时，卡片拉取照旧。

    期望值来源：应答头之前的读超时属可重发的传输故障（上游 `A2ARemoteAgentClient.isRetryableTransportFailure`），
    读超时短于调用超时时，一个只是慢的健康远端会被原样投递 4 次、执行 4 次；上游协议库客户端
    （a2a-java `JdkA2AHttpClient`）请求上不设超时，慢远端只由端点调用超时（权威 L2 `Feat-Func-004`
    「endpoint timeout 形成 `REMOTE_TIMEOUT`」）收束；上游的卡片发现走另一个客户端。两个端点的调用超时手写为
    30 与 120 秒；远端调用在 JSON-RPC 下全是 POST，卡片拉取是 GET，后者的读超时是 httpx 默认的 5 秒。
    读的是客户端真正发出的请求上生效的超时（请求钩子跑过之后），不是客户端的默认值。

    怎样才会失败：宿主退回 `httpx.AsyncClient()` 的默认超时（远端调用读 5 秒）即红；整个客户端一并放宽、
    卡片拉取跟着等到调用超时也红。
    """
    import httpx  # noqa: PLC0415

    from deploy.host_app import _build_remote_orchestration  # noqa: PLC0415

    opened: list = []
    real_cls = httpx.AsyncClient

    class _Recording(real_cls):  # type: ignore[misc,valid-type]
        def __init__(self, *args, **kwargs) -> None:
            super().__init__(*args, **kwargs)
            opened.append(self)

    monkeypatch.setattr(httpx, "AsyncClient", _Recording)
    cfg = dataclasses.replace(
        RuntimeConfig(),
        a2a=A2AConfig(remote_invocation=RemoteInvocationConfig(endpoints=(
            RemoteEndpointConfig(agent_id="fast", url="http://127.0.0.1:19001", timeout_s=30.0),
            RemoteEndpointConfig(agent_id="slow", url="http://127.0.0.1:19002", timeout_s=120.0),
        ))),
    )
    runner, init, close = _build_remote_orchestration(cfg, _FakeStore(), None)

    async def read_timeout_of(method: str) -> float | None:
        request = opened[0].build_request(method, "http://127.0.0.1:19002/a2a/")
        for hook in opened[0].event_hooks["request"]:
            await hook(request)
        return request.extensions["timeout"]["read"]

    try:
        assert runner is not None and init is not None and len(opened) == 1
        invocation, card = asyncio.run(read_timeout_of("POST")), asyncio.run(read_timeout_of("GET"))
        assert invocation is None or invocation >= 120.0, (
            f"远端调用的读超时 {invocation} 秒短于端点调用超时 120 秒，慢远端会被重发"
        )
        assert card == 5.0, f"卡片拉取的读超时应照旧是 httpx 默认的 5 秒，实为 {card}"
    finally:
        asyncio.run(close())
