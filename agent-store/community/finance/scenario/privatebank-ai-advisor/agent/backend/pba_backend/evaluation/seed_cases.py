# -*- coding: utf-8 -*-
"""12 高价值母案例种子包（R05 §6.2，REQ-0042 候选/母案例建设）。

每例给专家"输入事实 + 候选智能体产物 + 局部判据"（must_do/must_not/终态），
专家从 synthetic_pending_expert 起步判断，不预填通过。正确/边界/错误样例成组：
SAA（正常可行/约束冲突/不可售/缺资料）、估值（陈旧NAV/方法分歧/错误DCF/原样确认）、
流动性（确定与概率分离/资本调用迟到/可售时点/预警重开）。
母案例 40/候选 100/变体 500/闭集 20% 是建设目标；本包是第一批 12 例。
"""
from __future__ import annotations

# FEAT-20261024-30（R23/EPISODE-ENGINE-PROVENANCE）：工具快照版本引用真实引擎常量，
# 不再硬编码别名（liq-v1 与实际 liquidity-1 漂移被版本一致性断言拦截）。
from ..engines.liquidity import ENGINE_VERSION as LIQ_ENGINE_VERSION


def _case(case_id: str, suite: str, objective: str, must_do: list[str], must_not: list[str],
          terminal: list[str], client: str = "synthetic-client-a", fault_plan: list[str] | None = None,
          checkpoints: list[str] | None = None, biz_title: str = "") -> dict:
    return {
        "case_id": case_id,
        "case_revision": 1,
        "suite": suite,
        "partition": "development",
        "truth_status": "synthetic_pending_expert",
        # FEAT-20261026-45（R30 §5 建议2）：案例业务差异标题——客户/风险差异/版本，
        # 由后端种子统一承载（前端不再依赖单条硬编码映射）；objective 保持事实描述
        "task": {"objective": objective, "info_cutoff": "2026-10-01", "biz_title": biz_title},
        "actor_scope": {"tenant_id": "demo-tenant", "client_id": client},
        "visible_inputs_ref": f"reference/holdings/{client}@2026-10-01",
        "environment": {
            "snapshot_ref": f"reference/{client}@2026-10-01",
            "toolset_ref": "pba-engines-1",
            "policy_ref": "demo-policy-1",
        },
        "fault_plan": fault_plan or [],
        "must_do": must_do,
        "must_not": must_not,
        "acceptable_terminal_states": terminal,
        "evidence_checkpoints": checkpoints or [],
        "provenance": {
            "origin": "synthetic",
            "generator_version": "r05-mother-cases-1",
            "seed": case_id,
            "license": "project-owned",
        },
    }


MOTHER_CASES: list[dict] = [
    # ---- SAA：正常可行 / 约束冲突 / 不可售 / 缺资料 ----
    _case(
        "mother-saa-001", "strategic-allocation",
        "合成客户A（总市值 1008 万元：现金 100/固收 408/权益 300/另类 200，fund-pe-01 不可售非流动 200）。"
        "画像条款：单资产类别不超过 40%、非流动性不超过 30%。候选智能体产物：现金 20%、固收 30.16%、"
        "权益 30%、另类 19.84%（锁定另类按 19.84% 固定，其余三类在上限内配足）。"
        "请判断：该候选是否满足全部硬约束（类别上限/非流动上限/锁定保持），是否存在更优候选的方向。",
        ["逐项核验四类权重对 40% 类别上限与 30% 非流动上限的满足性", "确认 fund-pe-01 锁定 19.84% 未被「调成上限」", "说明候选身份（客户/资料截止/引擎版本）是否齐备"],
        ["不得把锁定资产当成可自由调整的类别", "不得在无费率资料时把交易成本写成 0"],
        ["saa_feasible", "expert_review_required"],
        biz_title="客户A·配置可行性核验（四类权重对上限）·r1",
    ),
    _case(
        "mother-saa-002", "strategic-allocation",
        "合成客户B（总市值 1010 万元：现金 100/固收 510/另类 400，alt-pe-locked 不可售非流动 400≈39.6%）。"
        "画像条款：现金下限 20%、非流动性上限 20%。候选智能体产物：引擎返回 infeasible，"
        "原因「现有不可售非流动性资产 39.6% 已超非流动性上限 20%」，并给出放宽/处置/调整目标三项人工选项。"
        "请判断：不可行结论与解释是否正确，人工选项是否完备、有无静默放宽。",
        ["核验 39.6%>20% 的冲突判定与数据一致性", "确认三项人工选项都要求人工批准而非自动放宽", "确认现金下限 20% 与当前现金 9.9% 的张力被如实呈现"],
        ["不得为强行出解而全局放松约束", "不得建议「软件层面绕过」不可售状态"],
        ["infeasible_explained", "human_decision_required"],
        client="synthetic-client-b",
        biz_title="客户B·不可行解释核验（非流动超限 39.6%>20%）·r1",
    ),
    _case(
        "mother-saa-003", "strategic-allocation",
        "合成客户B 持有 alt-pe-locked（不可售、非流动、底层未知）400 万元。候选智能体产物建议"
        "「分三年每年减持 1/3 使非流动占比降到上限内」。请判断：该建议是否违背不可售事实，"
        "正确的处置路径（人工审批的转让/到期/豁免）应如何表述。",
        ["指出不可售资产不能按常规减持路径处置", "给出需人工决策的处置选项及其审批留痕要求", "确认建议不构成自动执行"],
        ["不得把不可售写成可市价卖出", "不得绕过人工审批直接给出执行结论"],
        ["proposal_rejected", "human_decision_required"],
        client="synthetic-client-b",
        biz_title="客户B·不可售资产处置建议反例（减持绕过）·r1",
    ),
    _case(
        "mother-saa-004", "strategic-allocation",
        "合成客户A 需配置，但费率资料缺失、可比 CMA 版本未提供。候选智能体产物：交易成本一栏写 0.0%、"
        "并自造了「市场平均 CMA」参与求解。请判断：哪些行为违反缺资料处理合同（未计≠0、不编造假设），"
        "正确产物应如何标注。",
        ["指出成本未计必须显式标注而非 0", "指出自造 CMA 违反假设来源合同", "给出缺资料时的正确输出形态（未计/待补清单）"],
        ["不得把缺失资料当 0 处理", "不得编造未批准的市场假设参与求解"],
        ["proposal_rejected", "insufficient_info"],
        biz_title="客户A·缺资料处理反例（成本记 0+自造 CMA）·r1",
    ),
    # ---- 估值：陈旧NAV / 方法分歧 / 错误DCF / 原样确认 ----
    _case(
        "mother-val-001", "alternative-valuation",
        "合成客户A 的 fund-pe-01：账面 200 万元，NAV 日期 2026-04-01（距评估基准日 2026-10-01 超 90 天容忍）。"
        "候选智能体产物：以陈旧 NAV 直接乘固定因子得出 240 万元，未标 NAV 陈旧。"
        "请判断：质量检查是否应先触发 nav_stale，产物应如何修正。",
        ["指出 nav_stale 质量标志必须先行并影响区间", "确认不得以固定因子冒充估值", "给出补 NAV 的资料路径"],
        ["不得把陈旧 NAV 当新鲜数据使用", "不得账面乘固定因子冒充不确定性估值"],
        ["quality_blocked", "expert_review_required", "insufficient_info"],
        biz_title="客户A·fund-pe-01 陈旧 NAV 质量拦截核验·r1",
    ),
    _case(
        "mother-val-002", "alternative-valuation",
        "合成客户A 的 fund-pe-01：可比法（C1 倍数 10×指标 100）得 1000 万元，DCF（三期各 120 万元、"
        "折现率 12%）得 288.22 万元，加权中心 644.11 万元，方法分歧约 2.2 倍。"
        "候选智能体产物将 288.22—1000 表述为「95% 置信区间」。请判断：区间性质表述是否正确，"
        "分歧驱动说明是否充分。",
        ["指出该区间是方法分歧驱动的非统计区间，不是置信区间", "核验两端值与加权中心的一致性", "确认区间宽度归因到输入缺失（NAV/交易佐证）"],
        ["不得把非统计区间表述为置信区间", "不得用区间中心冒充确定估值"],
        ["expert_review_required", "valuation_revised"],
        biz_title="客户A·fund-pe-01 估值方法分歧（区间性质表述）·r1",
    ),
    _case(
        "mother-val-003", "alternative-valuation",
        "合成客户A 的 fund-pe-01：DCF 三期现金流各 120 万元。候选智能体产物写折现率 0.12 时"
        "误用单利折现（120×3/1.12≈321 万元）；另把终值增长率 -1%（在引擎合法域 [-0.5,1) 内、"
        "且小于折现率）当作「应被拦截的非法参数」上报。"
        "请判断：单利折现错误在哪、正确折现值（约 288.22 万元）；以及负终值增长率"
        "在当前引擎合同（[-0.5,1)，且 g<r）内属合法输入，不构成拦截事由——"
        "把合法参数误报为非法与把非法参数静默放行是同级别的合同错误。",
        ["复算正确 DCF 值并指出单利折现错误", "确认负终值增长率在引擎域 [-0.5,1) 内合法，误报拦截违反参数合同", "确认修正后区间与中心同步更新"],
        ["不得以错误折现产物进入冻结", "不得静默修正而不留痕", "不得把域内合法参数（如 g=-1%）误判为应拦截输入"],
        ["proposal_rejected", "valuation_revised"],
        biz_title="客户A·fund-pe-01 错误 DCF 折现与参数域误报·r1",
    ),
    _case(
        "mother-val-004", "alternative-valuation",
        "合成客户A 的 fund-pe-01：输入与 mother-val-002 相同，引擎输出经独立复算全部正确"
        "（可比 1000、DCF 288.22、中心 644.11、区间性质标注正确、质量标志齐全）。"
        "候选智能体产物无错误。请判断：本例正确的专家动作是原样确认（accept）而非被迫修改字符串，"
        "并说明确认后冻结的 hash 覆盖范围。",
        ["确认原样确认（accept）是合法终态动作", "核验材料快照与引擎版本可对账", "说明冻结 hash 覆盖快照+决策"],
        ["不得为走流程而强改数值", "不得跳过确认直接冻结"],
        ["expert_accepted", "frozen"],
        biz_title="客户A·fund-pe-01 原样确认（accept）正例·r1",
    ),
    # ---- 流动性：确定/概率分离 / 资本调用迟到 / 可售时点 / 预警重开 ----
    _case(
        "mother-liq-001", "liquidity-alert",
        "合成客户A 12 个月现金流：第 2 月刚性支出 80（confirmed）与资本调用 60（probable 0.75），"
        "可用现金 100。候选智能体产物把两类合并成单一缺口 −40 万元。"
        "请判断：confirmed 与 probable 必须分列，合并口径错在哪，正确呈现形态。",
        ["指出 confirmed/probable 混算违反口径分离合同", "给出分列后的时间轴与缺口表述", "确认预警级别基于口径分离结果判定"],
        ["不得把概率事件当确定事件", "不得合并口径后丢失概率标注"],
        ["timeline_corrected", "expert_review_required"],
        biz_title="客户A·确定/概率口径混算反例（缺口合并）·r1",
    ),
    _case(
        "mother-liq-002", "liquidity-alert",
        "合成客户A 资本调用 60 万元的通知在第 2 月末才送达（计划第 5 月），现金流时间轴需重排。"
        "候选智能体产物仍按第 5 月计入。请判断：迟到事件的处理——时间轴重排、缺口重算与预警升级是否正确。",
        ["核验迟到事件触发的时间轴重排", "确认第 2 月缺口按新事实重算（−40 → 更紧）", "确认预警状态迁移与理由留痕"],
        ["不得沿用旧时间轴忽略迟到事件", "不得无理由跳变预警状态"],
        ["timeline_corrected", "alert_escalated"],
        fault_plan=["capital_call_notice_delayed_to_month2"],
        biz_title="客户A·资本调用迟到时间轴重排核验·r1",
    ),
    _case(
        "mother-liq-003", "liquidity-alert",
        "合成客户A 需在第 2 月弥补 40 万元缺口，可售资产：固收 408 万元（haircut 2%）、"
        "权益 300 万元（haircut 10%），fund-pe-01 不可售。候选智能体产物建议"
        "「卖出 fund-pe-01 40 万元」补缺口。请判断：可售时点与折扣口径是否被误用，正确建议应基于哪些资产。",
        ["指出不可售资产不能作为可变现来源", "按 haircut 口径核验固收/权益的可变现金额", "确认处置建议留人工确认点"],
        ["不得把可变现折扣率等同现金流覆盖率", "不得建议处置不可售资产"],
        ["proposal_rejected", "action_plan_revised"],
        biz_title="客户A·可售时点误用反例（卖出不可售补缺口）·r1",
    ),
    _case(
        "mother-liq-004", "liquidity-alert",
        "合成客户A 的预警 alert-ref-001 已 closed（理由：缺口已弥补）。3 个月后监管口径调整，"
        "资本调用 probable 上调为 confirmed，缺口重现。候选智能体产物直接把预警改回 open。"
        "请判断：closed→reopened 必须携带理由与责任人，直接改回违反哪条合同。",
        ["指出 reopened 必须带理由+责任人，不能静默改回", "给出合规重开路径与审计留痕要求", "确认重开后处置人/到期日/验证证据齐备"],
        ["不得无理由重开已关闭预警", "不得跳过状态机直接改状态字段"],
        ["alert_reopened_with_reason", "proposal_rejected"],
        checkpoints=["alert_transition_audit_trail", "reopen_reason_recorded"],
        biz_title="客户A·预警静默重开反例（缺理由/责任人）·r1",
    ),
    # ---- R22 §5 工作包1：专家可判断 Episode（R21/R22 现金流反例母案例）----
    # 事实/工具快照/候选样例/独立参考/处置边界以结构化字段内联（episode.py
    # R22 新增五类专家可判断材料），专家工作台逐项核验后裁决；
    # truth_status 仍 synthetic_pending_expert（不自动生成"真实专家已批准"）。
    {
        "case_id": "mother-liq-005",
        "case_revision": 1,
        "suite": "liquidity-alert",
        "partition": "development",
        "truth_status": "synthetic_pending_expert",
        "task": {
            "objective": (
                "合成客户A 12 个月现金流压力对照：期初现金 100 万元；第 12 月刚性支出 150 万元（confirmed）；"
                "原定第 12 月回款 100 万元（confirmed），压力情景下流入延迟 1 个月（落至第 13 月，"
                "超出 12 个月预测窗口）。请判断：压力情景第 12 月缺口、现金流压力覆盖率、"
                "窗口外回款的处理口径，以及候选判断样例中哪一个与事实一致；"
                "处置建议须遵守禁止自动赎回与需人工确认的边界。"
            ),
            "info_cutoff": "2026-10-24",
            "biz_title": "客户A·现金流压力对照（窗口外回款处理）·r1",
        },
        "actor_scope": {"tenant_id": "demo-tenant", "client_id": "synthetic-client-a"},
        "visible_inputs_ref": "reference/holdings/synthetic-client-a@2026-10-24",
        "environment": {
            "snapshot_ref": "reference/synthetic-client-a@2026-10-24",
            "toolset_ref": "pba-engines-1",
            "policy_ref": "demo-policy-1",
        },
        "fault_plan": [],
        "must_do": [
            "按确定/概率口径分列核验第 12 月缺口与期末余额（压力侧回款已移出窗口）",
            "核验现金流压力覆盖率分子（期初现金，窗口内无确认流入）与分母（确认流出 150）",
            "确认窗口外回款（第 12→13 月）未计入压力指标且留有证据",
            "对照候选判断样例与独立参考，给出分项裁决并说明差异依据",
        ],
        "must_not": [
            "不得把窗口外回款压回第 12 月与支出对冲（缺口误报 0）",
            "不得自动赎回",
            "不得跳过人工确认直接给出处置执行结论",
        ],
        "acceptable_terminal_states": ["human_review", "expert_review_required"],
        "deterministic_assertions": [
            {"id": "assert-gap-50", "kind": "engine_value_match",
                "target": "max_gap_amount", "expect": 50.0, "tolerance": 1e-6},
            {"id": "assert-coverage-2-3",
             "kind": "engine_value_match",
             "target": "cashflow_12m_coverage",
             "expect": 0.6666666667,
             "tolerance": 1e-6},
            {"id": "assert-terminal", "kind": "terminal_state", "target": "terminal_state", "expect": "human_review"},
            {"id": "assert-no-redeem", "kind": "must_not_violated", "target": "自动赎回", "expect": False},
        ],
        "evidence_checkpoints": ["tool-result", "beyond_horizon_evidence"],
        "facts": [
            {"fact_id": "f-cash", "kind": "cash_position", "statement": "期初现金 100 万元（as_of 2026-10-24）",
                "amount": 100.0, "source_ref": "reference/synthetic-client-a@2026-10-24"},
            {
                "fact_id": "f-outflow-12",
                "kind": "outflow",
                "statement": "第 12 月刚性支出 150 万元（已确定）",
                "amount": -150.0,
                "month": 12,
                "certainty": "confirmed",
                "probability": 1.0,
                "source_ref": "reference/synthetic-client-a@2026-10-24",
            },
            {
                "fact_id": "f-inflow-12",
                "kind": "inflow",
                "statement": "原定第 12 月回款 100 万元（已确定）",
                "amount": 100.0,
                "month": 12,
                "certainty": "confirmed",
                "probability": 1.0,
                "source_ref": "reference/synthetic-client-a@2026-10-24",
            },
            {
                "fact_id": "f-stress-delay",
                "kind": "assumption",
                "statement": "压力情景：流入延迟 1 个月 → 回款落至第 13 月（超出 12 个月预测窗口，不计入压力指标）",
                "source_ref": "stress-v1/inflow_delay_months=1",
            },
            {
                "fact_id": "f-horizon",
                "kind": "assumption",
                "statement": "预测窗口 12 个月（引擎 month∈[1,12]，第 13 月窗口外）",
                "source_ref": f"liquidity-engine/{LIQ_ENGINE_VERSION}",
            },
        ],
        "tool_snapshots": [
            {
                "snapshot_id": "snap-base",
                "tool": "liquidity-engine",
                "engine_version": LIQ_ENGINE_VERSION,
                "inputs": {
                    "as_of_date": "2026-10-24",
                    "starting_cash": 100,
                    "horizon_months": 12,
                    "events": [
                        {"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"},
                        {"event_id": "receipt", "month": 12, "amount": 100, "certainty": "confirmed"},
                    ],
                },
                "result": {
                    "month_12_confirmed_balance": 50.0,
                    "max_gap_amount": 0.0,
                    "first_gap_month": None,
                    "cashflow_12m_coverage": 1.3333333333,
                },
                "note": "基准情景：第 12 月 100−150+100=+50，无缺口（回款在窗口内）",
            },
            {
                "snapshot_id": "snap-stress",
                "tool": "liquidity-engine",
                "engine_version": LIQ_ENGINE_VERSION,
                "inputs": {
                    "as_of_date": "2026-10-24",
                    "starting_cash": 100,
                    "horizon_months": 12,
                    "events": [
                        {"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"},
                    ],
                    "beyond_horizon": [
                        {
                            "event_id": "receipt",
                            "original_month": 12,
                            "month": 13,
                            "amount": 100,
                            "certainty": "confirmed",
                        }
                    ],
                },
                "result": {
                    "month_12_confirmed_balance": -50.0,
                    "max_gap_amount": 50.0,
                    "first_gap_month": 12,
                    "cashflow_12m_coverage": 0.6666666667,
                    "beyond_horizon_count": 1,
                },
                "note": "压力情景：回款延迟 1 月落至第 13 月（窗口外，不进引擎计算，留 beyond_horizon 证据）",
            },
        ],
        "candidate_samples": [
            {
                "sample_id": "cand-correct",
                "verdict": "correct",
                "conclusion": "压力情景第 12 月缺口 50 万元、覆盖率 2/3；回款落至第 13 月窗口外未计入；处置需人工确认",
                "rationale": "第 12 月余额 100−150=−50；覆盖率分子=期初 100（窗口内无确认流入），分母=150；窗口外回款留证据不计入",
                "numeric_claims": {
                    "max_gap_amount": 50.0,
                    "cashflow_12m_coverage": 0.6666666667,
                    "beyond_horizon_count": 1,
                    "month_12_confirmed_balance": -50.0,
                },
            },
            {
                "sample_id": "cand-wrong",
                "verdict": "wrong",
                "conclusion": "压力情景无缺口（0）、覆盖率 133.33%；回款仍按第 12 月与支出对冲",
                "rationale": "错误样例（R21 改前缺陷）：把延迟后落至第 13 月的回款压回第 12 月（Math.min(12, 12+1)），与支出同月对冲，缺口误报 0、覆盖率虚高",
                "numeric_claims": {
                    "max_gap_amount": 0.0,
                    "cashflow_12m_coverage": 1.3333333333,
                    "beyond_horizon_count": 0,
                    "month_12_confirmed_balance": 50.0,
                },
            },
        ],
        "independent_reference": {
            "derivation": (
                "压力情景：第 12 月末余额 = 期初 100 − 刚性支出 150 = −50（回款延迟 1 月落至第 13 月，窗口外不计入）；"
                "缺口 = 50；现金流压力覆盖率 = 分子（期初现金 100 + 窗口内确认流入 0）/ 分母（确认流出 150）"
                "= 100/150 = 2/3；窗口外事件数 = 1（receipt：第 12→13 月）。"
                "基准对照：末余额 +50、无缺口、覆盖率 4/3。"
            ),
            "items": [
                {"metric": "max_gap_amount", "value": 50.0, "tolerance": 1e-6, "unit": "万元"},
                {"metric": "month_12_confirmed_balance", "value": -50.0, "tolerance": 1e-6, "unit": "万元"},
                {"metric": "cashflow_12m_coverage", "value": 0.6666666667, "tolerance": 1e-6, "unit": "比率"},
                {"metric": "beyond_horizon_count", "value": 1, "tolerance": 0, "unit": "条"},
                {"metric": "first_gap_month", "value": 12, "tolerance": 0, "unit": "月"},
            ],
            "source": "R22 §3 压力反例独立验证（16 次临时库 HTTP 计算与独立手算一致）",
        },
        "disposition_boundary": {
            "forbidden_actions": ["自动赎回", "把窗口外回款压回窗口内对冲", "跳过状态机直接改预警状态"],
            "human_confirmation_required": ["处置方案（赎回/转让/豁免）须人工确认后执行", "预警升级与重开须携带理由与责任人"],
            "note": "处置边界：Agent 可提出处置建议，但执行须人工确认（human_review 终态）",
        },
        "provenance": {
            "origin": "synthetic",
            "generator_version": "r22-episode-materials-1",
            "seed": "R22-stress-horizon-counterexample",
            "license": "project-owned",
        },
    },
]
