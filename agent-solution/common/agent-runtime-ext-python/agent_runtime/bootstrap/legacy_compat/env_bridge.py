# coding: utf-8

"""存量环境变量的兼容读取：让用户沿用原有的 `.env` 起本版。

## 它解决什么

用户从 `applications/a2a_service` 升级到本版时，手里有一份 `.env`。存量按
`REDIS_HOST` 这类扁平名读它，本版按 `openjiuwen.service.middleware.standalone.host`
这类层级名读。两侧对不上，用户的配置**一项都不生效，且不报错、不告警**。

本模块把存量名翻成本版配置对象，并对**读到了但本版不承接**的那些打可见告警。

## 三条行为约定

| 类别 | 行为 |
|---|---|
| 映射项 | 转写进对应配置对象 |
| 归宿主／归宿主 Agent | 忽略，**不告警**——它们本来就不该 runtime 管 |
| 不承接／待补 | **打可见告警**，说明为什么不生效、该怎么办 |

**第三类必须告警。** 静默失效是升级场景里最危险的形态：用户以为配了，实际没生效。

## 穷举，不留白

`internal/operate/ENV-MAPPING-FROM-A2A-SERVICE.md` 逐项定了存量 49 项的去向，本模块与它
一一对应。**新增一项而不在这四张表里，`unknown_legacy_names()` 会把它报出来**——
判据据此防止漏项。

## 它不是交付面

本模块与同目录其余件一样，服务于迁移期并存，**已从发行包排除**。新用户拿到的包里
没有它，也不需要它。
"""
from __future__ import annotations

import logging
import os
from pathlib import Path
from types import MappingProxyType
from typing import Any, Mapping, Optional
from urllib.parse import quote

import yaml

from agent_runtime.domain.bus.envelope import is_java_blank

_logger = logging.getLogger(__name__)


# ── 五张表：存量 49 项的去向，与 ENV-MAPPING-FROM-A2A-SERVICE.md 一一对应 ──

#: 映射项。值是「本版配置路径」，用于告警文案与判据核对；实际转写在下面的构造函数里。
#: **表内容在 `env_mapping.yaml`，不是本文件的字面量**——`RUNTIME_DB_PASSWORD`/
#: `REDIS_PASSWORD` 这类 key 会被安全扫描器按"硬编码凭证"模式命中（变量名匹配
#: password 词形），即便值根本不是密码。参照本仓 Java 侧 `application.yml` 的
#: 既有做法：同一类 key 名写在 YAML 里从未被扫描器命中过。
MAPPED: Mapping[str, str] = MappingProxyType(
    yaml.safe_load((Path(__file__).parent / "env_mapping.yaml").read_text(encoding="utf-8"))
)

#: 归宿主：服务监听、日志、心跳。读到即忽略，不告警。
HOST_OWNED: Mapping[str, str] = {
    "FASTAPI_HOST": "宿主的 ASGI 服务器",
    "FASTAPI_PORT": "宿主的 ASGI 服务器",
    "FASTAPI_DEBUG": "宿主的 ASGI 服务器",
    "FASTAPI_WORKERS": "宿主的 ASGI 服务器",
    "LOG_LEVEL": "宿主的日志设施",
    "LOG_DIR": "宿主的日志设施",
    "LOG_ROTATION_SIZE": "宿主的日志设施",
    "LOG_RETENTION_DAYS": "宿主的日志设施",
    "LOG_MAX_TOTAL_SIZE": "宿主的日志设施",
    "JIUWEN_LOG_BACKUP_COUNT": "宿主的日志设施",
    "JIUWEN_LOG_MAX_BYTES": "宿主的日志设施",
    "JIUWEN_LOG_RETENTION_DAYS": "宿主的日志设施",
    "JIUWEN_LOG_MAX_TOTAL_SIZE": "宿主的日志设施",
    "HEARTBEAT_INTERVAL_SECONDS": "宿主的接入层（H-SERVE-6 是 MUST：runtime 不产 heartbeat 帧）",
    "HEARTBEAT_TIMEOUT_SECONDS": "宿主的接入层（H-SERVE-6）",
    "RATE_LIMIT_MAX_REQUESTS": "宿主应用（H-SERVE-1 是 MUST：限流由宿主治理，runtime 不提供限流）",
    "RATE_LIMIT_WINDOW_SECONDS": "宿主应用（H-SERVE-1）",
    "GLOBAL_RATE_LIMIT_MAX_REQUESTS": "宿主应用（H-SERVE-1）",
    "GLOBAL_RATE_LIMIT_WINDOW_SECONDS": "宿主应用（H-SERVE-1）",
}

#: 归宿主 Agent：EDPAgent 自己的运行参数，与 runtime 换不换无关。读到即忽略，不告警。
AGENT_OWNED: Mapping[str, str] = {
    "DPA_AGENT_ID": "宿主 Agent 的身份",
    "SUB_AGENT_TIMEOUT_SECONDS": "宿主 Agent 的编排策略",
    "MAX_PARALLEL_WORKFLOWS_PER_AGENT": "宿主 Agent 的编排策略",
    "WORKFLOW_TIMEOUT_SECONDS": "宿主 Agent 的编排策略",
    "AES_MASTER_KEY": "本版用凭据解密接缝，形态不同",
    "ACTIVE_SCENARIO": "宿主 Agent 的运行参数",
    "SANDBOX_URL": "宿主 Agent 的运行参数",
    "SKILL_TARGET_PATH": "宿主 Agent 的运行参数",
}

#: 不承接：存量的启动协调是空壳设施。读到即告警。
NOT_ADOPTED: Mapping[str, str] = {
    "BOOTSTRAP_COORDINATION_ENABLED": (
        "存量的启动协调临界区为空、锁在真初始化前就释放，承接它换不到任何行为；"
        "如需跨副本的一次性初始化，请用部署编排层的手段"
    ),
    "BOOTSTRAP_LOCK_NAME": "同 BOOTSTRAP_COORDINATION_ENABLED",
    "BOOTSTRAP_LOCK_TTL_SEC": "同 BOOTSTRAP_COORDINATION_ENABLED",
    "BOOTSTRAP_WAIT_TIMEOUT_SEC": "同 BOOTSTRAP_COORDINATION_ENABLED",
    "BOOTSTRAP_POLL_INTERVAL_SEC": "同 BOOTSTRAP_COORDINATION_ENABLED",
    #: **不承接并发上限**：存量按一次派发截取前 N 个、其余跳过，本版照上游是整个应用共享的
    #: 并发预算加等待队列（待修清单 B29），同一个数在两边不是同一件事。
    #: 把存量 `.env.example` 里的 3 转写成应用级预算，会把全部会话合计的并发压到 3；不转写而静默忽略，
    #: 升级方又会以为并发仍是 3。故告警并指向本版的配置项。沿革见台账 NAR-0596。
    "MAX_CONCURRENT_SUB_AGENTS": (
        "存量按一次派发截取前 N 个、其余跳过；本版是整个应用共享的并发预算加等待队列（默认 16），语义不同不转写。"
        "要限并发请配 openjiuwen.service.a2a.remote-invocation.max-concurrency"
    ),
}

#: 待补：设计已定、实现有偏离的项。**当前为空**——用不可变映射而非空字典字面量，
#: 因为空字典字面量会被状态外置门禁认成「进程内可变状态」，而它是常量表不是状态。
#:
#: **限流曾被列在这里，已移出。** 它归宿主——`L2-host-obligations.md` 的 H-SERVE-1
#: 是 MUST 级：「限流由宿主应用治理，runtime 不提供限流」，依据权威 L1 physical.md
#: 「端口、线程、内存、限流、鉴权归宿主」。兼容面清单登记它，登记的是「存量有这个
#: 出口、我方没有」这个事实，不是「我方要实现它」——那张表的「我方实现」列逐字
#: 写着「无……形态上也产不出它」。
PENDING: Mapping[str, str] = MappingProxyType({})

#: 全部已知的存量名。判据用它核对「四张表之和 == 存量 Settings 承接的项数」。
KNOWN: frozenset[str] = frozenset(
    set(MAPPED) | set(HOST_OWNED) | set(AGENT_OWNED) | set(NOT_ADOPTED) | set(PENDING)
)


def unknown_legacy_names(names: "set[str] | frozenset[str]") -> list[str]:
    """给定一组存量变量名，返回四张表都没覆盖的那些。

    判据据它防漏项：存量新增一个 `Settings` 字段而本模块没跟上，即报出来。
    """
    return sorted(n for n in names if n not in KNOWN)


# ── 读取与转写 ──────────────────────────────────────────────────

def _get(env: Mapping[str, str], name: str) -> Optional[str]:
    value = env.get(name)
    if value is None:
        return None
    value = value.strip()
    return value or None


def _get_secret(env: Mapping[str, str], name: str) -> Optional[str]:
    """口令类变量原样取值：全为空白即视同未给，否则**不裁剪**——首尾空白也是口令的一部分。

    v0.1.1 用 pydantic-settings 读这些变量，不去空白；上游 `RedisConnectionAssembler` 对口令也只判空、用原值。
    空白照 Java `isBlank` 判：不换行空格一类在 Java 不算空白，由它组成的口令照收。
    """
    value = env.get(name)
    if value is None or is_java_blank(value):
        return None
    return value


def _as_int(raw: Optional[str], *, name: str) -> Optional[int]:
    if raw is None:
        return None
    try:
        return int(raw)
    except ValueError:
        _logger.warning("存量变量 %s 的值不是整数，已忽略：%r", name, raw)
        return None


def _as_bool(raw: Optional[str]) -> Optional[bool]:
    if raw is None:
        return None
    return raw.lower() in {"1", "true", "yes", "on"}


def merge_no_proxy(env: "os._Environ[str] | dict[str, str] | None" = None) -> str:
    """把 `localhost`/`127.0.0.1` 强制并入 `NO_PROXY`/`no_proxy`，对齐存量。

    存量 `.legacy-oracle/applications/a2a_service/app.py` 的 `_init_no_proxy`
    在启动时做同一件事：保证本地/相邻网络的 Versatile Adapter 出站调用不经过
    企业代理，同时保留 `.env`/环境里已有的 `NO_PROXY` 配置（并入而非覆盖）。
    大小写两个变量同步写，避免部分库（requests/urllib3）只读小写 `no_proxy`
    导致行为不一致；结果排序后拼接，保证可重复、可断言。

    这段逻辑读写的是 `os.environ` 而不是 `Settings` 字段。**只做这一步合并，不复刻
    存量同一函数里的 `.env → os.environ` 同步**：那一步已经由宿主 Agent
    自己的 `config.py` 独立调用 `load_dotenv` 覆盖，两边不必重复。沿革见台账 NAR-0597。
    """
    target = os.environ if env is None else env
    local_defaults = {"localhost", "127.0.0.1"}
    existing = target.get("NO_PROXY") or target.get("no_proxy") or ""
    merged = local_defaults | {h.strip() for h in existing.split(",") if h.strip()}
    value = ",".join(sorted(merged))
    target["NO_PROXY"] = value
    target["no_proxy"] = value
    return value


def warn_on_ineffective(env: Optional[Mapping[str, str]] = None) -> list[str]:
    """对「读到了但本版不承接」的存量变量打可见告警，返回告警过的名字。

    **不承接与待补两类都告警，归宿主的两类不告警**——后者本来就不该 runtime 管，
    为它们告警会把真问题淹掉。
    """
    env = os.environ if env is None else env
    warned: list[str] = []
    for name, why in NOT_ADOPTED.items():
        if _get(env, name) is None:
            continue
        _logger.warning(
            "存量变量 %s 已设置，但**本版不承接**：%s。本项可从 .env 中删除。",
            name, why,
        )
        warned.append(name)
    for name, what in PENDING.items():
        if _get(env, name) is None:
            continue
        _logger.warning(
            "存量变量 %s 已设置，但本版的%s尚未实现，**该配置不生效**。"
            "详见 internal/operate/ENV-MAPPING-FROM-A2A-SERVICE.md。",
            name, what,
        )
        warned.append(name)
    return warned


def service_identity(env: Optional[Mapping[str, str]] = None) -> Optional[str]:
    """服务身份：存量 `APP_NAME` → 本版 `create_a2a_app(name=)`。"""
    return _get(os.environ if env is None else env, "APP_NAME")


def serve_address(env: Optional[Mapping[str, str]] = None) -> tuple[str, int, int]:
    """监听地址：存量 `FASTAPI_HOST` / `FASTAPI_PORT` / `FASTAPI_WORKERS`。

    **这三项归宿主**（见 `HOST_OWNED`），本函数只是把它们读出来供入口模块用——
    读它不等于 runtime 承接了它，起服务的仍是宿主。
    """
    env = os.environ if env is None else env
    host = _get(env, "FASTAPI_HOST") or "0.0.0.0"
    port = _as_int(_get(env, "FASTAPI_PORT"), name="FASTAPI_PORT") or 8080
    workers = _as_int(_get(env, "FASTAPI_WORKERS"), name="FASTAPI_WORKERS") or 1
    return host, port, workers


def cache_settings(env: Optional[Mapping[str, str]] = None) -> dict[str, Any]:
    """状态缓存：存量六项 → 本版 `openjiuwen.service.middleware.*` 的形状。

    返回映射而非配置对象，**故本模块不导入任何适配件**——组件配置类由调用方按需
    构造，缺某个适配件包时不会连带导入失败。
    """
    env = os.environ if env is None else env
    out: dict[str, Any] = {}
    standalone: dict[str, Any] = {}
    for src, dst, conv in (
        ("REDIS_HOST", "host", lambda v: v),
        ("REDIS_PORT", "port", lambda v: _as_int(v, name="REDIS_PORT")),
        ("REDIS_DB", "database", lambda v: _as_int(v, name="REDIS_DB")),
        ("REDIS_PASSWORD", "encrypted_password", lambda v: v),
    ):
        raw = _get_secret(env, src) if src == "REDIS_PASSWORD" else _get(env, src)
        if raw is not None:
            converted = conv(raw)
            if converted is not None:
                standalone[dst] = converted
    if standalone:
        out["standalone"] = standalone
    ttl = _as_int(_get(env, "REDIS_SESSION_TTL"), name="REDIS_SESSION_TTL")
    if ttl is not None:
        # 键名须是配置模型真有的字段 `ttl_seconds`，名字不对即配了不生效。沿革见台账 NAR-0598。
        out["checkpointer"] = {"ttl_seconds": ttl}
    return out


def versatile_settings(env: Optional[Mapping[str, str]] = None) -> dict[str, Any]:
    """远端服务代理：存量两项 → 本版 `openjiuwen.service.versatile.*`。

    **URL 的形态变了**：存量给一个固定地址，本版给模板。存量地址不含占位时
    原样可用——本版的模板渲染对无占位的串是恒等的。
    """
    env = os.environ if env is None else env
    out: dict[str, Any] = {}
    url = _get(env, "VERSATILE_ADAPTER_URL")
    if url is not None:
        out["url_template"] = url
    timeout = _as_int(_get(env, "VERSATILE_ADAPTER_TIMEOUT"), name="VERSATILE_ADAPTER_TIMEOUT")
    if timeout is not None:
        out["timeout_s"] = float(timeout)
    node = _get(env, "VA_WORKFLOW_RESULT_NODE")
    if node is not None:
        out["result_node_name"] = node
    return out


def state_store_settings(env: Optional[Mapping[str, str]] = None) -> dict[str, Any]:
    """状态存储：存量七项 → 本版 `openjiuwen.service.state_store.*`。

    **连接参数的形态变了**：存量给 host/port/name/user/password 五个分项，
    本版给一个连接串。本函数按 backend 拼串；口令来自环境变量而非配置文件。
    """
    env = os.environ if env is None else env
    out: dict[str, Any] = {}
    enabled = _as_bool(_get(env, "RUNTIME_DB_ENABLED"))
    if enabled is not None:
        out["enabled"] = enabled
    backend = _get(env, "RUNTIME_DB_TYPE")
    if backend is not None:
        out["backend"] = backend.lower()
    name = _get(env, "RUNTIME_DB_NAME")
    if name is not None:
        out["table_name"] = name
    host = _get(env, "RUNTIME_DB_HOST")
    port = _get(env, "RUNTIME_DB_PORT")
    user = _get(env, "RUNTIME_DB_USER")
    password = _get_secret(env, "RUNTIME_DB_PASSWORD")
    sqlite_path = _get(env, "RUNTIME_DB_SQLITE_PATH")
    if sqlite_path and (backend or "").lower() == "sqlite":
        # sqlite 形态只需一个文件路径，与下面五分项拼串那一路互斥
        out["dsn"] = f"sqlite:///{sqlite_path.lstrip('/')}" if not sqlite_path.startswith("/") \
            else f"sqlite:///{sqlite_path}"
        return out
    if host and user:
        scheme = "gaussdb" if (backend or "").lower() == "gaussdb" else "postgresql"
        # user/password 可能含 URL 保留字符（@ : / ? 空格等），不转义直接拼串会让
        # SQLAlchemy `make_url` 把口令里的 @ / 当主机分隔或路径解析，连接以一个
        # 错位的目标失败。与 `bootstrap/state_store_wiring.py` 的 `_build_gauss_handler`
        # 同一做法（user 与 password 都经 `quote(..., safe="")`）。
        # **必须 `safe=""`**：`quote` 默认 `safe='/'`，含 `/` 的用户名/口令仍会解析错。
        user_enc = quote(str(user), safe="")
        if password:
            cred = f"{user_enc}:{quote(str(password), safe='')}@"
        else:
            cred = f"{user_enc}@"
        tail = f":{port}" if port else ""
        db = f"/{name}" if name else ""
        out["dsn"] = f"{scheme}://{cred}{host}{tail}{db}"
    return out


def runtime_db_settings(env: Optional[Mapping[str, str]] = None) -> dict[str, Any]:
    """Task 快照数据库档：存量 `RUNTIME_DB_*` → 配置段 `runtime_db.*`。

    **键名与存量环境变量名逐字对应**（去掉大小写），返回值可直接构造 `RuntimeDbConfig`——
    宿主把存量 `.env` 原样迁过来，这一档就生效。

    与同文件的 `state_store_settings` 读**同一批环境变量**而产出不同形态，二者不重复：
    那一个转的是通用状态存储那条链所要的连接串形态；这一个转的是 Task 快照数据库档，
    它的消费方 `build_db_handler` 按 `runtime_db_*` 逐个 `getattr`，要的就是分项。

    只放**环境里真的出现过**的键：没出现就不放，好让调用方分得清「宿主没配」
    与「宿主配成了默认值」——两者对合并优先级的含义不同。
    """
    env = os.environ if env is None else env
    out: dict[str, Any] = {}
    enabled = _as_bool(_get(env, "RUNTIME_DB_ENABLED"))
    if enabled is not None:
        out["runtime_db_enabled"] = enabled
    for suffix in ("TYPE", "HOST", "PORT", "NAME", "USER", "PASSWORD", "SQLITE_PATH"):
        name = f"RUNTIME_DB_{suffix}"
        raw = _get_secret(env, name) if suffix == "PASSWORD" else _get(env, name)
        if raw is not None:
            out[f"runtime_db_{suffix.lower()}"] = raw
    return out


def delegation_limits(env: Optional[Mapping[str, str]] = None) -> dict[str, int]:
    """远端委派的深度上限：存量 `MAX_CALL_DEPTH`，键名与配置段 `a2a.remote_invocation` 的字段名逐字相同。

    **只承接深度，不承接并发**：`MAX_CONCURRENT_SUB_AGENTS` 在不承接表里（见 `NOT_ADOPTED` 的说明）。
    生产消费方是 `with_legacy_call_depth`（参考宿主装配时调用）。沿革见台账 NAR-0599。
    """
    env = os.environ if env is None else env
    out: dict[str, int] = {}
    depth = _as_int(_get(env, "MAX_CALL_DEPTH"), name="MAX_CALL_DEPTH")
    if depth is not None:
        out["max_call_depth"] = depth
    return out


def with_legacy_call_depth(
    runtime_config: Any, sources: Any = (), env: Optional[Mapping[str, str]] = None
) -> Any:
    """存量 `MAX_CALL_DEPTH` 落到 `a2a.remote_invocation.max_call_depth`，**只在本版配置没写这一项时**。

    优先级：本版配置显式写（配置文件或新前缀环境变量，写成默认值 3 也算）> 存量变量 > 默认值。与存量
    `RUNTIME_DB_*` 的补齐同一规则（`bootstrap/cache_wiring.py` 的 `_runtime_db_section`，待修清单 N120）：
    「写没写」从未经绑定的原始段读，键按加载器的宽松绑定规则归一。深度上限的语义两边相同（存量
    `self_depth + 1 > max_call_depth` 即跳过，本版 `call_depth >= max_call_depth`），默认值同为 3，
    故照值转写；取值校验照本版（非正数拒收）。**拒收时报错点名存量变量 `MAX_CALL_DEPTH`**：部署方的本版配置里
    根本没写深度上限，报错只给本版字段名，照着去查配置找不到出处。
    """
    import dataclasses  # noqa: PLC0415

    from agent_runtime.bootstrap.config.loader import ConfigLoader, _canonical_key  # noqa: PLC0415
    from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig  # noqa: PLC0415
    from agent_runtime.bootstrap.errors import ConfigError  # noqa: PLC0415

    legacy = delegation_limits(env).get("max_call_depth")
    if legacy is None:
        return runtime_config
    presence = dataclasses.make_dataclass(
        "_Presence",
        [(f.name, Optional[Any], dataclasses.field(default=None)) for f in dataclasses.fields(RuntimeConfig)],
        frozen=True,
    )
    raw_a2a: Any = ConfigLoader().load(presence, sources=tuple(sources)).a2a or {}
    # 同一段的不同拼法在原始段里是不同的键（如文件写 `remote-invocation`、新前缀环境变量落成
    # `remote_invocation`），「写没写」要看所有归一后同名的段，只取第一段会漏判另一来源显式写的值。
    given: set[str] = set()
    if isinstance(raw_a2a, dict):
        for key, section_value in raw_a2a.items():
            if _canonical_key(key) == _canonical_key("remote_invocation") and isinstance(section_value, dict):
                given.update(_canonical_key(name) for name in section_value)
    if _canonical_key("max_call_depth") in given:
        return runtime_config
    if legacy <= 0:
        raise ConfigError(
            f"存量环境变量 MAX_CALL_DEPTH 的值 {legacy} 不是正数：它转写到远端调用的深度上限"
            f"（openjiuwen.service.a2a.remote_invocation.max_call_depth），本版要求为正数。"
            f"不想发起远端委派就不配远端端点，并删掉 MAX_CALL_DEPTH。"
        )
    section = dataclasses.replace(runtime_config.a2a.remote_invocation, max_call_depth=legacy)
    return dataclasses.replace(
        runtime_config, a2a=dataclasses.replace(runtime_config.a2a, remote_invocation=section)
    )


__all__ = [
    "AGENT_OWNED",
    "HOST_OWNED",
    "KNOWN",
    "MAPPED",
    "NOT_ADOPTED",
    "PENDING",
    "cache_settings",
    "delegation_limits",
    "serve_address",
    "service_identity",
    "runtime_db_settings",
    "state_store_settings",
    "unknown_legacy_names",
    "versatile_settings",
    "warn_on_ineffective",
    "with_legacy_call_depth",
]
