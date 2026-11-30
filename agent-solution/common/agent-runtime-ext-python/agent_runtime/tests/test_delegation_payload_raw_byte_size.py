# coding: utf-8
# 判据读批次快照这一内部持久化形态；与被测件同属本仓、随同一次改动一起变。
# pylint: disable=protected-access

"""委派载荷里的 `raw` 片段带解码后的字节数 `byteSize`（Feat-Func-036b，待修清单 S7）。

## 判什么

本地智能体委派远端时带的文件字节片段，在两处落成载荷字典：委派中断载荷（`build_delegation_payload`），
与批次快照的成员条目（`RemoteBatchExecutor` 落定成员时写的 `parts`，续轮据它把片段带回远端）。
两处的 `raw` 片段都要带 `byteSize`，值为解码后的字节数。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）：

- `service/agent-service-app/.../controller/a2a/A2AProtocolAdapter.extractParts`：`raw` 片段依次写
  `kind`、`bytesBase64`、`byteSize`（`decodedByteSize`：空串为 0，否则 base64 解码后的长度）、`filename`、
  `mediaType`，后两项非空白才写；
- `orchestrator/RemoteInvocationBatchMapper.normalizedParts` 原样复制这份映射进成员的 `parts`，`snapshot`
  原样写出。

字节数按手算：`b"\\x01\\x02\\x03"` 是 3 字节，其 base64 为 `AQID`；空字节串的 base64 为空串、字节数 0。

## 怎样会失败

载荷编码不写 `byteSize`（修前形态）：两条判据都转红。
"""
from __future__ import annotations

import asyncio
import json

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")

from a2a.server.tasks import InMemoryTaskStore  # noqa: E402
from a2a.types.a2a_pb2 import Task  # noqa: E402

from agent_runtime.adapters.outbound.delegation_codec import (  # noqa: E402
    DELEGATION_MARKER,
    build_delegation_payload,
)
from agent_runtime.adapters.outbound.remote.batch_runner import (  # noqa: E402
    RemoteBatchExecutor,
    shadow_task_id,
)
from agent_runtime.domain.message_part import MessagePart  # noqa: E402
from agent_runtime.domain.remote.delegation import (  # noqa: E402
    OUTCOME_PENDING_INPUT,
    MemberOutcome,
    RemoteDelegation,
)

_FILE = MessagePart(kind="raw", raw=b"\x01\x02\x03", filename="b.bin", media_type="application/octet-stream")
_EMPTY = MessagePart(kind="raw", raw=b"")

#: 上游 `extractParts` 的键序与取值，逐键手写。
_FILE_PAYLOAD = {
    "kind": "raw", "bytesBase64": "AQID", "byteSize": 3, "filename": "b.bin", "mediaType": "application/octet-stream",
}
_EMPTY_PAYLOAD = {"kind": "raw", "bytesBase64": "", "byteSize": 0}


def test_raw_parts_in_the_delegation_payload_carry_their_decoded_byte_size() -> None:
    """委派中断载荷里的 `raw` 片段带 `byteSize`，键序照上游，零字节也写 0。"""
    payload = build_delegation_payload(
        agent_id="gw", tool_name="gw", node_id="n1", tool_call_id="call-1",
        arguments={"query": "q", "attachments": [_FILE, _EMPTY]},
    )

    parts = payload[DELEGATION_MARKER]["parts"]
    assert parts == [_FILE_PAYLOAD, _EMPTY_PAYLOAD], parts
    assert [list(p) for p in parts] == [list(_FILE_PAYLOAD), list(_EMPTY_PAYLOAD)], "键序应照上游 extractParts"


def test_raw_parts_in_the_batch_snapshot_carry_their_decoded_byte_size() -> None:
    """成员停在要求输入时写进批次快照的 `parts` 同样带 `byteSize`（续轮据它把片段带回远端）。

    装配照生产：协议库的内存任务存储与协议库的任务类型（`build_remote_batch_runner` 收的就是这两样）。
    """
    store = InMemoryTaskStore()
    executor = RemoteBatchExecutor(caller=None, task_store=store, task_factory=Task)

    async def caller(delegation, member_ctx, cancel_signal=None):  # noqa: ANN001, ARG001
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id, outcome=OUTCOME_PENDING_INPUT, content="请补充", remote_task_id="rt-1",
        )

    executor._caller = caller
    member = RemoteDelegation(tool_call_id="call-1", agent_id="gw", tool_name="gw", node_id="n1", parts=(_FILE,))

    async def scenario() -> list:
        await executor.run_batch([member], parent_context_id="ctx", parent_task_id="p1", agent_id="gw")
        shadow = await store.get(shadow_task_id(parent_task_id="p1", agent_id="gw"), executor._call_context())
        assert shadow is not None, "成员停在要求输入时应写出影子任务"
        snapshot = json.loads(shadow.metadata["_remote_batch"])
        return [m.get("parts") for m in snapshot["members"]]

    assert asyncio.run(scenario()) == [[_FILE_PAYLOAD]]
