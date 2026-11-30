# coding: utf-8

"""RuntimeRedisClient 端口判据（Feat-Func-003b §2.3）。

命令面 = 上游 `spec/spi/RuntimeRedisClient` 的语义类别，经总体设计 §4 三项收窄后：
    get / set / setex / setnx / delete / exists / write_externally_governed / mget / scan

三项收窄及其依据（总体设计 §4，2026-07-30 经授权补入）：
  · 无过期写入 —— 不保留通用形态，只保留一个具名的外部治理写入
  · 不存在则写 —— 采纳并**强制带过期**，签名比上游更严
  · 单独设过期 —— **不提供**。原用于活跃态滑动续期，而续期已改由写入驱动、
    每次写入重设，无消费方（本仓实测：`expire` 曾存在但生产调用点为零）

**不得有 `cas`**：并发正确性由 **a2a-sdk 单写者 per Task + 部署实例亲和**
保证，不做 CAS——原「必须 CAS」经核实偏离 java（java 端口无 cas）、在 protobuf 整值
比较上做不对、且只盖 runtime 一层（agent-core 自有 Redis checkpointer 盖不住）。

裸环境可跑（ports 洋葱内圈，零框架依赖）。
"""
from __future__ import annotations

import agent_runtime.ports.cache as cache_mod
from agent_runtime.ports.cache import RuntimeRedisClient

#: 收窄后的命令面。**这是一份闭集**——多一个少一个都要转红。
#:
#: 十项命令 + 一项生命周期（`delete_if_equals` 于 2026-09-06 扩入，理由见下）。**释放不是命令，是资源契约**：上游的同名端口继承自
#: 「可自动关闭」（`openJiuwen/agent-runtime-java` 的
#: `spec/spi/RuntimeRedisClient extends AutoCloseable`），释放是契约的一部分。
#: 我方此前缺这一条，包装件靠属性探测决定要不要穿透释放——按端口写出来的实现
#: 没有该方法时，底层连接一次也不会被关，且零日志零信号。
#:
#: 扩这份闭集是破坏性变更，本次的依据是上游端口原文，不是实现方便。
#
#: **`delete_if_equals` 是 2026-09-06 扩入的，这是一次登记在案的破坏性变更。**
#: 上面「不得有 cas」那条给了三条理由，逐条核过，只有第一条命中：
#:
#: - **「偏离 java（java 端口无 cas）」——属实，登记为偏离。** 已核实上游
#:   `agent-runtime-java@origin/develop` 的
#:   `service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/spi/RuntimeRedisClient.java`
#:   全部九项命令面（get/set/setex/setnx/del/exists/expire/mget/scanIter）确无比较类原语。
#:   **根因是上游压根没有 Redis 槽位要释放**：它的任务准入计数是进程内
#:   `AtomicInteger`（`agent-solution@origin/common` 的 `TaskAdmissionControl.java`），
#:   一个 JVM 即一个实例，够用。我方部署形态每实例多 worker 进程，进程内计数会
#:   退化成「每 worker 各自一个上限」，违反权威 `CL-88c91b157b56`/`CL-c3c19348d03d`
#:   的整实例级要求，故计数必须外置；外置到 Redis 后，固定大小的槽位键会被反复
#:   占用与释放，「按键裸删」无法分辨是不是自己那一次占用，会误删他人的占用而
#:   把并发上限凭空放大。**该偏离是前一个已登记偏离的下游后果，不是新的口味选择。**
#: - **「protobuf 整值比较上做不对」——不适用。** 比对的是我方自己生成的不透明
#:   记号（`task_id:uuid8` 的字节串），逐字节相等即可判定，不涉及 protobuf 整值语义。
#: - **「只盖 runtime 一层，agent-core 自有 checkpointer 盖不住」——不适用。**
#:   本原语只用于准入槽位键，那批键只有本仓写，不存在盖不住的第二个写入方。
#:
#: 设计落点：`Feat-DFX-002b` 的**槽位生命周期**一节（占用凭据、释放语义、
#: TTL 下界）。**按名字引不按节号引**——2026-09-09 该详设重排章节时，
#: 原 §2.4 移到了 §4.3，按节号写的引用当场悬空；同批 46 处按名字写的一处未受影响。
_COMMAND_SURFACE = frozenset({
    "get", "set", "setex", "setnx", "delete", "exists",
    "delete_if_equals", "write_externally_governed", "mget", "scan",
    "aclose",
    # FEAT-003-STRUCT：九项带默认体的结构化命令与脚本执行（详设 §2.3.1）——闭集 11→20。
    "hset", "hget", "hdel", "hgetall", "sadd", "sismember", "srem",
    "hincrby", "eval",
})


def test_command_surface_is_exactly_the_narrowed_set():
    """命令面恰好是收窄后的那一份闭集，不多不少。

    权威 `FEAT-003:61` MUST：须提供消费方需要的**最小**读写、生存期、删除、
    存在性判断、批量读取与扫描语义；`FEAT-003:175` 重申使用方经统一接口完成这六类操作；
    `FEAT-003:42` 要求不同拓扑与适配实现对上层暴露的接口**保持一致**——
    闭集断言正是「一致」的落点：端口一旦能被单方面加方法，一致性就无从谈起。

    **闭集断言而非逐项存在**：只断言「这些方法存在」拦不住有人往端口加方法，
    而端口是稳态与敏态的唯一接触处，加一个方法就是一次破坏性变更。
    总体设计 §4 的三项收窄若被静默撤销，这条转红。

    **它能失败**：加回 `expire` 转红，删掉具名外部治理写入也转红。
    """
    import inspect

    actual = {
        name for name, _ in inspect.getmembers(RuntimeRedisClient)
        if not name.startswith("_")
    }
    extra = actual - _COMMAND_SURFACE
    missing = _COMMAND_SURFACE - actual
    assert not extra, f"端口出现收窄面之外的方法：{sorted(extra)}——扩端口是破坏性变更，须走设计"
    assert not missing, f"收窄面中的方法缺失：{sorted(missing)}"


def test_no_standalone_expire():
    """不提供单独设过期。

    上游端口有该方法（两个重载），我方**有意不提供**：续期已改由写入驱动、
    每次写入重设，无消费方。将来若出现真实消费方，扩端口须走设计。
    """
    assert not hasattr(RuntimeRedisClient, "expire"), (
        "expire 不应存在：总体设计 §4 明写不提供，理由是无消费方"
    )


def test_no_cas_on_port():
    """端口**不提供 cas**——并发正确性靠单写者+亲和，不做 CAS。"""
    assert not hasattr(RuntimeRedisClient, "cas"), (
        "cas 应删除：对齐 java（其端口无 cas）；"
        "protobuf 整值 CAS 不成立且只盖 runtime 一层"
    )


def test_old_port_name_gone():
    """旧名 `CacheStore` 已废（权威名 `RuntimeRedisClient`）。"""
    assert not hasattr(cache_mod, "Cache" + "Store")
    assert hasattr(cache_mod, "RuntimeRedisClient")
