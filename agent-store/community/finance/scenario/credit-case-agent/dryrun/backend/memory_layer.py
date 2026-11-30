# -*- coding: utf-8 -*-
"""G06：JiuwenMemory 应用级集成 —— 案件隔离语义记忆层。

按项目决定 D1/D3 封装：
- 进程内 assemble（in_memory 引擎要求 scope.space == ''），permission 允许全部动词
- 案件隔离：session = 'case-{caseId}'（同案召回命中，他案 session 隔离）
- 对外同步接口：内核同步 add/search 即 asyncio.run 桥接；R38/A 起
  本层入口（save/recall/register）内置 _run_sync 边界桥——检测到
  运行中事件循环自动转独立线程池执行，调用方无需再包线程边界
  （agent.py to_thread / skills._MEM_POOL 为冗余防御，均兼容）
- 语义记忆只是召回层：SQLite 仍是权威状态源；memory 一切失败静默降级
  （log 后继续，不阻断调查）
- 跨案召回：session 隔离使"空 session"检索不命中任何案件会话（探针验证），
  因此遍历本层登记过的案件会话逐案检索，结果携带 caseId 标记，
  不把别案结论当本案事实（调用方须按 caseId 区分呈现）

R37/MEMORY-AUTHORITY-REBUILD（REQ-0019@r4/REQ-0039/§26.5/PARITY-04/06）：
in_memory 引擎进程内，重启即失 → 本层新增 SQLite 权威源镜像与冷启动重建：
- case_memories 表（业务库同文件，与权威对象同库同事务域，不建第二数据库）；
- save 成功后同步镜像写（镜像失败静默降级，与业务提交状态分开留痕）；
- 冷进程（_known_cases 未见的 (workspace, caseId)）经 agent.run 入口或
  recall 惰性触发 rebuild_from_authority：从镜像表逐条 add 回 SDK 召回层，
  同 (workspace, caseId, content hash) 幂等去重，逐字重放不升级事实
  （pending 不变 verified）；audit memory.rebuilt 留痕。
不引入生产向量库/分布式事务（§26.5.3 维持范围边界）。

R39（沿 R37/MEMORY-AUTHORITY-REBUILD 续修）：逐条重放失败的完整性反馈——
单条 api.add 失败记入 _replay_failed pending 域（不再吞成"完成"）；部分
失败（B 成功 A 失败）不登记 _known_cases（"已开始恢复"≠"全部应恢复项
已完成"），register/recall 惰性双入口在 pending 清空前不短路，失败条
经后续正常入口重试（已成功条按 _replayed 幂等不膨胀）。不引入后台
重试平台/持久重试状态表/无限自动重试（R39 §4.1 最小目标）。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import sqlite3
import threading
from concurrent.futures import ThreadPoolExecutor
from typing import Any, Dict, List, Optional

from jiuwen_memory.api import (
    Context,
    DisclosureLevel,
    MemoryAPI,
    Modality,
    Scope,
    assemble,
    legacy_request_context,
)

logger = logging.getLogger(__name__)

_api: Optional[MemoryAPI] = None
_api_failed = False
# 已写入过记忆的案件（跨案遍历召回用；重建后与镜像表对齐）
_known_cases: set = set()

# R38/A：memory 层同步边界——SDK 同步接口（add/search 内部
# asyncio.run 桥接，见 jiuwen_memory/api/memory_api_impl/write_ops.py:71）
# 不能在运行中事件循环线程执行；本层入口（register_case/
# recall_case_memory/recall_cross_case）调用方若未走线程池边界
# （如 agent 事件循环线程直接同步调用），在此自动转独立线程执行。
# 与 skills._MEM_POOL 同一边界原则，但内置为兜底，任何入口遗漏都兜住。
_BRIDGE_POOL = ThreadPoolExecutor(max_workers=2, thread_name_prefix="membridge")


def _in_event_loop() -> bool:
    """当前线程是否存在运行中事件循环（asyncio.run 桥接会抛边界错）。"""
    try:
        asyncio.get_running_loop()
        return True
    except RuntimeError:
        return False


def _run_sync(fn, *args, **kwargs):
    """同步边界桥：无运行循环直接执行；有则转独立线程池执行。"""
    if _in_event_loop():
        return _BRIDGE_POOL.submit(fn, *args, **kwargs).result(timeout=60)
    return fn(*args, **kwargs)

# R37：镜像表 DDL（幂等；业务库同文件自持，不动 StateStore SCHEMA_SQL）
# R38/B：去重域显式落库——唯一索引 (workspace, case_id, content_hash)，
# 同案重复被索引吸收，跨案同文各自成行（memory_id 三段身份与之对齐）。
_MEMORY_SCHEMA = """
CREATE TABLE IF NOT EXISTS case_memories (
    memory_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    workspace TEXT NOT NULL DEFAULT 'business',
    content TEXT NOT NULL,
    content_hash TEXT NOT NULL,
    tags TEXT NOT NULL DEFAULT '[]',
    version_ref TEXT,
    cycle_id TEXT,
    kind TEXT,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_case_memories_scope
    ON case_memories(workspace, case_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_case_memories_dedup
    ON case_memories(workspace, case_id, content_hash);
"""

# R37：默认镜像库路径（业务 state.db 同文件；无 StateStore 依赖，
# 由调用方 ensure_memory_schema(store) 显式接线）
DEFAULT_MIRROR_DB = ""


def _mirror_db_path(store=None, workspace: str = "business") -> Optional[str]:
    """镜像库文件 = 各空间业务库自身（权威对象同库，不建第二数据库）。

    优先取传入 store 的 db_path（运行时唯一正确来源——两空间各自
    StateStore 各自库文件，REQ-0039.2 隔离在库级天然成立）；store 缺席
    （纯进程内测试/旧调用）按 workspace 回退 env：presentation →
    DEMO_STATE_DB，business → STATE_DB。均未配置返回 None（镜像与重建
    静默跳过，召回层降级不阻断调查）。
    """
    if store is not None:
        try:
            return str(store.db_path)
        except Exception:  # noqa: BLE001
            pass
    import os
    if workspace and workspace != "business":
        return os.environ.get("DEMO_STATE_DB") or None
    return os.environ.get("STATE_DB") or None


def ensure_memory_schema(store=None, workspace: str = "business") -> bool:
    """R37：幂等建镜像表（优先复用传入 store 的连接；否则按
    _mirror_db_path 自建）。失败返回 False（静默降级）。
    """
    path = _mirror_db_path(store, workspace)
    if not path:
        return False
    try:
        if store is not None:
            conn = store.connection()
            conn.executescript(_MEMORY_SCHEMA)
            conn.commit()
            return True
    except Exception as e:  # noqa: BLE001
        logger.warning("ensure_memory_schema(store) failed: %s", e)
        return False
    try:
        conn = sqlite3.connect(path, timeout=30)
        conn.executescript(_MEMORY_SCHEMA)
        conn.commit()
        conn.close()
        return True
    except Exception as e:  # noqa: BLE001
        logger.warning("ensure_memory_schema failed: %s", e)
        return False


def _content_hash(content: str) -> str:
    return hashlib.sha256((content or "").encode("utf-8")).hexdigest()[:16]


def _get_api() -> Optional[MemoryAPI]:
    """惰性装配进程内 JiuwenMemory（in_memory 引擎）。装配失败则永久降级 no-op。"""
    global _api, _api_failed
    if _api is not None:
        return _api
    if _api_failed:
        return None
    try:
        _api = assemble(config={"permission": {"default": {"target": "allow_all"}}})
    except Exception as e:  # noqa: BLE001
        _api_failed = True
        logger.warning("JiuwenMemory assemble failed: %s; memory degraded to no-op", e)
        return None
    return _api


def _scope(case_id: str, workspace: str = "business") -> Scope:
    """Memory scope（REQ-0039.2）：session 带工作空间前缀，两空间同 caseId
    记忆互不可见；business 兼容旧 session 格式（读旧案仍命中旧写入）。"""
    if workspace and workspace != "business":
        session = f"{workspace}-case-{case_id}"
    else:
        session = f"case-{case_id}"
    return Scope(space="", org="csi", user="loanagent",
                 agent="case-agent", session=session)


def register_case(case_id: str, workspace: str = "business",
                  store=None) -> None:
    """登记案件（供跨案召回遍历；未写过记忆的案件本无可召回内容）。

    按 (workspace, caseId) 登记：跨案召回也只在同空间内遍历（REQ-0039.2）。
    R37：登记未见过的冷案时从权威镜像源重建该案记忆（冷进程恢复——
    in_memory 引擎重启即失，旧经验从 case_memories 重放回召回层）。
    R38/A：重建**成功才登记**（原实现先登记后重建，失败后 recall 惰性
    重建因已登记跳过，首次失败不能由兜底通道挽回）——镜像**读取失败**
    （RebuildReadError）不进 _known_cases，同进程 recall 惰性重建/下次
    run 入口仍可重试；空镜像（replayed=0 且镜像读取成功）属"该案无
    旧内容"照常登记。重建失败静默降级（log 后继续，不阻断调查）。
    """
    # R38/A：SDK 同步 add 经 asyncio.run 桥接——运行中事件循环线程内
    # 直接调用必抛边界错（R38 原反例根因）；经 _run_sync 边界桥自动
    # 转独立线程执行，agent.run 的 to_thread 接线与直接同步调用均安全。
    _run_sync(_register_case_sync, case_id, workspace, store)


def _register_case_sync(case_id: str, workspace: str = "business",
                        store=None) -> None:
    key = (workspace, case_id)
    if key in _known_cases:
        return
    # store 缺席时按 workspace env 回退镜像路径（与 _maybe_lazy_rebuild
    # 同源）；路径未配置 = 无镜像（空）照常登记，路径坏 = 读失败可重试。
    try:
        rebuild_from_authority(store, workspace, case_id)
    except Exception as e:  # noqa: BLE001
        # R38/A：重建失败（镜像读失败 RebuildReadError 或内部错误）保留
        # 可重试状态——不标记完成（不登记），log 后继续，不阻断调查；
        # register 调用方不感知（静默降级），recall 惰性重建/下次入口
        # 仍会重试。空镜像（0 条且读取成功）不在此路径，照常登记。
        logger.warning("cold rebuild on register failed (case=%s): %s",
                       case_id, e)
        return
    # R39：部分失败不登记——单条 add 失败（B 成功 A 失败）时该案
    # "已开始恢复"≠"全部应恢复项已完成"，不进 _known_cases（不吞成
    # 完成；不进跨案遍历域）。pending 条目保留可重试：下次 register
    # 入口（本函数 key 未登记不短路）与 recall 惰性入口都会再跑
    # rebuild 重试失败条（成功条按 _replayed 幂等跳过）。空镜像/
    # 全部成功/读失败三条路径行为零改动。
    if _replay_pending(workspace, case_id):
        return
    _known_cases.add(key)


class RebuildReadError(Exception):
    """镜像读取失败（rebuild 前置读库错误）——与"空镜像"区分。"""


def _mirror_insert(case_id: str, content: str, tags: List[str],
                   workspace: str, store=None) -> bool:
    """R37：save 成功后镜像写 case_memories（幂等按 content hash 去重）。

    镜像失败静默降级返回 False——召回层定位不变，业务提交状态
    不受影响（audit 留痕由调用方处理）。无镜像库路径时跳过。
    """
    path = _mirror_db_path(store, workspace)
    if not path:
        return False
    try:
        ensure_memory_schema(store, workspace)
        conn = sqlite3.connect(path, timeout=30)
        h = _content_hash(content)
        # R38/B：持久身份三段（workspace + case_id + content hash）——
        # 原仅 workspace 前缀 + hash，同空间双案同文本主键冲突被
        # INSERT OR IGNORE 静默吞掉（后案漏持久化）。三段身份与
        # idx_case_memories_dedup 唯一约束 (workspace, case_id, hash)
        # 对齐：同案重复被去重、跨案同文各自成行。
        conn.execute(
            "INSERT OR IGNORE INTO case_memories"
            " (memory_id, case_id, workspace, content, content_hash, tags,"
            "  version_ref, cycle_id, kind, created_at)"
            " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (f"mem-{workspace}-{case_id}-{h}", case_id, workspace, content, h,
             json.dumps(list(tags or []), ensure_ascii=False),
             next((t for t in (tags or []) if str(t).startswith("version:")), None),
             next((t for t in (tags or []) if str(t).startswith("cycle:")), None),
             next((t for t in (tags or []) if str(t).startswith("kind:")), None),
             now_iso()))
        conn.commit()
        conn.close()
        return True
    except Exception as e:  # noqa: BLE001
        logger.warning("memory mirror write failed (case=%s): %s", case_id, e)
        return False


def rebuild_from_authority(store, workspace: str, case_id: str) -> int:
    """R37：从镜像表逐条重放回 SDK 召回层（幂等，逐字不升级事实）。

    返回重放条数（0 = 镜像无该案记录或降级）。同 (workspace, case_id,
    content hash) 已写入过则跳过（重复重建不膨胀）。pending 文本逐字
    重放——重建不参与任何状态迁移，verified/pending 以权威库为准。
    R38/A：镜像**读取失败**抛 RebuildReadError（不再吞异常 return 0）
    ——调用方（register_case/_maybe_lazy_rebuild）据此区分"读失败可
    重试"与"空镜像（0 条正常）"，不再把读失败误当空镜像登记。
    MONEY-FACT-r1：逐条重放前经 money_facts.validate_text 校验；非
    VERIFIED 条不 api.add、不记 _mark_replayed、不计数，写
    memory.rebuild_blocked_amount 审计后继续处理其他行（合法行照常
    幂等重放）。
    """
    api = _get_api()
    if api is None:
        return 0
    path = _mirror_db_path(store, workspace)
    if not path:
        return 0
    try:
        ensure_memory_schema(store, workspace)
        conn = sqlite3.connect(path, timeout=30)
        rows = conn.execute(
            "SELECT memory_id, content, content_hash, tags, version_ref,"
            " cycle_id, kind, created_at FROM case_memories"
            " WHERE workspace=? AND case_id=? ORDER BY created_at",
            (workspace, case_id)).fetchall()
        conn.close()
    except Exception as e:  # noqa: BLE001
        logger.warning("rebuild read mirror failed (case=%s): %s", case_id, e)
        raise RebuildReadError(str(e)) from e
    scope = _scope(case_id, workspace)
    replayed = 0
    # MONEY-FACT-r1：重放前用当前权威金额事实校验镜像文本——校验不通过的
    # 历史自由文本不得重新灌入活动召回层（已确认错误金额不能复活）。
    import money_facts
    for (mid, content, h, tags_json, version_ref, cycle_id, kind, created) in rows:
        if h in _replayed_hashes(workspace, case_id):
            continue
        try:
            report = money_facts.validate_text((store, case_id), content)
        except Exception as e:  # noqa: BLE001
            report = {"status": money_facts.ERROR, "issues": [],
                      "error": f"金额校验执行异常：{str(e)[:160]}"}
        if report.get("status") != money_facts.VERIFIED:
            # 失败关闭：不 api.add（不复活旧错值）、不标 _mark_replayed
            # （保留可审计/后续处理）、不计入 replayed；其余合法行照常重放。
            logger.warning("rebuild blocked by amount gate (case=%s mid=%s"
                           " status=%s)", case_id, mid, report.get("status"))
            if store is not None:
                try:
                    store.audit(case_id, "memory.rebuild_blocked_amount", payload={
                        "workspace": workspace, "caseId": case_id,
                        "memoryId": mid, "status": report.get("status"),
                        "reason": money_facts.summarize_issues(report),
                        "contentPreview": (content or "")[:120], "hash": h})
                except Exception as e:  # noqa: BLE001
                    logger.warning("memory.rebuild_blocked_amount audit failed: %s", e)
            continue
        try:
            tags = json.loads(tags_json or "[]")
        except Exception:  # noqa: BLE001
            tags = []
        try:
            api.add(
                content, scope, Modality.TEXT,
                security=legacy_request_context(scope),
                tags=tags,
                user_metadata={"caseId": case_id, "workspace": workspace,
                               "memoryId": mid, "rebuilt": True})
            _mark_replayed(workspace, case_id, h)
            replayed += 1
        except Exception as e:  # noqa: BLE001
            logger.warning("rebuild add failed (case=%s mid=%s): %s",
                           case_id, mid, e)
            # R39：失败记入 pending 域（不吞成"完成"）——调用方据
            # _replay_pending 判定"应恢复未全恢复"，不登记完成；
            # 后续正常入口（register/recall 惰性）重试该条，已成功
            # 条按 _replayed 幂等 continue 不膨胀。
            with _replayed_lock:
                _replay_failed.add((workspace, case_id, h))
    if replayed and store is not None:
        try:
            store.audit(case_id, "memory.rebuilt", payload={
                "workspace": workspace, "caseId": case_id,
                "rebuilt": replayed, "source": "case_memories"})
        except Exception as e:  # noqa: BLE001
            logger.warning("memory.rebuilt audit failed: %s", e)
    return replayed


# R37：已重放 hash 集合（进程内幂等记账；(workspace, case) 域）
_replayed: set = set()
# R39：重放失败域（pending）——单条 api.add 失败且尚未成功进入 SDK 召回层
# 的 (workspace, case_id, content_hash) 三元组；与 _replayed 同域同锁。
# 语义="该案应恢复但未全部恢复"（区分"已开始恢复"与"全部完成"）：
# 部分失败不登记 _known_cases（保留双入口可重试）；成功（_mark_replayed）
# 或同内容 save 成功时清除。跨进程天然可重试（进程内集合重启即空，
# 全量重放幂等由 _replayed 承担）。
_replay_failed: set = set()
_replayed_lock = threading.Lock()


def _replayed_hashes(workspace: str, case_id: str) -> set:
    with _replayed_lock:
        return {h for (w, c, h) in _replayed
                if w == workspace and c == case_id}


def _replay_pending(workspace: str, case_id: str) -> bool:
    """R39：该案存在失败且未恢复的重放条目（应恢复未全恢复）。"""
    with _replayed_lock:
        return any(w == workspace and c == case_id
                   for (w, c, _h) in _replay_failed)


def _mark_replayed(workspace: str, case_id: str, content_hash: str) -> None:
    with _replayed_lock:
        _replayed.add((workspace, case_id, content_hash))
        # R39：成功即清除 pending（重试成功/同内容 save 成功都算恢复）
        _replay_failed.discard((workspace, case_id, content_hash))


def now_iso() -> str:
    """UTC ISO 时间戳（镜像表 created_at；与权威库 now_iso 口径一致）。"""
    from datetime import datetime, timezone
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def save_case_memory(case_id: str, content: str,
                     tags: Optional[List[str]] = None,
                     workspace: str = "business",
                     store=None) -> bool:
    """写入案件语义记忆。tags 建议含 cycleId / playbookId / kind。失败静默降级。

    R37：SDK 写成功后镜像写 case_memories（权威源持久化——重启后经
    rebuild_from_authority 恢复召回层）；镜像失败只 log，不影响本函数
    返回（SDK 召回本周期仍可用），audit 由调用方按需留痕
    （memory.mirrored / memory.mirror_failed 与业务提交状态分开）。
    R38/A：SDK add 经 _run_sync 边界桥（事件循环线程直接调用安全）。
    """
    api = _get_api()
    if api is None or not content:
        return False
    scope = _scope(case_id, workspace)
    try:
        units = _run_sync(
            api.add, content, scope, Modality.TEXT,
            security=legacy_request_context(scope),
            tags=list(tags or []),
            user_metadata={"caseId": case_id, "workspace": workspace})
        _known_cases.add((workspace, case_id))
        _mark_replayed(workspace, case_id, _content_hash(content))
        mirrored = _mirror_insert(case_id, content, list(tags or []),
                                  workspace, store)
        if store is not None:
            try:
                store.audit(case_id, "memory.mirrored" if mirrored
                            else "memory.mirror_failed", payload={
                                "workspace": workspace, "caseId": case_id,
                                "tags": list(tags or []),
                                "contentLen": len(content or "")})
            except Exception:  # noqa: BLE001
                pass
        return bool(units)
    except Exception as e:  # noqa: BLE001
        logger.warning("save_case_memory failed (case=%s): %s; ignored", case_id, e)
        return False


def _annotate_amount_flags(hits: List[Dict[str, Any]], store,
                           case_id: str) -> List[Dict[str, Any]]:
    """R42 缺口 B：召回项金额保真标注（追加更正，不改写原文）。

    对每条召回 hit 的 content 用**当前权威证据**（本案全周期 active
    证据数值锚点）做金额保真检查：存在量级缩小失配（文本 v×10/
    v×100 命中证据锚点且 v 不在池中）→ 附加
    supersededByEvidence=True + correctionNote（"该记忆文本中的金额
    与当前证据锚点量级不符（疑似缩写失真），引用前须按工具返回
    原值核对"）。原文照常返回（历史可追溯，不重写旧镜像/版本）。

    R43 记忆消费者收口：判定从 R41 全案单池 amount_fidelity_gate
    升级为 domain.amount_gate_memory_bound 字段语义绑定两段判定——
    召回文本无候选引用 ids，改用金额短语前后窗口语义词绑定带字段
    键路径的锚点子池（往来类/余额类）：同周期独立银行余额 6,100,000
    不再掩蔽关联往来 61,000,000 的 ×10 缩写关系（R43 §4.2 反例
    masked-memory-not-recalled-without-warning）；锚点复述豁免 +
    宽松路径全案池保持 R41 原行为（无掩蔽场景 4/4 语义等价，
    正确值/合法双字段零标注变化）。

    store 缺席/查询失败/无数值证据 → 不标注（fail-safe：标注层
    故障不阻断召回）。正确值内容零改动（只加字段不改原键）。

    MONEY-FACT-r1：非 VERIFIED 项追加 usableAsFact=False / active=False
    （MISMATCH 另留 supersededByEvidence=True），调用方据此把旧错值/
    未核验文本从"可用事实"通道隔离，但 content 保留供追溯。
    """
    if store is None:
        return hits
    try:
        # MONEY-FACT-r1：记忆召回按当前权威金额事实精确核对（任何非等值
        # 都标注，不再只识别 10/100 倍）；未核验金额显式标量，不冒充事实。
        import money_facts
        ctx = _MemCaseCtx(store, case_id)
        reports = [(h, money_facts.validate_text(ctx, h.get("content") or ""))
                   for h in hits]
        if not any(r["status"] != money_facts.VERIFIED for _h, r in reports):
            return hits
        out: List[Dict[str, Any]] = []
        for h, report in reports:
            status = report.get("status")
            if status == money_facts.VERIFIED:
                out.append(h)
                continue
            issues = report.get("issues") or []
            parts = []
            for m in issues[:3]:
                exp = (m.get("expected") or [{}])[0]
                exp_txt = (f"应为 {exp.get('label') or exp.get('metricKey')}"
                           f" {money_facts.format_money(money_facts.Decimal(exp['value']))}"
                           f"（{exp.get('evidenceId')}，{exp.get('value')}）"
                           ) if exp.get("value") else ""
                parts.append(f"{m.get('phrase') or ''} {exp_txt}"
                             f"{('（' + m.get('reason') + '）') if m.get('reason') else ''}")
            if status == money_facts.MISMATCH:
                # 保留 content 供追溯，但显式作废：不再是可用事实
                out.append({**h, "supersededByEvidence": True,
                            "active": False, "usableAsFact": False,
                            "amountVerification": money_facts.MISMATCH,
                            "correctionNote": "该记忆文本中的金额与当前证据锚点"
                            "量级不符（数值精确核对失败），引用前须按工具返回"
                            "原值核对：" + "；".join(parts)})
            else:
                # UNVERIFIED/ERROR：未核验，不能作为本案有效事实
                out.append({**h,
                            "active": False, "usableAsFact": False,
                            "amountVerification": status,
                            "correctionNote": "该记忆文本中的金额未能核验"
                            "（无权威字段或口径不支持），未核验，不能作为本案"
                            "有效事实，引用前须核对："
                            + "；".join(parts)})
        return out
    except Exception as e:  # noqa: BLE001
        logger.warning("amount annotate failed (case=%s): %s", case_id, e)
        # 失败关闭：标注本身不可用时不能把未核验召回项当可用事实返回
        return [{**h, "active": False, "usableAsFact": False,
                 "amountVerification": "ERROR",
                 "correctionNote": "金额核验未完成（标注层异常），不得作为本案"
                 "有效事实，引用前须按证据核对"}
                for h in hits]


class _MemCaseCtx:
    """召回标注层最小 ctx 适配（evidence_amount_pool 只用 store/case_id）。

    不构造完整 CaseContext（其要求 cycle/run/task 上下文且带写入
    副作用语义；读路径只要只读适配即可）。
    """

    def __init__(self, store, case_id: str):
        self.store = store
        self.case_id = case_id


def recall_case_memory(case_id: str, query: str,
                        limit: int = 10,
                        workspace: str = "business",
                        store=None) -> List[Dict[str, Any]]:
    """召回本案语义记忆（同案二轮可召回已验证事实/已证伪假设）。失败静默降级。

    R37：冷案（本进程未见写入且未重放过）召回前惰性从权威镜像源重建
    ——清缓存/重启后不调 memory_save 生成新样本即可召回旧标记。
    R38/A：经 _run_sync 边界桥——事件循环线程直接调用同样安全
    （SDK search 同为 asyncio.run 桥接，见 _BRIDGE_POOL 注释）。
    R42 缺口 B：召回结果经 _annotate_amount_flags 金额保真标注——
    旧错值 hit 携带 supersededByEvidence + correctionNote（追加更正，
    不再以"当前可用事实"身份进入模型上下文）；原文照常返回。
    MONEY-FACT-r1：标注同时给出 usableAsFact=False（未核验/已更正），
    上游 skills.skill_memory_recall 据此隔离到 supersededMemories。
    """
    api = _get_api()
    if api is None or not query:
        return []
    _run_sync(_maybe_lazy_rebuild, case_id, workspace, store)
    scope = _scope(case_id, workspace)
    try:
        result = _run_sync(
            api.search, query, Context(scope=scope),
            security=legacy_request_context(scope),
            top_k=max(1, limit), disclosure=DisclosureLevel.L2)
        hits = [
            {"content": item.content,
             "score": getattr(item, "score", None),
             "tags": getattr(item, "tags", None) or [],
             "caseId": (getattr(item, "user_metadata", None) or {}).get(
                 "caseId", case_id)}
            for item in result.items
        ]
        return _annotate_amount_flags(hits, store, case_id)
    except Exception as e:  # noqa: BLE001
        logger.warning("recall_case_memory failed (case=%s): %s; return empty",
                       case_id, e)
        return []


def _maybe_lazy_rebuild(case_id: str, workspace: str, store) -> None:
    """R37：冷案惰性重建——本进程既未写也未重放该案时，从镜像源恢复。

    与 register_case 入口重建互为兜底（双通道）；_replayed_hashes
    非空表示已重建过，不重复（幂等）。store 为 None 时无 audit 留痕
    但重建照做（镜像读不依赖 store）。
    R38/A：RebuildReadError 只 log 不标记（保持可重试）；重建成功后
    _known_cases 不登记（该键语义=已写入/已恢复，由 rebuild 幂等记账
    _replayed 承担），register 入口通道独立成立。
    R39：存在 pending 失败条目时**不跳过**——原守卫"任一 hash 已重放
    即跳过"在部分成功（B 重放成功 A 失败）后把失败条目的重试通道
    挡死（R39 反例根因之二）。改为"无 pending 才跳过"：全部成功/
    正常已重建案幂等跳过语义原样保留；部分失败案经本入口重试失败条
    （已成功条按 _replayed 幂等 continue 不膨胀）。
    """
    key = (workspace, case_id)
    if key in _known_cases:
        return
    if _replayed_hashes(workspace, case_id) and not _replay_pending(
            workspace, case_id):
        return
    try:
        rebuild_from_authority(store, workspace, case_id)
    except Exception as e:  # noqa: BLE001
        logger.warning("lazy rebuild failed (case=%s): %s", case_id, e)


def recall_cross_case(query: str, limit: int = 10,
                      exclude_case_id: Optional[str] = None,
                      workspace: str = "business",
                      store=None) -> List[Dict[str, Any]]:
    """跨案召回：遍历同空间已登记案件会话逐案检索，结果带 caseId 标记。

    他案记忆仅作参考线索（Playbook/经验复用），不得当作本案事实——
    返回项均显式携带 caseId，调用方按 caseId 区分呈现。
    跨空间不隐式读取（REQ-0039.2/REQ-0043.4）。
    R37：遍历目标案先惰性重建（冷进程跨案召回同样从权威源恢复）。
    R38/A：经 _run_sync 边界桥（同 recall_case_memory）。
    R42 缺口 B：跨案召回经 recall_case_memory 已逐案做金额标注
    （他案错值参考线索同样不得当本案事实，标注逻辑复用单案路径）。
    """
    api = _get_api()
    if api is None or not query:
        return []
    return _run_sync(_recall_cross_case_sync, query, limit, exclude_case_id,
                     workspace, store)


def _recall_cross_case_sync(query: str, limit: int = 10,
                            exclude_case_id: Optional[str] = None,
                            workspace: str = "business",
                            store=None) -> List[Dict[str, Any]]:
    merged: List[Dict[str, Any]] = []
    for (ws, cid) in list(_known_cases):
        if ws != workspace or cid == exclude_case_id:
            continue
        merged.extend(recall_case_memory(cid, query, limit=limit,
                                         workspace=workspace, store=store))
    merged.sort(key=lambda r: (r.get("score") or 0.0), reverse=True)
    return merged[:max(1, limit)]
