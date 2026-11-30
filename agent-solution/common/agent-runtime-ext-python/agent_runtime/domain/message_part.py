# coding: utf-8

"""消息片段的框架中立模型 MessagePart（洋葱最内层，FEAT-036 R-RT-2）。

R-RT-2 要求 Handler **模型**保留完整 Part 集合与共享文件元数据，**不得以仅有文本字段的内部模型
替代外部承诺**；这个内部模型就是领域层的 `ServeRequest`，故本类型也在领域层。

**不直接用协议对象**：根设计要求「A2A wire 类型不穿透」。protobuf 的 `Struct`／`ListValue`
穿透进 `ServeRequest.metadata` 时，领域层的 `isinstance(..., dict)` 判别对报文嵌套值恒为假
（见 `adapters/inbound/a2a/protocol_adapter.py` 的 `_client_metadata`），Part 同理。

**`raw` 存已解码字节**：base64 是 wire 表述（`CL-f961068e8354`），Handler 要的是「raw 字节」
（`CL-731a85d8ff69`）；传输编码属适配层，「解码后不大于 10MB」的限额（`CL-e04703b873a8`）
也因此有直接的度量对象，不必在限额件里再解码一次。

**字段与 wire 对应**（`a2a-sdk==1.0.0` 的 `lf.a2a.v1.Part`）：`oneof content` 为
`['text','raw','url','data']`（`CL-339f3c2d5b2b`），`kind` 承载其判别结果；`filename`、
`media_type`（wire 上写作 `mediaType`）是与内容并列的共享元数据。`data` 的 wire 类型是
`google.protobuf.Value`，数字只有双精度（`{"risk": 3}` 到手是 `3.0`），与上游 Java 一致。
沿革见台账 NAR-0655。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

#: `kind` 的四个取值。与协议库 `Part` 的 `oneof content` 字段名逐字相同——
#: **不另起一套本地名字**：两套名字之间的映射表是一处只会静默出错的地方，
#: 而这四个词在 `FEAT-036:63` 里已经是对外词表的一部分。
KIND_TEXT = "text"
KIND_RAW = "raw"
KIND_URL = "url"
KIND_DATA = "data"

#: 顺序与协议库 `Part` 的 oneof 字段号一致（text=1、raw=2、url=3、data=4）。
#: 裸对象（非 protobuf）按「哪个内容键有值」判别 `kind` 时按本顺序取第一个。
PART_KINDS = (KIND_TEXT, KIND_RAW, KIND_URL, KIND_DATA)

#: 非文本的三类内容。`FEAT-036:33` 的「纯文本兼容」说的正是「不带这三类 Part 的调用」——
#: 判定点只此一处，入站构造与判据都引它，不各写各的字面量。
NON_TEXT_KINDS = (KIND_RAW, KIND_URL, KIND_DATA)


@dataclass(frozen=True, repr=False)
class MessagePart:
    """一条消息里的一个片段（不可变值对象）。

    每请求独立、不共享可变状态（L2-overview §9.2 横切并发不变量）：
    `frozen=True` 挡住重新赋值，`__post_init__` 复制唯一的可变容器 `metadata`
    ——与 `agent_runtime/domain/context.py` 的 `ServeRequest.__post_init__` 同一手法，
    理由也同：冻结数据类挡不住容器内改，也挡不住构造方还握着传进来的那个对象。
    """

    kind: str = KIND_TEXT
    text: str = ""
    #: **已解码字节**，不是 base64 字符串（理由见模块文档）。
    raw: bytes = b""
    url: str = ""
    #: 结构化数据，已归一为 Python 原生类型（dict/list/标量），不是 protobuf 的 `Value`。
    data: Any = None
    filename: str = ""
    media_type: str = ""
    metadata: dict[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        object.__setattr__(self, "metadata", dict(self.metadata))

    def __repr__(self) -> str:
        """**`raw` 只出 长度、不出内容**。

        `FEAT-036:30` 允许单个 `raw` 解码后达 10MB。数据类自动生成的 `__repr__` 会把
        这 10MB 原样拼进字符串——一条日志、一次断言失败信息、一个异常回溯都足以
        把它打出去。这不是美观问题：日志落盘与日志采集都会跟着放大，
        而 `FEAT-036:32` 的安全基线要的正是 raw 不四处流动。
        """
        return (
            f"MessagePart(kind={self.kind!r}, text={self.text!r}, "
            f"raw=<{len(self.raw)} bytes>, url={self.url!r}, data={self.data!r}, "
            f"filename={self.filename!r}, media_type={self.media_type!r}, "
            f"metadata={self.metadata!r})"
        )

    @property
    def is_text(self) -> bool:
        """本片段是不是纯文本片段。

        `FEAT-036:33` 的纯文本兼容按「有没有三类非文本 Part」判，不按「有没有 Part」判
        ——一次纯文本调用在 wire 上本来就带着一个 text Part。
        """
        return self.kind not in NON_TEXT_KINDS


__all__ = [
    "KIND_DATA",
    "KIND_RAW",
    "KIND_TEXT",
    "KIND_URL",
    "NON_TEXT_KINDS",
    "PART_KINDS",
    "MessagePart",
]
