"""Task 快照的**数据库档**：档选取、往返、落盘形态与存量一致（需求七，G-07）。

存量有这一档（`runtime_db_enabled` 默认假；为真时快照经 `TaskStoreAdapter` 走
`KvAdapter(namespace="task")` 落进两层存储），本版此前只有纯 Redis 一档——
丢了存量的功能特性就谈不上平滑替换升级（用户 2026-08-27 裁定）。

**判据经可替换的处理器入口注入替身**：标准构造要 `openjiuwen_runtime` 这个存量基础包。
注入处理器替身之后，档选取与各种装配期校验都验得到，且不依赖那个包——本文件各条即此。

**往返、落盘形态、缓存全丢后回源这三条在 `test_task_store_db_track_on_foundation.py`**：
它们要跑初始化钩子，钩子建表时取存量基础包的表定义
（`bootstrap/state_store_wiring.py` 的 `runtime_kv_table_def`），替身替不掉这一步。
那个包由存量真值导出提供，导出失败时那份文件整份跳过并写明原因（2026-09-24 拆开：
此前三条同在本文件，环境里没有那个包时恒红，被当成「背景红」挂账）。

能失败的点：档选错（开了还给纯 Redis）、落盘键名或编码改了、读侧丢掉存量的两条回落、
钩子没挂就能用。
"""
# 替身的方法面照被替之物写，`self` 未用不代表可以改成函数——改了就不再是那个方法面。
# pylint: disable=protected-access,no-self-use,add-staticmethod-or-classmethod-decorator
from __future__ import annotations

from typing import Any, Optional

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import (  # noqa: E402
    TASK_STATE_WORKING,
    Task,
    TaskStatus,
)

from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore  # noqa: E402
from agent_runtime.adapters.inbound.a2a.task_store_db import (  # noqa: E402
    TASK_NAMESPACE,
    DbTaskStore,
)
from agent_runtime.bootstrap.config.loader import PassthroughDecryptor  # noqa: E402
from agent_runtime.bootstrap.config.runtime_config import RuntimeDbConfig  # noqa: E402
from agent_runtime.bootstrap.task_store_wiring import build_a2a_task_store  # noqa: E402
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_9  # noqa: E402
from agent_runtime.tests.doubles import ConformingCache


class _Handler:
    """数据库处理器替身：一张内存表，按主键过滤。

    **方法面照端口写**（`connect`／`init_table`／`get`／`create`／`update`／`delete`），
    少一个就说明装配路径上有一步没走到。
    """

    def __init__(self) -> None:
        self.rows: dict[tuple, dict] = {}
        self.connected = False
        self.tables: list = []

    async def connect(self) -> None:
        self.connected = True

    async def init_table(self, table_def: Any) -> None:  # noqa: ANN401
        self.tables.append(table_def)

    @staticmethod
    def _key(filters: dict) -> tuple:
        return tuple(sorted(filters.items()))

    async def get(self, table_name: str, filters: dict) -> Optional[dict]:
        return self.rows.get(self._key(filters))

    async def create(self, table_name: str, data: dict) -> object:
        key = self._key({k: data[k] for k in ("state_domain", "state_key") if k in data})
        self.rows[key] = dict(data)
        return data

    async def update(self, table_name: str, filters: dict, data: dict) -> bool:
        key = self._key(filters)
        if key not in self.rows:
            return False
        self.rows[key].update(data)
        return True

    async def delete(self, table_name: str, filters: dict) -> bool:
        return self.rows.pop(self._key(filters), None) is not None


def _task(task_id: str = "t1", context_id: str = "c1") -> Task:
    return Task(id=task_id, context_id=context_id, status=TaskStatus(state=TASK_STATE_WORKING))


def test_the_default_track_is_still_pure_redis() -> None:
    """不开数据库档时装出来的仍是纯 Redis 存储，且没有初始化钩子。

    既有部署不因为多了一档而改变任何行为——**这条是本项改动的兼容底线**。
    """
    store, hook = build_a2a_task_store(ConformingCache(), runtime_db=RuntimeDbConfig())

    assert isinstance(store, RedisTaskStore)
    assert hook is None


def test_enabling_the_db_track_selects_the_db_store() -> None:
    """开启后装出来的是数据库档，并给出一个待挂载的初始化钩子。"""
    store, hook = build_a2a_task_store(
        ConformingCache(),
        runtime_db=RuntimeDbConfig(
            runtime_db_enabled=True,
            runtime_db_type="sqlite",
            runtime_db_sqlite_path="/var/lib/openjiuwen/runtime-kv.db",
        ),
        db_handler_factory=lambda settings: _Handler(),
    )

    assert isinstance(store, DbTaskStore)
    assert hook is not None


@pytest.mark.anyio
async def test_a_legacy_written_row_is_still_readable() -> None:
    """存量写下的行读得回来——**升级即丢数据是最不可接受的一种不兼容**。

    存量早期把整个 Task 存成字典（没有 `task_blob`）。读侧保留了那条回落。
    """

    class _LegacyKv:
        @staticmethod
        def namespace() -> str:
            return TASK_NAMESPACE

        async def get(self, key: str) -> dict:
            return {"task": {"id": key, "contextId": "c-legacy"}}

        async def put(self, *args: Any, **kwargs: Any) -> None:  # noqa: ANN401
            raise AssertionError("本判据不写入")

        async def delete(self, key: str) -> None:
            raise AssertionError("本判据不删除")

    back = await DbTaskStore(_LegacyKv()).get("t-legacy", None)  # type: ignore[arg-type]

    assert back is not None and back.id == "t-legacy" and back.context_id == "c-legacy"


@pytest.mark.anyio
async def test_using_the_store_before_the_hook_fails_diagnosably() -> None:
    """钩子没挂就用，当场报可诊断的错——不是惰性连接、也不是静默空结果。

    把「装配少挂了一步」伪装成「第一次请求失败」，排查的人会去查库、查网络。
    """
    store, _hook = build_a2a_task_store(
        ConformingCache(),
        runtime_db=RuntimeDbConfig(
            runtime_db_enabled=True,
            runtime_db_type="sqlite",
            runtime_db_sqlite_path="/var/lib/openjiuwen/runtime-kv.db",
        ),
        db_handler_factory=lambda settings: _Handler(),
    )

    with pytest.raises(RuntimeError, match="init_hooks"):
        await store.get("t1", None)


_CIPHERTEXT = "CIPHER"


_DB_TRACK_CONFIG = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: 127.0.0.1
        port: 6379
        database: 0
        timeout_ms: 3000
    runtime_db:
      runtime_db_enabled: true
      runtime_db_type: sqlite
      runtime_db_sqlite_path: /var/lib/openjiuwen/runtime-kv.db
"""

_REDIS_ONLY_CONFIG = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: 127.0.0.1
        port: 6379
        database: 0
        timeout_ms: 3000
"""


def _sources(tmp_path, text: str):  # noqa: ANN001, ANN202
    from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind  # noqa: PLC0415

    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return (ConfigSource(SourceKind.FILE, str(path)),)


def test_the_config_file_selects_the_track_through_the_wiring(tmp_path) -> None:  # noqa: ANN001
    """**从配置文件进**：写了 `runtime_db_enabled: true` 就装出数据库档，没写就还是纯 Redis。

    档选取此前只在 `build_a2a_task_store` 那一层有判据；宿主实际走的是
    `build_a2a_stores_with_init`，它自己再判一次配置。两处判断不一致时，
    上一层的判据一个字都不会说——这条对准宿主真正走的那条路。
    """
    from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init  # noqa: PLC0415

    redis_store, _cache, redis_hook = build_a2a_stores_with_init(
        _sources(tmp_path, _REDIS_ONLY_CONFIG)
    )
    db_store, _cache2, db_hook = build_a2a_stores_with_init(_sources(tmp_path, _DB_TRACK_CONFIG))

    assert isinstance(redis_store, RedisTaskStore) and redis_hook is None
    assert isinstance(db_store, DbTaskStore) and db_hook is not None


def test_the_two_tuple_entry_warns_when_it_drops_the_hook(tmp_path, caplog) -> None:  # noqa: ANN001
    """两元组入口丢掉钩子时会告警——**丢了不说话才是真缺陷**。

    开了数据库档而宿主仍用旧入口，存储会在第一次使用时报错；那条错误发生在运行期，
    这条告警发生在装配期。两道都在，排查的人不必等到首个请求。
    """
    import logging  # noqa: PLC0415

    from agent_runtime.bootstrap.cache_wiring import build_a2a_stores  # noqa: PLC0415

    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.cache_wiring"):
        store, _cache = build_a2a_stores(_sources(tmp_path, _DB_TRACK_CONFIG))

    assert isinstance(store, DbTaskStore)
    assert "build_a2a_stores_with_init" in caplog.text


def test_the_legacy_env_alone_turns_the_track_on(tmp_path, monkeypatch) -> None:  # noqa: ANN001
    """只把存量 `.env` 迁过来（配置文件里一个字没写这一档），也要生效。

    **平滑替换的第一步就是照搬 `.env`**。只认配置文件时，宿主搬完发现这一档静默不生效，
    且不报错——升级后快照只在 Redis 里，Redis 一失效就全丢，而这正是宿主开这一档的理由。
    """
    from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init  # noqa: PLC0415

    monkeypatch.setenv("RUNTIME_DB_ENABLED", "true")
    monkeypatch.setenv("RUNTIME_DB_TYPE", "sqlite")
    monkeypatch.setenv("RUNTIME_DB_SQLITE_PATH", str(tmp_path / "runtime-kv.db"))

    store, _cache, hook = build_a2a_stores_with_init(_sources(tmp_path, _REDIS_ONLY_CONFIG))

    assert isinstance(store, DbTaskStore) and hook is not None


def test_the_config_file_wins_over_the_legacy_env(tmp_path, monkeypatch) -> None:  # noqa: ANN001
    """文件里写了非默认值时以文件为准，环境桥只补文件没写的项。

    反向也要判：环境桥若无条件覆盖，宿主在文件里做的显式决定会被一份忘了清理的
    旧 `.env` 悄悄推翻。
    """
    from agent_runtime.bootstrap.cache_wiring import _runtime_db_section  # noqa: PLC0415

    monkeypatch.setenv("RUNTIME_DB_ENABLED", "true")
    monkeypatch.setenv("RUNTIME_DB_TYPE", "postgres")
    monkeypatch.setenv("RUNTIME_DB_HOST", TEST_NET_IP_9)

    section = _runtime_db_section(_sources(tmp_path, _DB_TRACK_CONFIG))

    assert section.runtime_db_type == "sqlite", "文件写的档被环境变量推翻了"
    assert section.runtime_db_host == TEST_NET_IP_9, "文件没写的项没有被环境桥补上"


_EXPLICIT_DEFAULTS_CONFIG = """
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: 127.0.0.1
        port: 6379
        database: 0
        timeout_ms: 3000
    runtime_db:
      runtime_db_enabled: false
      runtime-db-type: ""
"""


def test_a_value_written_as_the_default_is_not_overridden_by_the_legacy_env(
    tmp_path, monkeypatch,  # noqa: ANN001
) -> None:
    """配置文件显式写成默认值的项，存量环境变量给了不同值，也以文件为准（待修清单 N120）。

    走宿主真正调用的 `build_a2a_stores_with_init`：文件显式写 `runtime_db_enabled: false`（关掉这一档），
    忘了清理的旧 `.env` 写着开——装出来的必须仍是纯 Redis 档、没有初始化钩子。键的横杠写法
    （`runtime-db-type`）与蛇形写法同样算「显式给出」，照加载器的宽松绑定。

    怎样会失败：以「是不是默认值」判「文件里没写」时，写成默认值的两项被当成没写，
    环境桥把它们补成 `true` 与 `sqlite`，装出数据库档——宿主在文件里的显式决定被静默推翻。
    """
    from agent_runtime.bootstrap.cache_wiring import (  # noqa: PLC0415
        _runtime_db_section,
        build_a2a_stores_with_init,
    )

    monkeypatch.setenv("RUNTIME_DB_ENABLED", "true")
    monkeypatch.setenv("RUNTIME_DB_TYPE", "sqlite")
    monkeypatch.setenv("RUNTIME_DB_SQLITE_PATH", str(tmp_path / "runtime-kv.db"))

    sources = _sources(tmp_path, _EXPLICIT_DEFAULTS_CONFIG)
    store, _cache, hook = build_a2a_stores_with_init(sources)

    assert not isinstance(store, DbTaskStore), "文件显式关掉的数据库档被存量环境变量打开了"
    assert hook is None
    section = _runtime_db_section(sources)
    assert section.runtime_db_enabled is False
    assert section.runtime_db_type == "", "横杠写法显式给出的项被环境变量盖掉了"
    # 文件没写的项照旧由环境桥补齐。
    assert section.runtime_db_sqlite_path == str(tmp_path / "runtime-kv.db")


def test_the_known_db_types_match_the_dispatch_table() -> None:
    """校验放行的类型面与装配层真正会分派的类型面**完全相等**。

    两处各写一份，早晚会漂：这里放行而那边不认，宿主拿到的是一个不指名配置项的失败；
    这里拦下而那边支持，一档可用的配置被误拒。
    """
    from agent_runtime.bootstrap import state_store_wiring  # noqa: PLC0415
    from agent_runtime.bootstrap.task_store_wiring import _KNOWN_DB_TYPES  # noqa: PLC0415

    dispatch = (
        set(state_store_wiring._SQLITE)  # noqa: SLF001
        | set(state_store_wiring._POSTGRES)  # noqa: SLF001
        | set(state_store_wiring._GAUSS)  # noqa: SLF001
    )

    assert set(_KNOWN_DB_TYPES) == dispatch


def test_enabling_without_a_type_fails_at_assembly_naming_the_field() -> None:
    """开了这一档却没配类型：**装配期就抛，且指名到配置项**。

    存量在此处静默当作 sqlite、路径也空，失败发生在更靠后的地方且不含配置项名——
    本版有意偏离（见 `_reject_incomplete_db_settings` 的说明与问题台账）。
    详设 §12.1 判据六与配置文档 §2.5b 都要求有这一步。
    """
    with pytest.raises(ValueError, match="runtime_db_type"):
        build_a2a_task_store(ConformingCache(), runtime_db=RuntimeDbConfig(runtime_db_enabled=True))


def test_sqlite_without_a_path_fails_at_assembly_naming_the_field() -> None:
    """sqlite 档缺路径同样在装配期抛，且指名 `runtime_db_sqlite_path`。"""
    with pytest.raises(ValueError, match="runtime_db_sqlite_path"):
        build_a2a_task_store(
            ConformingCache(),
            runtime_db=RuntimeDbConfig(runtime_db_enabled=True, runtime_db_type="sqlite"),
        )


def test_an_unknown_db_type_fails_at_assembly() -> None:
    """未知类型在装配期抛，并列出支持的取值——不静默退回默认档。"""
    with pytest.raises(ValueError, match="不支持的 runtime_db_type"):
        build_a2a_task_store(
            ConformingCache(),
            runtime_db=RuntimeDbConfig(runtime_db_enabled=True, runtime_db_type="mysql"),
        )


def test_a_closed_track_never_validates() -> None:
    """**没开这一档时一个字都不校验**——既有部署照旧，不因为多了一档而多一种起不来的方式。"""
    store, hook = build_a2a_task_store(ConformingCache(), runtime_db=RuntimeDbConfig(runtime_db_type=""))

    assert isinstance(store, RedisTaskStore) and hook is None


# ── 迭代3：DB(GaussDB) 口令解密接线（超前实现 DP-2，对标 Java 无 DB 场景）──────────────
# build_db_handler 的默认路径导入存量基础包 openjiuwen_runtime；这里把它的处理器类换成
# 记录口令的替身（sys.modules 注入），使解密接线可在不装该包时验到——测的是**真实**的
# build_db_handler 默认路径，只替最外层的 DB 处理器类。设计：Feat-Func-000b §4.4 / K11。


class _DbDecryptor:
    """假 DB 解密器：把密文变成可识别明文，并记下每次调用的场景。"""

    def __init__(self) -> None:
        self.scenes: list = []

    def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
        self.scenes.append(scene)
        return "PLAIN:" + ciphertext


def _fake_openjiuwen_postgres(monkeypatch: pytest.MonkeyPatch) -> dict:
    """把 openjiuwen_runtime 的 postgres 处理器换成记录构造参数的替身。"""
    import sys  # noqa: PLC0415
    import types  # noqa: PLC0415

    captured: dict = {}

    class _FakePG:
        def __init__(self, **kwargs: Any) -> None:
            captured.update(kwargs)

    for name in ("openjiuwen_runtime", "openjiuwen_runtime.foundation", "openjiuwen_runtime.foundation.db"):
        monkeypatch.setitem(sys.modules, name, types.ModuleType(name))
    module = types.ModuleType("openjiuwen_runtime.foundation.db.postgresql_handler")
    module.PostgreSQLHandler = _FakePG  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "openjiuwen_runtime.foundation.db.postgresql_handler", module)
    return captured


def _fake_openjiuwen_gauss(monkeypatch: pytest.MonkeyPatch) -> dict:
    """把高斯档要的方言装载与 SQLAlchemy 处理器换成记录连接串的替身。"""
    import sys  # noqa: PLC0415
    import types  # noqa: PLC0415

    captured: dict = {}

    class _FakeSA:
        def __init__(self, url: str) -> None:
            captured["url"] = url

    for name in ("openjiuwen_runtime", "openjiuwen_runtime.foundation", "openjiuwen_runtime.foundation.db"):
        monkeypatch.setitem(sys.modules, name, types.ModuleType(name))
    dialects = types.ModuleType("openjiuwen_runtime.foundation.db.dialects")

    def _noop() -> None:
        return None

    dialects.ensure_async_gaussdb_installed = _noop  # type: ignore[attr-defined]
    dialects.ensure_gaussdb_dialect_registered = _noop  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "openjiuwen_runtime.foundation.db.dialects", dialects)
    handler_mod = types.ModuleType("openjiuwen_runtime.foundation.db.sqlalchemy_handler")
    handler_mod.SQLAlchemyHandler = _FakeSA  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "openjiuwen_runtime.foundation.db.sqlalchemy_handler", handler_mod)
    return captured


def _pg_settings(password: str) -> RuntimeDbConfig:
    return RuntimeDbConfig(
        runtime_db_type="postgres",
        runtime_db_host="h",
        runtime_db_port="5432",
        runtime_db_name="n",
        runtime_db_user="u",
        runtime_db_password=password,
    )


def test_db_password_is_decrypted_at_assembly_with_unknown_scene(monkeypatch: pytest.MonkeyPatch) -> None:
    """注入解密器时，DB 口令按**空串场景**解成明文交给处理器（对标无 DB 场景，超前）。"""
    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    captured = _fake_openjiuwen_postgres(monkeypatch)
    decryptor = _DbDecryptor()
    build_db_handler(_pg_settings("CIPHER"), decryptor=decryptor)
    assert captured["password"] == "PLAIN:CIPHER"
    assert decryptor.scenes == [""]  # 空串场景：对标 UNKNOWN，不新增 Java 缺失的场景常量


def test_db_password_passthrough_is_byte_for_byte_unchanged(monkeypatch: pytest.MonkeyPatch) -> None:
    """未注入解密器即透传：口令按配置转义还原后原样交给处理器，逐字节等于接线前。"""
    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    captured = _fake_openjiuwen_postgres(monkeypatch)
    build_db_handler(_pg_settings("a%20b"), decryptor=None)  # unquote_plus: %20 → 空格，同接线前
    assert captured["password"] == "a b"
    build_db_handler(_pg_settings(""), decryptor=None)
    assert captured["password"] == ""


def test_gauss_db_password_is_decrypted_then_url_escaped(monkeypatch: pytest.MonkeyPatch) -> None:
    """高斯档：口令按空串场景解成连接就绪明文后，再 quote_plus 进连接串（进 URL 须转义），
    不对解出的明文二次 URL 解码。
    """
    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    captured = _fake_openjiuwen_gauss(monkeypatch)
    decryptor = _DbDecryptor()
    settings = RuntimeDbConfig(
        runtime_db_type="gaussdb",
        runtime_db_host="gh",
        runtime_db_port="5432",
        runtime_db_name="gn",
        runtime_db_user="gu",
        runtime_db_password=_CIPHERTEXT,
    )
    build_db_handler(settings, decryptor=decryptor)
    assert decryptor.scenes == [""]
    # 明文 "PLAIN:CIPHER" 经 quote_plus 后冒号变 %3A——证明解密在 URL 转义之前
    assert "PLAIN%3ACIPHER" in captured["url"]


def test_db_decryption_failure_blocks_assembly_without_leaking_ciphertext(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """解密器抛出即装配失败，错误不带密文、不带解密器原消息，不静默退回明文。"""
    import traceback  # noqa: PLC0415

    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    _fake_openjiuwen_postgres(monkeypatch)
    # 密文经**变量**传入，不作字面量出现在下面的调用行——否则测试自身的调用帧源码里就带着它，
    # 检不出「代码是否泄露」。真正的泄露路径是解密器原始异常经 __context__ 链进渲染回溯。
    cipher = "c1ph3rtext"

    class _Boom:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            raise RuntimeError("PLAINTEXT-LEAK-" + ciphertext)

    settings = _pg_settings(cipher)
    with pytest.raises(ValueError) as excinfo:
        build_db_handler(settings, decryptor=_Boom())
    # `from None` 抑制 __context__ 链：解密器的 RuntimeError（含密文）不入渲染回溯。
    # 去掉 from None 时链恢复、"PLAINTEXT-LEAK-c1ph3rtext" 出现，本断言据此转红（变异分辨力）。
    rendered = "".join(
        traceback.format_exception(type(excinfo.value), excinfo.value, excinfo.value.__traceback__)
    )
    assert "PLAINTEXT-LEAK" not in rendered, "解密器原始异常随 __context__ 链入回溯（缺 from None）"
    assert cipher not in rendered, "密文随回溯泄漏"


def test_db_ciphertext_with_plus_reaches_decryptor_uncorrupted(monkeypatch: pytest.MonkeyPatch) -> None:
    """base64 密文含 `+`/`/` 时解密器收到的是**原值**，不被解密前的 unquote_plus 破坏。

    Major 2 回归防线：`+` 经 unquote_plus 会变空格、`%xx` 会解义——若在解密前 unquote，
    真实 base64 密文基本解不开。断言解密器实收的密文与配置原值逐字相等。
    """
    seen: dict = {}

    class _Recording:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            seen["cipher"] = ciphertext
            seen["scene"] = scene
            return "PLAINTEXT"

    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    captured = _fake_openjiuwen_postgres(monkeypatch)
    cipher = "aGVsbG8+d29ybGQ/Zm9vYmFy=="  # 含 + 与 /，典型 base64
    build_db_handler(_pg_settings(cipher), decryptor=_Recording())
    assert seen["cipher"] == cipher, "密文在解密前被 unquote_plus 破坏"
    assert seen["scene"] == ""
    assert captured["password"] == "PLAINTEXT"


def test_empty_db_password_does_not_call_decryptor(monkeypatch: pytest.MonkeyPatch) -> None:
    """空口令不进解密器（真实解密器遇空串可能抛，使『无口令 DB』装配失败）。"""
    calls: list = []

    class _Recording:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            calls.append(ciphertext)
            return "x"

    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    captured = _fake_openjiuwen_postgres(monkeypatch)
    build_db_handler(_pg_settings(""), decryptor=_Recording())
    assert calls == [], "空口令不该调用解密器"
    assert captured["password"] == ""


def test_production_passthrough_instance_still_url_unescapes(monkeypatch: pytest.MonkeyPatch) -> None:
    """**生产装配路径的透传**：`resolve_credential_decryptor` 未配置时返回的是
    `PassthroughDecryptor` **实例**（不是 `None`），此路径必须照样做存量 URL 转义还原。

    只测 `decryptor=None` 会漏掉这条真实路径（DEV-11 桩与生产接线的盲区）：若透传判据只认
    `None`，`PassthroughDecryptor` 实例会走真实解密分支、跳过 unquote，令所有存量 URL 转义
    口令静默变样。这里断言实例路径与 base 的 `unquote_plus(password)` 逐字一致。
    """
    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    captured = _fake_openjiuwen_postgres(monkeypatch)
    build_db_handler(_pg_settings("a%20b"), decryptor=PassthroughDecryptor())
    assert captured["password"] == "a b"


def test_passthrough_subclass_is_treated_as_real_decryptor(monkeypatch: pytest.MonkeyPatch) -> None:
    """**覆写 decrypt() 的 `PassthroughDecryptor` 子类是宿主装的真实解密器**：须调 decrypt()、
    不走存量 URL 还原（镜像评审严重项）。`isinstance` 会把子类误判成透传、跳过解密，与 Redis
    对同一实例照常调 decrypt() 的行为不一致；精确类型判（`type() is`）才不误判。

    断言：口令 `a%20b` 经子类 decrypt() 得 `SUB::a%20b`（`%20` 保留=没被 unquote），
    而非透传路径的 `a b`。
    """
    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    class _SubDecryptor(PassthroughDecryptor):
        @staticmethod
        def decrypt(ciphertext: str, *, scene: str = "") -> str:
            return "SUB::" + ciphertext

    captured = _fake_openjiuwen_postgres(monkeypatch)
    build_db_handler(_pg_settings("a%20b"), decryptor=_SubDecryptor())
    assert captured["password"] == "SUB::a%20b", "子类被误判成透传、跳过了 decrypt()"


def test_gauss_decrypted_password_with_space_round_trips(monkeypatch: pytest.MonkeyPatch) -> None:
    """**解出的明文含空格用 `%20`（quote）不用 `+`（quote_plus）**（镜像评审严重项）：
    SQLAlchemy `make_url` 用 `unquote` 解 URL 口令，`+` 当字面量——quote_plus 的 `+` 到不了驱动。
    断言连接串含 `pa%20ss`、不含 `pa+ss`，且经 SQLAlchemy 解回原空格明文。
    """
    from sqlalchemy.engine.url import make_url  # noqa: PLC0415

    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    class _SpaceReturning:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            return "pa ss"

    captured = _fake_openjiuwen_gauss(monkeypatch)
    settings = RuntimeDbConfig(
        runtime_db_type="gaussdb", runtime_db_host="gh", runtime_db_port="5432",
        runtime_db_name="gn", runtime_db_user="gu", runtime_db_password=_CIPHERTEXT,
    )
    build_db_handler(settings, decryptor=_SpaceReturning())
    assert "pa%20ss" in captured["url"] and "pa+ss" not in captured["url"]
    assert make_url(captured["url"]).password == "pa ss"


def test_real_decryptor_plaintext_is_not_url_decoded(monkeypatch: pytest.MonkeyPatch) -> None:
    """**真实解密器返回连接就绪明文，系统不再二次 URL 解码**（镜像评审严重项 · Finding 1）。

    解出的明文里合法的 `+`/`%xx`/空格若再 `unquote_plus` 会被破坏（`+`→空格、`%20`→空格）。
    对齐 Java：`CredentialDecryptor.decrypt` 出连接就绪明文，`buildRedisUrl` 不再解码。
    断言处理器收到的 postgres 口令与解密器返回的明文逐字相等。
    """
    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    plaintext = "p+a%20ss word"

    class _PlainReturning:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            return plaintext

    captured = _fake_openjiuwen_postgres(monkeypatch)
    build_db_handler(_pg_settings("CIPHER"), decryptor=_PlainReturning())
    assert captured["password"] == plaintext, "解出的明文被二次 URL 解码破坏"


def test_gauss_slash_in_user_and_password_is_escaped(monkeypatch: pytest.MonkeyPatch) -> None:
    """user/password 含 `/` 必须转义为 `%2F`（`quote` 默认 `safe='/'` 不转义会把连接目标解析错）。
    断言连接串不含裸斜杠的口令片段，且经 SQLAlchemy 解回原值。
    """
    from sqlalchemy.engine.url import make_url  # noqa: PLC0415

    from agent_runtime.bootstrap.state_store_wiring import build_db_handler  # noqa: PLC0415

    class _Slash:
        def decrypt(self, ciphertext: str, *, scene: str = "") -> str:
            return "p/w"

    captured = _fake_openjiuwen_gauss(monkeypatch)
    settings = RuntimeDbConfig(
        runtime_db_type="gaussdb", runtime_db_host="gh", runtime_db_port="5432",
        runtime_db_name="gn", runtime_db_user="u/s", runtime_db_password=_CIPHERTEXT,
    )
    build_db_handler(settings, decryptor=_Slash())
    assert "p%2Fw" in captured["url"] and "u%2Fs" in captured["url"]
    parsed = make_url(captured["url"])
    assert parsed.password == "p/w" and parsed.username == "u/s"
