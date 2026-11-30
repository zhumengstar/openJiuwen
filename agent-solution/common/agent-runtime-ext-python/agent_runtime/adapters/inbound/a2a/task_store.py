# coding: utf-8

"""Redis 支撑的 A2A TaskStore（FEAT-003 §4.2；实现 a2a-sdk TaskStore，消费 RuntimeRedisClient 端口）。

落位于 adapters/inbound/a2a：实现 a2a-sdk 的 `TaskStore` 接口（依赖 a2a_pb2.Task，a2a-sdk 绑定），
持久化经 `RuntimeRedisClient` 端口（依赖倒置，不见具体 Redis）。a2a-sdk 只出现在 adapters/bootstrap
——不落 application（否则把 a2a-sdk 拖进内层，破坏洋葱纪律）。

**过期时间统一、无例外键**（数据架构视图 §2.1「统一过期时间」）：所有 Task 快照——活跃、
挂起、终态——写入同一过期时间，默认 604800 秒（7 天），可配置。**不按状态分治**：权威
`Technical-AF/docs/develop/02-features/FEAT-003-agent-task-state-cache.md` §5.1.3 只要求「一个简单的
秒级 TTL 配置和默认值，不要求 LRU、max-entries、按租户配额或其他复杂 eviction 策略」，同文 §6
要求「简单统一的可配置 TTL，并在默认配置下避免无 TTL 写入」。

挂起态（等待客户端输入）**不设例外**——它同样带过期时间，runtime 不设等待截止、不设主动
清扫器、不设清扫领取键（数据架构视图 §6 关键决策第 1 条）。对存量的续接窗口是超集：存量
`session_ttl` 默认 1800 秒，本实现 604800 秒。

  key schema **是否为对外契约，取决于部署形态**（经用户裁定，两种形态都真实存在）：

    - **新部署 Redis**（runtime 独占）：键面是内部实现细节，可自由演进；
    - **复用存量 Redis**（与存量 `a2a_service` 共存）：键面是**共享寻址面**——同一批会话
      可能一半由存量写、一半由新实现写，键不一致即两边各写一份、**续接直接断**。

  故键面按**后者**约束：逐字对齐存量，不因为「我们这边算内部」就自由改；同仓
  `frozen_facts.py` 把四个键冻结进黄金基线。沿革见台账 NAR-0071。
"""
from __future__ import annotations

import base64
import logging
from dataclasses import dataclass
from typing import Any, AsyncIterator, List, Optional

from a2a.server.tasks import TaskStore
from a2a.types.a2a_pb2 import (
    ListTasksRequest,
    ListTasksResponse,
    Task,
)

from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)

_KEY_PREFIX = "a2a:task:"

#: 会话索引的键前缀。形态取自上游同名常量（`RedisTaskStore.java` 的 `CONTEXT_INDEX_PREFIX`）。
#:
#: 索引项形如 `a2a:task-context:v2:{base64url(会话标识)}:{任务标识}`，值是哨兵；就绪标志是该前缀下的
#: 固定键。**版本段是前缀的一部分**：索引形态若要改，换版本段即可与旧索引并存，
#: 不必清理——旧索引带过期时间，会自行消失。
_CONTEXT_INDEX_PREFIX = "a2a:task-context:v2:"

#: 「索引已建立过」的凭证键。**不是「索引与任务逐条一致」的保证**——后者由写序承担。
_CONTEXT_INDEX_READY_KEY = f"{_CONTEXT_INDEX_PREFIX}ready"

#: 索引项与就绪标志的值。取什么不重要，键存在即是全部信息。
_INDEX_VALUE = b"1"

#: 批量读取的每批条数。对齐上游同名常量。
#:
#: **不是可有可无的优化**：按会话查询要先拿到该会话的全部任务键，逐个往返读会让一次查询
#: 产生与任务数同阶的往返次数。分批则把它压到「任务数除以批大小」。
_MGET_BATCH_SIZE = 100

#: 统一过期时间的默认值，单位秒。7 天。
DEFAULT_TTL_S = 604800


@dataclass(frozen=True)
class TaskStoreTTL:
    """统一过期时间配置——**一个值，无例外键**。

    每次写入都带过期时间，与 Task 状态无关。挂起态不设例外：它不靠等待截止转终态，
    而是与其他状态同样到期回收。`RuntimeRedisClient` 端口的两种通用写入都强制带过期，
    故「无 TTL 写入」在端口层面即不可达，本配置只决定取值。
    """

    ttl_s: int = DEFAULT_TTL_S


def _key(task_id: str) -> str:
    return f"{_KEY_PREFIX}{task_id}"


def _context_index_prefix(context_id: str) -> str:
    """某个会话下全部索引项的公共前缀。**会话标识段做 Base64-URL 无填充编码。**

    对齐上游：`openJiuwen/agent-runtime-java` 的 `RedisTaskStore.java` 的
    `contextIndexPrefix` 就是 `Base64.getUrlEncoder().withoutPadding()` 编码后再拼；
    我方根设计（数据架构视图的会话索引键一行）与上游一致。

    **编码解决的是键结构完整性**：会话标识由上游平台给、runtime 不校验形态，
    含冒号的标识会把索引命名空间劈开（`a2a:task-context:v?:{会话}:{任务}` 的分段错位）。
    编码后该段恒不含分隔符，键结构不可被输入破坏。

    **前缀版本升到 v2**：编码改变了键的物理形态，旧版索引项按新前缀查不到；
    版本位一升，旧项随统一过期自然回收，不会与新项混在同一命名空间里互相干扰。
    索引缺失时 `list` 侧本就会按就绪标志重建（见 `_ensure_context_index`），
    故升版本不需要迁移动作。沿革见台账 NAR-0072。
    """
    encoded = base64.urlsafe_b64encode(context_id.encode("utf-8")).decode("ascii").rstrip("=")
    return f"{_CONTEXT_INDEX_PREFIX}{encoded}:"


def _context_index_key(context_id: str, task_id: str) -> str:
    return f"{_context_index_prefix(context_id)}{task_id}"


class RedisTaskStore(TaskStore):
    """A2A Task 快照读写：序列化经 RuntimeRedisClient，每次写入带统一过期时间。"""

    def __init__(self, cache: RuntimeRedisClient, *, ttl: Optional[TaskStoreTTL] = None) -> None:
        self._cache = cache
        self._ttl = ttl if ttl is not None else TaskStoreTTL()

    async def save(self, task: Task, context: Any) -> None:
        """写快照。**先写索引、后写 Task，写序不得颠倒**（数据架构视图 §1.2）。

        两种写序在失败时留下的残留物不同，而其中一种是有害且不自愈的：

        | 写序 | 索引写失败 | Task 写失败 |
        |---|---|---|
        | **先索引后 Task（本实现）** | 方法中断，Task 也不写 → 两者皆无，一致 | 留下**悬挂索引** |
        | 先 Task 后索引（**禁止**） | 留下**缺失索引** | 方法中断 → 一致 |

        悬挂索引无害：按会话查询时索引指向的 Task 读不到即跳过，且索引自带过期时间会自愈。
        缺失索引有害且不自愈：Task 在而查不到，续接、取消、重置全都会漏掉它。
        **该写序让失败只朝无害方向偏。**

        就绪标志**仅在已存在时续期**，不在此处创建——创建它意味着「全量索引已建立」，
        而这里只写了一个 Task 的索引项。在这里创建会让后续查询跳过重建，
        把「只有这一条有索引」当成「全都有索引」。
        """
        # ① 索引项无条件写。重复写已存在的索引项是幂等的。
        await self._cache.set(
            _context_index_key(task.context_id, task.id),
            _INDEX_VALUE,
            ttl_s=self._ttl.ttl_s,
        )
        # ② 再写 Task 快照。
        await self._cache.set(
            _key(task.id), task.SerializeToString(), ttl_s=self._ttl.ttl_s
        )
        # ③ 就绪标志已存在才续期，不存在不创建（理由见方法文档）。
        if await self._cache.exists(_CONTEXT_INDEX_READY_KEY):
            await self._cache.set(
                _CONTEXT_INDEX_READY_KEY, _INDEX_VALUE, ttl_s=self._ttl.ttl_s
            )

    async def get(self, task_id: str, context: Any) -> Optional[Task]:
        """读快照。**读路径绝不写**——任何状态转换都不在这里发生。

        本方法不做任何到期投影：过期由 Redis 自身按写入时的过期时间执行，届时键消失、
        本方法返回 `None`。runtime 不设等待截止，故不存在"已过期却仍显示 INPUT_REQUIRED"
        的中间态需要遮盖。

        此处曾实现过一版惰性转换：读到超期挂起就地落盘为 CANCELED。它是一次缺 fencing
        的清扫写伪装成读——GetTask 是任意副本都可服务的读路径，而单写者约束只覆盖写路径。
        丢更新场景：单写者刚提交 WORKING + 续接输入，另一副本的只读 GetTask 拿几毫秒前的
        旧快照盲写回去，用户的续接输入被吞掉。该实现已随等待截止整体撤销。
        """
        raw = await self._cache.get(_key(task_id))
        if raw is None:
            return None
        task = Task()
        task.ParseFromString(raw)
        return task

    async def delete(self, task_id: str, context: Any) -> None:
        """删快照与它的索引项。

        **先读出会话标识再删**：索引键含会话标识，Task 删掉之后就拼不出那个键了。
        读不到 Task 时只能删快照——索引项此时是悬挂的，随过期自愈（无害方向）。

        两个键分两次删、非原子；集群形态下它们本就落在不同槽位，无法合成一次调用。
        残留索引无害，残留 Task 随过期回收。
        """
        task = await self.get(task_id, context)
        if task is not None:
            await self._cache.delete(_context_index_key(task.context_id, task.id))
        await self._cache.delete(_key(task_id))

    async def list(self, params: ListTasksRequest, context: Any) -> ListTasksResponse:
        """列举任务。**带会话过滤时走索引，不做全量扫描**（数据架构视图 §1.2）。

        全量扫描的代价随存储里的任务总数增长，而按会话查询要的只是其中一个会话的那几条。
        索引把「扫全部再过滤」换成「扫这个会话的前缀」。

        分页 token 仍未实现（返回全量），**不静默截断**，总数如实回填。
        """
        if params.context_id:
            await self._ensure_context_index()
            prefix = _context_index_prefix(params.context_id)
            task_keys: List[str] = [
                f"{_KEY_PREFIX}{key[len(prefix):]}"
                async for key in self._scan_text(f"{prefix}*")
            ]
        else:
            task_keys = [key async for key in self._scan_text(f"{_KEY_PREFIX}*")]  # noqa: E501

        # 会话过滤已由索引承担，但**仍然复核一次**：索引可能悬挂到另一个会话的
        # 同名任务上（任务被删后同标识重建）。复核的代价是一次字段比较。
        def _wanted(task: Task) -> bool:
            by_context = not params.context_id or task.context_id == params.context_id
            by_status = not params.status or task.status.state == params.status
            return by_context and by_status

        tasks = [task for task in await self._read_tasks(task_keys) if _wanted(task)]
        return ListTasksResponse(tasks=tasks, total_size=len(tasks))

    async def _scan_text(self, pattern: str) -> AsyncIterator[str]:
        """按模式扫键，统一产出字符串形态。"""
        async for raw_key in self._cache.scan(pattern):
            yield raw_key.decode() if isinstance(raw_key, (bytes, bytearray)) else raw_key

    async def _read_tasks(self, task_keys: List[str]) -> List[Task]:
        """按键批量读任务，跳过读不到与解析不了的。

        **跳过而不是报错**：读不到多半是悬挂索引（指向已删的任务），那是写序刻意允许的
        无害残留；解析不了的是损坏条目，一条坏数据不该让整次列举失败。两者都留日志。
        """
        tasks: List[Task] = []
        for start in range(0, len(task_keys), _MGET_BATCH_SIZE):
            batch = task_keys[start:start + _MGET_BATCH_SIZE]
            values = await self._cache.mget(batch)
            if len(values) != len(batch):
                raise RuntimeError(
                    f"批量读返回 {len(values)} 个值，而请求了 {len(batch)} 个键——"
                    "两者必须一一对应，否则无从判断哪个键读到了什么"
                )
            # strict：两者长度上面已断言相等，这里显式声明——静默截断会让读到的任务少几条而无人察觉
            for key, raw in zip(batch, values, strict=True):
                if raw is None:
                    continue          # 悬挂索引指向的已删任务，写序允许的无害残留
                task = Task()
                try:
                    task.ParseFromString(raw)
                except Exception:  # noqa: BLE001  一条坏数据不该让整次列举失败
                    _logger.warning("跳过无法解析的任务条目：%s", key, exc_info=True)
                    continue
                tasks.append(task)
        return tasks

    async def _ensure_context_index(self) -> None:
        """确保索引已建立；没建过就全量重建一次，然后立就绪标志。

        **重建是兜底，不是常态**：它覆盖两种情形——索引机制刚启用（既有任务尚无索引项），
        或索引项异常缺失。重复写已存在的索引项是幂等的。

        就绪标志的语义是「索引已建立过」的凭证，**不是「索引与任务逐条一致」的保证**——
        后者由保存时的写序承担。这两件事分开，重建才不必去做逐条校验。
        """
        if await self._cache.exists(_CONTEXT_INDEX_READY_KEY):
            return
        keys: List[str] = [key async for key in self._scan_text(f"{_KEY_PREFIX}*")]
        for task in await self._read_tasks(keys):
            await self._cache.set(
                _context_index_key(task.context_id, task.id),
                _INDEX_VALUE,
                ttl_s=self._ttl.ttl_s,
            )
        await self._cache.set(
            _CONTEXT_INDEX_READY_KEY, _INDEX_VALUE, ttl_s=self._ttl.ttl_s
        )
