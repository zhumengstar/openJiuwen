# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""装配期契约校验的强度（独立验证抓出的三处）。

## 为什么单独立一组

这三条锁的不是「校验有没有跑」，而是**校验拦不拦得住真正会出事的形态**。
独立验证实测出：校验对「显式继承端口的实现」完全失效，而端口文档正推荐显式继承——
校验强度与实现方式负相关，按文档写的人被放过。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.bootstrap.contract_check import ContractViolation, require
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.callback import CallbackBackfiller
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.session import SessionRequestStore

_PORTS = [AgentHandler, RuntimeRedisClient, SessionRequestStore, CallbackBackfiller]


@pytest.mark.parametrize("protocol", _PORTS, ids=lambda p: p.__name__)
def test_empty_subclass_of_port_is_rejected(protocol) -> None:
    """继承端口但不实现任何方法的空壳，**装配期被拒**。

    协议的方法体是省略号，继承者会拿到一个**返回空且不报错**的实现——
    成员检查恒真，而调用它什么也不做。实测的四种病症全部由此而来：
    请求成功返回但会话上下文没写、回调一律判重复、启动钩子从未被调用。

    **这条判据能失败**：校验改回用成员存在性即转红（四个端口都会）。
    """
    empty = type("Empty", (protocol,), {})()
    with pytest.raises(ContractViolation) as caught:
        require(empty, protocol, param="probe")
    assert "继承来的省略号方法体" in str(caught.value), (
        "错误信息须说清「看似存在实为继承」，否则集成方会去查一个存在的方法"
    )


def test_duck_typed_and_explicit_subclass_both_pass() -> None:
    """两种正当写法都放行：鸭型实现、显式继承并真的实现。

    **反面判据，不可省**：只验「空壳被拒」的话，一个拒绝一切的校验同样能通过。
    """
    class _Duck:
        """鸭型实现：不继承端口，但方法面与签名都对得上。

        **签名要真的对得上**：校验除了「成员是不是自己提供的」，还比位置参数个数、
        关键字参数名、是不是协程——用 lambda 凑数会被拦下，那是对的。
        """

        agent_id = "x"
        priority = 0

        @staticmethod
        def is_healthy() -> bool:
            return True

        @staticmethod
        async def stream_query(request):  # noqa: ANN001,ANN201
            yield None

        @staticmethod
        async def query(request):  # noqa: ANN001,ANN201
            return None

        @staticmethod
        async def start() -> None:
            ...

        @staticmethod
        async def stop() -> None:
            ...

        @staticmethod
        async def clear_session(conversation_id: str) -> None:
            ...

    class _Sub(_Duck, AgentHandler):  # type: ignore[misc]
        """显式继承端口并真的实现——端口文档推荐的写法，同样要放行。

        **继承顺序有讲究**：端口写在后面。写在前面时，它的省略号方法体会排在
        实现之前被解析到，校验随即判成「实为继承来的空实现」——那个判定是对的，
        因为那时调用到的确实是空实现。
        """

    require(_Duck(), AgentHandler, param="p")
    require(_Sub(), AgentHandler, param="p")


def test_customer_adapter_forwards_close_to_component() -> None:
    """集成方适配件把释放**真的透传**给它包的组件。

    它继承缓存端口。此前不定义释放方法，于是继承到省略号方法体——释放调用落进去、
    返回空、不报错，**底层连接一次也不会被关且零信号**。实测确证过组件的关闭标志为假。

    **这条判据能失败**：删掉适配件的释放方法即转红（继承来的空实现顶上，标志不再置真）。
    """
    from agent_runtime.adapters.outbound.cache_redis.customer import (
        CustomerRuntimeRedisClient,
    )
    from agent_runtime.adapters.outbound.cache_redis.resilient import (
        ResilientRuntimeRedisClient,
    )

    class _Component:
        def __init__(self) -> None:
            self.closed = False

        async def aclose(self) -> None:
            self.closed = True

    component = _Component()
    wrapped = ResilientRuntimeRedisClient(CustomerRuntimeRedisClient(component))
    asyncio.run(wrapped.aclose())
    assert component.closed is True, "释放没有穿透到集成方组件——底层连接不会被关"


class _Caller:
    @staticmethod
    def call(
        agent_id,
        message,
        *,
        context_id="",
        metadata=None,  # noqa: ANN001,ANN201
        session_context=None,
        on_remote_task_id=None,  # noqa: ANN001
        cancel_signal=None,
        **_rail_kw,
    ):
        async def _g():
            return
            yield

        return _g()


def test_remote_wiring_refuses_outward_view_as_task_store() -> None:
    """远端装配**拒收对外视图**作为任务存储。

    批次协调与级联清理必须读得到影子任务，而对外视图的职责正是拒绝它们。
    传错时的现象是「读影子抛不支持 → 被吞 → 认领恒假」，对外无任何错误信号——
    独立验证黑盒实测确证过。装配期拒收把它变成一个当场可见的失败。

    **这条判据能失败**：去掉装配处的拒收即转红。
    """
    pytest.importorskip("a2a")
    from a2a.server.tasks import InMemoryTaskStore

    from agent_runtime.adapters.inbound.a2a.shadow_filter import OutwardTaskStoreView
    from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner

    with pytest.raises(ContractViolation) as caught:
        build_remote_batch_runner(
            coordinator=_Caller(),
            task_store=OutwardTaskStoreView(InMemoryTaskStore()),
            task_factory=object,
        )
    assert "对外视图" in str(caught.value)


def test_remote_wiring_accepts_raw_store() -> None:
    """未包装的原始存储照常接受——反面判据，防「拒绝一切」。"""
    pytest.importorskip("a2a")
    from a2a.server.tasks import InMemoryTaskStore

    from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner

    runner = build_remote_batch_runner(
        coordinator=_Caller(), task_store=InMemoryTaskStore(), task_factory=object
    )
    assert runner is not None


@pytest.mark.parametrize(
    "body,why",
    [
        (
            {
                "get_request": lambda self, cid: None,
                "put_request_if_absent": lambda self, cid: True,
            },
            "位置参数个数不对",
        ),
    ],
)
def test_signature_mismatch_is_rejected(body: dict, why: str) -> None:
    """成员齐全但签名不符时，**装配期被拒**。

    判据是**「能不能按协议的调用形态调用」**，不是「签名长得一不一样」。
    比得比协议还严会拒掉合法实现——实测误拒过四种：多一个带默认值的关键字参数、
    多一个带默认值的位置参数、构造期把协程赋成实例属性、静态方法。

    **「仅限关键字的参数写成位置或关键字型」不算不符**：产品按关键字调用它照样成功，
    实测确证过。独立验证曾把它列为漏网，核实后不采纳——判据要拦的是真会出事的形态。

    **这条判据能失败**：去掉签名比对即转红。
    """

    impl = type("Bad", (), dict(body))()
    with pytest.raises(ContractViolation) as caught:
        require(impl, SessionRequestStore, param="session_store")
    assert "签名不符" in str(caught.value), why


def test_bound_signature_unreadable_provider_is_rejected() -> None:
    """绑定签名读不出（ValueError: invalid method signature）的提供者方法，装配期即拒（恢复 fb80f7ebd）。

    形态：无接收者的普通函数被当类属性赋值（`response_metadata = lambda: {}`）。
    实例访问得到绑定形态时 `inspect.signature` 抛 ValueError；回退未绑定形态
    （lambda 签名 `()`）后按协议的调用形态绑定失败——实际调用
    `provider.response_metadata(session, request)` 必抛 TypeError。

    变异：把 contract.py 里绑定签名读不出时的未绑定回退去掉（直接 return None 放行）即转红。
    """
    from agent_runtime.adapters.outbound.agentcore.response_metadata import (
        ResponseMetadataProvider,
    )

    impl = type("NoRecv", (), {"response_metadata": (lambda: {})})()
    with pytest.raises(ContractViolation) as caught:
        require(impl, ResponseMetadataProvider, param="response_metadata_provider")
    assert "签名" in str(caught.value), str(caught.value)
    # 实际调用确实会抛（这就是「装配期就该拦住」的形态）
    with pytest.raises(TypeError):
        impl.response_metadata(object(), object())


def test_classmethod_provider_passes_wiring() -> None:
    """F3 回归（陈旧 finding，已修）：classmethod 提供者装配放行（6d5fc6760 已修，本次复测绿）。

    `@classmethod def response_metadata(cls, session, request)` 绑定后签名是 (session, request)；
    描述符协议已消掉 cls，不得把 cls 错算成调用参数（否则合法宿主装配期被误拒）。

    变异：把契约签名核定改回「从未绑定描述符剥 self」即红（classmethod 被拒）。
    """
    from agent_runtime.adapters.outbound.agentcore.response_metadata import (
        ResponseMetadataProvider,
    )

    class CmProvider:
        @classmethod
        def response_metadata(cls, session, request):
            return {"kind": "cm"}

    # 不应抛——合法 classmethod 提供者必须放行
    require(CmProvider(), ResponseMetadataProvider, param="response_metadata_provider")


def test_non_coroutine_member_is_rejected() -> None:
    """协议要求协程而实现写成同步方法时被拒。

    这一种最隐蔽：调用不抛异常，只是返回一个非 awaitable（如实例化替身返回 `None`，
    `await` 才抛 `TypeError`）——副作用从不发生，而调用方看到「成功返回」。
    """

    class _Sync:
        @staticmethod
        def get_request(conversation_id):  # noqa: ANN001,ANN201
            return None

        @staticmethod
        def put_request_if_absent(conversation_id, snapshot, *, ttl_s):  # noqa: ANN001,ANN201
            return True

    with pytest.raises(ContractViolation) as caught:
        require(_Sync(), SessionRequestStore, param="session_store")
    assert "不是协程" in str(caught.value)


def test_renamed_parameters_are_accepted() -> None:
    """参数改名不算不符——位置调用不受影响，强求同名会拒掉正当的实现。

    **反面判据，不可省**：签名比对若比参数名，集成方按自己的命名习惯写就会被拒。
    """

    class _Renamed:
        @staticmethod
        async def get_request(cid):  # noqa: ANN001,ANN201
            return None

        @staticmethod
        async def put_request_if_absent(cid, snap, *, ttl_s):  # noqa: ANN001,ANN201
            return True

    require(_Renamed(), SessionRequestStore, param="session_store")


def test_dynamic_proxy_is_rejected_consistently() -> None:
    """以 `__getattr__` 提供成员的动态代理被拒，且**跨解释器版本一致**。

    该形态的方法面在运行前不可知，装配期无从校验，放行等于把校验变成看运气。
    此前用协议成员检查时行为随版本变（曾实测 3.11 通过、3.12 被拒，本仓两者都用）；
    改为逐成员静态取值后两版一致地拒。

    替代路径见校验件文档：显式声明要暴露的方法（方法体转发给代理即可）。

    **这条判据能失败**：判别法改回依赖成员存在性即转红（动态代理会被放行）。
    """

    class _Proxy:
        def __init__(self) -> None:
            self.seen: list = []

        def __getattr__(self, name):  # noqa: ANN001,ANN204
            # **把访问记在实例上**：`__getattr__` 必须收 `self`，
            # 加 `staticmethod` 会破坏协议，而不用 `self` 被判 G.CLS.07。
            self.__dict__["seen"].append(name)

            async def _impl(*args, **kwargs):  # noqa: ANN002,ANN003,ANN202
                return None

            return _impl

    with pytest.raises(ContractViolation):
        require(_Proxy(), SessionRequestStore, param="p")


def test_explicit_forwarding_proxy_is_accepted() -> None:
    """显式声明转发方法的代理**放行**——那是上一条给出的替代路径。

    **反面判据，不可省**：只验「动态代理被拒」的话，一个连正当转发都拒的校验
    同样能通过，而那会把一整类合理实现挡在外面。
    """

    class _Forwarding:
        def __init__(self, inner) -> None:  # noqa: ANN001
            self._inner = inner

        async def get_request(self, conversation_id):  # noqa: ANN001,ANN201
            return await self._inner.get_request(conversation_id)

        async def put_request_if_absent(self, conversation_id, snapshot, *, ttl_s):  # noqa: ANN001,ANN201
            return await self._inner.put_request_if_absent(
                conversation_id, snapshot, ttl_s=ttl_s
            )

    require(_Forwarding(object()), SessionRequestStore, param="p")


def test_passing_class_instead_of_instance_is_named_clearly() -> None:
    """传类而非实例时，错误信息给出**集成方写的那个类名**。

    漏一对括号是常见笔误。不单独识别时，报出的是协议的元类名——集成方拿着它
    什么也查不到。独立验证实测过这个形态。

    **这条判据能失败**：去掉传类识别即转红（报出的会是元类名）。
    """

    class MyHandler:
        agent_id = "x"

    with pytest.raises(ContractViolation) as caught:
        require(MyHandler, AgentHandler, param="handler")  # 漏了括号
    message = str(caught.value)
    assert "MyHandler" in message, f"错误信息没给出集成方的类名：{message}"
    assert "括号" in message, f"没提示是漏了实例化：{message}"


def test_lifespan_rejects_malformed_handler() -> None:
    """生命周期入口拒收不满足端口的处理器。

    **这是宿主自带应用框架时的唯一入口**。此前它不校验、内部又用属性探测取启停方法——
    方法名拼错即静默跳过：装配通过、启动完成、启动钩子**从未被调用过**、无任何报错。
    独立验证黑盒实测确证过。

    **这条判据能失败**：入口去掉校验即转红。
    """

    from agent_runtime.bootstrap.lifespan import runtime_lifespan
    from agent_runtime.tests.doubles import ConformingHandler

    class _Typo(ConformingHandler):
        """把启动方法名拼错——探测的形态下它会被静默跳过。"""

        def __init__(self) -> None:
            super().__init__()
            self.started = False

        async def statr(self) -> None:  # noqa: N802  故意拼错
            self.started = True

    class _Missing:
        """只有启停两个方法，其余全缺。"""

        @staticmethod
        async def start() -> None:
            ...

        @staticmethod
        async def stop() -> None:
            ...

    async def _drive(handler) -> None:  # noqa: ANN001
        async with runtime_lifespan(None, handlers=(handler,)):
            pass

    # 拼错的那个：基类补齐了正确的启动方法，故契约满足、能起来；
    # 它验的是「拼错的方法不会被当成启动钩子」——真正的启动钩子是基类那个。
    typo = _Typo()
    asyncio.run(_drive(typo))
    assert typo.started is False, "拼错名字的方法被当成了启动钩子"
    assert "start" in typo.calls, "真正的启动钩子没被调用"

    # 缺方法的那个：入口当场拒收
    with pytest.raises(ContractViolation):
        asyncio.run(_drive(_Missing()))
