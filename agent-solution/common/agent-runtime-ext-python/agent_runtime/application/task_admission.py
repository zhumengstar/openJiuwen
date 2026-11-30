# coding: utf-8

"""任务级准入的纯判定规则（Feat-DFX-002b 准入控制）。

不碰外部世界——槽位键名怎么拼是一次字符串格式化，`max_concurrent_tasks` 是否表示
不限制是一次整数比较。真正去 Redis 里抢槽位、释放槽位的动作在适配层
（`agent_runtime/adapters/outbound/concurrency/task_admission.py`），依据同一条切口标准
（`L2-overview.md` §3.2：批次协调组件落适配层，application 只留不碰 I/O 的规则）。
"""
from __future__ import annotations

#: 槽位键的命名空间。与存量 keyspace 完全隔离。
SLOT_KEY_PREFIX = "runtime:task-admission:slot:"

#: 活跃任务登记键的命名空间（Feat-DFX-002b 活跃任务查询）。**与 `SLOT_KEY_PREFIX` 完全分开**——
#: 准入占用（"这个槽位有没有被谁占着"）与活跃任务跟踪（"现在有哪些任务在跑，
#: 它们的 task_id/conversation_id/status/startedAt 分别是什么"）是两个正交的职责
#: （对齐 Java 参考实现 `TaskAdmissionControl` 与 `TaskQuotaTracker` 的组件拆分），
#: 不共享同一个 key 空间——共享会让"按前缀 scan 枚举活跃任务"意外扫到槽位占用键，
#: 反之亦然。
ACTIVE_TASK_KEY_PREFIX = "runtime:task-admission:active:"

#: `max_concurrent_tasks` 的"不限制"取值（`CL-88c91b157b56`：缺省值为 -1）。
UNLIMITED = -1


def is_unlimited(max_concurrent_tasks: int) -> bool:
    """`max_concurrent_tasks` 是否表示不限制。"""
    return max_concurrent_tasks == UNLIMITED


def slot_key(index: int) -> str:
    """第 `index` 个槽位的键名（0-based）。"""
    return f"{SLOT_KEY_PREFIX}{index}"


def slot_keys(max_concurrent_tasks: int) -> list[str]:
    """全部槽位键，按序尝试用——池大小即并发上限。

    调用方必须先用 `is_unlimited` 排除 -1，本函数不处理该值
    （`range(-1)` 是空列表，会被静默误判为"零并发"而不是"不限制"，
    两种语义完全相反，不能靠这个函数自己兜底，必须调用方先判）。
    """
    return [slot_key(i) for i in range(max_concurrent_tasks)]


def active_task_key(correlation_id: str) -> str:
    """一条活跃任务登记的键名（Feat-DFX-002b 活跃任务查询）。

    `correlation_id` 只借来当键的后缀，本函数不解释其内部结构——调用方
    （REST/A2A 入口）传入的是以下两类值之一：

    - **`admission`（准入闸）给出的占用凭据**——`RedisTaskAdmission.try_acquire`
      （`adapters/outbound/concurrency/task_admission.py`）返回的是
      **槽位键 + 本次占用独有的记号**，不是裸槽位键：槽位键是确定性的
      （`slot:0`…`slot:N-1`）且会被反复占用释放，只凭它无法分辨"是不是我这一次占的"。
      记号里的随机部分取完整 `uuid4().hex`，所以**这一类凭据天然唯一**。

      **释放顺序的约束仍然成立，不得因凭据唯一而放宽**：调用方
      （`adapters/inbound/rest/router.py`/`bootstrap/a2a_app.py` 的
      `_release_admission`）固定"先解除登记、再释放槽位"，防的是
      "槽位已放开、别人立刻占到同一个槽位号，而本次的登记还没解除"这个窗口——
      与凭据是否唯一无关。竞态说明见那两处 `_release_admission` 的文档串。
    - **调用方现场生成的 `uuid4`**（`admission` 未配置或配置为"不限制"，
      但 `active_task_query` 被注入时的兜底值）——**这一类天然唯一**，每次
      请求各生成一个，不依赖上面那条顺序不变量也不会产生同名冲突。

    沿革见台账 NAR-0529。
    """
    return f"{ACTIVE_TASK_KEY_PREFIX}{correlation_id}"
