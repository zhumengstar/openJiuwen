# coding: utf-8

"""Redis 故障 DFX 判据（数据架构视图 §3「Redis 故障时的确定性行为」·
韧性设计 §3「故障注入靶子」的 FI-1／FI-2／FI-3）。

三条确定性行为（**不新造语义**，逐条取自数据视图 §3 表）：
- FI-1 瞬断     → **有界重试 + 退避**（N 次可配）；恢复则继续、无脏状态；
- FI-2 持续不可用 → **fail-fast**：可诊断错误码表面、**不伪成功**（绝不把失败读当 None 返回）；
- FI-3 状态推进写入时不可用 → 写失败**上抛**，调用方保持当前态、**绝不错误推进**。

红线（数据视图 §3 降级边界）：**不做"Redis 挂→自动切 in-memory"**——自动降级伪造状态、
破坏 P6 与两层一致性。本测试机械守这条：故障下只能失败，不得返回"看起来正常"的空值。

用 tests/fault_injection.py 的 FaultInjectingRedis 注入；退避时延用可注入的 sleep 桩，
测试不真等（也顺带证明退避是**可观测的调用**而非隐式 sleep）。
"""
from __future__ import annotations

import asyncio
import inspect

import pytest

pytest.importorskip("redis")
fakeredis = pytest.importorskip("fakeredis")
import fakeredis.aioredis  # noqa: E402

from agent_runtime.adapters.outbound.cache_redis.resilient import (  # noqa: E402
    RedisUnavailableError,
    ResilientRuntimeRedisClient,
    RetryPolicy,
)
from agent_runtime.adapters.outbound.cache_redis.standalone import (  # noqa: E402
    StandaloneRuntimeRedisClient,
)
from agent_runtime.ports.cache import RuntimeRedisClient  # noqa: E402
from agent_runtime.tests.fault_injection import FaultInjectingRedis  # noqa: E402


def _run(coro):
    return asyncio.run(coro)


class _SleepSpy:
    """退避时延桩：记录每次退避时长，测试不真等。"""

    def __init__(self) -> None:
        self.delays: list[float] = []

    async def __call__(self, delay: float) -> None:
        self.delays.append(delay)


def _client(*, fail_times=0, fail_always=False, fail_after_yields=None,
            target_ops=None, policy=None, sleep=None, return_inner=False):
    inner = FaultInjectingRedis(
        fakeredis.aioredis.FakeRedis(),
        fail_times=fail_times,
        fail_always=fail_always,
        fail_after_yields=fail_after_yields,
        target_ops=target_ops,
    )
    client = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(inner),
        policy=policy or RetryPolicy(max_attempts=3, base_delay_s=0.01),
        sleep=sleep,
    )
    return (client, inner) if return_inner else client


# ---------------------------------------------------------------- FI-1 瞬断

def test_fi1_transient_failure_recovers_within_bounded_retry():
    """瞬断：前 2 次失败、第 3 次成功 → 有界重试内恢复，结果正确、无脏状态。"""
    spy = _SleepSpy()
    s = _client(fail_times=2, policy=RetryPolicy(max_attempts=3, base_delay_s=0.01), sleep=spy)

    async def run():
        await s.set("k", b"v", ttl_s=604800)  # 前 2 次注入失败，第 3 次落库
        return await s.get("k")

    assert _run(run()) == b"v"
    assert len(spy.delays) == 2, "两次失败应退避两次"


def test_fi1_backoff_is_exponential_and_bounded():
    """退避是**指数递增**且有上限（不无限拉长、不固定间隔猛冲）。"""
    spy = _SleepSpy()
    policy = RetryPolicy(max_attempts=5, base_delay_s=0.1, max_delay_s=0.25)
    s = _client(fail_times=4, policy=policy, sleep=spy)
    _run(s.set("k", b"v", ttl_s=604800))
    assert spy.delays == [0.1, 0.2, 0.25, 0.25], f"期望指数退避并封顶，实际 {spy.delays}"


def test_fi1_retry_count_is_configurable():
    """重试次数可配（数据视图 §3「N 次，可配」）。"""
    spy = _SleepSpy()
    s = _client(fail_times=1, policy=RetryPolicy(max_attempts=1, base_delay_s=0.01), sleep=spy)
    with pytest.raises(RedisUnavailableError):
        _run(s.set("k", b"v", ttl_s=604800))  # 只允许 1 次尝试 → 不重试直接 fail-fast
    assert spy.delays == [], "max_attempts=1 不应退避"


# --------------------------------------------------- FI-2 持续不可用 fail-fast

def test_fi2_persistent_unavailable_fails_fast_with_diagnosable_error():
    """持续不可用 → fail-fast：可诊断错误（含操作名/尝试次数），不吞异常。"""
    s = _client(fail_always=True, policy=RetryPolicy(max_attempts=3, base_delay_s=0.0),
                sleep=_SleepSpy())
    with pytest.raises(RedisUnavailableError) as exc:
        _run(s.get("k"))
    msg = str(exc.value)
    assert "get" in msg and "3" in msg, f"错误须可诊断（操作名+尝试次数），实际：{msg}"
    assert exc.value.retryable is True, "须标注可重试语义（客户端可感知）"
    assert exc.value.__cause__ is not None, "须保留底层原因，不丢诊断链"


def test_fi2_never_fakes_success_on_read():
    """**绝不伪成功**：读失败不得静默返回 None（那等价于"键不存在"，会伪造状态）。"""
    s = _client(fail_always=True, policy=RetryPolicy(max_attempts=2, base_delay_s=0.0),
                sleep=_SleepSpy())

    async def run():
        try:
            return ("returned", await s.get("k"))
        except RedisUnavailableError:
            return ("raised", None)

    outcome, _ = _run(run())
    assert outcome == "raised", "读故障必须上抛，不得退化为 None（伪造'键不存在'）"


def test_fi2_no_silent_fallback_to_in_memory():
    """红线：不做"Redis 挂→自动切 in-memory"（数据视图 §3 降级边界）。

    故障下写入必须失败；不得出现"写进了某个本地兜底、后续读得到"的伪可用。
    """
    s = _client(fail_always=True, policy=RetryPolicy(max_attempts=2, base_delay_s=0.0),
                sleep=_SleepSpy())

    async def run():
        with pytest.raises(RedisUnavailableError):
            await s.set("k", b"v", ttl_s=604800)
        with pytest.raises(RedisUnavailableError):
            await s.get("k")  # 若存在本地兜底，这里会返回 b"v" —— 那就是静默降级

    _run(run())


# ------------------------------------------------ FI-3 状态推进写入时不可用

def test_fi3_state_advance_write_failure_never_advances_state():
    """状态推进写入失败 → 上抛可重试错误；**保持当前态**，绝不错误推进。"""
    # 只对写注入故障：读通、写挂 —— 精确模拟"推进时写不进去"
    s = _client(fail_always=True, target_ops={"set", "setex"},
                policy=RetryPolicy(max_attempts=2, base_delay_s=0.0), sleep=_SleepSpy())

    async def run():
        await s.set("a2a:task:t1", b"WORKING", ttl_s=604800)  # 建立当前态？——写就挂，等下确认
    with pytest.raises(RedisUnavailableError):
        _run(run())

    # 换一个"当前态已在库"的场景：先用无故障客户端落当前态，再注入写故障做推进
    healthy_inner = fakeredis.aioredis.FakeRedis()
    healthy = ResilientRuntimeRedisClient(StandaloneRuntimeRedisClient(healthy_inner))
    injected = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(
            FaultInjectingRedis(healthy_inner, fail_always=True, target_ops={"set", "setex"})
        ),
        policy=RetryPolicy(max_attempts=2, base_delay_s=0.0),
        sleep=_SleepSpy(),
    )

    async def advance():
        await healthy.set("a2a:task:t1", b"WORKING", ttl_s=604800)   # 当前态
        with pytest.raises(RedisUnavailableError):
            await injected.set("a2a:task:t1", b"COMPLETED", ttl_s=604800)  # 推进 → 写失败
        return await healthy.get("a2a:task:t1")        # 读通：状态应**未变**

    assert _run(advance()) == b"WORKING", "写失败后状态必须保持原态，绝不错误推进"


def test_fi3_error_is_retryable_so_caller_may_retry():
    """推进失败给的是**可重试**错误——调用方可原样重试，不是终态失败。"""
    s = _client(fail_always=True, policy=RetryPolicy(max_attempts=1, base_delay_s=0.0),
                sleep=_SleepSpy())
    with pytest.raises(RedisUnavailableError) as exc:
        _run(s.setex("k", 30, b"v"))
    assert exc.value.retryable is True


# ------------------------------------------------------------ 端口面完整性

def test_wraps_full_port_surface_including_scan():
    """装饰器覆盖 RuntimeRedisClient 全端口面（含 scan 异步迭代）。"""
    s = _client()

    async def run():
        await s.set("a2a:task:1", b"1", ttl_s=604800)
        await s.setex("a2a:task:2", 60, b"2")
        created = await s.setnx("a2a:task:3", b"3", ttl_s=604800)
        await s.write_externally_governed("todo:t1", b"p")
        vals = await s.mget(["a2a:task:1", "a2a:task:2"])
        keys = [k async for k in s.scan("a2a:task:*")]
        exists = await s.exists("a2a:task:1")
        await s.delete("a2a:task:1")
        return created, vals, len(keys), exists, await s.get("a2a:task:1")

    created, vals, n_keys, exists, gone = _run(run())
    assert created is True and vals == [b"1", b"2"] and n_keys == 3
    assert exists is True and gone is None  # 真删后的 None 是真相，不是故障伪装


# -------------------------------------------------- FEAT-003-STRUCT 非幂等与默认不重试

def test_non_idempotent_commands_never_retry_even_with_high_max_attempts():
    """判据七：`hincrby`/`eval` 显式把 `max_attempts` 调到 5 也不重试——首次瞬断即抛
    `RedisUnavailableError(retryable=False, outcome_unknown=True)`；同装配下幂等命令照退（对照组）。
    """
    for op in ("hincrby", "eval"):
        # 注入同时钉在 eval 与 hincrby 上：实现走哪个存储层命令都拦得住，
        # 判据不依赖实现细节（单键脚本走 eval、原生命令走 hincrby）。
        inner = FaultInjectingRedis(
            fakeredis.aioredis.FakeRedis(), fail_times=99, target_ops={"eval", "hincrby"}
        )
        s = ResilientRuntimeRedisClient(
            StandaloneRuntimeRedisClient(inner),
            policy=RetryPolicy(max_attempts=5, base_delay_s=0),
            sleep=_SleepSpy(),
        )

        async def attempt(_op: str = op, _s: ResilientRuntimeRedisClient = s) -> None:
            if _op == "hincrby":
                await _s.hincrby("k", "f", 1, ttl_s=60)
            else:
                await _s.eval("return 1", ["k"])

        with pytest.raises(RedisUnavailableError) as exc:
            _run(attempt())
        assert exc.value.attempts == 1, f"{op} 不应重试，实得 {exc.value.attempts} 次尝试"
        assert exc.value.retryable is False, f"{op}：重发同一条命令可能二次生效，须标不可重试"
        assert exc.value.outcome_unknown is True, f"{op}：无法确定是否已生效，须标明"
        assert inner.calls == 1, f"{op}：注入包装层只应看到一次调用，实得 {inner.calls}"

    # 对照：同一装配下幂等命令仍按策略重试
    inner = FaultInjectingRedis(fakeredis.aioredis.FakeRedis(), fail_times=2)
    s = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(inner),
        policy=RetryPolicy(max_attempts=3, base_delay_s=0),
        sleep=_SleepSpy(),
    )
    _run(s.set("k", b"v", ttl_s=60))
    assert inner.injected == 2 and inner.calls == 3, "幂等命令的有界重试不受非幂等规则影响"


def test_default_policy_fails_first_attempt():
    """判据八：默认策略不重试——一次瞬断立即失败（`retryable=True`、`outcome_unknown=False`）。"""
    assert RetryPolicy().max_attempts == 1, "默认策略必须是 max_attempts=1（CL-d594f9dd3008）"
    inner = FaultInjectingRedis(fakeredis.aioredis.FakeRedis(), fail_times=1)
    s = ResilientRuntimeRedisClient(StandaloneRuntimeRedisClient(inner), sleep=_SleepSpy())
    with pytest.raises(RedisUnavailableError) as exc:
        _run(s.get("k"))
    assert exc.value.attempts == 1
    assert inner.calls == 1, f"默认不重试：只应看到一次调用，实得 {inner.calls}"
    assert exc.value.retryable is True and exc.value.outcome_unknown is False


def test_structured_commands_flow_through_the_decorator():
    """判据十一：9 项新命令都经装饰器（默认策略下单次执行、结果正确）。"""
    s = _client()

    async def part1():
        created = await s.hset("k", "f", b"v", ttl_s=60)
        got = await s.hget("k", "f")
        allf = await s.hgetall("k")
        added = await s.sadd("sk", "m1", "m2", ttl_s=60)
        return created, got, allf, added

    created, got, allf, added = _run(part1())
    mem = _run(s.sismember("sk", "m1"))
    removed = _run(s.srem("sk", "m1"))
    deleted = _run(s.hdel("k", "f"))
    assert created == 1 and got == b"v" and allf == {"f": b"v"}
    assert added == 2 and mem is True and removed == 1 and deleted == 1


def test_decorator_defines_every_port_member_itself():
    """判据十：装饰器**自己**定义端口的每个成员（反射，不用写死清单）。

    漏掉一个成员时，该成员从端口继承默认体——命令落进省略号/默认体，
    DFX 行为静默丢失且零信号。
    """
    port_members = [
        n for n, _member in inspect.getmembers(RuntimeRedisClient, inspect.isfunction)
        if not n.startswith("_")
    ]
    missing = [n for n in port_members if n not in vars(ResilientRuntimeRedisClient)]
    assert not missing, f"装饰器未自行定义这些成员（会落到端口默认体）：{missing}"


# ------------------------------------------------ FI-4 扫描产出中途不可用

def test_scan_mid_stream_failure_is_not_retried_and_surfaces():
    """扫描**产出中途**失败：直接上抛，**不重扫**，已交付的键不重复交付。

    期望值来源：本仓实现里那条路径的设计红线——建流阶段可重试（调用方一项都没拿到，
    重试是安全的），**已产出键后失败直接上抛**（重扫会把已交付的键再交付一遍，
    而调用方无从分辨哪些是重复的）。权威把扫描列在统一操作接口内，
    重复交付会让按键做幂等判断的消费方误判。

    **这条路径此前无任何故障注入用例**——由外部缺口评估报告扫出。注入基座当时
    只支持「建流时抛」，测不到产出中途，所以这条红线长期裸奔。基座为此加了
    `fail_after_yields`。

    **两条断言缺一不可**：
      1. 抛出的是可诊断的不可用错误，不是把异常吞掉或伪装成扫描结束（后者最危险——
         调用方会把半截结果当成全部）；
      2. 交付数恰为注入点，**没有第二轮**。只断言抛错测不出重扫——重扫后再抛
         同样满足第一条。

    **这条判据能失败**：把实现里那条 `except` 改成重试（重新建流），第二条断言转红。
    """
    s, inner = _client(fail_after_yields=2, target_ops={"scan_iter"}, return_inner=True)

    async def run():
        for i in range(5):
            await s.set(f"a2a:task:{i}", str(i).encode(), ttl_s=604800)
        got = []
        with pytest.raises(RedisUnavailableError) as exc:
            async for key in s.scan("a2a:task:*"):
                got.append(key)
        return got, exc.value

    got, err = _run(run())
    assert err.operation == "scan", f"错误没有标明是扫描操作：{err.operation}"
    assert len(got) == 2, f"交付项数与注入点不符，可能发生了重扫：{got}"
    assert inner.yielded == 2, f"基座记到 {inner.yielded} 次交付——重扫会让它继续增长"
    assert inner.injected == 1, f"注入次数 {inner.injected}——大于 1 意味着重试了"
