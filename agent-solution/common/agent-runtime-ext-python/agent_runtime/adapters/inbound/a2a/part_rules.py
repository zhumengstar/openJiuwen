# coding: utf-8

"""A2A 协议层的 Part 校验守卫（FEAT-036「协议层校验」；权威 Func-036 §2.2 步骤 3）。

权威列出的校验项里，**依赖报文编码的落在本模块**：Part 结构（片段是否对象、判别字段是否
缺失）与 base64 合法性。其余各项——总数、单 `raw` 解码后大小、单 `text`/`data` 大小、
`url` 非空白与 scheme、`filename` 长度、`metadata` 大小——落在领域层的
`agent_runtime.domain.part_limits`，由 `/a2a` 与后续的 multipart 入口**共用同一个函数**
（FEAT-036 明禁为 multipart 建私有执行链路）。

## 为什么 base64 校验必须发生在 proto 解析**之前**

`a2a-sdk==1.0.0` 的 protobuf JSON 解析对 base64 完全宽松：含非法字符、长度非 4 的倍数、
含空格、缺 padding 的输入都不报错，静默解出垃圾字节。**这一条决定了整个校验层的落点**：
既不能把 base64 校验交给 SDK，也不能放在 `ParseDict` 之后——解析完成时原始字符串已经
不存在了，事后无论如何都判不出它当初合不合法。

`base64.b64decode(s, validate=True)` 对这几类输入全部拒绝。**残留的一例如实写在
`_decoded_raw` 的说明里**（`"YWJj="`），它是已知且经过判断的边界，不是漏网。

## 守卫接管哪些错误、放行哪些

**权威异常响应表列出的 Part 违规由守卫判、按权威措辞报**（权威 Func-036 §2.2 异常响应表、
§7.3 错误表面验收）。其中判别字段多个并存协议库本来也报 `-32602`，但 message 不含权威
要求的关键词，故由守卫先判。「不抢答 SDK 已有的错误分类」出自对外兼容，runtime 本体
按权威设计严格遵从，这条对 Part 违规不成立。

**报文信封本身畸形的一律原样放行**：body 不是对象、没有 `method`、`params` 缺失、
`parts` 不是列表等等，交给 SDK 产出它既有的 `-32700`／`-32600`／`-32601`／`-32602`
——它们不是 Part 违规，权威也没有为它们另定 message。

## 为什么两条 `/a2a` 路径必须共用本模块的同一个入口

`agent_runtime/bootstrap/a2a_app.py` 的两条路径承载同一个协议入口，**任何对外收敛都必须
同时落在两条上**；只改一条的后果是静默的——合规的那条上一切正常，绕过的那条无人问津。
本模块因此导出 `guarded_jsonrpc_routes`，由装配根在两处各调一次，
**从结构上杜绝改一处漏一处**。沿革见台账 NAR-0051。
"""

from __future__ import annotations

import base64
from typing import Any, Optional

from a2a.server.jsonrpc_models import InvalidParamsError
from a2a.server.request_handlers.response_helpers import build_error_response
from a2a.server.routes import create_jsonrpc_routes
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from agent_runtime.domain.interrupt_anchor import is_blank_text
from agent_runtime.domain.message_part import (
    KIND_DATA,
    KIND_RAW,
    KIND_TEXT,
    KIND_URL,
    PART_KINDS,
    MessagePart,
)
from agent_runtime.domain.part_limits import (
    MAX_PARTS_PER_REQUEST,
    PART_COUNT_EXCEEDED,
    PartLimitExceeded,
    check_part_limits,
)

#: `/a2a` 报文里 Part 列表的参数路径。领域层的违规描述不带它，由本层补上，
#: 拼成权威异常响应表的 message 形态（如 `params.message.parts[1].url must use ...`）。
_PARTS_PATH = "params.message.parts"

#: 携带 `message.parts` 的两个方法。协议库把二者映射到同一个 `SendMessageRequest`
#: proto 类型（其 `JsonRpcDispatcher.METHOD_TO_MODEL`），故 `FEAT-036`「两种 method 对
#: Part 的解析、校验和 Handler 输入语义一致」是**一处改动天然覆盖两者**，不需要两套代码。
#:
#: `GetTask`／`SubscribeToTask`／`CancelTask` 等没有 `message.parts`，守卫原样放行、
#: 不做任何解析——**多碰一个方法就多一份改变既有对外表面的风险**。
#: **与 `bootstrap/a2a_app.py` 的 `_TASK_CREATING_METHODS` 取值相同是巧合，
#: 不要合并、不要加一致性约束。** 两者是语义不同的两个集合：本表问「哪些方法
#: 会携带 Part、因而要校验」，那张表问「哪些方法会创建新任务、因而要占额度」。
#: 当前 A2A 协议下恰好都是这两个方法；协议若新增一个「携带 Part 但不创建任务」
#: 的方法，二者就该分叉。把它们焊死会让那次分叉变成一处静默错误。沿革见台账 NAR-0052。
PART_BEARING_METHODS = ("SendMessage", "SendStreamingMessage")


class PartRuleViolation(Exception):
    """入站报文的 Part 违反协议层校验。适配层把它译成 JSON-RPC `-32602`。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        #: 填进错误信封 `data` 位的原因串。**只描述违规事实，不回显内容**——
        #: 回显意味着把一个可达 10MB 的 base64 串拼进错误响应。
        self.reason = reason


def validate_jsonrpc_body(body: Any) -> None:
    """对**原始 JSON 报文**跑协议层 Part 校验；违规抛异常，其余一律安静返回。

    校验的执行顺序（不可换）：

    1. **Part 总数**——在解任何 base64 之前。否则 101 个 10MB 的片段会先被解出约 1GB，
       然后因为数量超限而全部丢弃。
    2. **Part 结构**——片段不是对象、判别字段缺失或多个并存、`raw` 不是字符串。
       多个并存协议库本来也拒（同时给 `text` 与 `raw` 时 `ParseDict` 抛
       `should not have multiple "content" oneof fields`），但它产的 message 不含权威
       要求的关键词，故由守卫先判；判别字段缺失协议库根本不报错，静默收成一个
       无内容片段再跳过。
    3. **base64 合法性**——见模块文档，必须在此处、对着原始字符串做。
    4. **限额**——把报文里的真实取值（文本、`url`、`data`、`filename`、`metadata`、
       上一步解出的字节）交给领域层的 `check_part_limits`。`raw` 的度量对象是
       解码后的字节，与权威「单 raw 解码后不大于 10MB」字面一致，且不用解码两次。

    第 1 步与第 4 步在数量上重叠一次（同一个常量），这是有意的：第 1 步是为省力，
    第 4 步是**两条入站共用的那一份判定**——multipart 入口不经过本函数，
    但同样要撞上它。沿革见台账 NAR-0053。
    """
    parts = _parts_in(body)
    if parts is None:
        return
    if len(parts) > MAX_PARTS_PER_REQUEST:
        raise PartRuleViolation(f"{_PARTS_PATH} {PART_COUNT_EXCEEDED}")
    decoded: list[MessagePart] = []
    for index, part in enumerate(parts):
        if not isinstance(part, dict):
            raise PartRuleViolation(f"{_PARTS_PATH} entries must be objects")
        decoded.append(_message_part(part, _content_kind(part, index), index))
    try:
        check_part_limits(decoded)
    except PartLimitExceeded as exceeded:
        raise PartRuleViolation(_wire_reason(exceeded)) from exceeded
    #: **归一化之后一个片段都不剩就拒**（权威异常响应表末行）。两种输入落到同一条：
    #: `parts` 是空数组，或所有片段都是会被跳过的纯空白文本。
    #:
    #: **顺序不能提前**：上游 Java 也是先跑限额校验、再判空集
    #: （`A2aPartRules.validate` 在前，`normalized.isEmpty()` 在后）。提到限额之前，
    #: 一个「空数组 + 超限」的报文会得到与上游不同的错误。
    #:
    #: 不交给协议库：空数组它的字段校验也回 `-32602`，但 message 是它自己的
    #: `Validation failed`，**不含权威要求的关键短语**；纯空白文本它整条放行、
    #: 一路跑到业务 Agent 并产出终答。沿革见台账 NAR-0054。
    if all(_is_skipped_blank_text(part) for part in parts):
        raise PartRuleViolation(f"{_PARTS_PATH} {_AT_LEAST_ONE_PART}")
    #: **定向与不定向的文本片段混用不在这里判**（FEAT-009）。上游没有协议库之前的同类守卫：
    #: 它在执行器的去协议化一步抛 `REMOTE_TOOL_INPUT_TARGET_MIXED`（`A2AProtocolAdapter.extractText`），
    #: 协议库回内部错误 `-32603` 并把现存任务收成失败。本侧同样交给执行器（`executor.py` 的
    #: `_execute` 照样抛内部错误）——在这里拒会让任务停在等待，与上游相反，也与总线入口
    #: （不经本守卫）的结果不一致。


def _is_skipped_blank_text(part: dict) -> bool:
    """这一片段会在归一化时被整条跳过吗——**只有纯空白文本会**。

    与上游 Java 同判：它的 `textContent` 对 `isBlank()` 的文本返回空，该片段于是在
    `parseNormalizedPart` 里被整条跳过。**空白语义只对 `text` 成立**——
    `raw`/`url`/`data` 三类在 Java 侧只判 `null`（`contentOrEmpty`），空白与否
    不改变它们的存在性。放宽到四类会把 `{"url": "   "}` 判成空集，而权威对它另有一行
    （`url` 须为非空白字符串），两行的 message 不同。
    """
    if any(part.get(kind) is not None for kind in (KIND_RAW, KIND_URL, KIND_DATA)):
        return False
    text = part.get(KIND_TEXT)
    #: **只认 `None` 与纯空白字符串，类型不对的取值不算**：`{"text": 5}` 若落进这一支，
    #: 当它是唯一片段时守卫会提前抛「至少要有一个片段」，**把一个类型错误换成了一个内容错误**。
    #:
    #: 本模块的既有分层是「`text` 类型不对交给协议库产它自己的解析错误」
    #: （`_message_part` 的文档串逐字写着这一条，它对类型不对的取值按空值填、不在此处拒）。
    #: 守卫抢答这一类，等于把分层拆掉。沿革见台账 NAR-0055。
    if text is None:
        return True
    # 纯空白照上游 `isBlank()` 判（`is_blank_text`），不用 `str.strip`。沿革见台账 NAR-0056。
    return isinstance(text, str) and is_blank_text(text)


def _parts_in(body: Any) -> Optional[list]:
    """从原始报文里取 `params.message.parts`；本次调用不该被守卫过问时返回 `None`。

    **判不出就放行**，理由见模块文档：守卫不抢答 SDK 已有的错误分类。
    """
    if not isinstance(body, dict):
        return None
    if body.get("method") not in PART_BEARING_METHODS:
        return None
    params = body.get("params")
    if not isinstance(params, dict):
        return None
    message = params.get("message")
    if not isinstance(message, dict):
        return None
    parts = message.get("parts")
    return parts if isinstance(parts, list) else None


#: 判别字段缺失或多个并存的违规描述（权威异常响应表的 message 示例去掉参数路径）。
_EXACTLY_ONE_CONTENT = "must contain exactly one of text/raw/url/data"

#: 归一化后一个片段都不剩时的违规描述（权威异常响应表末行）。
#: **逐字取自上游 Java 的 `A2aJsonRpcParamsParser`**——权威 §7.3 错误表面验收按 message
#: 里的关键短语断言，措辞不一致即不算实现了那一行。
_AT_LEAST_ONE_PART = "must contain at least one part"


def _content_kind(part: dict, index: int) -> str:
    """按存在的内容键判别片段类别；一个都没有或多个并存即拒（权威异常表「Part 判别字段缺失或多个并存」）。

    取值为 `null` 的内容键按缺失算，与上游 Java 解析器同判。`{"data": null}` 协议库会收成
    一个 `data` 片段，权威不收，这里同样按缺失拒。

    **多个并存由守卫先判**：协议库对它本来也拒（oneof 的两个成员都被赋了值），但它产的
    message 只有 `Invalid params`，不含权威 §7.3 要求的关键词。空串 `text` 与其他内容键
    并存同样算并存，与协议库的判定一致。

    **带 `text` 键却无内容**（`{"text": null}`）不算缺失：空白文本 Part 维持既有的跳过语义
    （权威 §2.2 步骤 2、§4.2），协议库对它也是收成无内容片段再跳过。
    """
    present = [kind for kind in PART_KINDS if part.get(kind) is not None]
    if len(present) > 1:
        raise PartRuleViolation(f"{_PARTS_PATH}[{index}] {_EXACTLY_ONE_CONTENT}")
    if present:
        return present[0]
    if KIND_TEXT in part:
        return KIND_TEXT
    raise PartRuleViolation(f"{_PARTS_PATH}[{index}] {_EXACTLY_ONE_CONTENT}")


def _message_part(part: dict, kind: str, index: int) -> MessagePart:
    """原始 JSON 片段 → 交给领域层限额件去量的 `MessagePart`。

    **填报文里的真实取值，不造只有 `kind` 的空壳**：领域层量的是这些字段，
    空壳会让每一条尺寸判定都量到空值、恒通过。

    类型不对的取值（`text` 不是字符串、`metadata` 不是对象等）按空值填、不在此处拒，
    那一类由协议库产它既有的解析错误。`url` 不是字符串时按空串填，领域层据此报
    「须为非空白字符串」。

    本函数的产出**只用于限额判定**，不进 `ServeRequest`——那一路的判别由
    `protocol_adapter._kind_of` 对着 proto 对象做。
    """
    raw = b""
    if kind == KIND_RAW:
        value = part.get(KIND_RAW)
        if not isinstance(value, str):
            raise PartRuleViolation(f"{_PARTS_PATH}[{index}].raw must be a string")
        raw = _decoded_raw(value, index)
    metadata = part.get("metadata")
    return MessagePart(
        kind=kind,
        text=_string_or_empty(part.get(KIND_TEXT)) if kind == KIND_TEXT else "",
        raw=raw,
        url=_string_or_empty(part.get(KIND_URL)) if kind == KIND_URL else "",
        data=part.get(KIND_DATA) if kind == KIND_DATA else None,
        filename=_string_or_empty(part.get("filename")),
        media_type=_string_or_empty(part.get("mediaType")),
        metadata=metadata if isinstance(metadata, dict) else {},
    )


def _string_or_empty(value: Any) -> str:
    return value if isinstance(value, str) else ""


def _wire_reason(exceeded: PartLimitExceeded) -> str:
    """领域层的违规 → 权威异常响应表的 message 形态：`/a2a` 参数路径 + 违规描述。

    拼法在领域层（`PartLimitExceeded.located`），自定义 REST 入口用的是同一个。
    """
    return exceeded.located(_PARTS_PATH)


def _decoded_raw(raw: str, index: int) -> bytes:
    """base64 → 字节；非法即抛（权威 Func-036 §2.2 步骤 3 的 base64 合法性校验）。

    违规描述取权威异常响应表的原句 `params.message.parts[i].raw is not valid base64`，
    不附解码器自己的异常文本。

    **一处已知残留、经判断保留**：`"YWJj="`（一个完整的 4 字符组后多带一个填充符）
    `validate=True` 不拒，解出 `b'abc'`。**决定不为它加手写的额外严格档**——它的解码
    结果唯一确定、不产生垃圾字节，不构成 FEAT 要防的那类数据完整性风险；而手写额外规则
    （如强制 `len % 4 == 0`）要自己实现一遍 RFC 4648，出错风险高于它挡住的收益。
    判据 `test_a2a_part_rules.py` 正面锁住这一取值仍被放行——**日后有人加严或放松都会
    转红**，那时看到的是一个有意的取舍，不是一个漏网。
    """
    try:
        return base64.b64decode(raw, validate=True)
    # 只写 `ValueError`：`binascii.Error` 本就是它的子类，两个都列属重复捕获
    # （上游 CodeCheck 的 not-get-same-exception）。捕获面一字未变。
    except ValueError as exc:
        raise PartRuleViolation(
            f"{_PARTS_PATH}[{index}].raw is not valid base64"
        ) from exc


def guarded_jsonrpc_routes(
    request_handler: Any, rpc_url: str, context_builder: Any = None,
) -> list[Route]:
    """协议库的 JSON-RPC 路由 + Part 校验守卫。装配根用它取代 `create_jsonrpc_routes`。

    **守卫不是可关闭的中间件，是路由构造的一部分**——装配根不提供关掉它的开关。
    这是 `FEAT-036:120`「业务校验不得取代协议层限额校验」的结构性保证：请求要到业务
    Agent，必然已经过守卫，没有任何绕过路径。

    `context_builder` 缺省为空：传入时原样交给协议库的 `create_jsonrpc_routes`
    （Feat-DFX-002b 准入控制：调用上下文携带准入租约，把额度归还点从响应
    收尾移到执行器收尾）。两处路由构造点（挂载子应用、无尾斜杠路径）共用
    本入口，**两处都要传**：漏传一处，该路径上的请求就拿不到租约、退回
    响应级释放（详设 §4.5 第 2 点，判据 RL16）。
    """
    return [
        _guarded(route)
        for route in create_jsonrpc_routes(request_handler, rpc_url, context_builder=context_builder)
    ]


class _PartGuardedDispatcher:
    """协议库 JSON-RPC 分发器的装饰件：先跑 Part 校验，再原样交给它。

    ## 为什么是一个类而不是一个闭包

    装配面的既有判据**从路由反向摸到请求处理器**再取任务存储，以此证明组合根交给协议库
    的是对外视图而不是原始存储（`agent_runtime/tests/test_shadow_task_isolation.py`
    的 `test_composition_root_wraps_store_with_outward_view`，其文档逐字写着
    「这条才是真正防『有定义、无挂载』的那道判据」）。它走的路径是
    `route.endpoint.__self__.request_handler`。

    用闭包包一层会**把那条路径掐断**——判据立刻转红，而它守的那个缺陷并没有复发。
    本类以 `__getattr__` 把被装饰分发器的可内省面原样转发出去，那条判据穿过守卫仍能
    看到底下的存储。**装饰件不该顺手削掉被装饰者的可观察面**，与本仓既有的两处
    「组合包装、不继承」的处置同一取向（`bootstrap/a2a_app.py` 的存储视图与等待窗口）。
    """

    def __init__(self, inner: Any) -> None:
        #: 被装饰的端点（协议库的 `JsonRpcDispatcher.handle_requests` 绑定方法）。
        self._inner = inner

    def __getattr__(self, name: str) -> Any:
        """未定义的属性一律转发给被装饰的分发器；它不是绑定方法时按无此属性处理。"""
        target = getattr(self._inner, "__self__", None)
        if target is None:
            raise AttributeError(name)
        return getattr(target, name)

    async def handle_requests(self, request: Request) -> Response:
        """守卫本体：先校验，再原样调协议库的端点。

        守卫先自己 `await request.json()`，通过则**用同一个 Request 对象**继续。
        **这一步是安全的**：Starlette 的 `Request.body()` 把结果缓存在 `_body` 上，
        协议库的分发器再次 `await request.json()` 时读的是缓存，不会遇到已耗尽的
        receive 流。故不需要 ASGI 层的 receive 重放，也就不引入那一层的风险。
        该前提由判据 `test_a2a_part_rules.py` 的第一条正面锁住。
        """
        try:
            body = await request.json()
        except Exception:  # noqa: BLE001  报文不是 JSON：交给 SDK 产它既有的 -32700
            return await self._inner(request)
        try:
            validate_jsonrpc_body(body)
        except PartRuleViolation as violation:
            return _invalid_params(body, violation.reason)
        return await self._inner(request)


def _guarded(route: Route) -> Route:
    """把一条 JSON-RPC 路由换成带守卫的同路径同方法路由。

    **另建 `Route` 而不是就地改 `route.endpoint`**：Starlette 的 `Route.__init__` 在
    构造期就把 `self.app = request_response(endpoint)` 定了下来，事后改 `endpoint`
    属性对真正被调用的那个可调用对象没有任何影响——改了不报错、也不生效，
    是一个静默失效的形态。

    路径与方法集**照抄原路由**，不写字面量：协议库改了它们，本处跟着改。
    """
    guard = _PartGuardedDispatcher(route.endpoint)
    return Route(
        path=route.path,
        endpoint=guard.handle_requests,
        methods=sorted(route.methods or ()),
    )


#: `-32602` 的 message 前缀：协议库 `InvalidParamsError` 的默认 message 加冒号，
#: 与上游 Java 解析器 `invalid(detail)` 的拼法相同。
_MESSAGE_PREFIX = "Invalid params: "


def _invalid_params(body: Any, reason: str) -> JSONResponse:
    """`-32602 Invalid params` 的响应。**复用协议库的信封生成器，不手写**。

    手写信封会在协议库改形态时静默分叉；复用则天然逐字节一致——生成器与错误类都取自
    协议库分发器 `_generate_error_response` 用的同两处，连 HTTP 状态码 200 也同。

    `message` 带违规描述：权威 Func-036 §7.3 要求 message 含违规关键词，协议库的默认
    message 只有 `Invalid params`。`data` 位放同一句，沿用既有形态。

    `request_id` 按分发器的同一规则取：非 `str`/`int` 一律置 `None`。沿革见台账 NAR-0057。
    """
    request_id = None
    if isinstance(body, dict):
        candidate = body.get("id")
        if isinstance(candidate, (str, int)):
            request_id = candidate
    return JSONResponse(
        build_error_response(
            request_id,
            InvalidParamsError(message=f"{_MESSAGE_PREFIX}{reason}", data=reason),
        ),
        status_code=200,
    )


__all__ = [
    "PART_BEARING_METHODS",
    "PartRuleViolation",
    "guarded_jsonrpc_routes",
    "validate_jsonrpc_body",
]
