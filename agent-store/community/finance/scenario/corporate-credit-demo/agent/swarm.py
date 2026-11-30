"""Swarm 多智能体协同运行时（讨论室 + 主持人 + 参与者 + A2A 消息）。

依据 openJiuwen 社区 JiuwenSwarm 协同契约，落地一个本地可运行的轻量协作层：

  - 角色：room_host（主持人 = 元调度智能体）、room_participant（各专业智能体）；
  - Room：以单户授信审批为目标，维护共享 Object + 消息流 + 决策汇聚；
  - 主持人通过 ask / reply / record / submit_summary 四个受控动作驱动协同，
    替代原先固定的顺序函数调用（分散在 engine.py 的串行 for 链）。

真实的 JiuwenSwarm 运行时由部署方基于 openjiuwen 提供（本仓库不分发其源码），
本模块遵循同一协作契约；配合 ``swarm_extension/`` 中的 manifest/profiles 声明，
可将本场景的智能体作为 Expert Harness Package 拉取安装到其运行时。

各专业智能体的确定性计算仍复用 ``tools``，大模型语义分析复用 ``llm_env``，
仅在编排层引入讨论室与 A2A 消息，保持计算可复现、全程事件可溯源。
"""

import logging
from datetime import datetime, timezone

from . import agents, config

logger = logging.getLogger(__name__)

# 主持人角色名，与事件溯源中的「元调度智能体」保持一致
HOST = "元调度智能体"

# 参与协同的专业智能体（岗位名），供讨论室消息与前端拓扑展示使用
PARTICIPANT_INTAKE = "进件核验智能体"
PARTICIPANT_DD = "尽调编队"
PARTICIPANT_RISK = "风控编队"
PARTICIPANT_FINANCE = "财务核验智能体"
PARTICIPANT_TREASURY = "财务工作台智能体"
PARTICIPANT_COLLATERAL = "押品管理智能体"
PARTICIPANT_DISBURSE = "放款核准智能体"
PARTICIPANT_AUDIT = "合规审计智能体"


def _iso():
    return datetime.now(timezone.utc).astimezone().isoformat()


def _progress(state, progress_cb):
    if progress_cb is not None:
        progress_cb(state.percent, state.stage, state.message)


class SwarmRoom:
    """一间讨论室：维护共享 Object、消息流与受控命令。"""

    def __init__(self, goal):
        self.goal = goal
        self.object = {}       # 共享可变状态（各环节结论）
        self.messages = []     # A2A 消息流（全链路可审计）
        self._seq = 0

    def post(self, sender, role, recipient, intent, payload=None):
        """写入一条 A2A 消息，返回消息对象。"""
        self._seq += 1
        msg = {
            "seq": self._seq,
            "sender": sender,
            "role": role,               # host | participant
            "recipient": recipient,
            "intent": intent,           # ask | reply | record | submit_summary
            "payload": payload,
            "ts": _iso(),
        }
        self.messages.append(msg)
        return msg

    def read(self):
        """主持人视角读取 Room 状态。"""
        return {"goal": self.goal, "object": self.object}

    def record(self, key, value):
        """主持人将参与者结论写入共享 Object。"""
        self.object[key] = value

    def to_dict(self):
        return {
            "goal": self.goal,
            "object": self.object,
            "messages": self.messages,
        }


def _run_stage(state, room, participant, handler, progress_cb):
    """一轮协同：主持人 ask → 参与者执行并 reply → 主持人 record。

    同时将本轮协同作为一条溯源事件写入 ``state``，使讨论室消息与业务
    事件链对齐，便于监控台按「智能体 → 环节」回溯。
    """
    room.post(HOST, "host", participant, "ask")
    result = handler()
    room.post(participant, "participant", HOST, "reply", result)
    room.record(participant, result)
    state.emit(HOST, "swarm_round", f"{HOST} 调度 {participant} 完成一轮协同")
    _progress(state, progress_cb)
    return result


def _ensure_room(state, loan_amount):
    """获取或重建讨论室，使 A2A 消息流在三岗分段之间保持连续。"""
    if state.room is None:
        state.room = SwarmRoom(goal=f"对 {state.company_name} 审批 {float(loan_amount):.1f} 万元授信")
    return state.room


def _open_stages(state, company, loan_amount, loan_purpose, progress_cb):
    """客户经理受理阶段：进件核验 + 贷前尽调。"""
    room = state.room
    intake = _run_stage(
        state, room, PARTICIPANT_INTAKE,
        lambda: agents.run_intake(state, company),
        progress_cb,
    )
    state.set_result("intake", intake)

    dd = _run_stage(
        state, room, PARTICIPANT_DD,
        lambda: agents.run_due_diligence(state, company, loan_amount, loan_purpose),
        progress_cb,
    )
    state.set_result("due_diligence", dd)
    return dd


def _risk_stages(state, company, loan_amount, progress_cb):
    """风控审批阶段：押品管理 + 风控评审，并汇聚决策路径。

    Returns:
        (decision, needs_human) —— decision 为 approved/approved_with_condition/
        rejected，needs_human 表示是否需风控岗人工决策。
    """
    room = state.room
    dd = state.result.get("due_diligence") or {}

    # 押品评估先于风险评审：风险意见需纳入押品缓释结论，避免“先出意见后补押品”的时序倒置
    collateral = _run_stage(
        state, room, PARTICIPANT_COLLATERAL,
        lambda: agents.run_collateral(state, company, loan_amount),
        progress_cb,
    )
    state.set_result("collateral", collateral)

    risk = _run_stage(
        state, room, PARTICIPANT_RISK,
        lambda: agents.run_risk_review(
            state, company, loan_amount, dd.get("metrics"), dd.get("legal"), collateral
        ),
        progress_cb,
    )
    state.set_result("risk", risk)

    score = risk["score_obj"]["score"]
    red_lines = risk["compliance"]["red_lines"]
    decision, needs_human = agents.decide_flow(score, red_lines)
    room.post(HOST, "host", HOST, "submit_summary", {"decision": decision, "needs_human": needs_human})
    state.set_result(
        "decision",
        {"decision": decision, "needs_human": needs_human, "decision_source": "auto_suggestion"},
    )

    if red_lines or score < config.MANUAL_REVIEW_SCORE:
        state.risk_level = "high"
    elif needs_human:
        state.risk_level = "medium"
    else:
        state.risk_level = "low"

    state.emit(
        HOST, "decide_flow",
        f"输出自动决策建议（不替代人工终审）：decision={decision}, needs_human={needs_human}",
        {"score": score, "red_lines": red_lines, "decision_source": "auto_suggestion"},
    )
    return decision, needs_human


def _finance_stages(state, company, loan_amount, progress_cb):
    """财务核验阶段：财务审核 + 财务工作台（转移定价 / 流动性风险）。"""
    room = state.room
    dd = state.result.get("due_diligence") or {}
    risk = state.result.get("risk") or {}

    finance = _run_stage(
        state, room, PARTICIPANT_FINANCE,
        lambda: agents.run_finance_review(state, company, dd.get("metrics")),
        progress_cb,
    )
    state.set_result("finance", finance)

    treasury = _run_stage(
        state, room, PARTICIPANT_TREASURY,
        lambda: agents.run_treasury(
            state, company, loan_amount, dd.get("metrics"), risk.get("score_obj"), state.loan_term_months
        ),
        progress_cb,
    )
    state.set_result("treasury", treasury)


def _closing_stages(state, company, decision, loan_amount, progress_cb):
    """收口阶段：放款核准 + 合规审计（decision 为最终放款决策）。

    审批拒绝 / 财务拒放时不进入放款核准与前置条件核验，仅记录跳过事件后
    进入审计，保证流程顺序符合信贷业务逻辑。
    """
    room = state.room
    if decision == "rejected":
        state.emit(
            "放款核准智能体",
            "skip_disbursement",
            "审批未通过，不进入放款核验与放款指令生成",
            {"decision": decision},
        )
        disbursement = {"disbursed": False, "voucher": None, "skipped": True, "reason": "审批未通过，流程终止"}
        room.post(PARTICIPANT_DISBURSE, "participant", HOST, "reply", disbursement)
        room.record(PARTICIPANT_DISBURSE, disbursement)
    else:
        disbursement = _run_stage(
            state, room, PARTICIPANT_DISBURSE,
            lambda: agents.run_disbursement(state, company, decision, loan_amount),
            progress_cb,
        )
    state.set_result("disbursement", disbursement)

    audit = _run_stage(
        state, room, PARTICIPANT_AUDIT,
        lambda: agents.run_audit(state),
        progress_cb,
    )
    state.set_result("audit", audit)


def run_review(state, company, loan_amount, loan_purpose, progress_cb=None):
    """客户经理发起授信：受理 → 押品评估 + 风控评分 → 决策分流。

    - 低风险（无红线且评分达标）→ 自动跑完财务核验 + 放款 + 审计，``done``；
    - 中 / 高风险 → ``pending_risk_review``，流转至风控审批岗人工决策。
    """
    _ensure_room(state, loan_amount)
    state.emit(HOST, "dispatch", "元调度主持人建立讨论室，拆解任务并调度参与智能体")

    _open_stages(state, company, loan_amount, loan_purpose, progress_cb)
    decision, needs_human = _risk_stages(state, company, loan_amount, progress_cb)

    if needs_human:
        state.update(
            status="pending_risk_review",
            percent=70,
            stage="待风控审批",
            message="已完成进件、尽调与风险初评，流转至风控审批岗",
        )
        state.needs_human_review = True
        _progress(state, progress_cb)
        state.set_result("swarm", state.room.to_dict())
        return state

    # 低风险自动审批：财务核验 + 放款 + 审计
    _finance_stages(state, company, loan_amount, progress_cb)
    _closing_stages(state, company, decision, loan_amount, progress_cb)

    state.update(status="done", percent=100, stage="完成", message="低风险自动审批完成")
    _progress(state, progress_cb)
    state.set_result("swarm", state.room.to_dict())
    return state


def finalize_risk_review(state, company, human_decision, progress_cb=None):
    """风控审批岗人工决策：approved / approved_with_condition / rejected。

    - rejected → 不放款，旁路审计后 ``done``；
    - approved / approved_with_condition → 财务核验阶段 → ``pending_finance_review``。
    """
    room = _ensure_room(state, state.loan_amount)
    state.emit("风控审批岗", "human_decision", f"风控审批决策：{human_decision}", {"decision": human_decision})
    state.human_decision = human_decision

    if human_decision == "rejected":
        state.emit("风控审批岗", "reject", "风控审批拒绝，终止放款流程")
        _closing_stages(state, company, "rejected", state.loan_amount, progress_cb)
        state.update(status="done", percent=100, stage="风控拒绝", message="风控审批拒绝，授信流程终止")
        _progress(state, progress_cb)
        state.set_result("swarm", room.to_dict())
        return state

    state.emit("风控审批岗", "approve", "风控审批通过，流转至财务放款核验岗")
    _finance_stages(state, company, state.loan_amount, progress_cb)
    state.update(
        status="pending_finance_review",
        percent=88,
        stage="待财务核验",
        message="风控已通过，流转至财务岗进行转移定价与放款核验",
    )
    _progress(state, progress_cb)
    state.set_result("swarm", room.to_dict())
    return state


def finalize_finance_review(state, company, finance_decision, progress_cb=None):
    """财务放款岗核验决策：approved / approved_with_condition / rejected。

    - approved / approved_with_condition → 放款核准；
    - rejected → 暂缓 / 拒放。
    随后旁路审计并 ``done``。
    """
    room = _ensure_room(state, state.loan_amount)
    state.emit("财务放款岗", "finance_decision", f"财务放款核验决策：{finance_decision}", {"decision": finance_decision})
    state.finance_decision = finance_decision

    _closing_stages(state, company, finance_decision, state.loan_amount, progress_cb)

    if finance_decision == "rejected":
        state.update(status="done", percent=100, stage="财务拒放", message="财务核验不予放款，流程结束")
    else:
        state.update(status="done", percent=100, stage="完成", message="授信审批流程结束，放款核准完成")
    _progress(state, progress_cb)
    state.set_result("swarm", room.to_dict())
    return state