"""Agent Memory 适配（agent-memory mem2.0）：隔离、持久、可失效。

- 真实使用 jiuwen_memory（JiuwenMemory==0.2.0，来源 mem2.0 分支，见 ADR-0001）。
- 记忆按 org/space/user/agent/session 及 customer/purpose/recipient 隔离。
- 默认 shadow：写成功不宣称主读上线。业务按政策安全降级，不掩盖权威事务失败。
"""

from __future__ import annotations

import asyncio
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

from sqlalchemy.orm import Session

from app.config import get_settings
from app.core.clock import to_utc
from app.core.ids import new_id
from app.db import models as m
from app.domain.enums import MemoryMode

try:  # pragma: no cover - 依赖存在性验真
    from jiuwen_memory.api import assemble
    from jiuwen_memory.common.security.authentication.authentication_impl.dev_authenticator import DevAuthenticator
    from jiuwen_memory.common.security.request_context import new_request_context
    from jiuwen_memory.common.security.types import Credentials, Surface
    from jiuwen_memory.common.type_def import Context, Scope

    _SDK_AVAILABLE = True
except ImportError:  # pragma:no cover -兼容 PyPI 0.2.0 wheel 的旧布局（前过渡期）
    from jiuwen_memory.api import assemble  # noqa: F811
    from jiuwen_memory.common.security.authentication_impl.dev_authenticator import DevAuthenticator
    from jiuwen_memory.common.security.request_context import new_request_context
    from jiuwen_memory.common.security.types import Credentials, Surface
    from jiuwen_memory.common.type_def import Context, Scope

    _SDK_AVAILABLE = True
except Exception:  # pragma: no cover
    _SDK_AVAILABLE = False


def _persistent_config(settings) -> dict | None:
    """按配置生成持久装配 config：真实持久库与审计路径可配置）。

    - kv_store.default 经 SQLiteKVStore 落盘（assemble(kv=...) 真源注入）。
    - audit.default 落盘独立 SQLite（默认 :memory: 不跨进程）。
    - 未配置任一持久路径时返回 None，保持默认进程内栈（行为不变）。
    """
    kv_path = settings.memory_kv_path
    audit_path = settings.memory_audit_path
    if not kv_path and not audit_path:
        return None
    config: dict = {}
    if kv_path:
        Path(kv_path).parent.mkdir(parents=True, exist_ok=True)
        config["kv_store"] = {"default": {"target": "sqlite", "params": {"db_path": kv_path}}}
    if audit_path:
        Path(audit_path).parent.mkdir(parents=True, exist_ok=True)
        config["audit"] = {"default": {"target": "sqlite", "params": {"db_path": audit_path}}}
    return config


@dataclass
class RecalledItem:
    unit_id: str
    content: str
    score: float | None = None


def _is_forgotten(unit) -> bool:
    """SDK delete 软删除后单元 lifecycle=FORGOTTEN，读路径过滤。"""
    lifecycle = getattr(unit, "lifecycle", None)
    if lifecycle is None:
        return False
    state = getattr(lifecycle, "value", lifecycle)
    return str(state).lower() == "forgotten"


# 分页遍历上限与页大小——SDK list 支持 offset/limit
# 分页；固定 limit=200 只能定位前 200 条已接受单元（第 201 条不可达）。
_PAGE_SIZE = 200
_MAX_PAGES = 50  # 防御上限：单 scope 最多遍历 10000 条，避免无界遍历


def _iter_scope_units(api, scope, security, run_sdk):
    """在当前授权 scope 内按 offset 分页遍历全部单元（生成器）。

    第 1/200/201 条已接受单元均可定位——不臆造 SDK 接口，
    使用 list(offset, limit) 真实分页；短页（返回条数 < limit）即终止。
    """
    offset = 0
    for _page in range(_MAX_PAGES):
        page = run_sdk(lambda off=offset: api.list(scope, security=security, offset=off, limit=_PAGE_SIZE))
        items = list(getattr(page, "items", []) or [])
        if not items:
            return
        yield from items
        if len(items) < _PAGE_SIZE:
            return
        offset += _PAGE_SIZE


class MemoryAdapter:
    """真实 SDK 适配层；禁止伪造接口/类名。"""

    def __init__(self, mode: str | None = None) -> None:
        settings = get_settings()
        self.mode = mode or settings.memory_mode
        self.org = settings.memory_org
        self._api = None
        self.degraded = False
        if _SDK_AVAILABLE and self.mode != MemoryMode.DISABLED.value:
            try:
                config = _persistent_config(settings)
                self._api = assemble(config=config) if config else assemble()
            except Exception:
                self.degraded = True
                self._api = None
        elif not _SDK_AVAILABLE:
            self.degraded = True

    # --- 真实 SDK 调用 ---------------------------------------------------- #
    @staticmethod
    def _run_sdk(fn):
        """SDK 同步入口内部经 asyncio.run 执行协程：在已运行的事件循环内
        直接调用会嵌套 asyncio.run 抛 RuntimeError。
        检测到运行中的 loop 时经线程桥接执行，无 loop 时原样同步调用。
        """
        try:
            asyncio.get_running_loop()
        except RuntimeError:
            return fn()
        with ThreadPoolExecutor(max_workers=1) as pool:
            return pool.submit(fn).result()

    def _scope(
        self,
        *,
        user: str,
        customer_id: str,
        session_key: str,
        purpose: str = "",
        recipient: str = "",
        case_id: str = "",
    ):
        """scope 隔离：purpose/recipient/case 编码进 session 维度。

        SDK Scope 为固定五维（org/space/user/agent/session），无法新增字段；
        用途/接收方/案件作为会话键前缀参与物理隔离：同客户换用途或接收方
        召回不到原记忆。agent 维保持客户隔离不变。
        """
        # InMemory 默认栈要求 space == ''；customer 进 agent 维做细粒度隔离。
        # 空维度保留维度名占位（/D-MEMORY-SCOPE）：
        # recipient=partyA,case='' 与 recipient='',case=partyA 不得产生相同 session 串。
        session = f"purpose={purpose}:recipient={recipient}:case={case_id}:session={session_key}"
        return Scope(org=self.org, space="", user=user, agent=f"cust:{customer_id}", session=session)

    def _security(self, scope):
        # 新版 SDK 要求认证 actor 单主体（user 与 agent 恰好一个非空，
        # validate_actor_form）。资源 scope 照旧由业务参数完整表达（org/space/user/
        # agent/session 五维）；认证 actor 只取执行者身份（org+user），授权经
        # scope_covers 以 user 为主维覆盖 agent/session 子 scope（owner 路径）。
        actor = Scope(org=self.org, user=scope.user)
        return new_request_context(DevAuthenticator(actor=actor).authenticate(Credentials()), surface=Surface.SDK)

    def remember(
        self,
        *,
        user: str,
        customer_id: str,
        session_key: str,
        content: str,
        tags: list[str] | None = None,
        purpose: str = "",
        recipient: str = "",
        case_id: str = "",
    ) -> str | None:
        if self._api is None:
            self.degraded = True
            return None
        scope = self._scope(
            user=user,
            customer_id=customer_id,
            session_key=session_key,
            purpose=purpose,
            recipient=recipient,
            case_id=case_id,
        )
        units = self._run_sdk(lambda: self._api.add(content, scope, security=self._security(scope), tags=tags or []))
        return units[0].id if units else None

    def find_unit(
        self,
        *,
        user: str,
        customer_id: str,
        session_key: str,
        unit_id: str,
        purpose: str = "",
        recipient: str = "",
        case_id: str = "",
    ):
        """按当前授权 scope 查找记忆单元（quote-to-assertion 来源核验）。

        写回前必须确认 SDK 单元真实存在于当前
        授权 scope（user/customer/purpose/recipient/case 同维隔离），不凭
        调用方提供的 unit_id 字符串直接采信。找不到返回 None。

        SDK delete 为软删除（单元标记 forgotten
        非物理删除），list 仍会返回 forgotten 单元——读路径必须过滤
        lifecycle=FORGOTTEN，forget 后（含新实例/新进程）不可召回。
        """
        if self._api is None:
            return None
        scope = self._scope(
            user=user,
            customer_id=customer_id,
            session_key=session_key,
            purpose=purpose,
            recipient=recipient,
            case_id=case_id,
        )
        # 分页遍历（第 201+ 条可定位），非固定 limit=200
        for unit in _iter_scope_units(self._api, scope, self._security(scope), self._run_sdk):
            if getattr(unit, "id", "") == unit_id:
                if _is_forgotten(unit):
                    return None
                return unit
        return None

    def recall(
        self,
        *,
        user: str,
        customer_id: str,
        session_key: str,
        query: str,
        top_k: int = 5,
        purpose: str = "",
        recipient: str = "",
        case_id: str = "",
    ) -> list[RecalledItem]:
        if self._api is None:
            self.degraded = True
            return []
        scope = self._scope(
            user=user,
            customer_id=customer_id,
            session_key=session_key,
            purpose=purpose,
            recipient=recipient,
            case_id=case_id,
        )
        result = self._run_sdk(
            lambda: self._api.search(query, Context(scope), security=self._security(scope), top_k=top_k)
        )
        items = [
            RecalledItem(
                unit_id=getattr(item, "unit_id", ""),
                content=getattr(item, "content", ""),
                score=getattr(item, "score", None),
            )
            for item in result.items
        ]
        if items:
            return items
        # 持久后端跨进程恢复：热倒排索引随进程消失，search 空结果时经 list（KV 真源
        # 权限鉴权）回退，按查询关键词在 scope 内匹配（重启后按权限恢复）。
        return self._recall_from_source(scope, query=query, top_k=top_k)

    def _recall_from_source(self, scope, *, query: str, top_k: int) -> list[RecalledItem]:
        if self._api is None:
            return []
        try:
            # 分页遍历（第 201+ 条可召回），非固定 limit=200
            keywords = [k for k in query.split() if k.strip()] or [query]
            hits: list[RecalledItem] = []
            for unit in _iter_scope_units(self._api, scope, self._security(scope), self._run_sdk):
                if _is_forgotten(unit):  # forget 软删除单元不召回
                    continue
                content = getattr(unit, "content", "")
                if any(k in content for k in keywords):
                    hits.append(RecalledItem(unit_id=getattr(unit, "id", ""), content=content))
                    if len(hits) >= top_k:
                        break
            return hits
        except Exception:
            return []

    def forget(
        self,
        *,
        user: str,
        customer_id: str,
        session_key: str,
        unit_id: str,
        purpose: str = "",
        recipient: str = "",
        case_id: str = "",
    ) -> bool:
        if self._api is None:
            return False
        scope = self._scope(
            user=user,
            customer_id=customer_id,
            session_key=session_key,
            purpose=purpose,
            recipient=recipient,
            case_id=case_id,
        )
        try:
            # DeleteSelector 真实位置在
            # jiuwen_memory.api.memory_api（旧路径 common.type_def 不存在，
            # ImportError 被吞导致 forget 恒 False）。selector.scope 必须
            # 传调用方 scope——SDK 按 selector.scope 鉴权 DELETE，缺省
            # scope=None 时引擎全匹配（user='*'），范围外调用方也能删
            # 任意单元。删除后单元标记 forgotten（软删除），读路径过滤
            # lifecycle=FORGOTTEN 后不可召回。
            #
            # 按实际删除结果返回——
            # 1) 删除前先经 list 核验当前授权 scope 内单元状态：不存在或
            #    已 forgotten（重复删除幂等 no-op）直接返回 False，不
            #    调 SDK delete；
            # 2) SDK delete() 返回实际命中 unit id 列表（未命中 → []）：
            #    不存在 id / 范围外（错误 user/错误 customer）返回 False。
            from jiuwen_memory.api.memory_api import DeleteSelector

            # 删除前核验经分页遍历（第 201+ 条已接受单元可
            # 定位/可遗忘），非固定 limit=200
            raw = next(
                (
                    u
                    for u in _iter_scope_units(self._api, scope, self._security(scope), self._run_sdk)
                    if getattr(u, "id", "") == unit_id
                ),
                None,
            )
            if raw is None or _is_forgotten(raw):
                # 单元不存在于当前授权 scope，或已 forgotten（重复删除）
                return False
            deleted = self._run_sdk(
                lambda: self._api.delete(
                    DeleteSelector(unit_ids=[unit_id], scope=scope), security=self._security(scope)
                )
            )
            # SDK 0.2.0 返回 list[str]（命中单元 id）；防御 None/其他形状
            deleted_ids: list[str] = list(deleted or [])
            return unit_id in deleted_ids
        except Exception:
            return False


def record_memory_ref(
    session: Session,
    *,
    adapter: MemoryAdapter,
    unit_id: str,
    customer_id: str,
    user: str,
    purpose: str,
    recipient: str,
    now: datetime,
    retention_until: datetime | None = None,
    state_version_ref: str = "",
    session_key: str = "",
    case_id: str = "",
) -> m.MemoryRef:
    """记忆引用审计：state_version_ref 绑定写入时的输入 revision，可失效。

    scope 保存**原始完整五维授权上下文**（含
    session_key/case），遗忘时用原始 scope 精确定位（retention 不再写死
    session_key="retention"——错误 scope 定位不到单元，forget 恒失败）。
    case_id 独立于 scope.session 保留（SDK session 维由 purpose/recipient/
    case/session_key 四段编码，遗忘时需全部原始值重建）。
    """
    ref = m.MemoryRef(
        id=new_id("mref"),
        scope={
            "org": adapter.org,
            "user": user,
            "agent": f"cust:{customer_id}",
            "session_key": session_key or purpose,
            "case_id": case_id,
        },
        unit_id=unit_id,
        customer_id=customer_id,
        purpose=purpose,
        recipient=recipient,
        state_version_ref=state_version_ref,
        mode=adapter.mode,
        retention_until=to_utc(retention_until) if retention_until else None,
        created_at=to_utc(now),
    )
    session.add(ref)
    return ref


def memory_status(adapter: MemoryAdapter) -> dict:
    return {
        "mode": adapter.mode,
        "sdk_available": _SDK_AVAILABLE,
        "degraded": adapter.degraded,
        "note": "shadow 模式写成功不代表主读上线" if adapter.mode == MemoryMode.SHADOW.value else "",
    }
