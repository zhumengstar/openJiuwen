# coding: utf-8

"""片段从委派对象走到传输件的两跳（Feat-Func-036b §4.8）。

## 为什么与报文形态那组分开

`test_remote_outbound_parts.py` 判的是**构造出来的报文长什么样**，走的是请求构造件。
本组判的是另一件事：片段有没有**被交到**传输件手里。两者缺一不可——
逆映射写得再对，中间某一跳不转交，出站报文里照样一个附件都没有；
而那种断法不报错，调用方看到的是「委派成功、远端正常应答」。

这正是本仓记过的断法：**两端都在、断的是中间**。故这两跳各判一条，
判的是传输件（或协调件）实际收到的关键字参数，不是签名里有没有这个形参。

## 只在非空时传，也要判

空片段时不传这个关键字，是本仓既有的可选参数纪律：无条件传会把一个可选能力
变成对协作方实现的强制签名要求——按端口写出来的宿主实现会因多出一个关键字而报错。
故两条判据各带一个「不带附件时这个关键字根本不出现」的断言。
"""
from __future__ import annotations

import asyncio

from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig, RemoteEndpoint
from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
from agent_runtime.domain.message_part import MessagePart
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.domain.result import QueryChunk

_ATTACHMENT = MessagePart(
    kind="raw", raw=b"\x01\x02", filename="a.bin", media_type="application/octet-stream"
)


class _RecordingClient:
    """传输件替身：记下每次被调用时收到的全部关键字参数。

    **收 `**kwargs` 而不是逐个形参**：这样「根本没传这个关键字」与
    「传了一个空值」在判据里是两种可分辨的读数——写成具名形参带默认值时，
    两者都表现为空元组，而本组要判的恰恰是前者。
    """

    def __init__(self) -> None:
        self.calls: list[dict] = []

    def stream(self, message, **kwargs):  # noqa: ANN001, ANN201
        self.calls.append(dict(kwargs))

        async def _gen():
            yield QueryChunk.of_final_answer("ok")

        return _gen()

    async def cancel(self) -> None:
        return None


class _RecordingCoordinator:
    """协调件替身：记下每次被调用时收到的全部关键字参数。"""

    def __init__(self) -> None:
        self.calls: list[dict] = []

    def call(self, agent_id, message, **kwargs):  # noqa: ANN001, ANN201
        self.calls.append(dict(kwargs))

        async def _gen():
            yield QueryChunk.of_final_answer("ok")

        return _gen()


def _coordinator_with(client: _RecordingClient) -> RemoteCallCoordinator:
    directory = RemoteAgentDirectory()
    directory.mark_available("planner", "https://planner/a2a/", [{"id": "plan"}])
    return RemoteCallCoordinator(
        RemoteAgentConfig(endpoints=(RemoteEndpoint("planner", "https://planner/a2a/"),)),
        directory,
        lambda url, **_: client,
    )


def _drain(agen) -> list:  # noqa: ANN001
    async def run() -> list:
        return [chunk async for chunk in agen]

    return asyncio.run(run())


def test_the_coordinator_hands_the_parts_to_the_transport() -> None:
    """协调件把片段原样交给传输件（§4.8）。

    **原样**：这一层不解释也不改写——逆映射成协议库片段是传输层的事，
    在编排层做会把协议库绑定穿透上来。

    **这条判据能失败**：协调件不转交片段（去掉那一行赋值），传输件收不到这个
    关键字，本条转红。
    """
    client = _RecordingClient()
    _drain(_coordinator_with(client).call("planner", "查一下", parts=(_ATTACHMENT,)))

    assert client.calls, "传输件没被调用"
    assert "parts" in client.calls[0], f"片段没交到传输件手里：{client.calls[0].keys()}"
    assert client.calls[0]["parts"] == (_ATTACHMENT,), client.calls[0]["parts"]


def test_a_call_without_parts_does_not_force_the_keyword_onto_the_transport() -> None:
    """不带附件时不传这个关键字，传输件的调用形态与本批之前完全一致。

    **这条判据能失败**：改成无条件传（哪怕传空元组），关键字出现，本条转红。
    """
    client = _RecordingClient()
    _drain(_coordinator_with(client).call("planner", "查一下"))

    assert client.calls, "传输件没被调用"
    assert "parts" not in client.calls[0], f"空片段也传了关键字：{client.calls[0].keys()}"


def test_the_member_caller_hands_the_delegation_parts_to_the_coordinator() -> None:
    """成员调用把委派自带的片段交给协调件（§4.8）。

    这是委派对象到出站编排的那一跳。断在这里时，载荷里的附件读回来了、
    协调件与传输件也都支持片段，而它们之间没人转交——**对外表现与完全没有这个
    能力时一模一样**。

    同时锁住元数据那一路：整份委派参数会被当元数据发给远端，附件在构造载荷时
    已从参数里摘出，故这里的元数据里不该有任何附件痕迹。

    **这条判据能失败**：成员调用不转交片段，协调件收不到这个关键字，本条转红。
    """
    coordinator = _RecordingCoordinator()
    caller = RemoteMemberCaller(coordinator)
    delegation = RemoteDelegation(
        tool_call_id="tc-1",
        agent_id="planner",
        tool_name="ask",
        arguments={"query": "查一下"},
        parts=(_ATTACHMENT,),
    )

    asyncio.run(caller(delegation, "member-ctx-1"))

    assert coordinator.calls, "协调件没被调用"
    assert "parts" in coordinator.calls[0], f"片段没交到协调件手里：{coordinator.calls[0].keys()}"
    assert coordinator.calls[0]["parts"] == (_ATTACHMENT,), coordinator.calls[0]["parts"]
    assert coordinator.calls[0]["metadata"] == {"query": "查一下"}, coordinator.calls[0]["metadata"]


def test_a_delegation_without_parts_does_not_force_the_keyword_onto_the_coordinator() -> None:
    """不带附件的委派不传这个关键字，调用形态与本批之前完全一致。

    **这条判据能失败**：改成无条件传，关键字出现，本条转红。
    """
    coordinator = _RecordingCoordinator()
    caller = RemoteMemberCaller(coordinator)
    delegation = RemoteDelegation(
        tool_call_id="tc-2", agent_id="planner", tool_name="ask", arguments={"query": "q"},
    )

    asyncio.run(caller(delegation, "member-ctx-2"))

    assert coordinator.calls, "协调件没被调用"
    assert "parts" not in coordinator.calls[0], f"空片段也传了关键字：{coordinator.calls[0].keys()}"
