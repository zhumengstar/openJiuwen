# coding: utf-8

"""状态存储的装配：按配置构造数据库处理器与两层存储。

## 装配开关是显式的

未使能时**不构造存储、不连数据库**——返回空。这与存量一致：
配置没开却建了连接，等于在一个不该用数据库的部署里占着连接数。

## 后端类型未知时立即失败

不静默退回默认后端。退回会让「配错了」表现为「用了别的库」，
而那时数据写在哪里取决于默认值，排查要从数据落点倒推。
"""
from __future__ import annotations

import logging
from collections.abc import Callable
from typing import Any, Optional
from urllib.parse import unquote_plus

from agent_runtime.adapters.outbound.state_cached.store import CachedStateStore
from agent_runtime.adapters.outbound.state_db.store import DEFAULT_TABLE, DbStateStore
from agent_runtime.bootstrap.config.loader import PassthroughDecryptor
from agent_runtime.ports.json_cache import JsonCachePort
from agent_runtime.ports.state_store import StateStorePort

_logger = logging.getLogger(__name__)

#: 缓存键前缀默认值，与存量一致。
DEFAULT_KEY_PREFIX = "runtime"

#: sqlite 档里会让 SQLAlchemy 选 `StaticPool` 的路径取值。
#:
#: **这不是本仓的限制，是存量库的**：`sqlite+aiosqlite:///` 后接空串或 `:memory:` 时
#: SQLAlchemy 选 `StaticPool`，而存量的 `build_async_engine_kwargs()`
#: （`.legacy-oracle/foundation/openjiuwen_runtime/foundation/db/engine_options.py` 的
#: 同名函数）无条件下发 `pool_size`／`max_overflow`／`pool_timeout`，`StaticPool` 三个
#: 都不收，于是 `connect()` 在库内部抛
#: `TypeError: Invalid argument(s) 'pool_size','max_overflow','pool_timeout'`。
#: 文件路径档选 `AsyncAdaptedQueuePool`，收这三个参数，不受影响。
#:
#: 不在装配期拒绝这些取值，而在我方这一侧绕开，理由两点：
#:
#: 1. 存量的 `runtime_db_sqlite_path` 默认就是 `None`
#:    （`.legacy-oracle/applications/a2a_service/config.py` 的同名字段），
#:    而 `doc/configuration.md` 把 `sqlite` 写成状态存储 backend 的默认值——
#:    拒绝会让照文档默认配置的部署在装配期被自己拒绝
#: 2. 「不改存量」要求的是不改存量的文件，不是不能在我方这一侧绕开它的缺陷。
#:    绕开的落点在本模块，存量一个字节都不动。沿革见台账 NAR-0623。
_SQLITE_STATIC_POOL_PATHS = frozenset({"", ":memory:", "None", "none"})

#: `StaticPool` 不收、必须从 engine 参数里剔掉的三项。
#: **逐个列出而不是「凡是 pool_ 开头的都剔」**：`pool_pre_ping` 与 `pool_recycle`
#: 同样以 `pool_` 开头，而 `StaticPool` 收它们——按前缀剔会把两个有效参数一起丢掉。
_STATIC_POOL_REJECTS = ("pool_size", "max_overflow", "pool_timeout")

#: 支持的后端类型。**别名成组列出**：同一后端的两个名字走同一条构造路径。
_SQLITE = frozenset({"sqlite"})
_POSTGRES = frozenset({"postgres"})
_GAUSS = frozenset({"gaussdb", "opengauss"})


def _base_engine_kwargs(connect_args: Any) -> dict:
    """取存量的 engine 参数；**存量库缺席时退回本仓自己的一份等价默认值**。

    存量的 `build_async_engine_kwargs` 是这些参数的权威来源，能取到就取它——
    它一改我们跟着改，不会漂。

    **但不能假设它一定在**：`openjiuwen_runtime` 不是本仓的运行期依赖，
    判据侧用 `pytest.importorskip` 跳过缺席的情形；产品代码直接 import 会让
    没装该包的环境在装配时失败。装配层对可选依赖的正确姿势是降级，不是假设。

    退回的这份只保留 `StaticPool` 收得下的项：三个被剔的池参数本来就要去掉，
    留 `echo` 与 `connect_args` 两项即可——**不复制 `pool_pre_ping` 与 `pool_recycle`**，
    那两项对 StaticPool 无意义（它只维持单个连接，没有回收与预检的对象）。
    沿革见台账 NAR-0624。
    """
    try:
        from openjiuwen_runtime.foundation.db.engine_options import (  # noqa: PLC0415
            build_async_engine_kwargs,
        )
    except ImportError:
        _logger.debug("存量的 engine 参数构造缺席，用本仓的等价默认值")
        return {"echo": False, "connect_args": connect_args or {}}
    return build_async_engine_kwargs(connect_args=connect_args)


def _make_static_pool_safe_handler_class() -> Any:
    """惰性构造「剔掉 StaticPool 不收参数」的 sqlite 处理器类。

    **惰性是必需的**：基类来自数据库基础库，模块级导入会让没装该库的部署
    连导入本模块都失败——而本模块的其余分支（内存档、Redis 档）本来不需要它。
    """
    try:
        from openjiuwen_runtime.foundation.db.sqlite_handler import (  # noqa: PLC0415
            SQLiteHandler as _Base,
        )
    except ImportError as exc:  # pragma: no cover - 缺依赖的环境
        raise RuntimeError(
            "配置了 sqlite 状态存储，但数据库基础库 openjiuwen_runtime 不在环境里。"
            "它不是本仓的运行期依赖——要用 sqlite 档须先装它。"
        ) from exc

    class _StaticPoolSafe(_Base):  # type: ignore[misc,valid-type]
        """连接时剔掉 `StaticPool` 不收的三个连接池参数。

        **只覆写 `connect()`，其余全部继承**——存量那个方法只做三件事：
        建 engine、建 session 工厂、记一行日志。复制它的其余逻辑会让本类
        在存量升级时悄悄落后，而覆写点越小越不容易漂。

        为什么不改存量：存量是兼容基线（副本可写就一定会被改，
        差分取的「存量真值」于是不再是存量）。绕开落在我方这一侧，存量零改动。
        沿革见台账 NAR-0625。
        """

        #: `connect()` 里建好后挂上来。**在类上声明**：存量基类没有这两个属性，
        #: 只在方法里赋值会被上游 CodeCheck 判「类属性在 __init__ 外定义」。
        engine: Any = None
        session_factory: Any = None

        async def connect(self) -> None:
            from sqlalchemy.ext.asyncio import (  # noqa: PLC0415
                AsyncSession,
                async_sessionmaker,
                create_async_engine,
            )

            kwargs = _base_engine_kwargs(self.connect_args)
            dropped = [k for k in _STATIC_POOL_REJECTS if kwargs.pop(k, None) is not None]
            self.engine = create_async_engine(self.database_url, **kwargs)
            self.session_factory = async_sessionmaker(
                self.engine, class_=AsyncSession, expire_on_commit=False
            )
            # **记下剔了什么**：这条日志是这段绕开逻辑在生产上唯一的痕迹。
            # 不记的话，日后有人看到 sqlite 连上了、却不知道池参数去哪了。
            _logger.info(
                "sqlite 走 StaticPool，已剔除它不接受的连接池参数：%s", ",".join(dropped) or "无"
            )

    return _StaticPoolSafe


def _make_static_pool_safe_sqlite_handler(*, db_path: str) -> Any:
    """构造一个剔掉 StaticPool 不收参数的 sqlite 处理器。"""
    return _make_static_pool_safe_handler_class()(db_path=db_path)


#: DB 口令解密场景。对标实现**无 DB 场景**（`CredentialSceneType` 无 DB 项、Java 全仓无
#: DB 口令解密），属超前实现（DP-2）。按凭据解密契约「未列出场景传空串」的 policy 走
#: **空串场景**（对标 `UNKNOWN`），不新增 Java 缺失的场景常量；待上游定义 DB 场景后按
#: DP-5 采用其标识（详设 Feat-Func-000b §4.4 场景表下说明、K11）。
_DB_PASSWORD_SCENE = ""


def _is_builtin_passthrough(decryptor: Any) -> bool:
    """是否内建透传解密器 `PassthroughDecryptor` 本体。**判据是「`decrypt` 仍是内建空操作」**，不是单纯 `isinstance`——
    覆写了 `decrypt()` 的子类是宿主装的真实解密器，只判 `isinstance` 会把它误判成透传、跳过 DB 解密，
    而 Redis 路径对同一实例照常调 `decrypt()`，两处行为就不一致（镜像评审严重项）。`type(x).decrypt is
    PassthroughDecryptor.decrypt` 比的是方法本身，未覆写的子类等价于透传，覆写了的算真实解密器。

    生产装配路径 `resolve_credential_decryptor` 未配置时返回的正是 `PassthroughDecryptor` 实例
    （不是 `None`，见其实现，且 `test_extension_wiring` 钉死该契约），故此判据是「未配真实解密器」的信号。
    不用「解密结果是否等于原值」判——真实解密器的明文也可能恰好等于密文串，值比较不可靠。
    """
    return isinstance(decryptor, PassthroughDecryptor) and (
        type(decryptor).decrypt is PassthroughDecryptor.decrypt
    )


def _decrypt_db_password(raw: str, decryptor: Optional[Any]) -> str:
    """把 DB 口令解成连接明文，返回**连接就绪**的口令（调用方不再做 URL 解码）。

    两条路径，由是否配了真实解密器分（`None` 或内建 `PassthroughDecryptor` 本体即透传）：

    - **透传（未配真实解密器）**：配置里的口令是存量按 URL 转义存放的明文，`unquote_plus`
      还原后交驱动——与 base（`origin/common`）的 `unquote_plus(str(password))` **逐字节一致**，
      保住对外兼容。生产装配注入的是 `PassthroughDecryptor` 实例（非 `None`），此路径照样命中。

    - **真实解密器**：配置里的口令是密文，解密器契约是**返回连接就绪的明文**（对齐上游
      `CredentialDecryptor.decrypt`；`RedisConnectionAssembler.buildRedisUrl` 也不对解出的明文
      再 URL 解码）。故**不再 `unquote_plus`**——否则明文里合法的 `+`/`%xx` 会被破坏。
      密文不先 `unquote_plus`：base64 常带 `+`/`/`，先解会毁掉密文。

    **空值短路**：空口令不进解密器（真实解密器遇空串可能抛）、也不 unquote，原样返回。

    **失败不泄密文**：解密器抛出时只报场景与异常类型、用 `from None` 断因果链，
    密文不随回溯进日志（对齐 Feat-Func-000b §4.4.1 边界与 cache_redis 的 `_connection_password`）。
    """
    if not raw:
        return raw
    # `is None` 与内建透传都走存量 URL 还原；`is None` 内联在此，mypy 据此把下方 else 分支
    # 收窄为「decryptor 非 None」，`.decrypt` 不再报 union-attr（否则 `_is_builtin_passthrough`
    # 跨函数不为 mypy 收窄，会新增一条 Committer 会拦的 mypy 错误）。
    if decryptor is None or _is_builtin_passthrough(decryptor):
        return unquote_plus(raw)
    try:
        return decryptor.decrypt(raw, scene=_DB_PASSWORD_SCENE)
    except Exception as exc:  # noqa: BLE001 —— 断因果链避免密文入日志
        raise ValueError(f"数据库口令解密失败（解密器抛出 {type(exc).__name__}，DB 口令场景）。") from None


def build_db_handler(settings: Any, *, decryptor: Optional[Any] = None) -> Any:
    """按配置构造数据库处理器。

    **处理器实现来自数据库基础库**，不是 runtime 的领域——runtime 只消费
    `DbHandlerPort` 的四个动作。这里做的是类型分派与参数拼装。

    参数 ``decryptor``：注入的凭据解密器（有 ``decrypt(ciphertext, *, scene)``）。DB 口令经它
    按空串场景解成**连接就绪**明文；未注入真实解密器即透传（存量 URL 转义明文还原后交驱动，
    详设 §13）。转义/解密的先后与出口口径统一收在 `_decrypt_db_password`，此处不再二次解码。
    对齐上游「凭据经共享 `CredentialDecryptor` 解密」的机制；DB 场景为超前（见 `_DB_PASSWORD_SCENE`）。
    """
    db_type = (getattr(settings, "runtime_db_type", None) or "sqlite").lower()
    if db_type in _POSTGRES:
        from openjiuwen_runtime.foundation.db.postgresql_handler import (  # noqa: PLC0415
            PostgreSQLHandler,
        )

        return PostgreSQLHandler(
            host=settings.runtime_db_host,
            port=settings.runtime_db_port,
            database=settings.runtime_db_name,
            user=settings.runtime_db_user,
            # 连接就绪明文直接交驱动（透传时含存量 URL 转义还原，真实解密时不再解码，
            # 见 `_decrypt_db_password`）；**不记日志**。
            password=_decrypt_db_password(str(settings.runtime_db_password or ""), decryptor),
        )
    if db_type in _GAUSS:
        return _build_gauss_handler(settings, decryptor)
    if db_type in _SQLITE:
        from openjiuwen_runtime.foundation.db.sqlite_handler import (  # noqa: PLC0415
            SQLiteHandler,
        )

        path = settings.runtime_db_sqlite_path
        if str(path) in _SQLITE_STATIC_POOL_PATHS:
            # 走 StaticPool 的那几档：包一层把它不收的三个参数剔掉。
            # `str(path)` 而非 `path`——存量该字段默认是 `None`，不转字符串会漏判。
            return _make_static_pool_safe_sqlite_handler(db_path=":memory:")
        return SQLiteHandler(db_path=path)
    raise ValueError(f"unsupported runtime_db_type: {db_type}")


def _build_gauss_handler(settings: Any, decryptor: Optional[Any] = None) -> Any:
    """高斯系后端：先装方言再拼连接串。两步顺序不可换——方言没注册时连接串解析不了。

    参数 ``decryptor`` 同 `build_db_handler`：`_decrypt_db_password` 先出**连接就绪**明文
    （透传时含存量 URL 转义还原、真实解密时不再解码），本函数再对该明文做进连接串所需的
    URL 转义。**不再二次 `unquote_plus`**——那会破坏解出的合法明文。

    **用 `quote` 不用 `quote_plus`**：SQLAlchemy `make_url` 用 `urllib.parse.unquote` 解 URL 里的
    user/password（不是 `unquote_plus`），`+` 被当字面量而非空格——`quote_plus` 把空格编成 `+`，
    解出来仍是 `+`，含空格的口令/用户名到不了驱动。
    `quote` 把空格编成 `%20`，`unquote` 还原成空格，才能圆回来。
    **必须 `safe=""`**：`quote` 默认 `safe='/'` 不转义斜杠，含 `/` 的用户名/口令会把连接目标解析错。
    user 与 password 同此处理。沿革见台账 NAR-0626。
    """
    from urllib.parse import quote  # noqa: PLC0415

    from openjiuwen_runtime.foundation.db.dialects import (  # noqa: PLC0415
        ensure_async_gaussdb_installed,
        ensure_gaussdb_dialect_registered,
    )
    from openjiuwen_runtime.foundation.db.sqlalchemy_handler import (  # noqa: PLC0415
        SQLAlchemyHandler,
    )

    ensure_async_gaussdb_installed()
    ensure_gaussdb_dialect_registered()
    user = quote(str(settings.runtime_db_user or ""), safe="")
    password = quote(
        _decrypt_db_password(str(settings.runtime_db_password or ""), decryptor), safe=""
    )
    url = (
        f"gaussdb+async_gaussdb://{user}:{password}@"
        f"{settings.runtime_db_host}:{settings.runtime_db_port}/{settings.runtime_db_name}"
    )
    return SQLAlchemyHandler(url)


def runtime_kv_table_def() -> Any:
    """状态表定义。

    **命名空间与键的联合唯一索引不可省**：写入路径靠它触发完整性错误来判定
    「这条已存在」，没有它第二次写入会插出第二行，版本永远停在 1。
    """
    from openjiuwen_runtime.foundation.db.table_def import (  # noqa: PLC0415
        ColumnDefinition,
        IndexDefinition,
        TableDefinition,
    )

    return TableDefinition(
        table_name=DEFAULT_TABLE,
        columns=[
            ColumnDefinition(
                name="id", data_type="integer", primary_key=True,
                autoincrement=True, nullable=False,
            ),
            ColumnDefinition(name="state_domain", data_type="string", length=128, nullable=False),
            ColumnDefinition(name="state_key", data_type="string", length=256, nullable=False),
            ColumnDefinition(name="payload", data_type="json", nullable=False),
            ColumnDefinition(name="version", data_type="integer", nullable=False, default=1),
            ColumnDefinition(name="state_metadata", data_type="json", nullable=True),
            ColumnDefinition(name="updated_at", data_type="datetime", nullable=False),
            ColumnDefinition(name="expire_at", data_type="datetime", nullable=True),
        ],
        indexes=[IndexDefinition(columns=["state_domain", "state_key"], unique=True)],
    )


async def build_state_store(
    *,
    settings: Any,
    cache_store: JsonCachePort,
    table_name: str = DEFAULT_TABLE,
    key_prefix: str = DEFAULT_KEY_PREFIX,
    db_handler_factory: Optional[Callable[[Any], Any]] = None,
    decryptor: Optional[Any] = None,
) -> tuple[StateStorePort, Any]:
    """构造两层状态存储，返回（存储，数据库处理器）。

    **处理器一并返回**：连接的生命周期归调用方，装配件不替它决定何时释放。

    参数 db_handler_factory：处理器的构造入口，缺省用本模块的 `build_db_handler`。
    **它存在的理由是存量的可替换点**——存量的同名装配函数在**自己模块内**调
    `_build_db_handler`，于是替换该模块属性就能换掉处理器；而兼容外观若只把
    我方的构造函数别名再导出，替换外观上的名字打不中这里的调用，
    存量下可替换的那个点在我方就消失了。有此参数，外观才能把自己模块里
    那个可替换的名字传进来。

    参数 decryptor：DB 口令解密器。**只穿给缺省的 `build_db_handler`**——注入了
    自定义 `db_handler_factory`（settings-only 契约）时，口令处置归宿主自己，解密器不参与，
    与 cache 工厂「注入 client/store 时解密器不参与」同规矩。
    """
    if db_handler_factory is None:
        handler = build_db_handler(settings, decryptor=decryptor)
    else:
        handler = db_handler_factory(settings)
    await handler.connect()
    await handler.init_table(runtime_kv_table_def())
    db_store = DbStateStore(handler, table_name=table_name)
    store = CachedStateStore(db_store=db_store, cache_store=cache_store, key_prefix=key_prefix)
    _logger.info("状态存储就绪：写先库后缓存、读缓存未命中回源并回填、删先库后缓存")
    return store, handler
