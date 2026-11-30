# coding: utf-8

"""准入记录的 Redis 实现：**跨重启与多副本的创建幂等**。

## 它关掉的是详设 §13 登记的那条缺口

进程内那版（`memory_store.py`）明确不承诺跨重启与多副本一致性——重启后记录丢失，
重复投递会创建出第二个 Task。而权威 `CL-1497315dc055` 是 MUST：
「创建类调用必须以 `tenantId + idempotencyKey` 约束 runtime Task 创建；
重复投递或重试不得创建多个 Task」——它没有限定「同一进程内」。

所需的原子语义缓存端口已具备：端口有 `setnx`（`agent_runtime/ports/cache.py` 的该方法：
「键不存在才写入……实现必须以**单命令原子**完成」），而它正是「一次性领取」语义，
准入预留要的就是这个。

## 为什么 `setnx` 够用，不需要比较并写入

准入的核心判定是「这个幂等键**第一次**见到吗」。`setnx` 的返回值直接回答：
写成功即首次（新建），写失败即已存在（再读一次比摘要，分复用与冲突）。

比较并写入解决的是「读到 A 之后写回 A′、期间不能有人插队」——那是状态**转换**的问题。
准入的状态转换（已预留 → 已受理）**不承重**：转换失败最坏是一条记录停在已预留态，
而幂等保护来自那条记录**存在**这件事，与它的状态无关。

这与根设计的既定裁定一致：`agent_runtime/ports/cache.py` 的模块文档写明「不做 CAS
（对齐上游 Java），并发正确性靠单写者与实例亲和」，而本件不需要 CAS。

## 键面与存量完全隔离

前缀 `runtime:bus:admission:`。根设计的 keyspace 隔离要求：本版不碰任何存量键面。

## 它不替代进程内那版

两版并存，由装配期选：不接 Redis 的部署形态（本地联调、单机演示）用进程内那版，
接了的用本件。**这不是「有更好的就把旧的删掉」**——进程内那版是无 Redis 部署的
唯一可用实现，删掉它等于把本特性变成强依赖 Redis。沿革见台账 NAR-0261。
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
from typing import Any, AsyncIterator, Dict, List, Optional, Tuple

from agent_runtime.domain.bus.admission import (
    AdmissionKey,
    AdmissionOutcome,
    AdmissionRecord,
    AdmissionState,
)
from agent_runtime.domain.bus.event_types import EventFamily, ProjectionKind
from agent_runtime.domain.bus.projection import (
    BusProjection,
    ProjectionSequence,
    advance_sequence,
    sequence_key,
)
from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)

#: 键的命名空间。**与存量 keyspace 完全隔离**——根设计的 keyspace 隔离要求。
_KEY_PREFIX = "runtime:bus:admission:"

#: 投影记录的命名空间。**与准入记录分开**：两者的生命周期不同（一个 Task 有多条
#: 投影），混在一个前缀下会让「这个 Task 受理过吗」与「这条投影发过吗」
#: 在排查时分不开。
_PROJECTION_PREFIX = "runtime:bus:projection:"


#: 反向索引的命名空间：「租户 + 任务标识」→ 幂等键。
#: **状态投影从 Task 那一侧来**，手上只有任务标识，没有幂等键。
_TASK_INDEX_PREFIX = "runtime:bus:task-index:"


#: 键面的分段符。三个键都用它拼租户与其后的标识。
_KEY_SEPARATOR = ":"

#: 分段符在标识里出现时的替身。取百分号编码而非删除或替换成别的字符：
#: 编码可逆，排查时看得出原值；删除或换字符会让两个不同的标识映射到同一个键。
_ESCAPED_SEPARATOR = "%3A"

#: 转义符自身的替身。**先转义它、再转义分段符**，顺序不可换。
#:
#: 不转义转义符时编码不是单射：`b:c` 编成 `b%3Ac`，而字面量 `b%3Ac` 不含分段符、
#: 原样保留——两个不同的标识落到同一个键上，正是本条要消除的那种碰撞换了个形态。
#: 沿革见台账 NAR-0262。
_ESCAPE_CHAR = "%"
_ESCAPED_ESCAPE_CHAR = "%25"

#: 孤立代理字符（JSON 的 `\\ud800` 这类转义原样产出）与它在键里的替身。
_LONE_SURROGATE = re.compile("[\ud800-\udfff]")
_ESCAPED_SURROGATE = re.compile("%u(D[89A-F][0-9A-F]{2})")

#: 记录值的编码：孤立代理字符按 `surrogatepass` 原样保留（`json.loads` 读字节时同样按它解码）。
_VALUE_ERRORS = "surrogatepass"


def _safe_segment(value: str, *, what: str, context: str) -> str:
    """把一段标识编码成不会破坏键结构的形式。

    ## 为什么必须编码

    三个键都是 `前缀 + 租户 + ':' + 后段` 的形态。租户标识含冒号时键面会**错位**：
    租户 `a:b` 与幂等键 `c` 拼出 `...:a:b:c`，与租户 `a`、幂等键 `b:c` 拼出的
    **完全相同**——两个不同租户的记录落到同一个键上，一方的写入覆盖另一方的，
    而 `CL-080a2ff2b87f` 要的正是禁止跨租户读写。租户标识来自入站请求，本层不对它做形态约束。

    ## 为什么编码而不是拒绝

    拒绝会改变受理结果——存量接受的请求不得在本版变成拒绝，空 query、
    请求体大小两处已按同一理由裁定不在这层新增拒绝。编码不改变任何请求的受理与否，
    只保证键结构不被破坏。

    ## 为什么留痕

    含分段符的标识是异常形态，运维需要看得见——它可能是上游的配置错误，
    也可能是有人在试探键面。**只记标识本身，不记键的其余部分**：
    幂等键与事件标识可能带业务语义。

    正常标识零变化：既不含分段符也不含转义符时原样返回，不记日志。沿革见台账 NAR-0263。
    """
    lone = _LONE_SURROGATE.search(value) is not None
    if _KEY_SEPARATOR not in value and _ESCAPE_CHAR not in value and not lone:
        return value
    # **转义符先于分段符**，顺序不可换：反过来时先编出的 `%3A` 会被第二步
    # 再编一次成 `%253A`，而原本就写着 `%3A` 的标识只编成 `%253A`——两者仍相同。
    encoded = value.replace(_ESCAPE_CHAR, _ESCAPED_ESCAPE_CHAR)
    encoded = encoded.replace(_KEY_SEPARATOR, _ESCAPED_SEPARATOR)
    # 孤立代理字符编成 `%uXXXX`：键按 UTF-8 编码，严格编码遇它即抛，消息退回重投、每次同样失败。
    encoded = _LONE_SURROGATE.sub(lambda m: f"%u{ord(m.group()):04X}", encoded)
    if _KEY_SEPARATOR in value:
        # **只对含分段符的记告警**：含转义符的标识本身不破坏键结构，
        # 编码它只是为了保住单射，那不是异常形态，不该产生运维噪音。
        _logger.warning(
            "%s含键面分段符，已编码以免破坏键结构：%s=%r（%s）",
            what, what, value, context,
        )
    return encoded


def _unescape(segment: str) -> str:
    """`_safe_segment` 的逆：先还原分段符与孤立代理字符、再还原转义符（与编码顺序相反）。"""
    segment = segment.replace(_ESCAPED_SEPARATOR, _KEY_SEPARATOR)
    segment = _ESCAPED_SURROGATE.sub(lambda m: chr(int(m.group(1), 16)), segment)
    return segment.replace(_ESCAPED_ESCAPE_CHAR, _ESCAPE_CHAR)


def task_index_key_of(tenant_id: str, task_id: str) -> str:
    """反向索引的 Redis 键。"""
    return (
        f"{_TASK_INDEX_PREFIX}{_safe_segment(tenant_id, what='租户标识', context='总线任务反向索引')}"
        f"{_KEY_SEPARATOR}{_safe_segment(task_id, what='任务标识', context='总线任务反向索引')}"
    )


def projection_key_of(tenant_id: str, event_id: str) -> str:
    """投影发布记录的 Redis 键。租户在键面上就分开（`CL-080a2ff2b87f`）。"""
    return (
        f"{_PROJECTION_PREFIX}{_safe_segment(tenant_id, what='租户标识', context='总线投影记录')}"
        f"{_KEY_SEPARATOR}{_safe_segment(event_id, what='事件标识', context='总线投影记录')}"
    )


def admission_key_of(key: AdmissionKey) -> str:
    """准入记录的 Redis 键。

    **租户在键面上就分开**，不是读出来再比——按租户过滤的做法在「读到别的租户的
    记录再丢弃」那一刻就已经跨租户读了一次，而 `CL-080a2ff2b87f` 要的是禁止跨租户读写。
    """
    return (
        f"{_KEY_PREFIX}{_safe_segment(key.tenant_id, what='租户标识', context='总线准入记录')}"
        f"{_KEY_SEPARATOR}"
        f"{_safe_segment(key.idempotency_key, what='幂等键', context='总线准入记录')}"
    )


def _encode(record: AdmissionRecord) -> bytes:
    """记录 → JSON 字节。

    **用 JSON 而不是二进制**：排查时能直接读，不必先反序列化。准入记录很小，
    编码开销与它带来的可诊断性不成比例。
    """
    return json.dumps(
        {
            "taskId": record.task_id,
            "family": record.family.value,
            "correlationId": record.correlation_id,
            "traceId": record.trace_id,
            "requestDigest": record.request_digest,
            "createdAt": record.created_at,
            "state": record.state.value,
            "rejectReason": record.reject_reason,
            "requestId": record.request_id,
            "sourceServiceId": record.source_service_id,
            "targetServiceId": record.target_service_id,
            "routeHandle": record.route_handle,
        },
        ensure_ascii=False,
    ).encode("utf-8", _VALUE_ERRORS)


def _decode(key: AdmissionKey, raw: bytes) -> AdmissionRecord:
    """JSON 字节 → 记录。

    **解析失败抛出，不返回 None**：返回 None 会被调用方当成「键不存在」，
    于是重复投递建出第二个 Task——而那正是本件要防的事。
    「读失败不退化为键不存在」是本仓的既定红线
    （`agent_runtime/adapters/outbound/cache_redis/resilient.py` 的说明）。
    """
    try:
        data = json.loads(raw)
    # `JSONDecodeError` 是 `ValueError` 的子类，不并列写（重复捕获同类异常）。
    except (TypeError, ValueError) as exc:
        raise ValueError(
            f"准入记录无法解析（键 {admission_key_of(key)}）——"
            "不按「键不存在」处理：那会让重复投递建出第二个 Task"
        ) from exc
    return AdmissionRecord(
        key=key,
        task_id=str(data.get("taskId") or ""),
        family=EventFamily(data.get("family") or EventFamily.INVOCATION.value),
        correlation_id=str(data.get("correlationId") or ""),
        trace_id=str(data.get("traceId") or ""),
        request_digest=str(data.get("requestDigest") or ""),
        created_at=float(data.get("createdAt") or 0.0),
        state=AdmissionState(data.get("state") or AdmissionState.RESERVED.value),
        reject_reason=str(data.get("rejectReason") or ""),
        request_id=_request_id_value(data.get("requestId")),
        source_service_id=str(data.get("sourceServiceId") or ""),
        target_service_id=str(data.get("targetServiceId") or ""),
        route_handle=str(data.get("routeHandle") or ""),
    )


def _request_id_value(value: object) -> "str | int | float | None":
    """回读的请求标识：字符串与数值原样，其余为 `None`。

    没存这一项的旧记录同样得 `None`。沿革见台账 NAR-0264。
    """
    if isinstance(value, bool) or not isinstance(value, (str, int, float)):
        return None
    return value


class RedisAdmissionStore:
    """准入记录的 Redis 实现。实现 `agent_runtime/ports/bus.py` 的 `AdmissionStore`。"""

    def __init__(self, redis: RuntimeRedisClient, *, ttl_s: int) -> None:
        """
        参数 redis：**按端口标注，不用裸 `Any`**——本件的全部操作都经它，
            声明它才让换实现时的方法名与签名错误在静态检查阶段暴露。
        参数 ttl_s：记录存活期。**必填且为正**——不传即写出永不过期的键，
            而准入记录是一次调用的附属物，它活得比 Task 久没有意义。
        """
        if ttl_s <= 0:
            raise ValueError(f"准入记录存活期须为正数，实为 {ttl_s}")
        self._redis = redis
        self._ttl_s = ttl_s

    async def reserve(
        self,
        key: AdmissionKey,
        *,
        task_id: str,
        family: EventFamily,
        correlation_id: str,
        request_digest: str,
        trace_id: str = "",
        request_id: "str | int | float | None" = None,
        source_service_id: str = "",
        target_service_id: str = "",
        route_handle: str = "",
    ) -> Tuple[AdmissionOutcome, AdmissionRecord]:
        """按「租户 + 幂等键」预留。

        **走 `setnx` 而非「先读后判空再写」**：后者是三步、非原子。两个副本同时收到
        同一幂等键的首条事件时，两边都读到空、都判首次、都写入——各建一个 Task，
        而那正是 `CL-1497315dc055` 要防的事。
        """
        record = AdmissionRecord(
            key=key,
            task_id=task_id,
            family=family,
            correlation_id=correlation_id,
            trace_id=trace_id,
            request_digest=request_digest,
            created_at=0.0,
            request_id=request_id,
            source_service_id=source_service_id,
            target_service_id=target_service_id,
            route_handle=route_handle,
        )
        created = await self._redis.setnx(
            admission_key_of(key), _encode(record), ttl_s=self._ttl_s
        )
        if created:
            # 反向索引与主记录同存活期。**用 `setnx` 只占空位，不覆盖**（上游
            # `InMemoryBusTaskAdmissionStore.reserve` 的 `putIfAbsent`）：续接请求以被续接
            # Task 的标识预留，带新幂等键时主记录的 `setnx` 必然成功，而那个 Task 的索引
            # 早已指向原调用方的记录。覆盖写会让续接在预留后失败时索引停在一条从未受理的
            # 记录上，此后该 Task 的状态投影按它的族与 correlation 发给失败的续接方。
            # 改指只在受理成功时做，见 `admit`。
            await self._redis.setnx(
                task_index_key_of(key.tenant_id, task_id),
                key.idempotency_key.encode("utf-8", _VALUE_ERRORS),
                ttl_s=self._ttl_s,
            )
            return AdmissionOutcome.CREATED, record

        existing = await self.get(key)
        if existing is None:
            # 罕见但可能：`setnx` 之后、`get` 之前那条记录过期了。
            # **按新建处理**——此刻它确实不存在，而不存在就该建。
            _logger.info(
                "准入记录在预留与回读之间过期，按新建处理：%s", admission_key_of(key)
            )
            return AdmissionOutcome.CREATED, record
        # **索引缺了就补一条，已有则不动**（上游 `reserve` 对返回的那条记录一律 `putIfAbsent`，含已存在的）：
        # 索引与改指它的那次受理同存活期，可能早于本记录过期，此后该 Task 的状态投影查不到记录、不再发；
        # 原调用方重投时借复用补回（待修清单 N66）。
        await self._redis.setnx(
            task_index_key_of(key.tenant_id, existing.task_id),
            key.idempotency_key.encode("utf-8", _VALUE_ERRORS),
            ttl_s=self._ttl_s,
        )
        return existing.outcome_for(request_digest), existing

    async def admit(self, key: AdmissionKey, *, task_id: str = "") -> None:
        """转「已受理」，并可校正任务标识。

        **用 `set` 而不是 `setnx`**：这一步是覆盖写，键必然已存在。
        用 `setnx` 会静默失败——记录永远停在已预留态，而重启后的复用会拿到
        预留时那个占位标识，不是标准入口给的真标识。
        """
        record = await self.get(key)
        if record is None:
            _logger.warning(
                "受理时准入记录已不存在（可能已过期）：%s", admission_key_of(key)
            )
            return
        admitted = record.admitted()
        if task_id and task_id != admitted.task_id:
            admitted = admitted.with_task_id(task_id)
        await self._redis.set(
            admission_key_of(key), _encode(admitted), ttl_s=self._ttl_s
        )
        # **受理成功即改指，不论标识是否校正**（上游 `markAdmitted` 无条件
        # `put(key(tenantId, taskId), admitted)`）：标识校正时，预留写的索引指向占位
        # 标识，不改即按真标识查不到；续接受理时标识不变，但索引仍指向上一次受理的
        # 记录，此后的状态投影应发给这次受理的调用方。
        await self._redis.set(
            task_index_key_of(key.tenant_id, admitted.task_id),
            key.idempotency_key.encode("utf-8", _VALUE_ERRORS),
            ttl_s=self._ttl_s,
        )

    async def reject(self, key: AdmissionKey, *, reason: str) -> None:
        """转「已拒绝」。只用于准入前的确定性拒绝。"""
        record = await self.get(key)
        if record is None:
            return
        await self._redis.set(
            admission_key_of(key), _encode(record.rejected(reason)), ttl_s=self._ttl_s
        )

    async def get(self, key: AdmissionKey) -> Optional[AdmissionRecord]:
        raw = await self._redis.get(admission_key_of(key))
        if raw is None:
            return None
        return _decode(key, raw)

    async def list_records(self, tenant_id: str, limit: int) -> List[AdmissionRecord]:
        """本租户的准入记录，最多 `limit` 条（上游 `InMemoryBusTaskAdmissionStore.list`，修复扫描用）。

        **扫键空间**：只在修复扫描里调（缺省 5 秒一轮、每轮至多 100 条），不在事件路径上。
        """
        if limit <= 0:
            raise ValueError(f"条数上限须为正数，实为 {limit}")
        prefix = _tenant_prefix(_KEY_PREFIX, tenant_id)
        records: List[AdmissionRecord] = []
        async for raw_key in self._redis.scan(_scan_pattern(prefix)):
            key = raw_key.decode("utf-8") if isinstance(raw_key, bytes) else str(raw_key)
            if not key.startswith(prefix):
                continue
            # 按未转义的前缀切：扫描模式里租户的通配字符加了反斜杠，真实键里没有。按模式的长度切时，
            # 租户含 `*?[]\` 会让切出的幂等键错位、取回为空，该租户的准入记录一条都列不出。
            # 沿革见台账 NAR-0265。
            idempotency_key = _unescape(key[len(prefix):])
            try:
                record = await self.get(AdmissionKey(tenant_id=tenant_id, idempotency_key=idempotency_key))
            except ValueError:
                # 坏记录跳过、记日志，与投影记录的待发扫描同一处置。此前一条坏记录让整次列举抛出，修复扫描每轮
                # 撞上，直到它过期（缺省 7 天），该租户的 Task 状态补投整体停摆。
                # 沿革见台账 NAR-0266。
                _logger.warning("准入记录无法解析，修复扫描跳过：键=%s", key, exc_info=True)
                continue
            if record is not None:
                records.append(record)
            if len(records) >= limit:
                break
        return records

    async def find_by_task_id(
        self, tenant_id: str, task_id: str
    ) -> Optional[AdmissionRecord]:
        """按「租户 + 任务标识」反查，走**反向索引键**。

        **不扫键空间**：`SCAN` 在大 keyspace 上是线性的，而状态投影在每次 Task
        落盘时都会调它——那会让一次状态推进的代价随准入记录总数增长。

        反向索引在预留时占空位（已有则不动）、受理成功时改指，与主记录同存活期。
        **索引缺失时返回空而不是扫**：
        缺失只可能是索引先于主记录过期（两者同存活期，窗口极小），
        此时不投影比全表扫一遍好——投影本就是可观察面，漏一条不影响执行。
        """
        raw = await self._redis.get(task_index_key_of(tenant_id, task_id))
        if raw is None:
            return None
        idempotency_key = raw.decode("utf-8", _VALUE_ERRORS) if isinstance(raw, bytes) else str(raw)
        return await self.get(
            AdmissionKey(tenant_id=tenant_id, idempotency_key=idempotency_key)
        )


class RedisProjectionStore:
    """投影记录的 Redis 实现（上游 `InMemoryBusResponseProjectionStore` 的跨重启版）。

    实现 `ProjectionStore`。

    ## 记录、发布标记与次序缓存

    - 记录键（`runtime:bus:projection:<租户>:<事件标识>`）：存投影体。**落记录走 `setnx`**——两个副本并发落
      同一条时只有一方为真，于是只有一方去发布。
    - 已发布键（`runtime:bus:projection-published:<租户>:<事件标识>`）：发布成功之后才写
      （上游 `BusResponseRelay.attempt` 成功后 `markPublished`）。
    - 次序键（`runtime:bus:projection-seq:<租户>:<任务>:<correlation>`）：已落投影的次序缓存。
      记录与次序是两次写入，后者失败时前者仍可能存在；每次有序追加先归并已落记录再判次序。

    未发布的投影 = 有记录键而无已发布键，修复扫描据此捡回（上游 `pending`）。

    ## 为什么要有跨重启这一版

    进程内那版重启即丢：重启后同一条投影会被重复发布，未发布的也捡不回来。
    权威 `CL-8e50b0a83c6a` 是 MUST——「runtime 重复消费同一事件时**不得重复产生可见副作用**」，
    它不限定「同一进程内」。

    **兼容旧版记录**：旧版记录键只存 `1`、写入即算已发布。读到这种值按「已发布」处理，不当成待重发。
    沿革见台账 NAR-0267。
    """

    def __init__(self, redis: RuntimeRedisClient, *, ttl_s: int) -> None:
        if ttl_s <= 0:
            raise ValueError(f"投影记录存活期须为正数，实为 {ttl_s}")
        self._redis = redis
        self._ttl_s = ttl_s
        #: 次序键 →（锁，持有与等待的协程数）。同一次序键的读改写在本进程内串行，用完即删、不随任务数增长。
        self._order_locks: Dict[Tuple[str, str, str], List[Any]] = {}

    async def append(self, projection: BusProjection) -> bool:
        """落记录；次序不对抛 `ProjectionOrderViolation`、不落（上游 `append` 里的 `enforceOrder`，待修清单 N102）。

        **同一「租户 + 任务 + correlation」的读改写在本进程内串行**（上游 `append` 是 `synchronized`）：次序状态是
        读、判、写三步，中间有网络往返；不串行时同一进程的两个协程（用例层发响应的同时状态投影器发终态）交错，
        后写的次序覆盖先写的，已置位的终态标志丢失，此后的判定都基于退回去的状态，与进程内版判法不同。
        端口只有单键原语，**跨副本**并发仍可能漏判；记录本身由 `setnx` 保证只落一次。
        部分写入的恢复不是原子事务：每次有序追加以 SCAN MATCH 遍历键空间，匹配本租户的投影再按批读取。
        扫描成本随 Redis 键空间增长，读取与解码成本随本租户尚未过期的记录数增长。
        仍依赖单写者与实例亲和，不承诺修复跨副本并发。
        """
        seq_key = sequence_key(projection)
        if seq_key is None:
            return await self._append(projection, None)
        entry = self._order_locks.setdefault(seq_key, [asyncio.Lock(), 0])
        entry[1] += 1
        try:
            async with entry[0]:
                return await self._append(projection, seq_key)
        finally:
            entry[1] -= 1
            if not entry[1]:
                del self._order_locks[seq_key]

    async def _append(self, projection: BusProjection, seq_key: Optional[Tuple[str, str, str]]) -> bool:
        record_key = projection_key_of(projection.tenant_id, projection.event_id)
        if await self._redis.exists(record_key):
            return False
        advanced = None
        if seq_key is not None:
            raw = await self._redis.get(_sequence_key_of(*seq_key))
            sequence = await self._recover_sequence(seq_key, _decode_sequence(raw))
            needs_admission = raw is None and not sequence.accepted and projection.kind in _NEEDS_ACCEPTED
            if needs_admission and await self._admitted(projection):
                sequence = ProjectionSequence(accepted=True, terminal=sequence.terminal, revision=sequence.revision)
            advanced = advance_sequence(sequence, projection)
        if not await self._redis.setnx(record_key, encode_projection(projection), ttl_s=self._ttl_s):
            return False
        if seq_key is not None and advanced is not None:
            await self._redis.set(_sequence_key_of(*seq_key), _encode_sequence(advanced), ttl_s=self._ttl_s)
        return True

    async def _recover_sequence(
        self, seq_key: Tuple[str, str, str], sequence: ProjectionSequence,
    ) -> ProjectionSequence:
        """已落盘的投影事实单调归并进缓存，包含已发布记录；次序键存在也可能比记录旧。

        不重放 `advance_sequence`：扫描无序，且旧记录可能先过期。只恢复 accepted/terminal 与最高修订号，
        不清除既有缓存事实；查询 RESPONSE 经 `sequence_key` 排除。这样 repair 发布部分成功的终态后，
        后续追加仍受 Java 的终态屏障约束。
        """
        accepted, terminal, revision = sequence.accepted, sequence.terminal, sequence.revision
        async for stored in self._stored_projections(seq_key[0]):
            if sequence_key(stored) != seq_key:
                continue
            accepted = accepted or stored.kind is ProjectionKind.ACCEPTED
            terminal = terminal or stored.kind is ProjectionKind.TERMINAL
            revision = max(revision, stored.revision)
        return ProjectionSequence(accepted=accepted, terminal=terminal, revision=revision)

    async def _stored_projections(self, tenant_id: str) -> AsyncIterator[BusProjection]:
        """SCAN 后每批最多 100 个键交 MGET，不把本租户所有键和值同时装入内存。"""
        prefix = _tenant_prefix(_PROJECTION_PREFIX, tenant_id)
        keys: List[str] = []
        async for raw_key in self._redis.scan(_scan_pattern(prefix), count=100):
            key = raw_key.decode("utf-8") if isinstance(raw_key, bytes) else str(raw_key)
            if not key.startswith(prefix):
                continue
            keys.append(key)
            if len(keys) == 100:
                for projection in self._decode_records(tenant_id, keys, await self._redis.mget(keys)):
                    yield projection
                keys.clear()
        if keys:
            for projection in self._decode_records(tenant_id, keys, await self._redis.mget(keys)):
                yield projection

    @staticmethod
    def _decode_records(tenant_id: str, keys: List[str], values: List[Optional[bytes]]) -> List[BusProjection]:
        records = []
        for key, raw in zip(keys, values, strict=True):
            if raw is None or _is_legacy_mark(raw):
                continue
            try:
                projection = decode_projection(raw)
            except (TypeError, ValueError, KeyError):
                _logger.warning("投影记录无法解析，扫描跳过：键=%s", key, exc_info=True)
                continue
            if projection.tenant_id == tenant_id:
                records.append(projection)
        return records

    async def _admitted(self, projection: BusProjection) -> bool:
        """次序状态缺失时的兼容判断：这个 Task 的准入记录是否已受理、且属同一 correlation。

        次序键缺失有两种来路：升级前的版本只写投影记录占位值、没有次序键，在途 Task 此后推进时次序为空；
        落记录与写次序是两步，两步之间进程退出也会留下「接受投影已落、次序没写」。两种情形下等待输入与终态
        都会被判「须先有接受」、状态投影器只记日志跳过，调用方收不到结束通知。受理写回（`admit`）排在接受投影
        之前，已受理即说明接受投影已经或正在发出，按「已接受」放行；未受理（执行中、首投未完）照旧拦下——
        状态投影器在执行期间观察到的等待输入与终态正靠这一条挡在接受之前。上游次序与记录同在进程内存、一起
        丢失，没有这种状态。
        """
        raw = await self._redis.get(task_index_key_of(projection.tenant_id, projection.task_id))
        if raw is None:
            return False
        key = AdmissionKey(tenant_id=projection.tenant_id, idempotency_key=raw.decode("utf-8", _VALUE_ERRORS))
        raw_record = await self._redis.get(admission_key_of(key))
        if raw_record is None:
            return False
        try:
            record = _decode(key, raw_record)
        except ValueError:
            return False
        return record.state is AdmissionState.ADMITTED and record.correlation_id == projection.correlation_id

    async def is_published(self, tenant_id: str, event_id: str) -> bool:
        if await self._redis.exists(_published_key_of(tenant_id, event_id)):
            return True
        raw = await self._redis.get(projection_key_of(tenant_id, event_id))
        return raw is not None and _is_legacy_mark(raw)

    async def mark_published(self, tenant_id: str, event_id: str) -> None:
        if not await self._redis.exists(projection_key_of(tenant_id, event_id)):
            # 上游同：没落过记录的投影不能标记（`markPublished` 抛 `projection does not exist`）。
            raise ValueError(f"投影记录不存在：租户={tenant_id!r} 事件={event_id!r}")
        await self._redis.set(_published_key_of(tenant_id, event_id), b"1", ttl_s=self._ttl_s)

    async def pending(self, tenant_id: str, limit: int) -> List[BusProjection]:
        if limit <= 0:
            raise ValueError(f"条数上限须为正数，实为 {limit}")
        prefix = _tenant_prefix(_PROJECTION_PREFIX, tenant_id)
        keys = [
            k.decode("utf-8") if isinstance(k, bytes) else str(k) async for k in self._redis.scan(_scan_pattern(prefix))
        ]
        found: List[BusProjection] = []
        for key, raw in zip(keys, await self._redis.mget(keys), strict=True):
            if raw is None or _is_legacy_mark(raw):
                continue
            event_id = key[len(prefix):]
            if await self._redis.exists(_PUBLISHED_PREFIX + key[len(_PROJECTION_PREFIX):]):
                continue
            try:
                found.append(decode_projection(raw))
            except (TypeError, ValueError, KeyError):
                _logger.warning("投影记录无法解析，修复扫描跳过：事件=%s", event_id, exc_info=True)
        return sorted(found, key=lambda p: p.occurred_at)[:limit]


#: 须先有接受投影的两类（上游 `enforceOrder`）。
_NEEDS_ACCEPTED = (ProjectionKind.INPUT_REQUIRED, ProjectionKind.TERMINAL)

#: 投影次序状态的命名空间（待修清单 N102）。
_SEQUENCE_PREFIX = "runtime:bus:projection-seq:"


def _sequence_key_of(tenant_id: str, task_id: str, correlation_id: str) -> str:
    context = "总线投影次序"
    return (
        f"{_SEQUENCE_PREFIX}{_safe_segment(tenant_id, what='租户标识', context=context)}"
        f"{_KEY_SEPARATOR}{_safe_segment(task_id, what='任务标识', context=context)}"
        f"{_KEY_SEPARATOR}{_safe_segment(correlation_id, what='correlation', context=context)}"
    )


def _encode_sequence(sequence: ProjectionSequence) -> bytes:
    return json.dumps(
        {"accepted": sequence.accepted, "terminal": sequence.terminal, "revision": sequence.revision}
    ).encode("utf-8")


def _decode_sequence(raw: Optional[bytes]) -> ProjectionSequence:
    if raw is None:
        return ProjectionSequence()
    data = json.loads(raw)
    return ProjectionSequence(
        accepted=bool(data.get("accepted")), terminal=bool(data.get("terminal")),
        revision=int(data.get("revision") or 0),
    )


#: 已发布标记的命名空间。与记录键同形，前缀不同。
_PUBLISHED_PREFIX = "runtime:bus:projection-published:"


def _published_key_of(tenant_id: str, event_id: str) -> str:
    return _PUBLISHED_PREFIX + projection_key_of(tenant_id, event_id)[len(_PROJECTION_PREFIX):]


def _tenant_prefix(namespace: str, tenant_id: str) -> str:
    """某租户在某命名空间下全部键的公共前缀（真实键的字面前缀）。"""
    return f"{namespace}{_safe_segment(tenant_id, what='租户标识', context='总线记录扫描')}{_KEY_SEPARATOR}"


def _scan_pattern(prefix: str) -> str:
    """按字面前缀扫描的模式：前缀里的通配字符转义，扫描不越出本租户。"""
    for char in "\\*?[]":
        prefix = prefix.replace(char, "\\" + char)
    return prefix + "*"


def _is_legacy_mark(raw: bytes) -> bool:
    return raw in (b"1", "1")


def encode_projection(projection: BusProjection) -> bytes:
    """投影 → JSON 字节（记录键的值）。"""
    return json.dumps(
        {
            "kind": projection.kind.value,
            "family": projection.family.value,
            "tenantId": projection.tenant_id,
            "eventId": projection.event_id,
            "causationMessageId": projection.causation_message_id,
            "correlationId": projection.correlation_id,
            "traceId": projection.trace_id,
            "occurredAt": projection.occurred_at,
            "taskId": projection.task_id,
            "streamRef": projection.stream_ref,
            "errorCode": projection.error_code,
            "retryable": projection.retryable,
            "inlinePayload": projection.inline_payload,
            "revision": projection.revision,
            "operation": projection.operation,
            "sourceServiceId": projection.source_service_id,
            "targetServiceId": projection.target_service_id,
            "routeHandle": projection.route_handle,
            "idempotencyKey": projection.idempotency_key,
        },
        ensure_ascii=False,
        default=str,
    ).encode("utf-8", _VALUE_ERRORS)


def decode_projection(raw: bytes) -> BusProjection:
    """JSON 字节 → 投影。"""
    data = json.loads(raw)
    return BusProjection(
        kind=ProjectionKind(data["kind"]),
        family=EventFamily(data["family"]),
        tenant_id=str(data["tenantId"]),
        event_id=str(data["eventId"]),
        causation_message_id=str(data.get("causationMessageId") or ""),
        correlation_id=str(data.get("correlationId") or ""),
        trace_id=str(data.get("traceId") or ""),
        occurred_at=float(data.get("occurredAt") or 0.0),
        task_id=str(data.get("taskId") or ""),
        stream_ref=str(data.get("streamRef") or ""),
        error_code=str(data.get("errorCode") or ""),
        retryable=bool(data.get("retryable")),
        inline_payload=data.get("inlinePayload"),
        revision=int(data.get("revision") or 0),
        operation=str(data.get("operation") or ""),
        source_service_id=str(data.get("sourceServiceId") or ""),
        target_service_id=str(data.get("targetServiceId") or ""),
        route_handle=str(data.get("routeHandle") or ""),
        idempotency_key=str(data.get("idempotencyKey") or ""),
    )
