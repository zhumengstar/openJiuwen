# coding: utf-8

"""外置心跳保活 ASGI 中间件（存量 wire 行为兼容补丁，不改 `agent_runtime/`）。

## 为什么这段代码活在 `agent_runtime/` 之外

`agent_runtime/tests/test_runtime_injects_no_keepalive.py` 断言 runtime 自己的出流
零注入保活帧；宿主义务 H-SERVE-6（MUST）写着「应用层保活帧由宿主接入层产出——
runtime **不产** heartbeat 帧」。本模块正是那个「宿主接入层」的一份参考实现：
纯外置 ASGI 中间件，包在 `agent_runtime.bootstrap.rest_app.create_rest_app` /
`agent_runtime.bootstrap.a2a_app.create_a2a_app` 产出的应用**外面**，只观察/改写
已经写上 wire 的字节，不读取、不依赖 runtime 的任何内部状态。

## 复现的是什么存量行为

存量 `.legacy-oracle/applications/a2a_service/orchestrator/heartbeat_runtime.py`
的 `HeartbeatRuntimeManager`：
- `interval_seconds=15`（:36）、`timeout_seconds=1800`（:37）——固定间隔定时器，
  **不被无关业务帧重置**：`_normal_loop`（:192-223）从 `start_heartbeat` 那一刻
  起，每 `interval_seconds` 无条件触发一次，直到超时或显式 `stop_heartbeat`。
- `notify_heartbeat`（:125-165）的帧形状：`contract_version="HB-CONTRACT-1.0"`、
  `request_id`、`heartbeat_type`、`status`、`timestamp`（`time.strftime("%Y-%m-%dT
  %H:%M:%SZ", time.gmtime())`）、`source`、`seq`——顺序即字典插入序（:149-157）。
- `_next_seq`（:225-240）是**单一权威计数器**——`initial`／`normal`／`end` 全部
  经它编号，`1,2,3,4,...` 绝对连续单调（`notify_heartbeat` 与 `attach_seq` 都
  经它取号，:146、:167-173）。
- `notify_heartbeat` 对 `"end"` 有幂等门（:136-144）：`request_id` 一旦进过
  `_end_forwarded` 集合，后续任何 `"end"` 直接返回 `forward_to_frontend=False`，
  从不入队——`requester_handler.py` 的 `_handle_raw_event`（:135-163）据此在
  `forward_to_frontend` 为假时直接 `return`，真实的 `"end"` 事件因此根本不会
  被封装成 a2a 事件发出去。

触发时机由 `.legacy-oracle/applications/a2a_service/orchestrator/handlers/
requester_handler.py` 的 `_handle_raw_event`（:124-168）决定：agent 产一条
`{"type":"heartbeat","data":{"heartbeat_type":"initial"|"end",...}}` 原始事件，
`heartbeat_type=="initial"` 起定时器，`heartbeat_type=="end"` 停（同一
`request_id` 的第二次 `"end"`——不论是本地定时器自己因超时先补的，还是 agent
自己后来真正跑完才发的——都会被上面那道幂等门连字节一起吞掉，从不上 wire）。

## 对外信封形状——逐字段抄自 `agent_runtime/adapters/inbound/rest/projection.py`

`to_agent_envelope`（:20-65）与 `_stamp_heartbeat_seq`
（`agent_runtime/adapters/inbound/rest/router.py:972-987`）合起来定义了心跳帧在
wire 上的精确形状与字段顺序（dict 插入序 = `json.dumps` 输出序，客户端按位取值）：

    custom_rsp_data = data, event, content, createdTime, latency, plugin
    外层            = success, agent_id, conversation_id, output, error,
                       execution_time, custom_rsp_data
    （心跳事件不在 `_EVENTS_WITH_ERROR_CODE` 里，外层没有 `error_code`；
      也不带 `display`——那只在远端帧显式携带该键时才由 `render_sub_task_inner`
      读出，心跳帧从不携带。）

内层 `data` 字段顺序抄自 `heartbeat_runtime.py:149-157` 的 `notify_heartbeat`：
`contract_version, request_id, heartbeat_type, status, timestamp, source, seq`。

`source` 固定字面量 `"a2a_service"`——不是 agent 自己产 initial/end 帧时用的
`"edp_agent"`（`.legacy-oracle/.../agents/EDPAgent/agent.py:959-978` 的
`_emit_heartbeat`），而是 `HeartbeatRuntimeManager._normal_loop` 自己硬编码的
来源（:208、:220）；`agent_runtime/tests/test_versatile_end_heartbeat.py:188`
对合成终帧同样断言 `source=="a2a_service"`，本模块的合成帧（周期 tick 与超时
终帧）与其同源同值。

`_emit_heartbeat` 的 `data` 字典里**没有 `seq` 键**（agent.py:970-977 逐行核对
过，`initial` 与 `end` 两种取值都没有）——agent 自己从不产 seq，seq 完全是
下游代理层的职责。

## 路径解析——照抄 `_match_channel_path`，不重新发明一份正则

`agent_runtime/adapters/inbound/rest/router.py:950-969` 的 `_match_channel_path`：
5 段（`project_id/agents/agent_id/conversations/conversation_id`），`v1` 版本段
在 `:189` 由调用方另行剥离（`version, _, remainder = base_path.strip("/")
.partition("/")`，只在 `version == "v1"` 时才继续匹配）。本模块内联复刻同一算法
（含 `v1` 剥离），不额外派生一份不同的切分规则；限流中间件若也需要同样的
`agent_id`/`conversation_id`，理应复用这同一份逻辑，而不是各自写一份可能漂移的
版本。

路径解析失败（不是 5 段 `.../agents/.../conversations/...` 形状——例如包在
`create_a2a_app` 产出的标准 A2A 协议应用外面）时，本中间件**整体不武装**：拿不到
合法的 `agent_id`/`conversation_id` 就无法构造符合形状的外层信封，宁可完全不
出手，也不要用错误的字段值伪造一帧。标准协议入口原本也不产这类自定义 REST
信封（其心跳/保活语义走 a2a-sdk 自己的 Task 状态），本中间件对它天然是空操作
——不武装的会话对 SSE body 完全不解析、纯字节透传，见 `_HeartbeatSession.
process_and_forward_body` 的 `enabled` 分支。

**同目录的限流中间件（`rate_limit.py`）独立复刻了同一形状的另一份判断**
（6 段、含 `v1` 一起切），两份实现各自内联、互不导入——这是本包刻意维持的
约定（包描述见 `legacy_compat_patch/__init__.py`）：每个补丁模块零依赖、
自成一体，都各自照抄 `_match_channel_path` 的算法，而不是共享一个辅助函数
制造模块间耦合。两处实现分头对照同一份权威源码（`router.py:950-969` 与
其调用点 `:189` 的 `v1` 剥离），不是同一段代码的两次调用。

## seq 编号：中间件是 wire 上唯一的权威（对齐存量单一计数器语义）

TO-BE 把 seq 编号职责分散在了两处**互不知情**的地方：
1. `router.py` 的 `_stamp_heartbeat_seq`（本文件不引用它，只读它的算法与产出
   形态）——只给**经过 router 的心跳帧**（agent 自己的 `initial`/`end`，以及
   `versatile_end_heartbeat` 合成的 `end`）编号，编号只在这几帧之间递增。
2. 本模块自己合成的周期 tick 与超时终帧。

若本模块只负责给自己合成的帧编号、对 router 已经编好号的真实帧只做「观察、
追高水位」（不改写），wire 上会出现两个独立计数器互不知情地各自递增，产生
重复的 seq——例如一次委派期间注入过几次 tick 之后，agent 真正产出的 `end`
帧仍会被 router 独立编号为一个已经被某次 tick 占用过的值。这不是本模块可以
自证清白的边界，是需要修的问题：存量的 `_next_seq` 只有一份，一切心跳帧
（`initial`/`normal`/`end`，不分谁产的）都从它取号，因此天然不会撞号。

**修法**：本模块把「观察」升级为「转发路径本身」——`wrapped_send` 不再对
SSE body 做「原样转发 + 另外解析一份副本去看」，而是用 `_SseFrameParser`
把字节切到完整的 `data: <json>\n\n` 帧边界，对**每一帧**判定：

- 不是心跳帧 → 原始字节一个不改，原样转发（`_handle_piece` 的
  `is_heartbeat` 分支为假时直接转发 `raw`）。
- 是心跳帧（不论是 router 已经编过号的真实 `initial`/`end`，还是本模块自己
  合成的 `normal`/`end`）→ 反序列化出来的 `envelope` 已经是一份独立对象，
  把 `data["seq"]` 覆盖为本模块自己维护的单一计数器 `_seq_counter` 的下一个
  值，再用 `_encode_frame` 同一套 `json.dumps(..., ensure_ascii=False)` 重新
  编码。**只字面量替换一个已存在 key 的整数值，不增删、不重排任何 key**——
  `json.loads`/`json.dumps` 对同一份内容、同样的 `ensure_ascii=False` 参数是
  确定性的（含浮点数的最短可回绕表示），因此这一改写不会在其余字段引入
  任何字节漂移；`test_rewriting_seq_in_place_reproduces_byte_identical_frame_
  elsewhere` 直接对着真实 `create_rest_app` 产出的字节实测这一点，不只是
  靠这段说明自证。
- 编号本身**必须与真正上 wire 的那一刻同一个不出让控制权的临界区完成**
  （`_send_heartbeat`，持 `_send_lock`）——本模块自己的周期 tick/超时终帧
  （`_emit`）与真实心跳帧的转发路径（`_handle_piece`）共用同一把锁、同一个
  `_seq_counter`，因此不论谁先谁后，编号顺序与实际到达 wire 的顺序严格一致。

这样，wire 上的 `initial`/`normal`.../`end` 就是单一递增序列，与存量
`_next_seq` 的语义一致；`router.py` 侧原本盖的号会被整体覆盖掉（作废，不
参与最终编号），这是预期行为，不是保留其中一部分。

## end 幂等：一次响应最多一帧 "end"

存量的第二个约束（`heartbeat_runtime.py:136-144` 的 `_end_forwarded`）：一旦
某个 `"end"` 已经决定要转发给前端（不论是超时定时器自己补的，还是 agent 真的
跑完发的），同一 `request_id` 后续任何 `"end"` 一律在服务端就地丢弃，连字节
都不产生，客户端永远只会看到一帧 `"end"`。

`_handle_piece` 对齐这一点：`self._ended` 一旦被置真（无论置真的是本模块自己
合成的超时终帧，还是转发过的一帧真实 `"end"`），后续任何解析出
`heartbeat_type == "end"` 的帧一律整体丢弃（既不转发原始字节，也不进入改写
/编号流程）——检查与置位在同一段不出让控制权的同步代码里完成（中间没有
`await`），因此定时器的超时分支与这里即便"同时"发生，也必然有严格的先后，
不会像存量偶发场景里那样需要一把显式的锁：asyncio 单线程协作式调度下，
只要临界区内没有 `await`，先后关系本身就是原子的。
"""
from __future__ import annotations

import asyncio
import json
import time
from typing import Any, Awaitable, Callable, MutableMapping, Optional

#: ASGI 的 scope 与 message 类型。**照 ASGI 规范写 `MutableMapping[str, Any]`，
#: 不写 `dict`**：Starlette/FastAPI 与 httpx 的 `ASGITransport` 都按规范标注，
#: 而 `Receive = Callable[[], Awaitable[Message]]` 的返回位是协变的——
#: `Message = dict` 会让「返回 MutableMapping 的真实 ASGI 应用」被判成不兼容，
#: 于是每一处 `HeartbeatMiddleware(app)` 都报 arg-type。运行期一字不变
#: （注解在 `from __future__ import annotations` 下本就不求值）。
Scope = MutableMapping[str, Any]
Message = MutableMapping[str, Any]
Receive = Callable[[], Awaitable[Message]]

#: SSE 数据行前缀。抽成常量而不是每处现写 `len("data:")`——
#: 后者的切片写法 `text[len("data:") :]` 会被上游扫描按「冒号前有空格」报，
#: 而去掉那个空格又与 PEP 8 对复杂切片的要求相悖。抽常量两头都不占。
_SSE_DATA_PREFIX = "data:"
_SSE_DATA_PREFIX_LEN = len(_SSE_DATA_PREFIX)
Send = Callable[[Message], Awaitable[None]]
ASGIApp = Callable[[Scope, Receive, Send], Awaitable[None]]

#: 心跳契约字面量——逐字抄自存量（见模块 docstring）。
_HB_CONTRACT_VERSION = "HB-CONTRACT-1.0"
_HB_SOURCE = "a2a_service"
_HB_TIME_FORMAT = "%Y-%m-%dT%H:%M:%SZ"

#: 自定义 REST 路由模板的固定关键字段，抄自
#: `agent_runtime/adapters/inbound/rest/router.py:950` 的 `_ROUTE_SEGMENTS`。
_ROUTE_SEGMENTS = ("agents", "conversations")

#: 存量默认值，抄自 `heartbeat_runtime.py:36-37`。测试需要更短的间隔时，
#: 直接给 `HeartbeatMiddleware(...)` 传参覆盖——不在此处为了可测性放宽 legacy
#: 那条 `timeout_seconds = max(timeout_seconds, interval_seconds + 1)` 的钳制
#: （那条钳制服务于生产默认值的自洽性，测试要的是更短、彼此独立的两个数）。
DEFAULT_INTERVAL_SECONDS: float = 15.0
DEFAULT_TIMEOUT_SECONDS: float = 1800.0

#: 安全下限——只是防御性钳制，从不出现在 wire 上（数值本身不是任何字段的值），
#: 对齐存量 `heartbeat_runtime.py:44-45` 的 `max(int(interval_seconds), 1)` /
#: `max(int(timeout_seconds), interval_seconds + 1)` 的保护意图，但不照抄它
#: 「timeout 必须比 interval 大 1」这条互相牵制的钳制——测试场景需要两个独立
#: 给定的小数字，这条下限只挡真正会失控的 0/负数（例如 `interval_seconds=0`
#: 会让 `_normal_loop` 变成 `asyncio.sleep(0)` 忙轮询）。
_MIN_INTERVAL_SECONDS: float = 0.001
_MIN_TIMEOUT_SECONDS: float = 0.001


def _match_channel_path(path: str) -> Optional[tuple[str, str, str]]:
    """5 段路径解析，算法与 `v1` 剥离逐条抄自
    `agent_runtime/adapters/inbound/rest/router.py` 的 `_match_channel_path`
    （:953-969）与其调用点的版本段剥离（:189）。

    输入是完整请求路径（如 `/v1/proj/agents/a/conversations/conv1`），
    不是已经剥过 `v1` 的剩余段——本中间件包在应用最外层，拿到的是原始
    `scope["path"]`，没有框架路由替它先剥掉版本段。

    **已知边界（未处理，留给部署侧注意）**：若宿主把应用挂载在非根路径下
    （ASGI 的 `scope["root_path"]` 非空，如 `/api`），`scope["path"]` 里会
    带着这段挂载前缀，而 Starlette 自己的路由匹配用的是「`path` 去掉
    `root_path`」之后的剩余部分——两者对同一次请求可能给出不同的匹配结果
    （中间件因为多出的前缀判不出 5 段形状而不武装，即便下游路由其实命中）。
    `rate_limit.py` 的同名函数有同样的边界。本次改动的范围只是「纯外置、
    照抄既有算法」，不含挂载前缀的归一化，如实记录、不在此顺手扩展范围。
    """
    version, _, remainder = path.strip("/").partition("/")
    if version != "v1":
        return None
    parts = [p for p in remainder.split("/") if p]
    if len(parts) != 5:
        return None
    project_id, kw_agents, agent_id, kw_convs, conversation_id = parts
    if (kw_agents, kw_convs) != _ROUTE_SEGMENTS:
        return None
    return project_id, agent_id, conversation_id


def _is_event_stream(headers: Any) -> bool:
    """`http.response.start` 的 `headers` 是 `[(bytes, bytes), ...]`
    （ASGI 规范）。取 `content-type`，容忍大小写与附加的 `; charset=...`。
    """
    for item in headers or ():
        try:
            key, value = item
        except (TypeError, ValueError):
            continue
        if isinstance(key, bytes) and key.lower() == b"content-type":
            return isinstance(value, bytes) and b"text/event-stream" in value.lower()
    return False


def _build_envelope(
    *,
    agent_id: str,
    conversation_id: str,
    request_id: str,
    heartbeat_type: str,
    status: str,
    seq: int,
    elapsed: float,
) -> dict[str, Any]:
    """构造合成心跳帧的外层信封。字段与字段顺序见模块 docstring 的引用段。

    `seq` 形参只是占位——真正上 wire 的值由 `_send_heartbeat` 在持锁那一刻
    覆盖（见模块 docstring「seq 编号」小节），调用方不需要、也不应该自己算好
    再传进来。
    """
    data: dict[str, Any] = {
        "contract_version": _HB_CONTRACT_VERSION,
        "request_id": request_id,
        "heartbeat_type": heartbeat_type,
        "status": status,
        "timestamp": time.strftime(_HB_TIME_FORMAT, time.gmtime()),
        "source": _HB_SOURCE,
        "seq": seq,
    }
    custom_rsp_data: dict[str, Any] = {
        "data": data,
        "event": "heartbeat",
        "content": "",
        "createdTime": int(time.time() * 1000),
        "latency": "",
        "plugin": "",
    }
    return {
        "success": True,
        "agent_id": agent_id,
        "conversation_id": conversation_id,
        "output": "",
        "error": "",
        "execution_time": elapsed,
        "custom_rsp_data": custom_rsp_data,
    }


def _encode_frame(envelope: dict[str, Any]) -> bytes:
    return f"data: {json.dumps(envelope, ensure_ascii=False)}\n\n".encode("utf-8")


class _SseFrameParser:
    """从任意切法的 ASGI body 字节流里切出完整的 `data: <json>\\n\\n` 帧。

    **按字节缓冲，不按字符缓冲**：分隔符 `\\n\\n` 全是单字节 ASCII，切分点必然
    落在一个完整 JSON 对象结束之后——因此按字节找分隔符永远不会切在一个多字节
    UTF-8 字符中间；只有攒够一整帧才做 `.decode()`，避免一次 ASGI send 恰好在
    多字节字符中间断开导致的解码错误。

    每一项返回 `(该帧的原始字节含尾部分隔符, 解析出的信封或 None)`——两者都给,
    是因为调用方（`_HeartbeatSession.process_and_forward_body`）需要「非心跳帧
    原始字节一个不能改」与「心跳帧要在结构化层面改写 seq 后重新编码」两种不同
    的转发方式，解析失败（不是 `data:` 开头、payload 不是合法 JSON、或顶层不是
    对象）时 `envelope` 为 `None`，此时按「原样转发这段原始字节」处理，不因为
    解析不出结构就丢字节。
    """

    def __init__(self) -> None:
        self._buf = bytearray()

    def feed(self, chunk: bytes) -> list[tuple[bytes, Optional[dict[str, Any]]]]:
        if chunk:
            self._buf.extend(chunk)
        frames: list[tuple[bytes, Optional[dict[str, Any]]]] = []
        while True:
            idx = self._buf.find(b"\n\n")
            if idx == -1:
                break
            raw = bytes(self._buf[: idx + 2])
            del self._buf[: idx + 2]
            text = raw.decode("utf-8", errors="replace").strip()
            envelope: Optional[dict[str, Any]] = None
            if text.startswith(_SSE_DATA_PREFIX):
                payload = text[_SSE_DATA_PREFIX_LEN:].strip()
                if payload:
                    try:
                        parsed = json.loads(payload)
                    # `json.JSONDecodeError` 是 `ValueError` 的子类，两个一起写
                    # 是在同一个 except 里重复捕获同类异常（华为 G.ERR.09）。
                    # 只留父类：`json.loads` 的解析失败本来就以 `ValueError` 到达，
                    # 覆盖面一个字没少。
                    except ValueError:
                        parsed = None
                    if isinstance(parsed, dict):
                        envelope = parsed
            frames.append((raw, envelope))
        return frames

    def flush_incomplete(self) -> bytes:
        """流已经跑完（`more_body=False`）时，把还没凑满一个 `\\n\\n` 边界的
        残留字节原样吐出——这是应用自己产出的真实字节，形状不完整也不能因此
        悄悄丢弃它。
        """
        raw = bytes(self._buf)
        self._buf.clear()
        return raw


class _HeartbeatSession:
    """单次响应作用域的心跳状态机——随响应结束而消失，不跨请求。"""

    def __init__(
        self,
        *,
        send: Send,
        interval_seconds: float,
        timeout_seconds: float,
        agent_id: Optional[str],
        conversation_id: Optional[str],
        enabled: bool,
    ) -> None:
        self._send = send
        self._interval = interval_seconds
        self._timeout = timeout_seconds
        self._agent_id = agent_id or ""
        self._conversation_id = conversation_id or ""
        self.enabled = enabled

        #: 出向 send 的唯一入口锁——透传帧与合成帧共用同一把锁，任何时刻至多
        #: 一次真实 ASGI send 在途，避免同一条连接上的并发写；同时也是 seq
        #: 编号的临界区（见 `_send_heartbeat`）。
        self._send_lock = asyncio.Lock()
        self._parser = _SseFrameParser()

        self.is_sse = False
        #: wire 上唯一的 seq 权威——见模块 docstring「seq 编号」小节。只在
        #: `_send_heartbeat` 里递增，且递增与实际 send 是同一个临界区。
        self._seq_counter = 0
        self._request_id: Optional[str] = None
        self._armed = False
        #: 已经转发过一帧 "end"（本中间件自己合成的超时终帧，或转发过的一帧
        #: 真实 "end"，不分先后）。一旦为真，后续任何 "end" 整体丢弃——对齐
        #: 存量 `_end_forwarded` 的幂等门（见模块 docstring「end 幂等」小节）。
        self._ended = False
        #: 响应已经不可能再被本中间件写入——自然结束、客户端断连，或已发过
        #: 终帧。一旦为真，`_emit` 一律放弃发送（真实帧的转发不受这个标志
        #: 影响，见 `_send_heartbeat` 的 `gate_on_stopped` 形参）。
        self._stopped = False
        self._start_response_monotonic: Optional[float] = None
        self._deadline_started_monotonic: Optional[float] = None
        self._timer_task: Optional[asyncio.Task[Any]] = None

    # ── 生命周期钩子（由中间件 `__call__` 驱动） ─────────────────────

    def observe_response_start(self) -> None:
        self._start_response_monotonic = time.monotonic()

    async def forward(self, message: Message) -> None:
        """把一条消息（应用自己的原始帧，或已经就地改写过的帧）经唯一的锁
        送上真实 send。不做 seq 编号——需要编号的心跳帧走 `_send_heartbeat`。
        """
        async with self._send_lock:
            await self._send(message)

    async def process_and_forward_body(self, chunk: bytes, more_body: bool) -> None:
        """SSE body 的转发入口：按帧边界处理，而不是原样透传整段 ASGI chunk。

        `enabled=False`（路径没匹配上 5 段自定义 REST 形状）时完全不解析、
        单次原样转发——保持与「不武装」语义一致的最小介入面，见模块 docstring
        「路径解析」小节。
        """
        if not self.enabled:
            await self.forward(
                {"type": "http.response.body", "body": chunk, "more_body": more_body}
            )
            if not more_body:
                await self.on_stream_complete()
            return

        pieces = self._parser.feed(chunk)
        if not more_body:
            leftover = self._parser.flush_incomplete()
            if leftover:
                pieces.append((leftover, None))

        for raw, envelope in pieces:
            await self._handle_piece(raw, envelope)

        if not more_body:
            # 应用自己的流到此为止：停表，不再合成任何帧；再补一条空的收尾
            # 消息把 `more_body=False` 这个终态信号如实传下去——上面的循环里
            # 真正携带这个标志的那一帧完全可能被 Finding 2 的幂等门丢弃掉
            # （例如流的最后一帧恰好是被判重的 "end"），所以不能把终态标志
            # 寄生在某一个可能被丢弃的帧上，必须单独、无条件地发一次。
            await self.on_stream_complete()
            await self.forward({"type": "http.response.body", "body": b"", "more_body": False})

    async def on_stream_complete(self) -> None:
        """应用自身的流已经跑完（`more_body=False`）。停表，不再合成任何帧——
        连接即将关闭，这之后的合成 send 没有意义。
        """
        self._stopped = True
        await self._cancel_timer()

    async def on_disconnect(self) -> None:
        """收到 `http.disconnect`。立即停表——继续合成 send 会作用在一条死
        连接上。
        """
        self._stopped = True
        await self._cancel_timer()

    # ── 单帧处理：判定→（幂等丢弃 / 原样转发 / 改写转发） ───────────────

    async def _handle_piece(self, raw: bytes, envelope: Optional[dict[str, Any]]) -> None:
        data: Optional[dict[str, Any]] = None
        if envelope is not None:
            inner = envelope.get("custom_rsp_data")
            if isinstance(inner, dict) and inner.get("event") == "heartbeat":
                candidate = inner.get("data")
                if isinstance(candidate, dict):
                    data = candidate

        if data is None:
            # 非心跳帧（或形状不对的心跳帧）：原始字节一个不改，原样转发。
            await self.forward({"type": "http.response.body", "body": raw, "more_body": True})
            return

        heartbeat_type = data.get("heartbeat_type")
        if heartbeat_type == "end":
            # Finding 2：end 幂等——检查与置位在同一段没有 `await` 的同步代码
            # 里完成，见模块 docstring「end 幂等」小节。
            if self._ended:
                return  # 整帧丢弃：既不转发，也不进入改写/编号流程。
            self._ended = True
            self._armed = False
            await self._cancel_timer()
        elif heartbeat_type == "initial":
            # 重启语义与存量一致：`heartbeat_runtime.py:66-68` 的
            # `start_heartbeat` 先 `stop_heartbeat(..., mark_end=False)`
            # 再起新一轮。
            await self._cancel_timer()
            self._ended = False
            request_id = data.get("request_id")
            self._request_id = (
                request_id if isinstance(request_id, str) and request_id else self._conversation_id
            )
            self._deadline_started_monotonic = time.monotonic()
            self._armed = True
            if not self._stopped:
                self._timer_task = asyncio.create_task(self._normal_loop())
        # "normal" 及其余取值：不改变状态机，直接走下面的改写转发。

        # **不用 `assert` 帮类型检查**（华为 G.TES.01：生产代码禁用 assert）——
        # `python -O` 下 assert 整条被优化掉，那时它既不校验也不报错。
        # 这里用一个真判断：`data` 非空则 `envelope` 必非空是上面那段的不变量，
        # 万一被破坏，早退比带着 `None` 往下走更容易查。
        if envelope is None:
            return
        await self._send_heartbeat(envelope, gate_on_stopped=False)

    async def _cancel_timer(self) -> None:
        task, self._timer_task = self._timer_task, None
        if task is not None and not task.done():
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass

    async def _normal_loop(self) -> None:
        """固定间隔定时器，逐条对齐存量 `heartbeat_runtime.py:192-223` 的
        `_normal_loop`——**不被业务帧重置**，从武装那一刻起每 `interval` 触发
        一次，直到超时或被 `_handle_piece`/`on_stream_complete`/`on_disconnect`
        取消。
        """
        while True:
            await asyncio.sleep(self._interval)
            if self._stopped or self._ended or not self._armed:
                return
            started = self._deadline_started_monotonic or time.monotonic()
            elapsed_since_initial = time.monotonic() - started
            if elapsed_since_initial >= self._timeout:
                if self._ended:
                    # 真实的 "end" 已经在这次 `sleep` 期间抢先转发并置位——
                    # 本轮不再补发合成终帧（Finding 2 的对称情形：真实 end
                    # 先到，合成终帧后到）。
                    self._armed = False
                    return
                self._ended = True
                self._armed = False
                await self._emit(heartbeat_type="end", status="timeout")
                return
            await self._emit(heartbeat_type="normal", status="processing")

    async def _emit(self, *, heartbeat_type: str, status: str) -> None:
        """构造并尝试发送一帧本中间件自己合成的心跳帧（周期 tick 或超时终帧）。"""
        envelope = _build_envelope(
            agent_id=self._agent_id,
            conversation_id=self._conversation_id,
            request_id=self._request_id or self._conversation_id,
            heartbeat_type=heartbeat_type,
            status=status,
            seq=0,
            elapsed=self._elapsed(),
        )
        await self._send_heartbeat(envelope, gate_on_stopped=True)

    async def _send_heartbeat(self, envelope: dict[str, Any], *, gate_on_stopped: bool) -> None:
        """给一帧心跳分配 seq、编码、发送——三步是同一个不出让控制权的临界区。

        **编号与真正上 wire 必须是同一个临界区**：这是唯一能保证「seq 数值的
        先后」与「字节真正抵达 wire 的先后」严格一致的办法（Finding 1）。
        真实心跳帧的转发路径（`_handle_piece`）与本中间件自己合成的
        `normal`/`end`（`_emit`）共用同一把 `_send_lock`、同一个
        `_seq_counter`，因此是 wire 上唯一的序号权威，对齐存量单一计数器
        `_next_seq` 的语义。

        `gate_on_stopped`：真实帧一律转发（不因为 `_stopped` 就吞掉应用自己
        产出的真实字节——存量与此前实现都是这个语义）；只有本中间件自己要
        合成新帧时才需要在持锁的那一刻重新判定 `_stopped`——`_emit` 可能在
        `asyncio.sleep` 醒来后才排上锁，等锁期间 `_handle_piece`/
        `on_stream_complete`/`on_disconnect` 完全可能已经把响应判定为终态，
        不在锁内复检就会在终帧之后再补发一帧，或者对着一条已经关闭的连接
        调用 send()。
        """
        data = envelope["custom_rsp_data"]["data"]
        async with self._send_lock:
            if gate_on_stopped and self._stopped:
                return
            self._seq_counter += 1
            data["seq"] = self._seq_counter
            frame = _encode_frame(envelope)
            await self._send({"type": "http.response.body", "body": frame, "more_body": True})

    def _elapsed(self) -> float:
        if self._start_response_monotonic is None:
            return 0.0
        return time.monotonic() - self._start_response_monotonic


class HeartbeatMiddleware:
    """纯外置 ASGI 中间件：复现存量 `HeartbeatRuntimeManager` 的周期保活与
    超时终帧，不改、不读 `agent_runtime/` 的任何内部状态。

    用法：`app = HeartbeatMiddleware(create_rest_app(handler))`——包在宿主
    组装出的应用最外层。对非 `text/event-stream` 响应、非 5 段自定义 REST
    路径的流，本中间件是纯透传（不改一个字节、不多发一帧）；对匹配上的
    SSE 流，心跳帧（不论真实还是合成）的 seq 由本中间件统一编号、重复的
    "end" 帧会被幂等丢弃，除此之外的字节原样转发。

    `interval_seconds`/`timeout_seconds` 默认对齐存量
    （`heartbeat_runtime.py:36-37`），测试场景可传更短的值——不做生产钳制
    （legacy 的 `timeout_seconds = max(timeout, interval+1)` 是生产默认值的
    自洽保护，不是本中间件必须继承的行为；测试需要两个独立的短数字），但仍
    钳制一个远低于任何合理配置的安全下限，避免 `interval_seconds<=0` 之类
    的取值让 `_normal_loop` 忙轮询（对齐存量 `heartbeat_runtime.py:44-45`
    的防御意图，见 `_MIN_INTERVAL_SECONDS`/`_MIN_TIMEOUT_SECONDS`）。
    """

    def __init__(
        self,
        app: ASGIApp,
        *,
        interval_seconds: float = DEFAULT_INTERVAL_SECONDS,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
    ) -> None:
        self._app = app
        self._interval_seconds = max(float(interval_seconds), _MIN_INTERVAL_SECONDS)
        self._timeout_seconds = max(float(timeout_seconds), _MIN_TIMEOUT_SECONDS)

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope.get("type") != "http":
            await self._app(scope, receive, send)
            return

        matched = _match_channel_path(scope.get("path", "") or "")
        session = _HeartbeatSession(
            send=send,
            interval_seconds=self._interval_seconds,
            timeout_seconds=self._timeout_seconds,
            agent_id=matched[1] if matched else None,
            conversation_id=matched[2] if matched else None,
            enabled=matched is not None,
        )

        async def wrapped_receive() -> Message:
            message = await receive()
            if message.get("type") == "http.disconnect":
                # 立即停表：这之后不得再尝试合成 send()（会作用在死连接上）。
                await session.on_disconnect()
            return message

        async def wrapped_send(message: Message) -> None:
            mtype = message.get("type")
            if mtype == "http.response.start":
                session.is_sse = _is_event_stream(message.get("headers"))
                session.observe_response_start()
                await session.forward(message)
                return
            if mtype == "http.response.body" and session.is_sse:
                body = message.get("body") or b""
                more_body = bool(message.get("more_body", False))
                await session.process_and_forward_body(body, more_body)
                return
            await session.forward(message)

        try:
            await self._app(scope, wrapped_receive, wrapped_send)
        finally:
            # 兜底：应用异常退出、或提前返回而没有自然产出 more_body=False
            # 的收尾帧时，仍要确保定时器任务被取消、不残留悬空任务。
            await session.on_stream_complete()
