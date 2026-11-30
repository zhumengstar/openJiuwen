# coding: utf-8

"""存量符号名的兼容外观：按存量的名字把我方的端口实现装配出来。

## 为什么落在装配层

**它的职责是装配**——存量的白盒用例按存量的类名与方法面取用一套对象，
本包负责用我方的件把那套对象装出来。放适配层会出现「适配层 import 装配层」的
反向依赖（装配工厂本就在装配层），分层门禁会挡下。

建成顶层包（如 `agent_runtime.compat`）同样会被挡：不落在任何一层里的包
不受分层约束，等于「换个目录即可逃逸」。

## 用法

把本目录挂上 `sys.path`，`common` 等顶层名即解析到这里的外观，而非存量副本。
**两种挂法互斥**：同一次执行里只能有一个胜出，而胜出方取决于路径顺序——
同时挂读数不可判定。

## 不是交付面

业务集成方用的是 `agent_runtime` 的端口与装配工厂，不是这里的存量符号名。
本包只服务于两件事：跑权威用例、迁移期并存。沿革见台账 NAR-0590。
"""
from __future__ import annotations

import logging

_logger = logging.getLogger(__name__)


def _patch_legacy_sqlite_static_pool() -> None:
    """把「StaticPool 档剔掉连接池参数」这条绕开推到 **import 面**。

    ## 为什么要在这里再做一次

    我方装配层 `state_store_wiring.py` 的 `build_db_handler` 已经绕开过一次（R-01），但权威用例
    绕开了我方装配层，直接构造存量的 `SQLiteHandler(db_path=":memory:")` 并 `connect()`。存量的
    `SQLAlchemyHandler.connect` 把 `build_async_engine_kwargs()` 产出的 `pool_size` /
    `max_overflow` / `pool_timeout` 无条件下发，而 `:memory:` 走的 `StaticPool` 一个都不收，
    `create_engine()` 因此抛 `TypeError: Invalid argument(s)`。

    ## 依据

    这是存量的缺陷（打存量实现的 `oracle` 模式下同样失败），不是我方回归。按用户裁定，
    在新版上定性为缺陷的要解决，新版优于存量版的差异不视为违反对外兼容，故只修我方这一侧。

    ## 为什么只打在 `SQLiteHandler` 的 StaticPool 档

    基类 `SQLAlchemyHandler` 还服务 PostgreSQL 与 GaussDB，文件档 SQLite（`db_path` 是真实路径）
    也走 `AsyncAdaptedQueuePool`，池参数对它们有效且必要；无条件剔会静默丢掉有效配置。

    存量零改动：绕开落在我方这一侧（存量副本若可写就一定会被改，差分取的「存量真值」于是
    不再是存量）。沿革见台账 NAR-0591。
    """
    try:
        from openjiuwen_runtime.foundation.db.sqlite_handler import (  # noqa: PLC0415
            SQLiteHandler,
        )
    except ImportError:
        return          # 数据库基础库不在环境里——本补丁无对象可打，不是错误

    # 幂等判定**不往存量类上挂标志**：那既是对第三方类的私有属性写入
    # （编码规范拦 `protected-access`），也会在存量升级时留下一个来路不明的字段。
    # 改判「`connect` 是不是已经落在 `SQLiteHandler` 自己的 `__dict__` 里」——
    # 存量的 `connect` 定义在基类 `SQLAlchemyHandler` 上，只有本补丁会把它挂到子类。
    if "connect" in SQLiteHandler.__dict__:
        return

    from agent_runtime.bootstrap.state_store_wiring import (  # noqa: PLC0415
        _SQLITE_STATIC_POOL_PATHS,
        _STATIC_POOL_REJECTS,
        _base_engine_kwargs,
    )

    async def _connect(self) -> None:
        from sqlalchemy.ext.asyncio import (  # noqa: PLC0415
            AsyncSession,
            async_sessionmaker,
            create_async_engine,
        )

        kwargs = _base_engine_kwargs(self.connect_args)
        static_pool = str(getattr(self, "db_path", "")) in _SQLITE_STATIC_POOL_PATHS
        dropped = (
            [k for k in _STATIC_POOL_REJECTS if kwargs.pop(k, None) is not None]
            if static_pool else []
        )
        self.engine = create_async_engine(self.database_url, **kwargs)
        self.session_factory = async_sessionmaker(
            self.engine, class_=AsyncSession, expire_on_commit=False
        )
        if dropped:
            # **记下剔了什么**：这是这段绕开在运行期唯一的痕迹。
            _logger.info(
                "sqlite 走 StaticPool，已剔除它不接受的连接池参数：%s", ",".join(dropped)
            )

    SQLiteHandler.connect = _connect                    # type: ignore[method-assign]


_patch_legacy_sqlite_static_pool()
