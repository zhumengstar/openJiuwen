# coding: utf-8

"""任务级准入闸（Feat-DFX-002b 准入控制）：`RedisTaskAdmission` 实现 `TaskAdmissionGate` 端口。

计数外置到 Redis：多 worker 部署下进程内计数互相看不见，上限会退化成每 worker 各自的
上限，违反权威 `CL-88c91b157b56`、`CL-c3c19348d03d` 的整实例级限制（Java
`TaskAdmissionControl` 用进程内 `AtomicInteger`，Python 不能照搬）。端口
本方案早于端口的原子计数（`hincrby`，FEAT-003 起提供）落地，用的是预分配槽位池加 `setnx`：N 个槽位键逐个尝试，
第一个成功即占用，全部失败即拒绝；拒绝路径最坏 O(N)，N 很大时的性能未经压测。

释放用端口的 `delete_if_equals`，只删本次占用写入的独有记号：槽位键会被复用，裸删会在
旧占用超过 TTL 之后删掉新占用者的槽位。沿革见台账 NAR-0278。
"""
from __future__ import annotations

import logging
import uuid
from typing import Optional

from agent_runtime.application.task_admission import slot_keys
from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)

#: 槽位的 TTL。**唯一职责**是兜住"占用方进程崩溃、走不到 `release()`"这种情形——
#: 没有它，并发上限会随崩溃次数单调下降到 0。
#:
#: **取值不是偏好，是推导结果**（详设 §1.6.3）：不变式为
#: **槽位 TTL ≥ 单次请求的墙钟上限**（即配置的调用超时）。小于它，正常
#: （未崩溃）的长任务会在执行途中丢掉自己的槽位，把"释放时记号已不匹配"
#: 从异常变成常态。3600 秒同时覆盖上游 Java 的 300 秒调用超时与存量的
#: 1800 秒，满足不变式。**调用超时若调整，本值须一并复核。**
DEFAULT_SLOT_TTL_S = 3600


class RedisTaskAdmission:
    """任务级准入闸的 Redis 实现。

    **`max_concurrent_tasks=-1`（不限制）由调用方在装配期短路**，不经过本类——
    见 `is_unlimited`。本类只处理"真的要挤过一道有限容量的闸"这一种情形。

    构造参数 `redis`：`RuntimeRedisClient` 端口实现。
    构造参数 `max_concurrent_tasks`：并发上限，调用方必须保证不是 -1
        （`is_unlimited` 判过之后才应该建这个类的实例；本类不重复判定这一点，
        建实例时若传 -1，`slot_keys` 会返回空列表，`try_acquire` 会对任何请求
        都判定为"无可用槽位"而拒绝——那是错误的"不限制"语义被误当成"零并发"，
        故调用方的短路判定不可省略）。
    """

    def __init__(
        self, redis: RuntimeRedisClient, *, max_concurrent_tasks: int,
        slot_ttl_s: int = DEFAULT_SLOT_TTL_S,
    ) -> None:
        self._redis = redis
        self._slots = slot_keys(max_concurrent_tasks)
        self._slot_ttl_s = slot_ttl_s

    @property
    def max_concurrent_tasks(self) -> int:
        """配置上限。槽位池是照它预分配的，长度即上限，不另存一份。"""
        return len(self._slots)

    async def try_acquire(self, task_id: str) -> Optional[str]:
        """尝试占用一个槽位。成功返回**本次占用的凭据**（释放时要原样传回）；
        全部槽位已被占用则返回 `None`——调用方据此返回 HTTP 503，不创建任务。

        **凭据 = 槽位键 + 本次占用独有的记号**，不是裸槽位键（详设 §1.6.1）。
        槽位键是确定性的（`slot:0`…`slot:N-1`）且会被反复占用释放，只凭它
        无法分辨"是不是我这一次占的"——释放时就会误删别人的占用，
        表现为并发上限被凭空放大。记号里带上 `task_id` 是为了人工读 Redis
        时能对上号，程序逻辑只比对整个记号是否逐字节相同。
        """
        # 取完整的 `uuid4().hex`，不截断：记号前缀常常没有熵（REST 传 `conversation_id`，
        # A2A 取不到标识时回落成 `"a2a-request"`），截短后两次占用撞上同一槽位就可能误删。
        # 沿革见台账 NAR-0279。
        marker = f"{task_id}:{uuid.uuid4().hex}".encode("utf-8")
        for key in self._slots:
            if await self._redis.setnx(key, marker, ttl_s=self._slot_ttl_s):
                return _encode_token(key, marker)
        return None

    async def release(self, acquired: str) -> None:
        """释放一个已占用的槽位：**比对记号相同才删**（详设 §1.6.2）。

        三种结局分别处置：

        - 记号相同、删除成功 → 正常释放，静默。
        - **记号不同或键已不存在** → 本次占用已超过 TTL 被回收（槽位可能已被
          他人占用）。**记 WARNING**——这是"槽位 TTL 配小了"的唯一可观测信号，
          吞掉它就再也发现不了；同时**不删**，避免误伤当前占用者。
        - 凭据格式不合法 → **抛 `ValueError`**。不存在传入非法凭据的合法场景，
          静默容忍只会把接线错误拖到线上。

        **对同一份凭据重复调用仍然幂等**：第二次比对必然不匹配，落到第二条，
        不产生副作用。调用方在"任务终态/INPUT_REQUIRED/异常"多条路径上
        都可能触发释放，不必自己去重。
        """
        key, marker = _decode_token(acquired)
        if not await self._redis.delete_if_equals(key, marker):
            _logger.warning(
                "准入槽位释放时占用记号已不匹配，本次占用可能已超过槽位 TTL(%d 秒)被回收，"
                "槽位或已被他人占用，故不删除：%s", self._slot_ttl_s, acquired,
            )

    async def current_count(self) -> int:
        """当前被占用的槽位数——**直接数槽位键，与 503 判定读同一批数据**。

        一次 `mget` 取回全部槽位，非空即占用。这样"查询到的活跃数"与
        "下一个请求会不会被拒"永远自洽（详设 §2.3）。
        """
        if not self._slots:
            return 0
        values = await self._redis.mget(self._slots)
        return sum(1 for value in values if value is not None)


#: 凭据的分隔符。槽位键由 `slot_key` 生成，形如 `runtime:task-admission:slot:3`，
#: **不含 `#`**；记号里的 `task_id` 由调用方传入、可能含任意字符，故按第一个
#: `#` 切分——左边是槽位键，右边整段都是记号。
_SLOT_MARKER_SEP = "#"


def _encode_token(key: str, marker: bytes) -> str:
    return f"{key}{_SLOT_MARKER_SEP}{marker.decode('utf-8')}"


def _decode_token(token: str) -> tuple[str, bytes]:
    """把凭据拆回（槽位键，记号）。形状不对即抛——见 `release` 的第三条结局。"""
    key, sep, marker = token.partition(_SLOT_MARKER_SEP)
    if not sep or not key:
        raise ValueError(
            f"准入槽位凭据格式非法：{token!r}。"
            f"合法形态是 try_acquire 返回的「槽位键{_SLOT_MARKER_SEP}占用记号」，"
            "不要自行构造，也不要把裸槽位键传进来。"
        )
    return key, marker.encode("utf-8")
