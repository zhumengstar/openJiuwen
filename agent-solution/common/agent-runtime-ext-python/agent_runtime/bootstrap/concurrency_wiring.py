# coding: utf-8

"""任务级并发的装配（Feat-DFX-002b 准入控制与活跃任务查询）：把 `concurrency` 配置段接到组合根。

按配置装出准入闸（`RedisTaskAdmission`）与活跃任务跟踪器（`RedisTaskQuotaTracker`），交给
两条入口（`create_a2a_app`、`build_rest_router`）的 `admission=`/`active_task_query=` 形参，
使权威 §1.3 能力对齐矩阵第一行的 `openjiuwen.service.concurrency.max-concurrent-tasks` 有落点。
本模块是 Java 侧 `ConcurrencyProperties`（`@ConfigurationProperties`）+
`ConcurrencyAutoConfiguration` 在无框架 Python 侧的对等物。

## 两个开关，不是一个

上游有**两个彼此独立的开关**，本模块照搬这个结构：

1. **ext 模块是否加载**——权威 §2.3 异常响应表有独立一行「ext 模块未加载 → 200、
   空列表（`ObjectProvider<ActiveTaskQuery>` 返回 null，降级为零任务响应）」，
   §1.5 升级路径写着「可分两步激活：第一步升级依赖，per-Task 模式不激活、**行为不变**；
   第二步实现 `AgentFactory` + 配置 `max-concurrent-tasks`」。
2. **`max-concurrent-tasks` 配了多少**——`-1` 不限流但仍跟踪，正整数 N 限流。

Python 侧以本段是否显式写出作为「ext 模块是否加载」的对等物（`RuntimeConfig.concurrency`
取 `Optional`，整段没写即 `None`）。不以「配了 Redis」为激活条件：上游的跟踪在进程内
`ConcurrentHashMap`，我方外置到 Redis，自动激活会让未改配置的部署每请求多两次 Redis 往返。

## 分支表，各自的依据

| 情形 | `admission` | `active_task_query` | 依据 |
|---|---|---|---|
| **整段未配置**（`config.concurrency is None`） | 空 | 空 | 权威 §2.3「ext 模块未加载」；§1.5「行为不变」 |
| 显式 `-1` | 空 | **建** | 权威 §2.3「`max-concurrent-tasks` = -1 → `currentActiveTasks` 仍返回实际数」 |
| 显式正整数 N | 建 | 建 | 权威 §1.3 能力对齐矩阵第一行与 §2.2 入参表 |
| 显式 `0`（零容量排空模式） | 建（`try_acquire` 恒假） | 建 | Java 扩展 `315f0e554`：`0` 是受支持的零容量排空模式，任务创建全拒、只读查询照常（§6.1） |
| 低于 `-1`（如 `-2`） | 启动失败 | 启动失败 | 同上：只拒低于 `-1`，文案见 §6.2 原文 |
| 显式配了合法值，但无 Redis 客户端 | 空 | 空 | 计数器必须外置，见下 |

整段未配置时空列表是权威认可的降级，中间件随之不挂载，热路径与没有本特性时相同。
显式 `-1` 的前提是 ext 已加载：此时不建准入闸、仍建跟踪器，两条入口在 `admission is None`
时以现场生成的 `uuid4` 作 correlation_id 登记；两者一起短路会让
`GET /v1/current_active_tasks` 恒回空列表，违反权威对 `max-concurrent-tasks=-1` 时
`currentActiveTasks` 仍返回实际数的要求。

显式配了合法值却无 Redis 客户端时返回两个空值、不抛，并告警：计数器必须外置（多 worker 下
进程内计数会退化成「每 worker 各一个上限」，见 `RedisTaskAdmission` 的模块文档），而抛异常
会让不使用本特性的既有部署起不来。值不合法（低于 `-1`）时启动失败，与有无共享存储无关：
校验固定排在早退之前（§6.2）。整段未配置时只记 debug：没要求任何东西，恒定告警只会训练
运维忽略告警。沿革见台账 NAR-0555。
"""
from __future__ import annotations

import logging
from typing import Optional, Tuple

from agent_runtime.application.task_admission import UNLIMITED, is_unlimited
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.task_admission import ActiveTaskTracker, TaskAdmissionGate

_logger = logging.getLogger(__name__)

#: 配置里承载本特性的段名。剥掉根前缀之后的路径即 `concurrency`，
#: 与权威的 `openjiuwen.service.concurrency.*` 逐字对应
#: （根前缀由 `ConfigLoader` 统一剥离，见其 `_FILE_ROOT_PATH`）。
#: **这一段写没写就是「特性激不激活」本身**，见模块文档「两个开关」。
SECTION = "concurrency"

#: 本段配置项的属性路径。**错误消息里必须出现它**——配置错误发生在启动期，
#: 而启动期的错误信息是运维唯一的线索（同 `config/loader.py` 的字段路径纪律）。
CONFIG_PATH = "runtime.concurrency.max_concurrent_tasks"


def build_task_concurrency(
    config: RuntimeConfig, redis: Optional[RuntimeRedisClient]
) -> Tuple[Optional[TaskAdmissionGate], Optional[ActiveTaskTracker]]:
    """按配置装出 `(准入闸, 活跃任务跟踪器)` 这一对，交给组合根。

    参数 config：整份运行时配置；本函数只读 `concurrency` 这一段。
    参数 redis：`RuntimeRedisClient` 端口实现，宿主没配共享存储时为空。

    **返回的是一对实例，由调用方原样喂给两条入口**（`create_a2a_app` 与
    `build_rest_router`／`create_rest_app`）。两条入口必须共用同一对，
    各自持有会让「整实例一个上限」退化成「每条入口各一个上限」，活跃任务视图
    同样会分裂成两条入口各自一半——两处形参的 docstring 都写着这条要求。

    `max_concurrent_tasks` 只拒**低于 `-1`**（如 `-2`）的取值，抛 `ConfigError`，消息里
    含属性路径——合法值有 `-1`（不限制）、`0`（零容量排空：任务创建全拒、只读查询
    照常）与正整数（并发上限）。`0` 照常启动，照常建出准入闸。校验固定排在本函数
    「无共享存储则告警并返回空对」的早退**之前**（§6.2）。
    """
    section = config.concurrency
    if section is None:
        # **整段未配置＝特性不激活**，对齐上游「ext 模块未加载」那条降级路径。
        # 不告警——没配不是异常，这是零配置升级的默认形态（权威 §1.5「行为不变」）。
        _logger.debug(
            "未配置 %s 段，任务级并发不装配——"
            "GET /v1/current_active_tasks 按「ext 模块未加载」分支应答（200、空列表）",
            SECTION,
        )
        return None, None

    limit = section.max_concurrent_tasks
    # **校验固定排在下方的「无共享存储」早退之前**（详设 §6.2）：排在其后，
    # 「配置低于 -1 且宿主没有共享存储」的部署会跳过校验、静默带着非法值启动，
    # 一旦同一份配置补上共享存储才在启动时失败。
    # **只拒低于 -1**：`0` 是零容量排空模式（任务创建全拒、只读查询照常），
    # 与 Java 扩展 `ConcurrencyAutoConfiguration.taskAdmissionControl`（`315f0e554`）一致。
    if limit < UNLIMITED:
        raise ConfigError(
            f"{CONFIG_PATH} 的值 {limit} 没有语义："
            f"合法值有 {UNLIMITED}（不限制）、0（零容量排空：任务创建全拒、只读查询照常）"
            f"与正整数（并发上限）；{UNLIMITED} 以下的负值不是这三种里的任何一种。"
            f"要不限制请写 {UNLIMITED}。"
        )

    if redis is None:
        # **不抛**：不配共享存储是既有的、合法的装配形态，见模块文档。
        # **一定告警**：走到这一行说明本段被**显式**写出来了——部署方明确要求了
        # 本特性，而它一点都不生效。整段没写的那条路径在上面就返回了，不到这里。
        _logger.warning(
            "已显式配置 %s=%s，但本次装配没有共享存储（Redis）客户端——"
            "任务级并发上限与活跃任务查询都不生效：并发计数器必须外置才能覆盖"
            "多 worker 部署，进程内计数会退化成「每 worker 各自一个上限」。"
            "要让本段生效，请一并配置 openjiuwen.service.middleware 段。"
            "GET /v1/current_active_tasks 此时按「ext 模块未加载」分支应答（200、空列表）。",
            CONFIG_PATH, limit,
        )
        return None, None

    from agent_runtime.adapters.outbound.concurrency.task_admission import (  # noqa: PLC0415
        RedisTaskAdmission,
    )
    from agent_runtime.adapters.outbound.concurrency.task_quota import (  # noqa: PLC0415
        RedisTaskQuotaTracker,
    )

    if is_unlimited(limit):
        # `-1` 只免掉准入判定，不免掉活跃任务可见性，见模块文档的分支表。
        # 没有准入闸就没有槽位可数，跟踪器只能按登记条数上报——那是该形态下
        # 唯一可能的取数源，且不存在额度上限，不会误导容量判断（详设 §2.3）。
        _logger.info(
            "%s 为 %s（不限制）：不设准入闸，活跃任务查询照常装配",
            CONFIG_PATH, UNLIMITED,
        )
        return None, RedisTaskQuotaTracker(redis, max_concurrent_tasks=limit)

    # **准入闸先建，再交给跟踪器**——顺序有意义，不是写法偏好：
    # `snapshot()` 的 `currentActiveTasks` 必须读准入闸的权威计数（与 503 判定
    # 同一批数据），而不是自己登记条数（坏条目会被跳过，导致上报值低于真实占用）。
    # 详设 §2.3；上游 `TaskQuotaTracker` 由构造参数接收 gate，同一形态。
    admission = RedisTaskAdmission(redis, max_concurrent_tasks=limit)
    _logger.info("任务级并发上限按配置装配：%s=%s", CONFIG_PATH, limit)
    return admission, RedisTaskQuotaTracker(
        redis, max_concurrent_tasks=limit, admission=admission,
    )


__all__ = ["CONFIG_PATH", "SECTION", "build_task_concurrency"]
