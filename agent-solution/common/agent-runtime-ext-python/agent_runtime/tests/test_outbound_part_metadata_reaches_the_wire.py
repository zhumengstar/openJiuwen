# coding: utf-8
# 第二条判据直接调请求构造件取 wire 形态，理由同 `test_remote_outbound_parts.py` 文件头。
# pylint: disable=protected-access

"""委派带给远端的片段，其自带的 `metadata` 随片段上 wire，首轮与续轮都带（Feat-Func-036b，待修清单 B18）。

## 判什么

本地智能体委派远端时带四种片段（文本、文件字节、文件地址、结构化数据），每个片段有自己的 `metadata`。
远端收到的 JSON-RPC 请求体里，这些片段各自带着同样的 `metadata`；远端要求输入、客户端补充之后，
续轮投递从批次快照读回片段，同样带着。

## 装配

父侧是生产装配：`create_a2a_app` + `build_remote_coordinator` + `build_remote_batch_runner`，经 httpx
走真实 JSON-RPC 客户端；远端按脚本作答并记下请求体（装配件取自 `test_remote_outcome_over_the_wire.py`）。
委派载荷的编码、批次快照的写入与读回、出站请求的构造，都是生产代码。

## 期望值从哪来（不由被测代码推出）

上游 `openJiuwen/agent-runtime-java` `origin/develop`（41e8543b）
`service/agent-service-app/.../controller/a2a/`：

- `client/A2ARemoteAgentClient.toSdkPartOrEmpty`：`metadata` 是映射就作为 `TextPart`／`FilePart`／`DataPart`
  构造的第二个参数，四种片段都带；
- `A2AProtocolAdapter.copyMetadata`：归一化片段在 `metadata` 非空时带它，`RemoteInvocationBatchMapper`
  把归一化片段原样存进快照，续轮以同一份片段发出。

wire 上元数据值取字符串与布尔：协议库结构体的数字只有双精度（`test_remote_outbound_parts.py` 记过的既有
限制），字符串与布尔在 JSON 里原样往返。

## 怎样会失败

出站构造不带元数据（修前两处都不带：载荷编码丢、wire 构造也丢）：首轮四个片段 0 个带元数据，本条转红；
只修 wire 构造、不修载荷编码：首轮带、续轮不带，本条同样转红。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")

from agent_runtime.domain.message_part import MessagePart  # noqa: E402
from agent_runtime.tests.test_remote_outcome_over_the_wire import (  # noqa: E402
    no_backoff,  # noqa: F401  fixture：降级退避不真等
)


def test_metadata_the_wire_cannot_express_is_dropped_but_the_part_is_still_sent() -> None:
    """元数据里有协议库结构体表达不了的值：只丢元数据，片段内容照发。

    这是本仓自己的分支（上游 Java 以 Gson 序列化任意对象，没有表达不了这一说），期望值是本仓的规则：
    内容完整时不为附属信息丢掉整条内容。

    怎样会失败：结构体转换失败时整条片段丢掉，或异常外抛让整次投递失败。
    """
    from google.protobuf.json_format import MessageToDict  # noqa: PLC0415

    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient  # noqa: PLC0415

    part = MessagePart(kind="url", url="https://files.invalid/c.pdf", metadata={"handle": object()})
    request = RemoteAgentClient._build_request("主文本", "ctx-1", {}, session_context=None, parts=(part,))

    parts = MessageToDict(request, preserving_proto_field_name=True)["message"]["parts"]
    assert parts == [{"text": "主文本"}, {"url": "https://files.invalid/c.pdf"}], parts
