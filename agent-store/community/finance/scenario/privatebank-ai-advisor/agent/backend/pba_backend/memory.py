# -*- coding: utf-8 -*-
"""FEAT-20261026-42（R30 §4 / 原 FEAT-35）：JiuwenMemory 生命周期服务封装。

REQ-0010：Memory 用途（经授权客户记忆）及客户租户隔离。

设计要点（探测结论，jiuwen_memory 0.2.0 InMemoryEngine）：
- ``assemble_runtime()`` 默认装配本地栈（InMemoryEngine，scope.space 必须空串）。
- 客户租户隔离用 ``Scope.user`` 维承载 client_id（space 限制下的映射）。
- PEP 规则：actor 须覆盖目标 scope 才可写——同 user 写自己、跨 user 即 PermissionDenied。
- 同步 API 内部 asyncio.run，不可在 FastAPI 事件循环直接调用 → 线程池桥接。
- ``delete(FORGET)`` 是非破坏式软删：search 出口天然排除（索引移除），但
  ``get``/``list`` 读真源不过滤 lifecycle——本层统一注入 lifecycle 过滤保证
  "删除后三出口不可见"合同；治理面（inspect/audit）走 ROOT 通道保留可审计可见。
- 内核不限制 content 长度 → 本层写入校验（污染控制）。
"""
from __future__ import annotations

import asyncio
import concurrent.futures
import threading
from dataclasses import dataclass
from typing import Any

from .errors import ForbiddenError, NotFoundError, ValidationError

# -- jiuwen_memory 导入（进程级单例延迟装配，失败如实抛出） ---------------------- #

_RUNTIME: Any = None
_RUNTIME_ERROR: str | None = None
_RUNTIME_LOCK = threading.Lock()
_POOL = concurrent.futures.ThreadPoolExecutor(max_workers=2, thread_name_prefix="pba-memory")
MEMORY_ORG = "pba"
MEMORY_AGENT = "pba-backend"

# 污染控制：写入内容长度上限（字节，UTF-8）
MAX_CONTENT_CHARS = 20_000


def _bridge(call):
    """同步 jiuwen_memory API 内部 asyncio.run——事件循环内调用必须走线程。"""
    try:
        asyncio.get_running_loop()
    except RuntimeError:
        return call()
    return _POOL.submit(call).result()


def _get_api():
    """进程级单例：默认装配本地内存栈；失败记录原因（health 如实探测）。"""
    global _RUNTIME, _RUNTIME_ERROR
    if _RUNTIME is not None:
        return _RUNTIME.api
    with _RUNTIME_LOCK:
        if _RUNTIME is None:
            try:
                from jiuwen_memory.api import assemble_runtime

                _RUNTIME = assemble_runtime()
            except Exception as e:  # noqa: BLE001
                _RUNTIME_ERROR = f"{type(e).__name__}: {e}"
                raise
        return _RUNTIME.api


def memory_health() -> dict[str, Any]:
    """health 真实探测：装配成功即可用，失败如实 false（不冒充）。"""
    try:
        _get_api()
        return {"mode": "jiuwen-memory-0.2.0-in-memory", "available": True, "error": ""}
    except Exception as e:  # noqa: BLE001
        return {
            "mode": "jiuwen-memory-0.2.0-in-memory",
            "available": False,
            "error": _RUNTIME_ERROR or f"{type(e).__name__}: {e}"[:200],
        }


def reset_runtime() -> None:
    """测试钩子：重置单例（每个测试模块独立装配隔离数据）。"""
    global _RUNTIME, _RUNTIME_ERROR
    with _RUNTIME_LOCK:
        _RUNTIME = None
        _RUNTIME_ERROR = None


# -- 安全上下文构造 ---------------------------------------------------------- #


def _security(user: str):
    """构造调用方安全上下文：actor=目标 scope（PEP 要求 actor 覆盖目标才可写）。

    user 维承载客户隔离；org 与目标一致（pba）。
    """
    from jiuwen_memory.common.security.request_context import new_request_context
    from jiuwen_memory.common.security.types import AuthContext, Role, Surface
    from jiuwen_memory.common.type_def import Scope

    return new_request_context(
        AuthContext(
            actor=Scope(org=MEMORY_ORG, space="", user=user),
            role=Role.USER,
            credential_type="pba-service",
            auth_method="service",
        ),
        surface=Surface.INTERNAL,
    )


def _root_security():
    """治理面（inspect/audit）ROOT 通道：空 actor 对 SQLite PEP 全放行（平台管理员）。"""
    from jiuwen_memory.common.security.request_context import new_request_context
    from jiuwen_memory.common.security.types import AuthContext, Role, Surface
    from jiuwen_memory.common.type_def import Scope

    return new_request_context(
        AuthContext(actor=Scope(), role=Role.ROOT, credential_type="pba-service", auth_method="service"),
        surface=Surface.INTERNAL,
    )


def _scope(client_id: str, session: str = ""):
    """客户租户 scope 映射：user 维承载 client_id（InMemoryEngine space 空串约束）。"""
    from jiuwen_memory.common.type_def import Scope

    return Scope(org=MEMORY_ORG, space="", user=client_id, agent=MEMORY_AGENT, session=session)


def _visible_filters():
    """可见性过滤：排除 forgotten/superseded（get/list 出口的"删除后不可见"合同）。"""
    from jiuwen_memory.common.type_def import FilterClause, FilterOp

    return FilterClause(field="lifecycle", op=FilterOp.NOT_IN, value=["forgotten", "superseded"])


@dataclass
class MemoryUnitView:
    """HTTP 投影：不透出内核对象。"""

    id: str
    client_id: str
    content: str
    tags: list[str]
    lifecycle: str
    tier: str
    supersedes: str
    created_at: str
    t_invalid: str
    # FEAT-20261026-46 S8（R31 §5.1）：来源/同意/敏感级别结构化元数据投影
    source: str = ""
    consent: str = ""
    sensitivity: str = ""


# 元数据 tags 约定（内核 tags 是唯一自由通道）：meta:source=xxx 等
_META_PREFIX = "meta:"


def _meta_from_tags(tags: list[str]) -> dict[str, str]:
    out: dict[str, str] = {}
    for t in tags or []:
        if t.startswith(_META_PREFIX) and "=" in t:
            k, v = t[len(_META_PREFIX):].split("=", 1)
            out[k] = v
    return out


def _view(unit) -> MemoryUnitView:
    t_invalid = unit.temporal.t_invalid
    meta = _meta_from_tags(list(unit.tags))
    return MemoryUnitView(
        id=unit.id,
        client_id=unit.scope.user,
        content=unit.content,
        tags=list(unit.tags),
        lifecycle=unit.lifecycle.value,
        tier=unit.tier.value,
        supersedes=unit.supersedes,
        created_at=(unit.temporal.t_ingest or unit.temporal.t_message).isoformat()
        if (unit.temporal.t_ingest or unit.temporal.t_message)
        else "",
        t_invalid=t_invalid.isoformat() if t_invalid else "",
        source=meta.get("source", ""),
        consent=meta.get("consent", ""),
        sensitivity=meta.get("sensitivity", ""),
    )


def _map_error(e: Exception) -> Exception:
    """内核异常 → PBA 错误合同。"""
    from jiuwen_memory.common.errors import (
        NotFoundError as JMNotFound,
        PermissionDeniedError as JMPermissionDenied,
        ValidationError as JMValidation,
    )

    if isinstance(e, JMNotFound):
        return NotFoundError(f"记忆单元不存在：{e}")
    if isinstance(e, JMPermissionDenied):
        return ForbiddenError(f"记忆访问被拒（租户隔离）：{e}")
    if isinstance(e, JMValidation):
        return ValidationError(f"记忆参数校验失败：{e}")
    return e


class MemoryService:
    """Memory 生命周期门面：写/读/更/删/检索 + 治理视图（ROOT）。"""

    # -- 数据面（客户隔离，actor=client scope） ------------------------------ #

    @staticmethod
    def add(
        client_id: str,
        content: str,
        tags: list[str] | None = None,
        session: str = "",
        *,
        source: str = "",
        consent: str = "",
        sensitivity: str = "",
    ) -> MemoryUnitView:
        """写：污染控制（内容非空 + 长度上限）后落盘，返回新单元。

        FEAT-20261026-46 S8（R31 §5.1）：结构化元数据 source（来源主体）/
        consent（同意状态：granted/pending/withdrawn）/sensitivity（敏感级别：
        normal/sensitive）经 tags 约定通道持久化并在视图投影——任务消费端
        可核对来源与同意状态，未知同意（pending）不进任务上下文。
        """
        if not content or not content.strip():
            raise ValidationError("记忆内容不能为空")
        if len(content) > MAX_CONTENT_CHARS:
            raise ValidationError(f"记忆内容超长（>{MAX_CONTENT_CHARS} 字符），拒绝写入")
        api = _get_api()
        from jiuwen_memory.common.type_def import Modality

        all_tags = list(tags or [])
        if source:
            all_tags.append(f"{_META_PREFIX}source={source}")
        if consent:
            all_tags.append(f"{_META_PREFIX}consent={consent}")
        if sensitivity:
            all_tags.append(f"{_META_PREFIX}sensitivity={sensitivity}")
        try:
            units = _bridge(
                lambda: api.add(
                    content,
                    _scope(client_id, session),
                    Modality.TEXT,
                    security=_security(client_id),
                    tags=all_tags or None,
                )
            )
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        return _view(units[0])

    @staticmethod
    def list_units(client_id: str, offset: int = 0, limit: int = 50) -> dict[str, Any]:
        """读列表：默认只回可见（active/archived）单元，含分页总数。"""
        api = _get_api()
        from jiuwen_memory.common.type_def import and_merge

        try:
            result = _bridge(
                lambda: api.list(
                    _scope(client_id),
                    security=_security(client_id),
                    offset=offset,
                    limit=limit,
                    filters=_visible_filters(),
                )
            )
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        return {"items": [_view(u) for u in result.items], "count": result.count}

    @staticmethod
    def get_unit(client_id: str, unit_id: str) -> MemoryUnitView:
        """读单条：不可见（forgotten/superseded）按 404 处置。"""
        api = _get_api()
        from jiuwen_memory.common.type_def import and_merge

        try:
            unit = _bridge(lambda: api.get(unit_id, _scope(client_id), security=_security(client_id)))
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        if unit.lifecycle.value in ("forgotten", "superseded"):
            raise NotFoundError(f"记忆单元 {unit_id} 不存在或已删除")
        return _view(unit)

    @staticmethod
    def update_unit(
        client_id: str,
        unit_id: str,
        content: str | None = None,
        tags: list[str] | None = None,
        t_invalid: str | None = None,
    ) -> MemoryUnitView:
        """更：SUPERSEDE 非破坏式版本链（新 id + supersedes 指旧版）；t_invalid 承载过期。"""
        if content is not None:
            if not content.strip():
                raise ValidationError("记忆内容不能为空")
            if len(content) > MAX_CONTENT_CHARS:
                raise ValidationError(f"记忆内容超长（>{MAX_CONTENT_CHARS} 字符），拒绝写入")
        api = _get_api()
        from jiuwen_memory.control import MemoryPatch, UpdateMode

        patch_kwargs: dict[str, Any] = {"mode": UpdateMode.SUPERSEDE}
        if content is not None:
            patch_kwargs["content"] = content
        if tags is not None:
            patch_kwargs["tags"] = list(tags)
        if t_invalid:
            import datetime as dt

            try:
                when = dt.datetime.fromisoformat(t_invalid)
            except ValueError as e:
                raise ValidationError(f"t_invalid 非法 ISO 时间：{t_invalid}") from e
            patch_kwargs["t_invalid"] = when
        patch = MemoryPatch(**patch_kwargs)
        try:
            unit = _bridge(lambda: api.update(unit_id, _scope(client_id), patch, security=_security(client_id)))
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        return _view(unit)

    @staticmethod
    def delete_unit(client_id: str, unit_id: str) -> list[str]:
        """删：FORGET 软删（可审计可恢复），返回命中 id。"""
        api = _get_api()
        from jiuwen_memory.control import DeleteMode, DeleteSelector

        selector = DeleteSelector(unit_ids=[unit_id], scope=_scope(client_id), mode=DeleteMode.FORGET)
        try:
            return _bridge(lambda: api.delete(selector, security=_security(client_id)))
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e

    @staticmethod
    def search(client_id: str, query: str, top_k: int = 10) -> dict[str, Any]:
        """检索：索引侧已排除 forgotten/superseded（delete 时索引软移除）。"""
        api = _get_api()
        from jiuwen_memory.api import Context

        try:
            result = _bridge(
                lambda: api.search(
                    query,
                    Context(scope=_scope(client_id)),
                    security=_security(client_id),
                    top_k=top_k,
                )
            )
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        return {
            "items": [
                {
                    "unit_id": item.unit_id,
                    "content": item.content,
                    "score": item.score,
                }
                for item in result.items
            ],
            "errors": [str(err) for err in getattr(result, "errors", [])],
        }

    @staticmethod
    def usable_memories(client_id: str, top_k: int = 8) -> list[dict[str, Any]]:
        """任务消费视图（FEAT-20261026-46 S8，R31 §5.1；R32 §3.2 白名单收紧）。

        返回当前对任务可用的记忆：可见（active）、未过期（t_invalid 空/未来）、
        同意状态为 granted。R32/MEMORY-CONSENT-WHITELIST：正向白名单——
        空/unknown/pending/withdrawn/deleted 一律不进入任务上下文（旧实现
        "空 consent 放行"属默认放行，已废弃）。每条含 content + 来源/同意/
        敏感元数据引用——工具结果与最终建议可核对来源。过滤在本层执行
        （内核无 consent 语义）；跨客户隔离由 scope 天然保证。
        """
        import datetime as dt

        items = MemoryService.list_units(client_id, offset=0, limit=200)["items"]
        now = dt.datetime.now(dt.timezone.utc)
        out: list[dict[str, Any]] = []
        for u in items:
            if u.t_invalid:
                try:
                    exp = dt.datetime.fromisoformat(u.t_invalid)
                    if exp.tzinfo is None:
                        exp = exp.replace(tzinfo=dt.timezone.utc)
                    if exp <= now:
                        continue
                except ValueError:
                    pass
            # R32 §3.2 正向白名单：仅 consent == "granted" 消费；
            # 空/未知/其他状态（pending/withdrawn/deleted/…）一律排除。
            if (u.consent or "") != "granted":
                continue
            out.append(
                {
                    "unit_id": u.id,
                    "content": u.content,
                    "source": u.source or "unattributed",
                    "consent": u.consent,
                    "sensitivity": u.sensitivity or "normal",
                }
            )
            if len(out) >= top_k:
                break
        return out

    # -- 治理面（ROOT：inspect 可见 FORGOTTEN + audit 审计链） ---------------- #

    @staticmethod
    def inspect_units(client_id: str, unit_ids: list[str]) -> list[MemoryUnitView]:
        """治理视图：软删单元仍可见（lifecycle=forgotten），可审计可恢复的证据出口。"""
        api = _get_api()
        try:
            units = _bridge(lambda: api.inspect(unit_ids, _scope(client_id), security=_root_security()))
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        return [_view(u) for u in units]

    @staticmethod
    def audit_events(action: str = "", limit: int = 100) -> list[dict[str, Any]]:
        """审计链查询（ROOT 通道）：删除/更新等操作全留痕。"""
        api = _get_api()
        filters: dict[str, str] = {}
        if action:
            filters["action"] = action
        try:
            events = _bridge(lambda: api.audit(filters, security=_root_security(), limit=limit))
        except Exception as e:  # noqa: BLE001
            raise _map_error(e) from e
        return [
            {
                "id": e.id,
                "action": e.action,
                "actor": f"{e.actor.org}/{e.actor.user}" if e.actor else "",
                "target_id": e.target_id,
                "decision": e.decision,
                "layer": e.layer,
                "occurred_at": e.occurred_at.isoformat() if e.occurred_at else "",
            }
            for e in events
        ]


service = MemoryService()
