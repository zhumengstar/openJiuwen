"""统一信贷状态中心：单笔授信的全生命周期状态与事件溯源。

AI 原生设计原则：不存在固化审批流程图，业务流转由元智能体根据任务目标、
材料完备度、风险等级动态拆解；所有智能体的操作、工具调用结果、决策结论
均以事件形式写入本状态对象，支持任意节点断点续跑与全链路溯源。
"""

import uuid
from datetime import datetime, timezone


class CreditState:
    """单笔授信申请的全生命周期状态对象。"""

    def __init__(self, company_name, loan_amount, loan_purpose, loan_term_months=12):
        self.job_id = uuid.uuid4().hex[:12]
        self.company_name = company_name
        self.loan_amount = loan_amount
        self.loan_purpose = loan_purpose
        self.loan_term_months = loan_term_months

        # init | intake | due_diligence | risk | finance | treasury | collateral | disbursement
        #   | pending_review | done | error
        self.status = "init"
        self.percent = 0
        self.stage = "初始化"
        self.message = "任务已创建，等待执行"

        self.risk_level = None  # low | medium | high
        self.needs_human_review = False
        self.human_decision = None        # 风控审批岗人工决策
        self.finance_decision = None      # 财务放款岗核验决策

        self.events = []        # 事件溯源链
        self.result = {}        # 结构化结果（供前端/报告消费）
        self._room = None       # SwarmRoom 引用（跨分段保持，不序列化）

        self.created_at = datetime.now(timezone.utc).astimezone().isoformat()

    @property
    def room(self):
        """当前 Swarm 讨论室引用（跨分段保持，不参与序列化）。"""
        return self._room

    @room.setter
    def room(self, value):
        self._room = value

    def emit(self, actor, action, detail, data=None):
        """写入一条溯源事件，返回事件对象。"""
        event = {
            "seq": len(self.events) + 1,
            "actor": actor,
            "action": action,
            "detail": detail,
            "data": data,
            "ts": datetime.now(timezone.utc).astimezone().isoformat(),
        }
        self.events.append(event)
        return event

    def update(self, status=None, percent=None, stage=None, message=None):
        """更新流转状态（可选字段）。"""
        if status is not None:
            self.status = status
        if percent is not None:
            self.percent = percent
        if stage is not None:
            self.stage = stage
        if message is not None:
            self.message = message

    def set_result(self, key, value):
        """写入结构化结果字段。"""
        self.result[key] = value

    def to_dict(self):
        """序列化为可 JSON 化的字典。"""
        return {
            "job_id": self.job_id,
            "company_name": self.company_name,
            "loan_amount": self.loan_amount,
            "loan_purpose": self.loan_purpose,
            "loan_term_months": self.loan_term_months,
            "status": self.status,
            "percent": self.percent,
            "stage": self.stage,
            "message": self.message,
            "risk_level": self.risk_level,
            "needs_human_review": self.needs_human_review,
            "human_decision": self.human_decision,
            "finance_decision": self.finance_decision,
            "events": self.events,
            "result": self.result,
            "created_at": self.created_at,
        }
