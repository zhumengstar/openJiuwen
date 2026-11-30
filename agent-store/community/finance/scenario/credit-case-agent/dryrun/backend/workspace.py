# -*- coding: utf-8 -*-
"""REQ-0038/0039（r3）：业务／演示学习双工作空间管理。

- business：既有 data/state.db，原地保留，零迁移；
- presentation：独立 data/demo_state.db，演示学习专用，由用户明确装载场景；
- 两空间各自持有 StateStore / CaseAgent / TaskWorker，同一条业务执行链；
- 进入／退出只切换观察与执行上下文：不重置、不复制事实、不调用模型；
- 切换前检查目标与当前空间的非终态任务，冲突返回 409（REQ-0039.5）；
- 演示全量／单案重置仅作用 presentation（REQ-0039.6，路由层强制）；
- 演示空间执行方式（demo/real）按需构造独立 CaseAgent，不影响业务空间
  引擎（REQ-0041）；real 未配置 LLM 凭据时不可选。
"""
from __future__ import annotations

import os
from pathlib import Path
from typing import Any, Dict, Optional

from state_store import StateStore, DEFAULT_DB_PATH

WORKSPACE_BUSINESS = "business"
WORKSPACE_PRESENTATION = "presentation"
WORKSPACES = (WORKSPACE_BUSINESS, WORKSPACE_PRESENTATION)

ACTIVE_TASK_STATUSES = ("queued", "running", "paused", "waiting")


def _business_db_path() -> Path:
    env = os.environ.get("STATE_DB", "")
    if env:
        return Path(env)
    return DEFAULT_DB_PATH


def _demo_db_path() -> Path:
    env = os.environ.get("DEMO_STATE_DB", "")
    if env:
        return Path(env)
    return DEFAULT_DB_PATH.parent / "demo_state.db"


class WorkspaceRuntime:
    """单空间运行时：store + agent（可按执行方式重建）+ worker。"""

    def __init__(self, workspace_id: str, db_path: Path,
                 execution_mode: str = "demo"):
        self.workspace_id = workspace_id
        self.db_path = db_path
        self.store = StateStore(db_path)
        # business 空间沿用进程级 AGENT_MODE（.env，重启生效）；
        # presentation 空间默认 demo（REQ-0041.2），可经 execution-mode 端点切换
        self.execution_mode = execution_mode
        self._agent = None
        self._agent_mode = None
        self.worker = None  # 由 WorkspaceManager 装配（需要 bus）

    @property
    def agent(self):
        if self._agent is None or self._agent_mode != self.execution_mode:
            from agent import CaseAgent
            self._agent = CaseAgent(self.store, self.execution_mode)
            self._agent_mode = self.execution_mode
            if self.worker is not None:
                self.worker.agent = self._agent
        return self._agent

    def set_execution_mode(self, mode: str) -> None:
        self.execution_mode = mode
        _ = self.agent  # 触发重建

    def active_tasks(self) -> list:
        """非终态任务（R13/B2）：queued/running/paused/waiting 统一集合判断。"""
        placeholders = ",".join("?" for _ in ACTIVE_TASK_STATUSES)
        return self.store.query(
            f"SELECT task_id, case_id, status, kind FROM tasks"
            f" WHERE status IN ({placeholders})"
            f" ORDER BY created_at", ACTIVE_TASK_STATUSES)

    def task_count(self) -> int:
        return self.store.query_one("SELECT COUNT(*) AS n FROM tasks")["n"]

    def has_versions(self) -> bool:
        return self.store.query_one(
            "SELECT COUNT(*) AS n FROM case_snapshots")["n"] > 0


class WorkspaceManager:
    """双空间管理器：app.py 全部业务路由经它取目标空间。"""

    def __init__(self, bus):
        self.bus = bus
        # business 执行方式来自进程级 AGENT_MODE（重启后端生效，不在线切换）
        _proc_mode = os.environ.get("AGENT_MODE", "demo")
        self.business = WorkspaceRuntime(WORKSPACE_BUSINESS, _business_db_path(),
                                         execution_mode=_proc_mode)
        # presentation 默认 demo（REQ-0041.2：不依赖真实 Key 即可学习）
        self.presentation = WorkspaceRuntime(WORKSPACE_PRESENTATION, _demo_db_path(),
                                             execution_mode="demo")
        self._active = WORKSPACE_BUSINESS  # 服务端当前激活空间（信息展示用）

    # -------------------------------------------------- 路由
    def resolve(self, workspace: Optional[str]) -> WorkspaceRuntime:
        """按请求头解析目标空间；缺省/非法回落 business（REQ-0038.1）。"""
        if workspace in (WORKSPACE_PRESENTATION, "presentation"):
            return self.presentation
        return self.business

    def get(self, workspace_id: str) -> Optional[WorkspaceRuntime]:
        return {WORKSPACE_BUSINESS: self.business,
                WORKSPACE_PRESENTATION: self.presentation}.get(workspace_id)

    @property
    def active(self) -> str:
        return self._active

    # -------------------------------------------------- 切换（REQ-0039.4/5）
    def switch(self, target: str) -> Dict[str, Any]:
        if target not in WORKSPACES:
            raise ValueError("target must be business|presentation")
        # 两侧空间都不得有非终态任务：保留原模式、任务与输入，不暗中取消
        for ws_id in WORKSPACES:
            rt = self.get(ws_id)
            tasks = rt.active_tasks()
            if tasks:
                raise WorkspaceConflict(
                    ws_id, tasks[0],
                    f"{ws_id} 空间存在非终态任务（{tasks[0]['case_id']} "
                    f"{tasks[0]['status']}），请先取消或等待完成后再切换")
        prev = self._active
        self._active = target
        return {"ok": True, "from": prev, "to": target}

    # -------------------------------------------------- 状态
    def status(self) -> Dict[str, Any]:
        def _ws_info(rt: WorkspaceRuntime) -> Dict[str, Any]:
            seeded = bool(rt.store.get_meta("seedVersion"))
            cases = rt.store.list_cases()
            return {
                "workspaceId": rt.workspace_id,
                "dbPath": str(rt.db_path),
                "seeded": seeded,
                "scenario": rt.store.get_meta("scenario", ""),
                "seedVersion": rt.store.get_meta("seedVersion", ""),
                "caseCount": len(cases),
                "executionMode": rt.execution_mode,
                "activeTaskCount": len(rt.active_tasks()),
                "taskCount": rt.task_count(),
                "hasVersions": rt.has_versions(),
                # R13/B3（REQ-0040）：三段教学进度按真实业务对象计算
                "guide": _teaching_progress(rt.store),
            }
        return {
            "active": self._active,
            "business": _ws_info(self.business),
            "presentation": _ws_info(self.presentation),
            "realConfigured": _real_configured(),
        }


class WorkspaceConflict(Exception):
    """切换冲突（REQ-0039.5）：409 + 冲突任务信息。"""

    def __init__(self, workspace_id: str, task: Dict[str, Any], message: str):
        super().__init__(message)
        self.workspace_id = workspace_id
        self.task = task


# ------------------------------------------------ R13/B3：三段教学真实进度投影

def _teaching_progress(store) -> Dict[str, Any]:
    """REQ-0040：三段教学按真实业务对象计算完成态（不做假完成）。

    ① 主案九步：主案（CS-2026-001）V>=3 且有定向周期、人工审批条件、
       放款执行、诉讼事件增量、贷后处置收口——对应九步故事完成链；
    ② 非主案对照：有资料案已评估（V>=1）、无资料案保留 unknown 因子、
       补材料案收到 auto_resumed 事件恢复调查；
    ③ Playbook 跨案复用：存在采用/拒绝记录（playbook_applications）。

    只看对象本身：只装种子、只建任务、任务失败或无关案件有版本
    均不足以判定对应段完成。
    """
    main = "CS-2026-001"

    # ① 主案九步
    main_case = store.get_case(main)
    main_done = False
    main_detail = "主案尚未开始九步主线（可装载九步故事场景）"
    if main_case:
        ver = int(main_case["current_version"] or 0)
        has_targeted = store.query_one(
            "SELECT 1 AS x FROM investigation_cycles WHERE case_id=?"
            " AND kind='targeted' LIMIT 1", (main,)) is not None
        has_incremental = store.query_one(
            "SELECT 1 AS x FROM investigation_cycles WHERE case_id=?"
            " AND kind='incremental' LIMIT 1", (main,)) is not None
        has_condition = store.query_one(
            "SELECT 1 AS x FROM approval_conditions WHERE case_id=? LIMIT 1",
            (main,)) is not None
        has_executed = store.query_one(
            "SELECT 1 AS x FROM disbursements WHERE case_id=?"
            " AND status='executed' LIMIT 1", (main,)) is not None
        has_lawsuit = store.query_one(
            "SELECT 1 AS x FROM external_events WHERE case_id=?"
            " AND type='lawsuit' LIMIT 1", (main,)) is not None
        pending_disp = store.query_one(
            "SELECT COUNT(*) AS n FROM post_loan_actions WHERE case_id=?"
            " AND status!='done'", (main,))["n"]
        has_disp = store.query_one(
            "SELECT COUNT(*) AS n FROM post_loan_actions WHERE case_id=?",
            (main,))["n"] > 0
        main_done = (ver >= 3 and has_targeted and has_incremental
                     and has_condition and has_executed and has_lawsuit
                     and has_disp and pending_disp == 0)
        if not main_done:
            missing = []
            if ver < 3:
                missing.append(f"主案版本 V{ver}/V3")
            if not has_targeted:
                missing.append("定向核实周期")
            if not has_incremental:
                missing.append("事件增量周期")
            if not has_condition:
                missing.append("人工审批条件")
            if not has_executed:
                missing.append("放款执行")
            if not has_lawsuit:
                missing.append("诉讼事件")
            if not (has_disp and pending_disp == 0):
                missing.append("贷后处置收口")
            main_detail = "九步主线未完成，缺：" + "、".join(missing)
        else:
            main_detail = f"主案九步完成（V{ver}，处置已收口）"

    # ② 非主案对照（无资料 unknown / 有资料评估 / 补资料恢复）
    # R37/CONTRAST-PROGRESS：区分"有资料评估样本"与"无资料样本"——
    # 有资料 = 非主案存在已评估因子行（level in high/medium/low，
    # 002/004 有资料故事 V1 满足）；005 无资料案 V1/V2 全 unknown 落版
    # 只满足 unknown 条件、不算"已评估"（仅 005 执行不点亮②段，
    # 004 有资料实际评估后才完成；重置对照案可回退）。
    with_data_evaluated = store.query_one(
        "SELECT c.case_id AS cid FROM risk_factors rf JOIN cases c"
        " ON c.case_id = rf.case_id WHERE c.case_id != ?"
        " AND rf.level IN ('high','medium','low') LIMIT 1",
        (main,)) is not None
    unknown_factor = store.query_one(
        "SELECT 1 AS x FROM risk_factors rf JOIN cases c"
        " ON c.case_id = rf.case_id WHERE c.case_id != ?"
        " AND rf.level='unknown' LIMIT 1", (main,)) is not None
    resumed = store.query_one(
        "SELECT 1 AS x FROM external_events WHERE route='auto_resumed'"
        " LIMIT 1") is not None
    contrast_done = with_data_evaluated and unknown_factor and resumed
    c_missing = []
    if not with_data_evaluated:
        c_missing.append("有资料案已实际评估（存在已评估因子）")
    if not unknown_factor:
        c_missing.append("无资料案保留未评估因子（unknown）")
    if not resumed:
        c_missing.append("补材料后恢复调查（auto_resumed 事件）")
    contrast_detail = "对照段完成" if contrast_done else (
        "非主案对照未完成，缺：" + "、".join(c_missing))

    # ③ Playbook 跨案复用
    n_apps = store.query_one(
        "SELECT COUNT(*) AS n FROM playbook_applications")["n"]
    n_distilled = store.query_one(
        "SELECT COUNT(*) AS n FROM playbooks WHERE origin='case_distilled'")["n"]
    playbook_done = n_apps > 0
    playbook_detail = (f"已有 {n_apps} 条采用/拒绝记录" if playbook_done
                       else "尚无 Playbook 采用/拒绝记录（沉淀"
                            f" {n_distilled} 个）")

    return {
        "mainNineSteps": {"done": main_done, "detail": main_detail},
        "caseContrast": {"done": contrast_done, "detail": contrast_detail},
        "playbookReuse": {"done": playbook_done, "detail": playbook_detail},
    }


def _real_configured() -> bool:
    """real 执行方式可用性：LLM 端点与密钥已配置（不验证连通、不发起调用）。"""
    conf = os.environ.get("AGENT_MODEL_CONF", "")
    if conf and conf.count("|") == 2:
        return all(p.strip() for p in conf.split("|"))
    return bool(os.environ.get("LLM_API_BASE", "")
                and os.environ.get("LLM_API_KEY", ""))
