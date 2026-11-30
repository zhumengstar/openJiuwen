# coding: utf-8
"""存量入口限流的纯外部 ASGI 中间件复刻。

对照的存量实现（只读、不导入）：
  `.legacy-oracle/applications/a2a_service/api/dispatch.py`
    - 常量 + Lua 脚本 + `_get_rate_limit_config` + `_check_rate_limit`：行 87-324
    - `dispatch()` 路由里对 `_check_rate_limit` 的调用与两条拒绝分支：行 893-967

本模块**不**依赖、**不**导入 `agent_runtime/` 任何内容——它是包裹在宿主
`create_rest_app`/`create_a2a_app` 产出的 ASGI app 外层的独立中间件，按
ASGI 原始 `scope["path"]` 自行判断是否命中限流路由形态，与 runtime 内部
路由实现（`agent_runtime/adapters/inbound/rest/router.py`）解耦——中间件
在运行时前面拦截，永远看不到 runtime 是否真的存在这条路由；命中判断只依赖
公开的 URL 形态（`/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`），
这与该文件 `_match_channel_path`（行 953-969）判断的是同一形态，但为保持本包
零导入依赖而在本文件独立复刻，不做代码复用。
"""

from __future__ import annotations

import json
import os
import time
import uuid
from typing import Any, Awaitable, Callable, Mapping, MutableMapping, Optional, Tuple

# ── 存量常量（逐字对照 dispatch.py:87-94） ──────────────────────────────
ERROR_CODE_RATE_LIMIT_EXCEEDED = "100001"
ERROR_MSG_RATE_LIMIT_EXCEEDED = "系统超负载，请在稍后重试"
DEFAULT_SESSION_MAX_REQUESTS = 1
DEFAULT_SESSION_WINDOW_SECONDS = 10
DEFAULT_GLOBAL_MAX_REQUESTS = 10
DEFAULT_GLOBAL_WINDOW_SECONDS = 10

# ── 路径匹配（对照 dispatch.py 里被 REST 入口复用的路由形态） ───────────
# REST 侧路由形态见 agent_runtime/adapters/inbound/rest/router.py:950-969
# 的 `_ROUTE_SEGMENTS = ("agents", "conversations")` 与 `_match_channel_path`：
# `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`，5 段
# 通配路径（不含 `v1`）。本中间件直接在原始 ASGI path 上匹配，含 `v1` 共 6 段。
_ROUTE_KEYWORDS = ("agents", "conversations")


def _match_channel_path(path: str) -> Optional[Tuple[str, str, str]]:
    """匹配 `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`。

    不命中返回 None。只做形态匹配，不做业务校验（agent_id/conversation_id
    是否合法留给下游 app 处理）。
    """
    parts = [p for p in path.strip("/").split("/") if p]
    if len(parts) != 6:
        return None
    version, project_id, kw_agents, agent_id, kw_convs, conversation_id = parts
    if version != "v1":
        return None
    if (kw_agents, kw_convs) != _ROUTE_KEYWORDS:
        return None
    return project_id, agent_id, conversation_id


# ── Lua 原子检查+登记脚本 —— 逐字节复制自 dispatch.py:96-161，不得手打 ──
_RATE_LIMIT_ATOMIC_LUA = """
-- KEYS[1]: session_rate_limit_key
-- KEYS[2]: global_rate_limit_key
-- ARGV[1]: current_time
-- ARGV[2]: session_window_start
-- ARGV[3]: session_max_requests
-- ARGV[4]: session_expire_seconds
-- ARGV[5]: global_window_start
-- ARGV[6]: global_max_requests
-- ARGV[7]: global_expire_seconds
-- ARGV[8]: conversation_id
-- ARGV[9]: session_member
-- ARGV[10]: global_member

local session_key = KEYS[1]
local global_key = KEYS[2]

local current_time = tonumber(ARGV[1])
local session_window_start = tonumber(ARGV[2])
local session_max_requests = tonumber(ARGV[3])
local session_expire_seconds = tonumber(ARGV[4])
local global_window_start = tonumber(ARGV[5])
local global_max_requests = tonumber(ARGV[6])
local global_expire_seconds = tonumber(ARGV[7])
local conversation_id = ARGV[8]
local session_member = ARGV[9]
local global_member = ARGV[10]

redis.call('ZREMRANGEBYSCORE', session_key, '-inf', session_window_start)
local session_requests = tonumber(redis.call('ZCARD', session_key))
if session_requests >= session_max_requests then
    return {0, 'session', session_requests, -1}
end

redis.call('ZREMRANGEBYSCORE', global_key, '-inf', global_window_start)
local global_requests = tonumber(redis.call('ZCARD', global_key))

local session_exists_in_global = 0
if global_requests >= global_max_requests then
    local prefix = conversation_id .. ':'
    local cursor = '0'
    repeat
        local scan_result = redis.call('ZSCAN', global_key, cursor, 'MATCH', prefix .. '*', 'COUNT', 100)
        cursor = scan_result[1]
        local members = scan_result[2]
        if members ~= nil and #members > 0 then
            session_exists_in_global = 1
            break
        end
    until cursor == '0'
end

if global_requests >= global_max_requests and session_exists_in_global == 0 then
    return {0, 'global', session_requests, global_requests}
end

redis.call('ZADD', session_key, current_time, session_member)
redis.call('EXPIRE', session_key, session_expire_seconds)
redis.call('ZADD', global_key, current_time, global_member)
redis.call('EXPIRE', global_key, global_expire_seconds)

if session_exists_in_global == 1 then
    return {1, 'ok_existing', session_requests + 1, global_requests + 1}
end
return {1, 'ok', session_requests + 1, global_requests + 1}
"""


def _positive_int(value: object, default: int) -> int:
    """逐字对照 dispatch.py:164-171。

    **不给 `value` 加 `isinstance` 收窄**：存量对任意对象直接 `int(...)`，
    定义了 `__int__` 的对象照样能转成功。加收窄会让那类输入落到 `default`，
    是行为变化——而本件的全部价值就是与存量逐字节同行为。

    故这里靠 `type: ignore` 而不是靠改代码。**错误码此前写的是 `arg-type`，
    而 mypy 实际报的是 `call-overload`**——码不对就等于没写，
    这一行的忽略从来没生效过（2026-09-10 由新加的「mypy 错误数不比基线多」
    那道准出抓到）。
    """
    try:
        parsed = int(value)  # type: ignore[call-overload]
        if parsed > 0:
            return parsed
    except (TypeError, ValueError):
        pass
    return default


class _BufferedReceive:
    """包一层的 ASGI `receive`：把 body 缓冲一次，回放给两个消费者。

    背景（设计要求逐字引用见调用方文档）：中间件要知道请求体里的 `stream`
    字段才能决定拒绝响应的形态（JSON 还是 SSE），但只有**判定拒绝**时才
    真正需要这个字段；如果放行，下游 app（真正的业务处理）还要完整读一遍
    同一个 body。ASGI 的 `receive()` 队列只能耗尽一次——中间件读过一次后，
    如果把原始 `receive` 原样转交给下游，下游再调用就会拿到空/挂起。

    做法：先用 `drain()` 耗尽一次底层 receive、把所有消息按序缓冲下来；
    之后不管中间件判定放行还是拒绝，都把 **本包装对象自己**（而不是原始
    receive）交给下游——下游第一次调用先重放缓冲区里的消息，缓冲区放完了
    才会退回到调用底层 receive（正常场景不会走到，因为 http.request 系列
    消息在 `more_body=False` 前已经全部被 `drain()` 收完）。
    """

    def __init__(self, receive: Callable[[], Awaitable[MutableMapping[str, Any]]]) -> None:
        self._receive = receive
        self._buffered: Optional[list] = None
        self._replay_index = 0

    async def drain(self) -> bytes:
        """耗尽底层 receive 直到 `more_body` 为假（或收到非 http.request 消息），
        把沿途所有消息原样缓冲，返回拼好的完整 body 字节。
        """
        if self._buffered is not None:
            return b"".join(
                m.get("body", b"") for m in self._buffered if m.get("type") == "http.request"
            )
        messages: list = []
        body_parts: list = []
        while True:
            message = await self._receive()
            messages.append(message)
            if message.get("type") == "http.request":
                body_parts.append(message.get("body", b"") or b"")
                if not message.get("more_body", False):
                    break
            else:
                # 例如客户端提前断开（http.disconnect）：停止耗尽，把这条也
                # 缓冲下来一并回放给下游，让下游自己看到断开信号。
                break
        self._buffered = messages
        return b"".join(body_parts)

    async def __call__(self) -> MutableMapping[str, Any]:
        if self._buffered is not None and self._replay_index < len(self._buffered):
            message = self._buffered[self._replay_index]
            self._replay_index += 1
            return message
        return await self._receive()


def _get_header(scope: Mapping[str, Any], name: bytes) -> str:
    for key, value in scope.get("headers") or []:
        if key.lower() == name:
            try:
                return value.decode("latin-1")
            except Exception:
                return ""
    return ""


def _try_parse_json_dict(raw_body: bytes, content_type: str) -> Optional[dict]:
    """只有「会走到存量 `_check_rate_limit` 那一步」的请求才需要真正解析。

    存量 `_dispatch_body`（dispatch.py:777-846）在到达限流检查（行 894）之前，
    对 content-type 非 JSON（778-798 → 415）、JSON 解析失败（800-823 → 400）、
    body 非 dict（825-846 → 400）这三种情况都**提前 return**，从未调用
    `_check_rate_limit`——即从未对 Redis 产生 ZADD 副作用。

    本中间件与下游 app 分处两个 ASGI 层：如果不复刻这道前置校验，对畸形
    请求也去跑一次 Lua 脚本（哪怕最终仍判定放行、把请求转发给下游由它自己
    返回 415/400），这次 Lua 执行本身仍会在允许的分支里往 Redis 里 ZADD
    一条记录、消耗掉一个限流名额——而存量对这类请求根本不消耗名额。
    两侧在「畸形请求之后紧跟一个合法请求是否被限流」这件事上会产生真实分歧。

    因此：三项校验任一不过，直接返回 None，中间件对这次请求整体让路
    （既不查限流也不拦截），交给下游 app 自己产出与存量等价的 415/400。
    """
    if "application/json" not in (content_type or "").lower():
        return None
    try:
        parsed = json.loads(raw_body.decode("utf-8"))
    except Exception:
        return None
    if not isinstance(parsed, dict):
        return None
    return parsed


#: 集群引导节点表（逗号分隔的 `ip:port`）。**取存量投产补丁同名的变量**，
#: 现场沿用同一套配置即可，不必为本补丁另记一套。
CLUSTER_NODES_ENV = "REDIS_CLUSTER_NODES"

#: 单入口集群开关（老形态，兼容）。
CLUSTER_FLAG_ENV = "REDIS_CLUSTER"


def _cluster_from_env() -> "tuple[bool, list[dict[str, Any]]]":
    """判定是否集群模式，并给出引导节点表。

    ## 为什么要有这一档

    存量在 Redis Cluster 下有一个**投产阻断级**缺陷：限流的 Lua 携带 session 与
    global 两个 key，而集群要求同一 EVAL 的 key 落在同一 hash slot；存量键名没有
    hash tag，两个键必落不同槽，客户端侧 100% 抛
    `Keys in request don't hash to the same slot`。该异常被存量的 fail-open 吞掉、
    请求继续，最终表现为 **HTTP 200 + 0 字节响应**，调用方完全看不出失败。
    （工单 `202609011547`，2026-08-29 起投产阻断，定位于 09-01。）

    本补丁逐字节复刻存量行为，**也就复刻了这个缺陷**。单机形态下它不显形
    （无 slot 概念），集群形态下必现。

    ## 取舍：为什么用开关而不是无条件加 hash tag

    加 hash tag 会改变键名（`edp_agent` → `{edp_agent}`），**与存量的键面不再一致**
    ——灰度期存量与本版并存时，两侧的限流计数不共享。

    所以按存量投产补丁的同一形态处理：**两个开关都不设 = 与存量逐字节一致**
    （单机客户端、键名无 hash tag，单机部署零影响）；设了任一个才切集群客户端
    并加 hash tag。集群下不加必挂，这时键面一致已无意义。
    """
    raw = (os.environ.get(CLUSTER_NODES_ENV) or "").strip()
    if raw:
        nodes = []
        for item in raw.split(","):
            item = item.strip()
            if not item:
                continue
            host, _, port = item.rpartition(":")
            if not host:
                raise ValueError(
                    f"{CLUSTER_NODES_ENV} 的节点 {item!r} 不是 `ip:port` 形态")
            nodes.append({"host": host, "port": int(port)})
        if not nodes:
            raise ValueError(f"{CLUSTER_NODES_ENV} 设了值但解析不出任何节点")
        return True, nodes
    flag = (os.environ.get(CLUSTER_FLAG_ENV) or "").strip().lower()
    return flag in ("1", "true", "yes", "on"), []


class RateLimitMiddleware:
    """存量入口限流的纯外部复刻，Starlette `app.add_middleware` 惯用签名。

    用法::

        app.add_middleware(
            RateLimitMiddleware,
            redis_url="redis://localhost:6379/0",
        )

    或直接注入已建好的 `redis.asyncio.Redis` 实例（宿主已有连接池时用这条）::

        app.add_middleware(RateLimitMiddleware, redis_client=existing_client)

    仅拦截 **POST 且路径形状为**
    `/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`
    的请求（对照 `agent_runtime/adapters/inbound/rest/router.py:950-969`
    `_ROUTE_SEGMENTS`/`_match_channel_path` 判断的同一形态）；其余请求原样放行、
    不发起任何 Redis 调用。
    """

    def __init__(
        self,
        app: Callable[..., Awaitable[None]],
        *,
        redis_client: Any = None,
        redis_url: Optional[str] = None,
        session_max_requests: int = DEFAULT_SESSION_MAX_REQUESTS,
        session_window_seconds: int = DEFAULT_SESSION_WINDOW_SECONDS,
        global_max_requests: int = DEFAULT_GLOBAL_MAX_REQUESTS,
        global_window_seconds: int = DEFAULT_GLOBAL_WINDOW_SECONDS,
        # 按 agent_id 覆盖整套配置，逐字对照 dispatch.py:199-207 的
        # `config_map`——命中即**整体替换**默认配置（不与默认值合并），
        # 与存量 `config_map.get(agent_id, default_config)` 语义一致。
        # 存量里唯一的条目 "edp_agent" 与默认配置逐字段相同（dispatch.py
        # 200-206 vs 192-198），并无实际差异——这里不替它编一个不存在的
        # 差异，只是把这个扩展点留给宿主，需要时可传
        # `rate_limit_config={"some_agent": {...}}` 覆盖。
        rate_limit_config: Optional[Mapping[str, Mapping[str, Any]]] = None,
    ) -> None:
        self.app = app
        #: 集群模式与引导节点：决定客户端类型与键名是否带 hash tag。
        self._cluster, self._cluster_nodes = _cluster_from_env()
        if redis_client is not None:
            # 宿主自己注入的客户端：**是不是集群由宿主负责**，本补丁只按
            # 环境变量决定键名形态——注入集群客户端却不设开关会退回无 hash tag，
            # 那时两个键跨槽，与存量在集群下的表现一致（即同样会挂）。
            self._redis = redis_client
        elif redis_url and self._cluster:
            from redis.asyncio.cluster import ClusterNode, RedisCluster

            # **整表引导，不吊在单个入口上**：给了节点表就全表传进去，
            # 首节点宕机时其余节点仍能引导；只给 URL 时退回单入口。
            if self._cluster_nodes:
                self._redis = RedisCluster(
                    startup_nodes=[
                        ClusterNode(n["host"], n["port"]) for n in self._cluster_nodes
                    ],
                    decode_responses=True,
                )
            else:
                self._redis = RedisCluster.from_url(
                    redis_url.replace("redis+cluster://", "redis://", 1),
                    decode_responses=True,
                )
        elif redis_url:
            import redis.asyncio as aioredis

            # decode_responses=True, protocol=2：对照存量
            # `.legacy-oracle/applications/a2a_service/common/redis_client.py:32`
            # 的 `RedisClient.connect`，保证 Lua 返回的 reason 字符串直接是
            # str 而非 bytes。
            self._redis = aioredis.from_url(redis_url, decode_responses=True, protocol=2)
        else:
            self._redis = None

        self._session_max_requests = _positive_int(
            session_max_requests, DEFAULT_SESSION_MAX_REQUESTS
        )
        self._session_window_seconds = _positive_int(
            session_window_seconds, DEFAULT_SESSION_WINDOW_SECONDS
        )
        self._global_max_requests = _positive_int(
            global_max_requests, DEFAULT_GLOBAL_MAX_REQUESTS
        )
        self._global_window_seconds = _positive_int(
            global_window_seconds, DEFAULT_GLOBAL_WINDOW_SECONDS
        )
        self._rate_limit_config: dict = dict(rate_limit_config or {})

    # ── ASGI 入口 ────────────────────────────────────────────────────
    async def __call__(self, scope, receive, send) -> None:  # noqa: ANN001
        if scope.get("type") != "http" or scope.get("method") != "POST":
            await self.app(scope, receive, send)
            return

        matched = _match_channel_path(scope.get("path", ""))
        if matched is None:
            await self.app(scope, receive, send)
            return
        _project_id, agent_id, conversation_id = matched

        buffered = _BufferedReceive(receive)
        raw_body = await buffered.drain()

        content_type = _get_header(scope, b"content-type")
        parsed_body = _try_parse_json_dict(raw_body, content_type)
        if parsed_body is None:
            # 存量在到达限流检查前就已经因 415/400 提前 return（dispatch.py
            # 777-846）——本请求从未消耗限流名额，中间件同样整体放行，把
            # 415/400 的产出交给下游 app。
            await self.app(scope, buffered, send)
            return

        allowed, error_msg, error_code = await self._check_rate_limit(agent_id, conversation_id)
        if allowed:
            await self.app(scope, buffered, send)
            return

        # 对照 mobile_bank_channel.py:47：`stream=bool(body.get("stream", True))`——
        # 未显式传 stream 字段时默认按流式处理。
        stream_mode = bool(parsed_body.get("stream", True))
        rejection = {
            "success": False,
            "error": error_msg,
            "error_code": error_code,
            "conversation_id": conversation_id,
            "agent_id": agent_id,
        }
        if stream_mode:
            await self._send_stream_rejection(scope, receive, send, rejection)
        else:
            await self._send_json_rejection(scope, receive, send, rejection)

    # ── 拒绝响应 —— 对照 dispatch.py:905-967 ────────────────────────────
    @staticmethod
    async def _send_json_rejection(scope, receive, send, rejection: dict) -> None:  # noqa: ANN001
        from starlette.responses import JSONResponse

        response = JSONResponse(content=rejection, status_code=429)
        await response(scope, receive, send)

    @staticmethod
    async def _send_stream_rejection(scope, receive, send, rejection: dict) -> None:  # noqa: ANN001
        from starlette.responses import StreamingResponse

        # **已核实的存量转录差异**：dispatch.py:917 实际写的是
        #     yield f"data: {json.dumps(rejection, ensure_ascii=False)}\\n\\n"
        # ——源码字节是两个反斜杠（`\\n`），Python 解析后运行期产出的是字面
        # 4 个字符 `\` `n` `\` `n`，不是两个真实换行符，因而不是一个合法
        # 的 SSE 帧终止符。同一份文件里另外两处结构几乎相同的 yield
        # （probe 分支 dispatch.py:1011、正常流式分支 dispatch.py:1195）
        # 都只写单个反斜杠、产出真实换行——全仓（`.legacy-oracle` 整棵树）
        # `grep` 双反斜杠 `data:` 帧只有这一处命中。三处本应同构却唯独这处
        # 不同，判定为存量的孤立转义 typo，不是有意为之的协议形态。
        #
        # 按迁移目标「对外字节形态与存量一致，存量自身 bug 除外」，这里选择
        # 产出**真实换行**（合法 SSE 帧），不复刻这个转义 bug；这也与本任务
        # 提示词给出的目标帧形态一致。如果需要逐字节复刻这个 bug，把下面
        # `\n\n` 换回字面 `\\n\\n` 即可——但那样发出的帧不是合法 SSE 事件，
        # 建议交由用户确认后再改。
        async def _single_frame():
            yield f"data: {json.dumps(rejection, ensure_ascii=False)}\n\n"

        response = StreamingResponse(
            _single_frame(),
            media_type="text/event-stream",
            status_code=429,
            headers={
                "Cache-Control": "no-cache",
                "Connection": "keep-alive",
                "X-Accel-Buffering": "no",
            },
        )
        # receive 已经被中间件耗尽（drain 时），此处不再需要读 body，
        # StreamingResponse 只用 receive 监听客户端断开，用原始 receive
        # 语义更直白（是否传 buffered 都无影响，因为已被清空）。
        await response(scope, receive, send)

    # ── 限流判定 —— 逐字对照 dispatch.py:211-324 ────────────────────────
    def _resolve_agent_config(self, agent_id: str) -> dict:
        default_config = {
            "enabled": True,
            "session_max_requests": self._session_max_requests,
            "session_window_seconds": self._session_window_seconds,
            "global_max_requests": self._global_max_requests,
            "global_window_seconds": self._global_window_seconds,
        }
        # 整体替换，不合并——对照 dispatch.py:208 `config_map.get(agent_id, default_config)`。
        return dict(self._rate_limit_config.get(agent_id, default_config))

    async def _check_rate_limit(
        self, agent_id: str, conversation_id: str
    ) -> Tuple[bool, Optional[str], Optional[str]]:
        try:
            # fail-open 之一：未配置 Redis（对照 dispatch.py:219-221 的
            # `if not settings.redis_host`）。
            if self._redis is None:
                return True, None, None

            rate_limit_config = self._resolve_agent_config(agent_id)
            # fail-open 之二：限流未启用（对照 dispatch.py:229-232，非故障容错
            # 分支，是特性开关）。
            #
            # 存量在这之前还有一条独立的 fail-open（dispatch.py:223-227）：
            # `redis_client = redis.client` 在 `RedisClient`（延迟连接的
            # 包装对象，见 `.legacy-oracle/applications/a2a_service/common/
            # redis_client.py` 的 `client` property）尚未调用 `connect()`
            # 时会抛 `RuntimeError`，单独 catch 并放行。本中间件的 `self._redis`
            # （构造逻辑见本类 `__init__`）从来不是这种「延迟连接、可能在访问时
            # 抛异常」的包装对象——要么是调用方传入的已建好实例，要么是
            # `redis.asyncio.from_url` 直接产出的客户端，要么是 `None`——没有
            # 与 dispatch.py:223-227 结构对应的状态，因此这里没有对应分支。
            # 任何真实发生的 Redis 连通性故障（连不上、超时等）都在下面
            # `self._redis.eval(...)` 调用时抛出，被本方法末尾的兜底
            # `except Exception` 统一按 fail-open 处理，效果与存量一致。
            if not rate_limit_config or not rate_limit_config.get("enabled", False):
                return True, None, None

            session_max = _positive_int(
                rate_limit_config.get("session_max_requests"), DEFAULT_SESSION_MAX_REQUESTS
            )
            session_window = _positive_int(
                rate_limit_config.get("session_window_seconds"), DEFAULT_SESSION_WINDOW_SECONDS
            )
            global_max = _positive_int(
                rate_limit_config.get("global_max_requests"), DEFAULT_GLOBAL_MAX_REQUESTS
            )
            global_window = _positive_int(
                rate_limit_config.get("global_window_seconds"), DEFAULT_GLOBAL_WINDOW_SECONDS
            )

            current_time = time.time()
            session_window_start = current_time - session_window
            # **集群模式下给 agent_id 套 hash tag**，两个键因此落同一槽；
            # 非集群模式原样输出，与存量键面逐字节一致。见 `_cluster_from_env`。
            tag = f"{{{agent_id}}}" if self._cluster else agent_id
            session_key = f"a2a_service:rate_limit:{tag}:session:{conversation_id}"
            global_window_start = current_time - global_window
            global_key = f"a2a_service:rate_limit:{tag}:global"

            result = await self._redis.eval(
                _RATE_LIMIT_ATOMIC_LUA,
                2,
                session_key,
                global_key,
                str(current_time),
                str(session_window_start),
                str(session_max),
                str(session_window * 2),
                str(global_window_start),
                str(global_max),
                str(global_window * 2),
                conversation_id,
                str(uuid.uuid4()),
                f"{conversation_id}:{uuid.uuid4()}",
            )

            if not isinstance(result, (list, tuple)) or len(result) < 2:
                raise RuntimeError(f"限流 Lua 返回异常: {result!r}")

            allowed = int(result[0]) == 1
            # 客户端若未设 decode_responses=True，reason 会是 bytes；两种都容错。
            reason_raw = result[1]
            _reason = reason_raw.decode() if isinstance(reason_raw, bytes) else str(reason_raw)

            if not allowed:
                # session / global / 未知原因三种拒绝，存量都回同一条错误
                # 信息+错误码（dispatch.py:286-306），本中间件同样不区分。
                return False, ERROR_MSG_RATE_LIMIT_EXCEEDED, ERROR_CODE_RATE_LIMIT_EXCEEDED

            return True, None, None
        except Exception:
            # fail-open 之三：检查过程中任何异常都不阻断主链路
            # （对照 dispatch.py:321-324）。
            return True, None, None
