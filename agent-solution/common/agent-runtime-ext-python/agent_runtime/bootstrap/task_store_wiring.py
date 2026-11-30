# coding: utf-8
"""A2A Task 快照存储的装配：按配置在**纯 Redis 档**与**数据库档**之间二选一。

存量有这两档（`runtime_db_enabled` 默认假 → 纯 Redis；为真 → 快照经
`TaskStoreAdapter` 落进通用键值两层存储）。两档都要保留：丢了存量的可选档，
就谈不上平滑替换升级。

## 为什么分两步（构造 / 连接）

数据库档要 `connect()` 与建表，两者都是协程；而组合根拿 Task 存储是同步的
（宿主在建应用之前就要把它交进去）。故本模块返回 **(存储, 初始化钩子)**：
存储对象当场可得，连接与建表由钩子在应用初始化阶段完成——组合根已有
`init_hooks` 这个挂点（`deploy/host_app.py` 的 `_init_workflow` 即用它）。

**不做惰性连接**：那会把「库连不上」推迟到第一次请求，且首个请求成为它的
诊断现场。钩子在启动期跑，连不上就起不来——与 `state_store_wiring` 的既有纪律一致。
沿革见台账 NAR-0627。
"""
from __future__ import annotations

import logging
from typing import Any, Awaitable, Callable, Optional, Tuple

from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore, TaskStoreTTL
from agent_runtime.adapters.inbound.a2a.task_store_db import TASK_NAMESPACE, DbTaskStore
from agent_runtime.application.kv_namespace import KvNamespace
from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)

#: 校验用的数据库类型面。**与装配层 `state_store_wiring` 的分派表必须一致**——
#: 这里放行而那边不认，宿主会拿到一个不指名配置项的失败；这里拦下而那边支持，
#: 一档可用的配置被误拒。两处一致由判据锁（`test_task_store_db_track.py` 的
#: `test_the_known_db_types_match_the_dispatch_table`），不靠人记得同步。
_KNOWN_DB_TYPES = {
    "sqlite": ("runtime_db_sqlite_path",),
    "postgres": ("runtime_db_host", "runtime_db_user", "runtime_db_name"),
    "gaussdb": ("runtime_db_host", "runtime_db_user", "runtime_db_name"),
    "opengauss": ("runtime_db_host", "runtime_db_user", "runtime_db_name"),
}


def build_a2a_task_store(
    cache: RuntimeRedisClient,
    *,
    ttl: Optional[TaskStoreTTL] = None,
    runtime_db: Any = None,
    db_handler_factory: Optional[Callable[[Any], Any]] = None,
    decryptor: Optional[Any] = None,
) -> Tuple[Any, Optional[Callable[[], Awaitable[None]]]]:
    """按配置产出 Task 存储与它的初始化钩子。

    数据库档未开启（默认）时返回 `(RedisTaskStore, None)`——与既有装配逐字一致，
    宿主不必改任何东西。开启时返回 `(DbTaskStore, 钩子)`，宿主把钩子挂进 `init_hooks`。

    参数 runtime_db：配置段对象，字段名逐字取存量（`runtime_db_enabled` 等）。
    参数 db_handler_factory：数据库处理器的构造入口，缺省用装配层的标准构造。
        **它是本档唯一的可替换点**——标准构造要 `openjiuwen_runtime` 这个存量基础包，
        本仓的环境里没有它（相关判据一直是跳过的）。判据经此注入替身，
        才能在不装那个包的前提下验到「档选对了没有、往返对不对、落盘形态是不是存量那套」。
    """
    ttl = ttl if ttl is not None else TaskStoreTTL()
    if not bool(getattr(runtime_db, "runtime_db_enabled", False)):
        return RedisTaskStore(cache, ttl=ttl), None

    _reject_incomplete_db_settings(runtime_db)

    from agent_runtime.adapters.outbound.state_cached.json_on_bytes import (  # noqa: PLC0415
        JsonCacheOnBytes,
    )
    from agent_runtime.bootstrap.state_store_wiring import (  # noqa: PLC0415
        build_state_store,
    )

    class _LateBoundNamespace(KvNamespace):
        """在钩子跑完之前拒绝服务的命名空间视图。

        **不是惰性连接**：这里不会「用到时才去连」，而是在没连上时**当场报可诊断的错**。
        钩子没挂上是装配缺陷，让它以「第一次请求失败」的形态出现，等于把装配问题
        伪装成运行期故障。
        """

        # 不调基类构造：基类要一个真存储对象，而本类存在的理由正是「此刻还没有」。
        def __init__(self) -> None:  # noqa: D107  见类说明  # pylint: disable=super-init-not-called
            self._delegate: Optional[KvNamespace] = None

        def _bound(self) -> KvNamespace:
            if self._delegate is None:
                raise RuntimeError(
                    "Task 快照的数据库档尚未初始化：`build_a2a_task_store` 返回的初始化钩子"
                    "没有被挂进组合根的 `init_hooks`。"
                )
            return self._delegate

        @property
        def namespace(self) -> str:  # noqa: D102  与基类同为属性，不是方法
            return TASK_NAMESPACE

        async def put(self, key, value, *, ttl_seconds=None, metadata=None):  # noqa: ANN001, ANN201, D102
            return await self._bound().put(key, value, ttl_seconds=ttl_seconds, metadata=metadata)

        async def get(self, key):  # noqa: ANN001, ANN201, D102
            return await self._bound().get(key)

        async def delete(self, key) -> None:  # noqa: ANN001, D102
            await self._bound().delete(key)

    # 状态外置豁免：本容器持有的是**存储句柄**，不是任何跨请求数据——
    # 它与同为装配期建出、活到进程结束的 Redis 客户端同类。真值全在外置存储里
    # （缓存 + 数据库），每个副本各建各的句柄、读写同一批外部数据，
    # 请求换副本读得到同样的东西。依据 `L2-host-obligations.md` 的 `§3`
    # （状态存储与回收）：该原则的射程是 Task 状态本身，连接句柄归部署与装配。
    late = _LateBoundNamespace()

    async def _init() -> None:
        store, handler = await build_state_store(
            settings=runtime_db,
            cache_store=JsonCacheOnBytes(cache),
            db_handler_factory=db_handler_factory,
            decryptor=decryptor,
        )
        late._delegate = KvNamespace(  # noqa: SLF001  同模块内的后期绑定，见类说明  # pylint: disable=protected-access
            store, namespace=TASK_NAMESPACE, default_ttl_seconds=ttl.ttl_s
        )
        # 处理器由存储链持有（存储 → 数据库存储 → 处理器），不另立引用。
        # **本档的连接释放未接关停钩子**，与 Redis 侧「释放能力已备、接入待宿主」
        # 同形，已登记在详设 §13。
        del handler
        _logger.info("Task 快照数据库档就绪：命名空间 %s，两层存储已连接", TASK_NAMESPACE)

    _logger.info("Task 快照采用数据库档（存量可选档），初始化钩子待组合根挂载")
    return DbTaskStore(late), _init


def _reject_incomplete_db_settings(runtime_db: Any) -> None:  # noqa: ANN401
    """开了这一档却没配全时，**在装配期抛错并指名到具体配置项**。

    **这是一处对存量的有意偏离，理由如下**。存量的配置类在此处只有一句注释——
    「启用DB时在 validator 中校验」——而那个校验器并不存在（`.legacy-oracle` 的
    `applications/a2a_service/config.py` 里没有针对 `runtime_db_*` 的校验器）。
    存量的实际行为是：类型留空即当作 sqlite，路径也留空，于是拿着空路径去连库，
    失败发生在更靠后的地方，错误信息里不含任何配置项名。

    偏离的边界很窄：**任何存量能真正跑起来的配置，在这里同样通过**——被拦下的
    只有存量也跑不起来的那几种。故它不改变任何可工作部署的行为，只把失败提前到
    装配期并说清缺哪一项。本特性详设 §12.1 的判据六「装配失败不静默退回」
    与配置文档 §2.5b 的「开启时必填」都要求有这一步。

    偏离已登记在问题台账（需求七）。沿革见台账 NAR-0628。
    """
    supported = "、".join(sorted(_KNOWN_DB_TYPES))
    db_type = str(getattr(runtime_db, "runtime_db_type", "") or "").lower()
    if not db_type:
        raise ValueError(
            "开启了 Task 快照的数据库档（runtime_db_enabled=true），但未配置 "
            f"runtime_db_type；支持的取值：{supported}"
        )
    required = _KNOWN_DB_TYPES.get(db_type)
    if required is None:
        raise ValueError(f"不支持的 runtime_db_type：{db_type}；支持的取值：{supported}")
    missing = [name for name in required if not str(getattr(runtime_db, name, "") or "")]
    if missing:
        raise ValueError(f"runtime_db_type={db_type} 时必须配置 {'、'.join(missing)}")


__all__ = ["build_a2a_task_store"]
