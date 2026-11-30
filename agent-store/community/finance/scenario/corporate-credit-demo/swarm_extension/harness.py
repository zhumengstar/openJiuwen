"""openJiuwen Harness 安全配置（声明式契约）。

本模块声明「对公信贷多智能体」在 JiuwenSwarm Agent Runtime 中的安全边界，
由 ``package.load_harness_config()`` 热加载后，Runtime 依据这些声明为
``direct / room_participant / room_host`` 三类 Profile 注入最小权限的
Tools、Skills 与 Rails，从而保证智能体「安全可控、结果符合预期」。

本仓库不分发 JiuwenSwarm 源码；本地可运行的同类协同逻辑见 ``agent/swarm.py``，
其确定性护栏（评分、一票否决、合规校验）见 ``agent/tools.py``，二者口径一致。
"""

# ---------------------------------------------------------------------------
# 受控协作动作（Room Command）
# 只有 room_host 能通过这 4 个语义化工具更新 Room Object；参与者只能回复，
# 不能直接改写 Object。Room Runtime 会对角色 / Schema / 版本 / 幂等键做校验。
# ---------------------------------------------------------------------------
ROOM_COMMANDS = (
    "read_room_object",                 # 读取协作成果（Room Object）
    "ask_room_participant",             # 定向询问某参与智能体
    "record_participant_response",      # 记录参与者的结构化回复
    "submit_room_summary",              # 提交主持人汇总结论
)

# ---------------------------------------------------------------------------
# Profile 最小权限边界（工具白名单）
# 三类 Profile 共享领域模型，但装配时切换到不同的 ToolSet 与 Rail。
# ---------------------------------------------------------------------------
PROFILE_TOOLS = {
    "direct": {
        # 直聊：可对当前用户授权的对象执行查询与写操作
        "tools": (
            "query_company",
            "run_intake",
            "run_due_diligence",
            "run_risk_review",
            "run_finance_review",
            "run_disbursement",
        ),
        "write_allowed": True,
    },
    "room_participant": {
        # 参与者：仅查询与汇报本职结论，无任何写权限
        "tools": (
            "query_company",
            "report_section",
        ),
        "write_allowed": False,
    },
    "room_host": {
        # 主持人：只能通过受控 Room Command 更新 Object，不直接写业务数据
        "tools": ROOM_COMMANDS,
        "write_allowed": False,
    },
}

# ---------------------------------------------------------------------------
# 安全护栏（Rails）
# 由 Runtime 在每次工具调用前后强制校验；金额单位统一为「万元」。
# 阈值与 agent/config.py 对齐：MIN_LOAN=100 / MAX_LOAN=10000 /
# AUTO_APPROVE_SCORE=80 / MANUAL_REVIEW_SCORE=50。
# ---------------------------------------------------------------------------
RAILS = {
    "input_schema": {
        "company_name": {"type": "str", "min_len": 1},
        "loan_amount": {"type": "number", "min": 100, "max": 10000},
        "loan_purpose": {"type": "str", "min_len": 1},
    },
    # 审批结论前必须执行的确定性校验（规则引擎，不依赖 LLM）
    "mandatory_checks": (
        "veto_check",
        "compliance_check",
        "fraud_check",
    ),
    "human_in_the_loop": {
        "auto_approve_score": 80,
        "manual_review_score": 50,
        "policy": "medium/high -> interrupt for human decision (approved/approved_with_condition/rejected)",
    },
    # 大模型调用约束：超时、最大输出、异常回退（保证链路可控不阻塞）
    "llm": {
        "timeout_seconds": 30,
        "max_tokens": 4000,
        "fallback_on_error": True,
    },
}


def tool_whitelist(profile):
    """返回指定 Profile 允许调用的工具名元组；未知 Profile 抛 ValueError。"""
    if profile not in PROFILE_TOOLS:
        raise ValueError(f"不支持的 profile：{profile}（仅支持 {'/'.join(PROFILE_TOOLS)}）")
    return PROFILE_TOOLS[profile]["tools"]
