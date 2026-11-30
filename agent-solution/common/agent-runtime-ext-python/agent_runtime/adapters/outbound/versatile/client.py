# coding: utf-8

"""Versatile 远端 HTTP 出站与响应分帧。``httpx`` 绑定隔离在本模块。

## wire 形态：不是纯 SSE，也不是纯 NDJSON

四方（上游详设／扩展仓对标实现／上游自有实现／存量）的**代码层面完全一致**：

    HTTP POST + JSON 请求体 → 响应按行分帧（一行一个完整 JSON）+ ``data:`` 前缀可选剥离

它不是纯 SSE——不聚合事件块、不拼接多行 ``data:``、空行不作事件边界、不解析
``event:``/``id:``/``retry:`` 的语义。也不是纯 NDJSON——声明的媒体类型就是
``text/event-stream``，且实际报文带 ``data:`` 前缀。准确的说法是
**「SSE 形态声明 + 宽容行分帧 JSON」**。

分歧只发生在声明层（谁负责发 Accept／Content-Type），不在解析层：对标实现代码不设
任何默认头、把媒体类型协商完全下推到配置；存量在头模板里写死。本实现取存量的声明面
（它是打到远端的实际报文内容，属南向对外 wire），取对标的解析语义（两边本就同构）。

## 三条负向约束，实现者不得越过

1. **不聚合 SSE 事件块**——空行不作分隔，多行 ``data:`` 不拼接
2. **不校验响应媒体类型**——远端可能回 application/json 也可能回 text/event-stream
3. **每行必须是一个完整 JSON**——解析失败即丢弃该行并告警，不做跨行缓冲
"""
from __future__ import annotations

import json
import logging
from typing import Any, AsyncIterator, Protocol, runtime_checkable
from urllib.parse import quote_plus

from agent_runtime.adapters.outbound.versatile.config import VersatileConfig
from agent_runtime.domain.interrupt_anchor import java_double

_logger = logging.getLogger(__name__)



def _java_str(value: Any) -> str:
    """照 Java `String.valueOf` 作用在 Jackson 解出的 JSON 值上（`VersatileRequestExtractor.extract` 对 `metadata.query`
    的每个值就是这样取字符串）：布尔小写 `true`/`false`，空值 `null`，列表 `[a, b]`、映射 `{k=v}`（元素递归、逗号加空格分隔、
    字符串不加引号），浮点照 Java 17 `Double.toString`（复用 `interrupt_anchor.java_double`，`1e20` 为 `1.0E20`），整数原样。Python 的 `str` 给的是
    `True`、`['a', 'b']`、`1e+20`，远端解码后与 Java 侧发出的对不上（镜像检视 2026-10-30，JDK 17 对拍）。
    """
    if value is None:
        return "null"
    if value is True:
        return "true"
    if value is False:
        return "false"
    if isinstance(value, float):
        return java_double(value)
    if isinstance(value, (list, tuple)):
        return "[" + ", ".join(_java_str(v) for v in value) + "]"
    if isinstance(value, dict):
        return "{" + ", ".join(f"{_java_str(k)}={_java_str(v)}" for k, v in value.items()) + "}"
    return str(value)


def _with_query_params(url: str, params: "dict[str, Any] | None") -> str:
    """调用方查询参数**追加**到 URL 模板已有的查询串之后，照 Java `VersatileHttpClient.withQueryParams`：
    键值按表单编码（`URLEncoder.encode` 同口径，空格为 `+`），键或值为空值的跳过，模板已带 `?` 用 `&` 接、否则用 `?`。

    此前交给 httpx 的 `params=`，它会**替换**模板里的查询串：模板带 `?type=controller&workspace_id=1` 而调用方给了
    `channel=app` 时，出站只剩 `?channel=app`，部署参数全丢（全量检视 2026-10-27 复现，基线即存在）。
    与 Java 的已知差异：`~` Java 编为 `%7E`，Python 视为不需编码（RFC 3986 非保留字符），远端解码后相同。
    """
    if not params:
        return url
    joined = "&".join(
        f"{quote_plus(str(k), safe='*')}={quote_plus(_java_str(v), safe='*')}"
        for k, v in params.items()
        if k is not None and v is not None
    )
    if not joined:
        return url
    return url + ("&" if "?" in url else "?") + joined


class VersatileTimeoutError(RuntimeError):
    """远端调用超时。

    ## 为什么要和传输失败分开

    存量在 Versatile 适配器调用超时与其他异常时，对外产的心跳终帧 `status` 位不同
    （`.legacy-oracle/applications/a2a_service/orchestrator/handlers/remote_agent_handler.py`
    的 `_call_versatile_adapter`：`asyncio.TimeoutError` 走 `status="timeout"`，
    其余异常走 `status="error"`）。两者一起落进兜底分支时对外分辨不出——要产逐字节一致的终帧，
    就得先在这里分开。

    **文案沿用 httpx 原文**：兜底分支把 `str(exc)` 送上 wire，
    换成固定文案会改变现有对外形态。httpx 的超时异常文案不含 URL
    （带远端地址的是 `HTTPStatusError` 与 `InvalidURL`，前者见下，后者在 `stream` 里换掉），
    故沿用是安全的。沿革见台账 NAR-0432。
    """


class VersatileHttpStatusError(RuntimeError):
    """远端返回了 4xx/5xx。**文案只带状态码，不带 URL**。

    ## 为什么要单独一个异常

    `httpx.HTTPStatusError.__str__` 逐字带着完整远端地址（主机、端口、路径与查询参数），
    而处理器的错误块会把这段文案投影进对外 SSE 帧的 `error` 与 `content` 两位，
    于是内部拓扑一并送给调用方。

    **出站这一侧与入站同一条规矩**：自定义 REST 入口的兜底帧不带异常原文
    （`agent_runtime/adapters/inbound/rest/router.py` 的 `_project(QueryChunk.of_error(""))`
    处写着「`str(exc)` 的来源不受控，第三方库异常常带主机、端口、连接串」），
    A2A 侧另有 `INTERNAL_ERROR_MESSAGE`。

    **存量同样不泄漏**：`applications/versatile_adapter/adapters/versatile_proxy.py`
    的 `except httpx.HTTPStatusError` 只把状态码与 url 记进日志然后 `raise`，不产对外帧。
    所以本类是「对外兼容」与「不泄漏内部拓扑」两条的交集，不是二者的取舍。

    **状态码保留在文案里**：调用方要靠它区分「远端拒绝了请求」与「远端不可达」，
    而状态码不含任何拓扑信息。部署级 E2E 逐字要求错误文案到达调用方
    （`deploy-e2e/run-versatile-down.sh` 的断言②「只发失败位不带原因，运维拿不到任何线索」），
    把文案清空会把那条要求一并抹掉。

    **不复用 `VersatileRemoteError`**：那个承载的是远端**业务**错误（error 事件帧里的
    原生错误码与消息，权威要求原样保留）；HTTP 状态是传输结果，两者的 `code` 语义不同。
    沿革见台账 NAR-0433。
    """

    def __init__(self, status_code: int) -> None:
        super().__init__(f"远端返回 HTTP {status_code}")
        self.status_code = status_code


@runtime_checkable
class VersatileStreamClient(Protocol):
    """远端服务的流式调用面。**处理器按本协议声明依赖，不按具体客户端类**。

    **协议立在本包内而不是 `ports/`**：端口声明的是运行时对外部世界的抽象需求，
    而本协议只是这个出站适配件内部的可替换接缝。提升成全局端口会让端口面
    对一个实现细节做出承诺。

    方法面只有一个——处理器只调用它。把客户端的其余方法搬上来，等于对
    未被消费的形态做出承诺，换实现时凭空多出必须实现的方法。

    **`agent_id` 是可选关键字**：处理器按签名探测，实现收它（具名或 `**kwargs`）才传；
    不收它的旧签名客户端照常被调用，地址模板里的 `{agent_id}` 由它自己处理。沿革见台账 NAR-0434。
    """

    def stream(
        self,
        *,
        conversation_id: str,
        body: dict[str, Any],
        caller_headers: dict[str, str] | None = None,
        caller_params: dict[str, Any] | None = None,
        agent_id: str = "",
    ) -> AsyncIterator[dict[str, Any]]:
        ...


#: 两个**内部承载键**：客户端产出、帧翻译器消费，是这两件之间的约定。
#:
#: **两侧不得各写一份字面量**——`agent_runtime/adapters/shadow.py` 对同类问题的
#: 判词逐字是「各写一份时改一处忘另一处」。本族已实证过一次代价：
#: 客户端产出 `_payload`（顶层不是对象的 JSON 帧）而翻译器没有对应分支，
#: **整帧静默丢弃**，而存量对同类行是原样透传的。
NON_DICT_PAYLOAD_KEY = "_payload"
RAW_LINE_KEY = "_raw_line"


class VersatileClient:
    """远端 Versatile 服务的流式调用客户端。按结构满足 `VersatileStreamClient`。"""

    def __init__(self, config: VersatileConfig, *, http_client_factory: Any = None) -> None:
        self._config = config
        # 工厂可注入，便于测试替身；生产走惰性 import 的 httpx。
        self._factory = http_client_factory
        self._tls_warned = False
        #: 常驻客户端。**首次调用时建，不在构造期建**——构造发生在装配期，
        #: 那时事件循环可能还没起，而 `httpx.AsyncClient` 要绑定当前循环。
        #: 对标同位实现在构造期建（`VersatileHttpClient.java` 的 `VersatileHttpClient`），
        #: 因为 Java 的 `HttpClient` 不绑定循环；这一处形态差异由生态决定，
        #: **复用这件事本身与对标一致**：一个实例服务全部请求，不是每调用一个。
        self._client: Any = None

    def _ensure_client(self) -> Any:
        """取常驻客户端，没有就建一个。

        **不加锁**：本方法只在事件循环里被协程调用，而协程间的切换只发生在
        `await` 处——本方法体内没有 `await`，因此两个协程不会同时走到这里
        建出两个客户端。加锁反而要引入一个装配期就得存在的锁对象。
        """
        if self._client is None:
            self._client = self._new_client()
        return self._client

    async def aclose(self) -> None:
        """关闭常驻客户端。**可重复调用**——关过之后再关是空操作。

        对标侧没有这个动作：Java 的 `HttpClient` 由运行时与其内建连接池自管。
        Python 这边必须有——`httpx.AsyncClient` 持有真实传输层对象，
        不关会泄漏连接，并在事件循环收尾时报未关闭的传输。
        """
        client, self._client = self._client, None
        if client is None:
            return
        aclose = getattr(client, "aclose", None)
        if aclose is not None:
            await aclose()

    def _new_client(self) -> Any:
        if self._factory is not None:
            return self._factory()
        import httpx  # httpx 绑定隔离在本 adapter，不进内层

        return httpx.AsyncClient(
            verify=self._config.verify_tls,
            # **读超时显式不设上限**（`read=None`），只对 connect/write/pool 三个维度
            # 取 `timeout_s`——对齐存量与上游对标实现，两者都不对帧间读取设上限
            # （见 `config.py` 的 `timeout_s` 字段注释，含存量故障排查记录出处）。
            # 把 `timeout_s` 当单个 float 传给 `timeout=` 时，httpx 语义下四个维度全部取同一个值，
            # 读超时会被收紧到 `timeout_s`。沿革见台账 NAR-0435。
            timeout=httpx.Timeout(self._config.timeout_s, read=None),
            # 连接池上限。**取值理由是「与单副本并发上限同量级」**——
            # 远端委派的并发预算默认 16、整个应用共享（`adapters/outbound/remote/batch_runner.py` 的
            # `DEFAULT_CONCURRENCY`），
            # 而本适配器的并发受事件循环与远端能力约束、本层不限流（§9.3），
            # 故取一个不会成为瓶颈又不放任无限连接的值。
            # 对标不显式配置这两项：Java 的 `HttpClient` 内建连接池有自己的默认，
            # 而 httpx 的默认（100/20）对单个远端服务偏大。
            limits=httpx.Limits(max_connections=32, max_keepalive_connections=16),
        )

    async def stream(
        self,
        *,
        conversation_id: str,
        body: dict[str, Any],
        caller_headers: dict[str, str] | None = None,
        caller_params: dict[str, Any] | None = None,
        agent_id: str = "",
    ) -> AsyncIterator[dict[str, Any]]:
        """向远端发起流式调用，逐帧产出已解析的 JSON 对象。

        参数 agent_id：本次请求的智能体标识，替换地址模板里的 `{agent_id}`（见 `build_url`）。

        参数 body：出站请求体。**顶层结构由调用方给全**——本方法不追加任何字段（体顶层自造
        ``metadata`` 之类的键属自造对外契约）。

        参数 caller_params：调用方首跳 URL 上的查询串，**原样拼到出站 URL**。

        三方一致要求它透传：

        - 存量 ``applications/versatile_adapter/adapters/versatile_proxy.py 的 dispatch_stream``
          构造与发起都带 ``params=params``
        - 上游扩展仓 ``agent-runtime-ext-java/.../agentfw/VersatileHttpClient.java`` 的 `VersatileHttpClient`
          ``String url = withQueryParams(request.url(), request.params());``
        - 本模块自述取「存量的声明面（它是打到远端的实际报文内容，属南向对外 wire）」——
          查询串同属该报文内容

        链路的前半段（``adapters/inbound/session_context.py`` 的快照存了 ``params``）
        由本参数接上最后一跳。

        返回：异步迭代器，每项是一个远端原生帧。迭代正常结束表示远端流关闭；
        终态判定不在本层，由流翻译件依据帧内容决定（见 stream_adapter）。

        实现者必须保证：消费方提前关闭生成器时，底层连接被释放。沿革见台账 NAR-0436。
        """
        url = self._config.build_url(conversation_id, agent_id)
        headers = self._config.build_headers(caller_headers)
        if not self._config.verify_tls and not self._tls_warned:
            # 只记一次，且只记「已校验／未校验」这个布尔事实——不记证书内容、不记凭据。
            # 这条日志的存在理由：未校验证书是刻意的兼容选择，但它必须是**可见的**选择，
            # 否则运维无从知道这条链路对中间人攻击无防护。
            _logger.info("Versatile 出站未校验远端 TLS 证书（兼容存量的刻意选择，可经配置开启）")
            self._tls_warned = True
        # **不在这里关客户端**：它是常驻的，关闭归 `aclose()`，由处理器的 `stop()` 调。
        # 每次调用后都关，下一次就要重建——连接与 TLS 握手一次都复用不到。沿革见台账 NAR-0437。
        import httpx  # httpx 绑定隔离在本 adapter，不进内层

        client = self._ensure_client()
        try:
            async with client.stream(
                "POST", _with_query_params(url, caller_params), json=body, headers=headers
            ) as response:
                self._raise_for_status(response)
                async for line in response.aiter_lines():
                    frame = self._parse_line(line)
                    if frame is not None:
                        yield frame
        except httpx.TimeoutException as exc:
            # **翻成领域异常**：处理器那层拿不到也不该拿 httpx 的类型，
            # 与 `_raise_for_status` 同一条理由。连接超时、读超时、写超时、
            # 连接池超时都是 `TimeoutException` 的子类，一支全收。
            raise VersatileTimeoutError(str(exc)) from exc
        except httpx.InvalidURL as exc:
            # **模板渲染出的地址 httpx 解析不了**（主机不是合法的 IPv4 或域名、端口不是数字、
            # 含不可打印字符）：原文逐字带着那段主机或端口（如
            # `Invalid IPv4 address: '10.20.30.400'`、`Invalid port: '30x1'`），
            # 而处理器的兜底分支把异常文案原样送进对外错误帧与自定义 REST 同步信封。
            # 与 `VersatileConfig.build_url` 的三种模板报错同一类，处置也相同：原文只进日志，
            # 对外只说出错类别与该改的配置项。沿革见台账 NAR-0438。
            _logger.error("Versatile URL 模板渲染出的远端地址不合法：%s", exc)
            raise ValueError(
                "URL 模板渲染出的远端地址不合法（主机或端口写法有误）："
                "请检查 openjiuwen.service.versatile.url-template 与 url-variables。"
            ) from exc

    @staticmethod
    def _raise_for_status(response: Any) -> None:
        """远端返回 4xx/5xx 时抛只带状态码的领域异常，**诊断原文只进日志**。

        httpx 原生异常的文案含完整远端 URL，理由与后果见 `VersatileHttpStatusError`。
        这里是 httpx 唯一能被观察到的地方——`httpx` 绑定隔离在本模块，
        处理器那层拿不到也不该拿 httpx 的类型。
        """
        import httpx  # httpx 绑定隔离在本 adapter，不进内层

        try:
            response.raise_for_status()
        except httpx.HTTPStatusError as exc:
            # 原文（含完整 URL 与查询参数）只到这里为止。
            _logger.error("Versatile 远端返回错误状态：%s", exc)
            raise VersatileHttpStatusError(exc.response.status_code) from exc

    def _parse_line(self, line: str) -> dict[str, Any] | None:
        """把一行原始文本解析为一个帧；不成帧则返回 None。

        规则顺序不可调换：先 strip、再剥 ``data:``、再判 SSE 字段行、最后解 JSON。
        """
        line = line.strip()
        if not line:
            return None  # 空行不作事件边界，直接丢弃
        if line.startswith("data:"):
            line = line[5:].strip()
            if not line:
                return None
        if not line.startswith(("{", "[")):
            # 非 JSON 起始的行：SSE 字段行（event: message / id: 3 / retry: 1000）落在这里。
            # 默认丢弃，与对标实现一致；存量的行为相反（当数据帧透传给前端），该差异待裁。
            if self._config.drop_sse_field_lines:
                _logger.debug("丢弃非 JSON 行：%.80s", line)
                return None
            return {RAW_LINE_KEY: line}
        try:
            parsed = json.loads(line)
        except json.JSONDecodeError:
            # 每行必须是完整 JSON。解析失败即丢弃并告警——**不静默跳过**，
            # 静默会让远端协议变更表现为「流正常结束但没有内容」的空完成。
            _logger.warning("Versatile 帧 JSON 解析失败，已丢弃：%.120s", line)
            return None
        return parsed if isinstance(parsed, dict) else {NON_DICT_PAYLOAD_KEY: parsed}
