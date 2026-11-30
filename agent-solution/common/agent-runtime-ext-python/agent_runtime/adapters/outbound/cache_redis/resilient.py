# coding: utf-8

"""Redis 故障 DFX 装饰器（数据架构视图 §3「Redis 故障时的确定性行为」·
韧性设计 §3「故障注入靶子」的 FI-1／FI-2／FI-3）。

包装任意 `RuntimeRedisClient` 实现，补上数据视图 §3 表逐条要求的确定性行为：

| 场景 | 本装饰器的行为 |
|---|---|
| 读/写瞬断 | 默认不重试（CL-d594f9dd3008），抛 `RedisUnavailableError(retryable=True)`；显式 `max_attempts>1` 回退为有界重试+指数退避 |
| 读/写持续不可用 | **fail-fast**：抛 `RedisUnavailableError`（可诊断：操作名+尝试次数+底层原因链） |
| 状态推进写入时不可用 | 写失败**上抛**——调用方不推进状态，Task 保持当前态 |
| 非幂等命令（`hincrby`、`eval`）不可用 | **任何配置下都不重试**：首次失败即抛 `retryable=False, outcome_unknown=True`——重发可能二次生效 |
| 客户端可见 | 可重试语义（`retryable`/`outcome_unknown` 标志，见异常类文档），不外泄内部细节 |

**红线：不做"Redis 挂→自动切 in-memory"**（数据视图 §3 降级边界）。第一性原理是 P6：
runtime 对状态无本地真值，静默降级等于伪造状态、破坏两层一致性。因此本装饰器在故障下
**只会失败，绝不返回"看起来正常"的值**——尤其读失败不退化为 `None`（那等价于谎称"键不存在"）。

**只重试可用性故障**：连接/超时类错误才退避重试；其余错误（如 `maxmemory` 下写被拒的
`OOM ...` ResponseError、命令用法错误）**原样上抛**——它们不是瞬断，重试无益且会掩盖根因。
`maxmemory` 策略本身是部署契约（数据架构视图 §2.5「已知限制」），不由重试兜底。

**已知限制**：退避不加随机抖动——多副本同时恢复时存在惊群。MVP 下单写者+实例亲和使并发
写者少，风险可接受；若未来放开亲和，此处需加抖动。

**scan 的重试边界**：一旦开始产出键就不再重试——重扫会重复已产出的键，比失败更糟。
中途故障直接抛 `RedisUnavailableError` 由调用方决定是否整体重来。
"""
from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from typing import Any, AsyncIterator, Awaitable, Callable, Optional, Tuple

from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)


def _transient_error_types() -> Tuple[type[BaseException], ...]:
    """可重试的"可用性故障"类型（连接/超时类）。redis 未装时退化为内建类型。

    **返回类型写成异常类的元组而非裸 `type`**：`except` 子句只接受异常类，
    静态检查在裸 `type` 上无从确认这一点，会报「异常类型须派生自 BaseException」——
    那与真正写错 `except` 的报错一模一样。
    """
    types: list[type[BaseException]] = [ConnectionError, TimeoutError, OSError]
    try:
        from redis.exceptions import ConnectionError as RedisConnectionError
        from redis.exceptions import TimeoutError as RedisTimeoutError

        types.extend([RedisConnectionError, RedisTimeoutError])
    except Exception:  # noqa: BLE001  redis 绑定缺失（裸环境）——退化到内建类型
        pass
    return tuple(types)


class RedisUnavailableError(RuntimeError):
    """Redis 不可用。可诊断：操作名+尝试次数+底层原因链。

    `retryable` 给**业务层**的信号：
      - True（幂等命令的不可用）：调用方按业务语义自行决定是否再试（不替业务决策）
      - False（非幂等命令 `hincrby`/`eval`）：**不要直接重发同一条命令**——这次执行
        可能已经生效，重发会二次生效（DS-564a93e36751：运行时失效不自动重试）。

    `outcome_unknown`：本次执行是否已在服务端生效无法确定——非幂等命令在「发出后、
    应答前」断连时置真。幂等命令即使超时也不置 `outcome_unknown`：重发不产生二义。
    """

    def __init__(
        self,
        operation: str,
        attempts: int,
        cause: Optional[BaseException] = None,
        *,
        retryable: bool = True,
        outcome_unknown: bool = False,
    ) -> None:
        # **成因可为空**：调用处的 `last` 由循环体赋值，静态检查推不出「一定进过 except」。
        # 在此如实接受可空，比在调用处加一句断言诚实——断言写错时会在生产上抛。
        detail = f"{type(cause).__name__}: {cause}" if cause is not None else "无成因记录"
        super().__init__(
            f"Redis 不可用：操作 {operation} 在 {attempts} 次尝试后仍失败（{detail}）"
        )
        self.operation = operation
        self.attempts = attempts
        self.retryable = retryable  # 可重试语义：默认非终态失败，调用方可原样重试
        self.outcome_unknown = outcome_unknown


@dataclass(frozen=True)
class RetryPolicy:
    """重试策略（数据视图 §3「N 次，可配」）。默认 `max_attempts=1`（CL-d594f9dd3008：
    框架不自动重试，失败即抛 `retryable=True` 的不可用错误）；显式配 >1 回退为有界重试。
    非幂等命令（`hincrby`、`eval`）不受本策略影响：任何配置下都不重试。
    """

    max_attempts: int = 1
    base_delay_s: float = 0.05
    max_delay_s: float = 1.0

    def delay_for(self, failure_index: int) -> float:
        """第 `failure_index`（从 0 起）次失败后的退避时长：指数递增并封顶。"""
        return min(self.base_delay_s * (2 ** failure_index), self.max_delay_s)


class ResilientRuntimeRedisClient(RuntimeRedisClient):
    """给任意 RuntimeRedisClient 补 §3 DFX 的装饰器（显式继承 Protocol → 编译期符合性校验）。"""

    def __init__(
        self,
        delegate: RuntimeRedisClient,
        *,
        policy: Optional[RetryPolicy] = None,
        sleep: Optional[Callable[[float], Awaitable[None]]] = None,
    ) -> None:
        self._delegate = delegate
        self._policy = policy or RetryPolicy()
        self._sleep = sleep or asyncio.sleep
        self._transient = _transient_error_types()

    async def aclose(self) -> None:
        """把释放穿透给被包装件。

        **不重试**：关停是一次性动作，重试只会拖长关停时间——而关停有宽限期。
        """
        # **直调，不探测**：释放已是端口契约的一部分（对齐上游的可自动关闭形态）。
        # 探测的形态下，按端口写出来的实现若没有该方法，底层连接一次也不会被关，
        # 而这件事零日志零信号。
        await self._delegate.aclose()

    @property
    def delegate(self) -> RuntimeRedisClient:
        """被包装的原生实现（只读；供装配断言与诊断，不用于绕过 DFX 调用）。"""
        return self._delegate

    async def _call(self, operation: str, func: Callable[[], Awaitable[Any]]) -> Any:
        """有界重试 + 退避执行；耗尽则 fail-fast。非瞬断类错误原样上抛。"""
        attempts = max(1, self._policy.max_attempts)
        last: BaseException | None = None
        for index in range(attempts):
            try:
                return await func()
            except self._transient as exc:  # 可用性故障 → 允许有界重试
                last = exc
                if index + 1 < attempts:
                    delay = self._policy.delay_for(index)
                    # 边界事件·告警：瞬断可自愈，但静默重试会掩盖劣化趋势。
                    # 只记操作名与退避参数——键名/值可能含业务标识，不入日志。
                    _logger.warning(
                        "Redis 操作 %s 第 %d/%d 次失败（%s），退避 %.3fs 后重试",
                        operation, index + 1, attempts, type(exc).__name__, delay,
                    )
                    await self._sleep(delay)
        # 边界事件·可诊断错误：fail-fast 前留下上下文，否则调用栈里只有一个异常。
        _logger.error(
            "Redis 操作 %s 在 %d 次尝试后仍不可用，fail-fast（不降级、不伪成功）",
            operation, attempts,
        )
        raise RedisUnavailableError(operation, attempts, last) from last

    async def _call_once(self, operation: str, func: Callable[[], Awaitable[Any]]) -> Any:
        """非幂等命令专用（`hincrby`、`eval`）：任何配置下都不重试，首次不可用即抛。

        抛 `retryable=False, outcome_unknown=True`：调用方不能安全地重发同一条命令，
        且无法确定这次是否已生效（CL-d594f9dd3008、DS-564a93e36751 同源）。非瞬断类错误原样上抛。
        """
        try:
            return await func()
        except self._transient as exc:
            _logger.error(
                "Redis 操作 %s 首次即不可用，不重试（非幂等命令，结果可能已生效）", operation,
            )
            raise RedisUnavailableError(
                operation, 1, exc, retryable=False, outcome_unknown=True
            ) from exc

    async def get(self, key: str) -> Optional[bytes]:
        return await self._call("get", lambda: self._delegate.get(key))

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        await self._call("set", lambda: self._delegate.set(key, value, ttl_s=ttl_s))

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        await self._call("setex", lambda: self._delegate.setex(key, ttl_s, value))

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        # ttl_s 必须透传：生产装配一律裹本装饰器，而唯一的调用方按端口契约传它。
        # 签名漏掉它时，调用在**运行时**抛 TypeError——不是丢失过期时间那么轻，
        # 是整条「到期转终态领取」路径在真实 Redis 装配下 100% 失败。
        return await self._call("setnx", lambda: self._delegate.setnx(key, value, ttl_s=ttl_s))

    async def delete(self, key: str) -> None:
        await self._call("delete", lambda: self._delegate.delete(key))

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        # 必须与 delete 一样裹进 _call：生产装配一律经本装饰器，漏掉这一个方法
        # 就等于准入槽位的释放路径**没有重试与熔断**，而它恰恰是额度不泄漏的那一步。
        return await self._call(
            "delete_if_equals", lambda: self._delegate.delete_if_equals(key, expected)
        )

    async def exists(self, key: str) -> bool:
        return await self._call("exists", lambda: self._delegate.exists(key))

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        await self._call(
            "write_externally_governed",
            lambda: self._delegate.write_externally_governed(key, value),
        )

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        return await self._call("mget", lambda: self._delegate.mget(keys))

    async def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        """建流阶段可重试；已产出键后失败直接上抛（重扫会重复，见模块说明）。"""
        iterator = await self._call(
            "scan", lambda: self._open_scan(match, count)
        )
        try:
            async for key in iterator:
                yield key
        except self._transient as exc:
            raise RedisUnavailableError("scan", 1, exc) from exc

    async def _open_scan(self, match: str, count: int) -> AsyncIterator[bytes]:
        return self._delegate.scan(match, count=count)

    # —— 结构化命令（Feat-Func-003b §2.3.1）：幂等成员走策略重试，非幂等成员单次执行 ——

    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        return int(await self._call("hset", lambda: self._delegate.hset(key, field, value, ttl_s=ttl_s)))

    async def hget(self, key: str, field: str) -> Optional[bytes]:
        return await self._call("hget", lambda: self._delegate.hget(key, field))

    async def hdel(self, key: str, *fields: str) -> int:
        return int(await self._call("hdel", lambda: self._delegate.hdel(key, *fields)))

    async def hgetall(self, key: str) -> dict[str, bytes]:
        return await self._call("hgetall", lambda: self._delegate.hgetall(key))

    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        return int(await self._call("sadd", lambda: self._delegate.sadd(key, *members, ttl_s=ttl_s)))

    async def sismember(self, key: str, member: str) -> bool:
        return bool(await self._call("sismember", lambda: self._delegate.sismember(key, member)))

    async def srem(self, key: str, *members: str) -> int:
        return int(await self._call("srem", lambda: self._delegate.srem(key, *members)))

    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        """非幂等：任何配置下都不重试（§4.2.1）。"""
        return int(await self._call_once("hincrby", lambda: self._delegate.hincrby(key, field, delta, ttl_s=ttl_s)))

    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        """非幂等：任何配置下都不重试（§4.2.1）。"""
        return await self._call_once("eval", lambda: self._delegate.eval(script, keys, *args))
