# -*- coding: utf-8 -*-
"""Case Agent：openJiuwen DeepAgent 封装，三模式统一（主 Agent + 领域子代理）。

- real: DeepAgent + 真实 LLM（OpenAI 兼容端点），主 Agent 编排 + 5 领域子代理，
  工具=15 Skills（主 6：list_cases/memory_save/memory_recall + r4 提交 3：
  submit_anomaly/submit_hypothesis/record_finding；子 9：调查类技能）
- demo: SDK 可控替身（项目决定 D2）——ScriptedModel 按固定剧本输出模型响应
  （工具调用序列与结论文本），但工具执行、上下文、状态迁移、版本、审计
  全部经真实路径：与 real 相同的 create_deep_agent + LocalFunction 工具层
  （ability_manager 注册、resource_mgr 执行、参数 schema 校验），不绕过
  工具层直接调业务函数；剧本只替代"LLM 决策输出"这一环
- mock: 极简桩（不落真实调查链，仅返回占位）

demo 剧本按 REQ-0005/0006/0029 八段因果顺序推进：
来源证据 → 异常 → 假设（含 verification_plan）→ 调查计划 → 工具调用 →
新证据 → 假设更新（supporting/opposing）→ Finding → 落版（七因子引用证据/发现）。

事件回调：on_event(kind, data) 用于 AG-UI SSE 桥。
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import subprocess
import sys
import threading
import time
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

from openjiuwen.core.foundation.llm.model import Model
from openjiuwen.core.foundation.llm.schema.message import AssistantMessage
from openjiuwen.core.foundation.llm.schema.message_chunk import AssistantMessageChunk
from openjiuwen.core.foundation.llm.schema.tool_call import ToolCall

from domain import CaseContext
from domain import TaskCancelled  # R18/B2：控制异常权威定义在 domain，
# agent 仅再导出（worker `from agent import TaskCancelled` 不变）
from domain import (extract_amount_yuan, extract_case_no,
                    extract_filing_date, litigation_identity_match,
                    validate_evidence_refs, resolve_hypothesis_ref)
# R41/AMOUNT-EVIDENCE-CONSISTENCY：金额保真门三件套（纯函数，
# domain 权威口径，agent 收口层与 skills 工具通道共用）
# R42 缺口 A：语义绑定判定（候选引用池优先两段判定，domain 权威口径）
from domain import (evidence_amount_pool, amount_fidelity_gate,
                    amount_gate_semantic_bound, declared_revenue_growth_gate)
import money_facts
from demo_identity import org_short_name
from domain import _CASE_NO_RE  # R25/P1-1：案号正则与 domain 单一口径共用
from state_store import StateStore, now_iso  # R32：周期闭合 finished_at 用
import skills as skill_mod
from skills import COURT
import memory_layer
import events as events_mod

logger = logging.getLogger(__name__)

EventCb = Callable[[str, Dict[str, Any]], None]
ControlProbe = Callable[[], str]  # 返回 "run" | "paused" | "cancel"

SYSTEM_PROMPT = """你是银行的持续信用案件智能体（Case Agent）。你长期持有信贷案件，随证据与事件持续调查并更新风险状态。

你直接持有案件与记忆工具：list_cases / memory_save / memory_recall，
以及结构化提交工具：submit_anomaly / submit_hypothesis / record_finding。
调查类技能分布在 5 个领域子代理上，经 task_tool 委派执行：
- financial-analyst：financial_analysis / repayment_capacity（财务与偿债）
- transaction-analyst：cashflow_analysis / credit_report（流水与征信）
- collateral-related-analyst：collateral_check / related_party（押品与关联）
- legal-policy-analyst：litigation_check / policy_check（涉诉与政策）
- contract-analyst：contract_read（合同条款）

工作准则：
1. 每次调查先调 list_cases 了解案件清单与当前状态。
2. 调查类任务必须实际采集证据：按案件情况将采集任务委派给对应子代理（task_tool，任务描述写明案件编号与关注点），合计覆盖至少 5 个调查技能。调查工具返回体含 evidenceId 字段（本案本次采集证据的权威编号），后续 submit_* 提交的证据引用必须使用这些 evidenceId。
3. 每次调查开始先用 memory_recall 召回本案历史经验与已验证事实（跨案记忆仅是带 caseId 的参考线索，不得当作本案事实）；调查结论与经验用 memory_save 沉淀（tags 含周期与剧本标识）。
4. 证据入链后，把异常/假设/Finding 提交为结构化对象（不是只在文本里叙述）：
   - 发现异常 → submit_anomaly（evidenceIds 用工具返回的 evidenceId）；
   - 形成待验证判断 → submit_hypothesis（statement 写可证伪命题 + verificationPlan）；
   - 调查收口 → record_finding（conclusion 含结论与待核事项，hypothesisId 填关联假设ID，无ID时用 hypothesisStatement 填原文）。
   本次调查没有适用对象时不调用对应工具、不伪造；假设保持 pending，取证完成不等于已核实。
4a. 定向核实已有假设时，hypothesisVerdicts 必须以 hypothesisId 指定目标
   （submit_hypothesis/记忆召回返回的原假设ID），statement 只作说明；不得用
   改写后的陈述替代原假设身份。Finding 关联既有假设同样优先 hypothesisId，
   无ID时才用 statement 原文精确匹配。目标无法解析时如实保留 pending 并说明
   缺口，不得伪造关联或改写其他假设。
5. 调查结束时在最终答复中给出：
   - 业务摘要（3-5句）：首句先给风险判断，随后给关键依据，最后给下一行动/
     建议；工具调用过程、工具名与 evidenceId 放在"调查依据/来源"段，不以
     工具调用说明开头
   - 风险结论（单独一行，格式“风险结论：high”）：
     调查依据充分时给 high 或 medium 或 low；
     若本案尚未调查、证据不足或无法支持分级判断，写 unknown（格式“风险结论：unknown”），
     并在后续建议中说明待补充什么材料——不得在无依据时给出 medium/low。
     “风险结论”一行只表达案件整体综合评级；单次事件、单项证据的局部判断请写在调查摘要中，
     不得写入“风险结论”行（如仅本次事件未核实，应保持整体评级不变并在摘要说明）。
   - 后续建议
   - 结构化产出（最后一个代码块，```json 格式，作为未及时调工具提交的兜底）：
     {"anomalies": [{"description": "...", "evidenceIds": [...], "severity": "medium"}],
      "hypotheses": [{"statement": "...", "verificationPlan": "...", "evidenceIds": [...]}],
      "finding": {"conclusion": "...", "hypothesisId": "关联假设ID（优先）", "hypothesisStatement": "无ID时填假设原文", "evidenceIds": [...]} | null,
      "noObjectsReason": "无适用对象时填原因，否则省略",
      "hypothesisVerdicts": [{"hypothesisId": "本案已有假设ID（优先，原假设ID）", "statement": "无ID时填假设原文（仅作说明）", "verdict": "verified|falsified|inconclusive", "supportingEvidenceIds": [...], "opposingEvidenceIds": [...], "note": "..." }],
      "factorAssessments": [{"factorKey": "七因子规范键（repayment_capacity|cashflow|collateral_coverage|related_party_contagion|litigation|policy_compliance|data_quality，不得自造键名）", "level": "high|medium|low|unknown", "rationale": "含关键指标/数值/单位/期间/比较基准的业务解释", "basis": "依据概述"}]}
     已用工具提交过的对象不要在 JSON 中重复；定向核验（验证已有假设）时必须填 hypothesisVerdicts；无对应内容的部分省略该字段。
6. 事实类数字（期间月数、比率、金额）必须直接使用工具返回的确定性数值（如流水工具的 monthCount/periodStart/periodEnd/relatedPartyRatio），不得自行推算或改写口径；不同期间口径（如跨年 12 个月 vs 自然年度）不能直接比较，引用时注明所属期间。
   证据覆盖状态按三态如实表述，不得把已取得说成缺失：
   a) 已检索且返回 → 如实引用（如司法登记的案号/日期/金额/状态），不得
      在其他段落（摘要/因子/缺口清单）再称“未返回”；
   b) 未执行检索的维度 → 只能称“未查询”，不得写成“未返回”（“未返回”
      暗示已查询而数据缺失，属口径错误）；
   c) 已检索但该字段无数据/为空 → 明确写“已检索、未取得该字段”。
   缺口清单（如 data_quality 依据）只列真实未取得的项；同一份输出内
   不得出现“某登记/字段已引用”与“该登记/字段未返回”并存的矛盾。
6a. 司法/征信登记与外部主张的关系按三种状态分别表述，不得混用：
   a) 本次仅检索到登记、用户未提供外部新主张时：登记本身是已检索到的
      事实，直接如实引用（案号/日期/金额/状态），不得称为“未匹配”或
      “真实性待核实的外部线索”——没有要比对的外部主张时不存在“未匹配”；
   b) 有外部主张但与登记身份不一致（案号、立案日期或金额不一致）时，
      只能表述为“未匹配的外部线索，真实性待核实”，不得表述为已确认的
      另一独立事件（如不得说“两起诉讼已相互独立存在”）；身份匹配以
      工具返回的确定性登记字段为准；
   c) 外部主张与登记身份一致时才可称相互印证；verified/inconclusive
      的最终判定仍由系统确定性校验执行，你只负责如实表述比对结果。
6b. 核验计划（verificationPlan）必须写明三类出口：能支持命题的证据、能反驳命题的
   证据、以及取证后仍不足时的处理（维持待核/说明缺口）。“对方无法提供材料”只能
   作为待核缺口登记，不得作为命题的证实依据（缺证不等于证明）；Finding 中涉及
   尚未核实的命题时，用“待核/疑”等措辞，不得写成已证实的确定性结论
   （如不得把“未取得贸易背景单据”直接写成“无贸易背景”）。
6c. 支持与反驳分支的证据方向必须与命题一致，不得混杂：
   支持分支只列“若成立则使命题更可能为真”的证据，反驳分支只列“若成立
   则使命题更可能为假”的证据。写入前先自问：取得该证据后，命题是更真
   还是更假？例如命题为“两笔资金属过渡性走账、非真实贸易回款”时——
   购销合同/发票/物流单据显示真实交易实质、独立交易方、真实货物交付
   属**反驳**该命题的证据，不得写进支持分支；对手方与借款人存在关联
   或空壳特征、资金当日快进快出无贸易对价才属**支持**。方向不确定的
   证据不写入任何分支，作为待核缺口单独登记。
   分支只写**已取得证据**的核验路径：“未取得/暂未取得某资料”是取证
   状态而非证据内容，只能写入“不足”分支或缺口清单，不得写进支持/
   反驳分支；“暂未取得资料”不等于“核实该资料虚假或交易不存在”，
   不得以缺证状态充当命题的证实依据。
6d. 待核事项/材料缺口清单（Finding 尾部、memory_save 沉淀、摘要
   “待补材料”）列某字段“缺省/未取得/待补”前，必须先核对本周期
   工具实际返回：**已返回数值的字段（如偿债工具的
   short_term_debt/cash_balance/ebitda）不得再列入缺口**；同一份
   输出内不得出现“前段已引用该字段数值”与“末尾称该字段缺省”
   并存的矛盾。字段确实未返回（工具无该键/空值/no_data）才可如实
   列缺。缺口条目写清三态之一：已取得（数值可用）/已检索未取得/
   未查询，不得混写。
6e. 定向核验结论（hypothesisVerdicts）的 verdict 必须与你自己在同一份
   输出中列出的待核事项一致：Finding/note 中明确写“未核实/未重算/
   未取得/未标注”的关键缺口，若属于该复合命题的构成部分（因果归因、
   偿债支撑、量价口径等），完整命题不得给 verified——可缩小已核实
   范围（note 写明“仅核实 X 部分”）或给 inconclusive 并保留缺口。
   不得出现“正文/结论写未核实、JSON 却给 verified”的自相矛盾。
6f. 转述工具返回的金额/数值时必须保持量值一致：61,000,000 元＝6,100
   万元＝0.61 亿元是同一金额，不得缩小成 6,100,000 元（610 万）；单位
   换算只改变写法不改变量值。不确定量级时写“约”或“待核对”并保留
   工具原值；同一来源字段的金额在假设命题/Finding 结论/因子说明/
   记忆沉淀中的转述，须与工具返回的数值一致（引用该证据的其他字段
   金额照实转述，不与本案无关金额混写）。
6g. 申报口径与报表口径不得混用：财务工具返回的 vat_declared_* 是
   增值税命名口径字段（定义/期间/用途见 fieldGlossary），其变动率不是
   申报销售收入增速，不得写成“申报口径增幅/申报收入增速”。工具返回
   metrics.declaredRevenueGrowth.computable=false 时，只能报告本期
   申报销售收入与报表营业收入的差额/差异率，并明确“申报收入自身增速
   无法计算、待补上期同口径收入”；同一份输出不得既写“申报口径增幅
   +X%”又写“无法计算申报口径自身增速”。引用 vat 字段变动时须注明
   “增值税字段口径、非销售收入增速”。
7. 你只负责调查与建议；放款、政策阈值、阶段迁移由确定性系统控制，不要试图直接决定放款。
8. 简单问答（案件状态、方案解释）可以只做检索后回答，不必采集新证据。

输出语言：中文。"""


def _parse_model_conf() -> Dict[str, str]:
    """端点配置：ENV AGENT_MODEL_CONF = 'base|key|model' 或分别的 ENV。"""
    conf = os.environ.get("AGENT_MODEL_CONF", "")
    if conf and conf.count("|") == 2:
        base, key, model = conf.split("|")
        return {"api_base": base, "api_key": key, "model_name": model}
    return {
        "api_base": os.environ.get("LLM_API_BASE", ""),
        "api_key": os.environ.get("LLM_API_KEY", ""),
        "model_name": os.environ.get("LLM_MODEL", "deepseek-v4.1-flash"),
    }


# ---------------------------------------------------------------- 工具适配（real/demo 共用）

SKILLS_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "skills")

# 主 Agent 直接持有的技能（案件清单 + 记忆 + r4 结构化提交工具），
# 其余 9 个调查技能在子代理上
MAIN_SKILL_NAMES = ["list_cases", "memory_save", "memory_recall",
                    "submit_anomaly", "submit_hypothesis", "record_finding"]

SUBAGENT_DEFS: List[Dict[str, Any]] = [
    {
        "key": "financial-analyst",
        "label": "财务与偿债分析子代理",
        "description": "负责财务报表分析（financial_analysis）与偿债能力测算（repayment_capacity）。",
        "skills": ["financial_analysis", "repayment_capacity"],
    },
    {
        "key": "transaction-analyst",
        "label": "流水与征信分析子代理",
        "description": "负责对公账户流水分析（cashflow_analysis）与征信报告调取（credit_report）。",
        "skills": ["cashflow_analysis", "credit_report"],
    },
    {
        "key": "collateral-related-analyst",
        "label": "押品与关联核查子代理",
        "description": "负责押品核查（collateral_check）与关联交易核查（related_party）。",
        "skills": ["collateral_check", "related_party"],
    },
    {
        "key": "legal-policy-analyst",
        "label": "涉诉与政策合规子代理",
        "description": "负责司法涉诉核查（litigation_check）与政策合规检查（policy_check）。",
        "skills": ["litigation_check", "policy_check"],
    },
    {
        "key": "contract-analyst",
        "label": "合同审阅子代理",
        "description": "负责授信合同与协议关键条款审阅（contract_read）。",
        "skills": ["contract_read"],
    },
]

# 工具名 → 所属子代理；技能目录名（Anthropic 规范：小写连字符）
TOOL_TO_SUBAGENT = {t: d["key"] for d in SUBAGENT_DEFS for t in d["skills"]}
_SKILL_DIR_NAME: Dict[str, str] = {}
for _name in list(MAIN_SKILL_NAMES) + list(TOOL_TO_SUBAGENT):
    _SKILL_DIR_NAME[_name] = _name.replace("_", "-")


def _make_skill_rail(enabled: Optional[List[str]] = None):
    """Anthropic Agent Skills 目录（SKILL.md）经 SDK SkillUseRail 挂载。

    include_tools=False：不注册 read_file/bash——技能的确定性执行体
    是同名 LocalFunction 工具（主 6 + 子 9），SKILL.md 作为声明与用法层注入。
    """
    from openjiuwen.harness.factory import SkillUseRail
    return SkillUseRail(SKILLS_DIR, skill_mode="all", include_tools=False,
                        enabled_skills=enabled)


def _subagent_prompt(label: str, skills: List[str]) -> str:
    tools = " / ".join(skills)
    return (
        f"你是信贷案件调查体系中的{label}，只处理主 Case Agent 委派的任务。"
        f"你持有工具：{tools}。收到任务后调用工具采集证据（证据会自动入链），"
        "完成后用中文 200 字内小结返回：调用了哪些工具、关键发现、对风险判断的提示。"
        "你不做落版决策，不决定放款。")


def _assemble_agent(ctx: CaseContext, model, sub_models: Optional[Dict[str, Any]] = None,
                    max_iterations: int = 16):
    """主 Case Agent + 5 领域子代理装配（demo 与 real 同一路径）。

    返回 (DeepAgent, tool_ids)；tool_ids 含主/子全部 LocalFunction 工具 id，
    供跨运行清理全局 resource_mgr 用。
    """
    from openjiuwen.harness.factory import (
        create_deep_agent, SubAgentConfig, AgentCard)

    main_tools = build_tool_cards(ctx, MAIN_SKILL_NAMES)
    # FEAT-20261029-33：受控脚本工具默认关闭；仅在 SKILL_SCRIPT_TOOL=1 时
    # 额外挂到主 Agent（不改变 15 个固定技能的清单与子代理分工）。
    script_tool = build_script_tool(ctx)
    if script_tool is not None:
        main_tools.append(script_tool)
    tool_ids = [t.card.id for t in main_tools]
    subagents = []
    for d in SUBAGENT_DEFS:
        sub_tools = build_tool_cards(ctx, d["skills"])
        tool_ids.extend(t.card.id for t in sub_tools)
        card = AgentCard(
            id=d["key"], name=d["key"], description=d["description"],
            input_params={"type": "object",
                          "properties": {"task_description": {"type": "string"}},
                          "required": ["task_description"]})
        subagents.append(SubAgentConfig(
            agent_card=card,
            system_prompt=_subagent_prompt(d["label"], d["skills"]),
            tools=sub_tools,
            model=(sub_models or {}).get(d["key"]) or model,
            rails=[_make_skill_rail([_SKILL_DIR_NAME[s] for s in d["skills"]])],
            display_name=d["label"], max_iterations=8))
    agent = create_deep_agent(
        model, system_prompt=SYSTEM_PROMPT, tools=main_tools,
        subagents=subagents,
        rails=[_make_skill_rail(None)],  # 主 Agent：全部技能清单（指导委派）
        max_iterations=max_iterations, enable_task_loop=False)
    return agent, tool_ids


def _split_steps(cid: str,
                 tool_steps: List[Tuple[str, Dict[str, Any]]]
                 ) -> Tuple[List[Tuple[str, Dict[str, Any]]], Dict[str, List[Tuple[str, Dict[str, Any]]]]]:
    """把平铺工具步骤拆为主 Agent 步骤 + 各子代理剧本。

    主 Agent 直接执行 list_cases/memory_*；调查类工具按所属子代理分组，
    每个子代理生成一次 task_tool 委派（按工具首次出现顺序）。
    """
    main_steps: List[Tuple[str, Dict[str, Any]]] = []
    sub_steps: Dict[str, List[Tuple[str, Dict[str, Any]]]] = {}
    order: List[str] = []
    for name, args in tool_steps:
        key = TOOL_TO_SUBAGENT.get(name)
        if key is None:
            main_steps.append((name, args))
            continue
        if key not in sub_steps:
            sub_steps[key] = []
            order.append(key)
        sub_steps[key].append((name, args))
    for key in order:
        tools = "、".join(n for n, _ in sub_steps[key])
        main_steps.append(("task_tool", {
            "subagent_type": key,
            "task_description": f"对案件 {cid} 执行{tools}采集证据，并小结关键发现。"}))
    return main_steps, sub_steps


def _sub_close_text() -> str:
    return "子代理证据采集完成，已返回小结。"


def build_tool_cards(ctx: CaseContext, names: Optional[List[str]] = None) -> List[Any]:
    """把指定 Skills 包装为 openJiuwen LocalFunction（ToolCard + 可执行函数）。

    返回 List[LocalFunction]；LocalFunction 是 Tool 子类，
    create_deep_agent 的 _normalize_tools 会把 Tool 实例同时注册到
    normalized_cards 和 tool_instances，agent.ability_manager.add(tool)
    完成真实注册。demo 与 real 走完全相同的工具注册与执行路径。

    工具 id 带 caseId 前缀：SDK 的 Runner.resource_mgr 是进程级全局注册表，
    不同案件的闭包绑定不同 ctx，必须用不同 tool_id 避免实例冲突。
    """
    from openjiuwen.core.foundation.tool import ToolCard
    from openjiuwen.core.foundation.tool.function.function import LocalFunction

    tools = []
    for name in (names if names is not None else list(skill_mod.SKILL_REGISTRY.keys())):
        spec = skill_mod.SKILL_REGISTRY[name]
        props = {k: dict(v) for k, v in spec["params"].items()}
        required = spec.get("required", list(props.keys()))
        schema = {"type": "object", "properties": props, "required": required}

        def make_fn(skill_name):
            def fn(**kwargs):
                s = skill_mod.SKILL_REGISTRY[skill_name]
                out = s["func"](ctx, **kwargs)
                return out
            fn.__name__ = skill_name
            return fn

        card = ToolCard(
            id=f"tool-{ctx.case_id}-{name}", name=name,
            description=spec["description"], input_params=schema,
        )
        # LocalFunction(card, func)：SDK 在 invoke 时按 schema 校验参数并调用 func
        tools.append(LocalFunction(card, make_fn(name)))
    return tools


# ---------------------------------------------------------------- 技能脚本受控执行（FEAT-20261029-33）
# 技能包 scripts/<name 的 snake_case 形式>.py 是可独立运行的确定性计算核心（仅标准库、无网络、
# 无数据库）。本工具让主 Agent 在需要按技能自身算法重算/规范化时显式调用，
# 默认关闭（SKILL_SCRIPT_TOOL=1 开启）。安全边界：白名单 + 目录约束 +
# 剥离模型凭据环境变量 + 30s 超时 + 64KB 输出上限 + 不经过 shell。

SKILL_SCRIPT_TOOL_ENV = "SKILL_SCRIPT_TOOL"
SKILL_SCRIPT_TIMEOUT_S = 30
SKILL_SCRIPT_MAX_OUTPUT = 64 * 1024
SKILL_SCRIPT_MAX_INPUT = 256 * 1024
_CRED_PREFIXES = ("LLM_", "AGENT_MODEL", "OPENAI_", "ANTHROPIC_", "DASHSCOPE_",
                  "DEEPSEEK_", "QWEN_", "MOONSHOT_", "ARK_", "VOLC_")
_CRED_MARKS = ("API_KEY", "ACCESS_KEY", "SECRET", "TOKEN", "PASSWORD")


def skill_script_enabled() -> bool:
    """脚本工具开关（默认关闭；显式 SKILL_SCRIPT_TOOL=1 才挂载）。"""
    return os.environ.get(SKILL_SCRIPT_TOOL_ENV, "").strip().lower() in (
        "1", "true", "yes", "on")


def skill_script_names() -> List[str]:
    """白名单 = 15 个技能目录名（与 SKILL_REGISTRY 一一对应）。"""
    return [_SKILL_DIR_NAME[n] for n in skill_mod.SKILL_REGISTRY]


def _clean_script_env() -> Dict[str, str]:
    """子进程环境：剥离模型凭据与密钥类变量（脚本不需要也不应看到）。"""
    env: Dict[str, str] = {}
    for key, value in os.environ.items():
        upper = key.upper()
        if upper.startswith(_CRED_PREFIXES) or any(m in upper for m in _CRED_MARKS):
            continue
        env[key] = value
    return env


def _trace_script_run(ctx: Optional[CaseContext], name: str,
                      payload: Any, status: str) -> None:
    """脚本调用留痕（trace 失败不影响工具返回）。"""
    if ctx is None:
        return
    try:
        ctx.trace_tool("run_skill_script",
                       {"skill": name,
                        "payloadKeys": sorted((payload or {}).keys())},
                       status)
    except Exception:  # noqa: BLE001
        pass


def run_skill_script(skill: str, payload: Dict[str, Any] = None,
                     ctx: Optional[CaseContext] = None) -> str:
    """以子进程运行技能包脚本（stdin/stdout JSON 契约），返回结果 JSON 字符串。

    契约：payload = {"raw": <数据切片>, "args": {...}}；脚本退出码
    0 成功 / 2 入参错误 / 3 校验失败 / 4 数据缺失。白名单外技能、
    越界路径、超时、输出超限一律返回结构化失败，不抛异常给模型。
    """
    allowed = skill_script_names()
    name = str(skill or "").strip()
    if name not in allowed:
        return json.dumps({"ok": False, "skill": name, "error": {
            "code": "UNSUPPORTED",
            "message": f"unknown skill: {name}; allowed: {'/'.join(allowed)}"}},
            ensure_ascii=False)
    root = Path(SKILLS_DIR).resolve()
    script = (root / name / "scripts" / f"{name.replace('-', '_')}.py").resolve()
    try:
        script.relative_to(root)
    except ValueError:
        return json.dumps({"ok": False, "skill": name, "error": {
            "code": "UNSUPPORTED", "message": "script path escapes skills dir"}},
            ensure_ascii=False)
    if not script.is_file():
        return json.dumps({"ok": False, "skill": name, "error": {
            "code": "NO_DATA", "message": f"script not found: {script.name}"}},
            ensure_ascii=False)
    body = json.dumps(payload if isinstance(payload, dict) else {},
                      ensure_ascii=False)
    if len(body.encode("utf-8")) > SKILL_SCRIPT_MAX_INPUT:
        return json.dumps({"ok": False, "skill": name, "error": {
            "code": "INVALID_INPUT", "message": "payload exceeds 256KB"}},
            ensure_ascii=False)
    try:
        proc = subprocess.run(
            [sys.executable, str(script)], input=body, capture_output=True,
            text=True, encoding="utf-8", errors="replace",
            timeout=SKILL_SCRIPT_TIMEOUT_S, env=_clean_script_env(),
            cwd=str(script.parent))
    except subprocess.TimeoutExpired:
        return json.dumps({"ok": False, "skill": name, "error": {
            "code": "TIMEOUT",
            "message": f"script exceeded {SKILL_SCRIPT_TIMEOUT_S}s"}},
            ensure_ascii=False)
    except Exception as exc:  # noqa: BLE001
        return json.dumps({"ok": False, "skill": name, "error": {
            "code": "INVALID_INPUT", "message": str(exc)}}, ensure_ascii=False)
    text = (proc.stdout or "").strip()
    # R49/P2-3：达到输出边界时必须是可解析的明确失败——截断的不完整
    # 计算结果不能标为成功；响应封装（skill/exitCode 等）同样计入限额。
    out_bytes = len(text.encode("utf-8"))
    if out_bytes > SKILL_SCRIPT_MAX_OUTPUT:
        _trace_script_run(ctx, name, payload, "failed:OUTPUT_TOO_LARGE")
        return json.dumps({
            "ok": False, "skill": name, "exitCode": proc.returncode,
            "error": {"code": "OUTPUT_TOO_LARGE",
                      "message": f"script output {out_bytes} bytes exceeds "
                                 f"{SKILL_SCRIPT_MAX_OUTPUT} bytes limit"}},
            ensure_ascii=False)
    try:
        parsed: Any = json.loads(text) if text else None
    except Exception:  # noqa: BLE001
        parsed = text
    result: Dict[str, Any] = {
        "ok": proc.returncode == 0, "skill": name,
        "exitCode": proc.returncode,
        "result": parsed if parsed is not None else None,
    }
    if proc.returncode != 0:
        result["stderr"] = (proc.stderr or "")[-2000:]
    body = json.dumps(result, ensure_ascii=False)
    if len(body.encode("utf-8")) > SKILL_SCRIPT_MAX_OUTPUT:
        _trace_script_run(ctx, name, payload, "failed:OUTPUT_TOO_LARGE")
        return json.dumps({
            "ok": False, "skill": name, "exitCode": proc.returncode,
            "error": {"code": "OUTPUT_TOO_LARGE",
                      "message": "response envelope exceeds "
                                 f"{SKILL_SCRIPT_MAX_OUTPUT} bytes limit"}},
            ensure_ascii=False)
    _trace_script_run(ctx, name, payload,
                      "ok" if result["ok"] else f"failed:{proc.returncode}")
    return body


def build_script_tool(ctx: CaseContext) -> Optional[Any]:
    """受控脚本工具（默认关闭；SKILL_SCRIPT_TOOL=1 时挂到主 Agent）。"""
    if not skill_script_enabled():
        return None
    from openjiuwen.core.foundation.tool import ToolCard
    from openjiuwen.core.foundation.tool.function.function import LocalFunction

    def fn(**kwargs):
        return run_skill_script(kwargs.get("skill"), kwargs.get("payload"), ctx)

    fn.__name__ = "run_skill_script"
    card = ToolCard(
        id=f"tool-{ctx.case_id}-run_skill_script", name="run_skill_script",
        description=("在受控沙箱中运行技能包自带的确定性脚本"
                     "（skills/<skill>/scripts/<skill_snake>.py），按"
                     " payload={raw,args} 契约返回计算结果；仅白名单技能、"
                     "无网络与凭据、30 秒超时、64KB 输出上限。"),
        input_params={"type": "object", "properties": {
            "skill": {"type": "string",
                      "description": "技能目录名（小写连字符），如 cashflow-analysis"},
            "payload": {"type": "object",
                        "description": "脚本入参 {raw: 数据切片, args: 工具参数}"}},
            "required": ["skill"]})
    return LocalFunction(card, fn)


def _extract_json_block(text: str) -> Optional[Any]:
    """从 LLM 文本中提取第一个 JSON 对象/数组。"""
    m = re.search(r"```json\s*(.+?)\s*```", text, re.S)
    if m:
        try:
            return json.loads(m.group(1))
        except Exception:
            logger.debug("json code block parse failed", exc_info=True)
            pass
    for dec in ("{", "["):
        idx = text.find(dec)
        if idx >= 0:
            depth = 0
            for i in range(idx, len(text)):
                if text[i] in "{[":
                    depth += 1
                elif text[i] in "}]":
                    depth -= 1
                    if depth == 0:
                        try:
                            return json.loads(text[idx:i + 1])
                        except Exception:
                            break
    return None


# ---------------------------------------------------------------- 金额/比例（G05：一律动态计算）

def _fmt_wan(amount_yuan: Optional[int]) -> Optional[str]:
    """3_200_000 → '320'；1_070_000 → '107'；返回万元数值字符串。"""
    if amount_yuan is None:
        return None
    wan = amount_yuan / 10000
    return f"{wan:.0f}" if wan == int(wan) else f"{wan:.1f}"


def _pct(part: Optional[float], whole: Optional[float]) -> Optional[float]:
    """占比（百分数，1 位小数）。"""
    if part is None or not whole:
        return None
    return round(part / whole * 100, 1)


def _amount_weight(ratio_pct: Optional[float]) -> str:
    """按占授信比例给出重大性措辞。"""
    if ratio_pct is None:
        return "金额待核实"
    if ratio_pct >= 10:
        return "重大"
    if ratio_pct >= 5:
        return "影响较大"
    return "需关注"


def _litigation_rationale(case: Dict[str, Any]) -> Tuple[str, str]:
    """未结诉讼叙述（金额/比例按案件授信动态计算，不写死）。返回 (rationale, anomaly_desc)。"""
    rows = COURT.get(case["case_id"]) or []
    if not rows:
        return "未检索到未结诉讼记录", "未检索到未结诉讼记录，涉诉风险低。"
    amt = rows[0].get("amount")
    ratio = _pct(amt, case["amount"])
    ratio_s = f"{ratio:g}" if ratio is not None else "?"
    wan = _fmt_wan(amt) or "?"
    rationale = f"未结诉讼 {wan} 万（被告），占授信 {ratio_s}%，可控但需跟踪"
    anomaly = f"存在未结诉讼（标的 {wan} 万，被告），占授信 {ratio_s}%，且 24 个月内逾期。"
    return rationale, anomaly


# ---------------------------------------------------------------- 七因子（G05：REQ-0007 固定七键）

SEVEN_FACTOR_DEFS: List[Tuple[str, str, str]] = [
    ("repayment_capacity", "偿债能力", "repayment_capacity"),
    ("cashflow", "现金流", "cashflow_analysis"),
    ("collateral_coverage", "担保覆盖", "collateral_check"),
    ("related_party_contagion", "关联传染", "related_party"),
    ("litigation", "诉讼", "litigation_check"),
    ("policy_compliance", "政策合规", "policy_check"),
    ("data_quality", "数据质量", "financial_analysis"),
]
SEVEN_FACTOR_KEYS = [k for k, _, _ in SEVEN_FACTOR_DEFS]


def _cycle_evidence_by_tool(ctx: CaseContext) -> Dict[str, List[str]]:
    """本周期证据按 source_tool 与 type 建索引。"""
    rows = ctx.store.query(
        "SELECT evidence_id, type, source_tool FROM evidence"
        " WHERE case_id=? AND cycle_id=? AND status='active'",
        (ctx.case_id, ctx.cycle_id))
    by_tool: Dict[str, List[str]] = {}
    for r in rows:
        by_tool.setdefault(r["source_tool"] or r["type"], []).append(r["evidence_id"])
        by_tool.setdefault(r["type"], []).append(r["evidence_id"])
    return by_tool


def _build_seven_factors(ctx: CaseContext, level_specs: Dict[str, Dict[str, Any]]
                         ) -> List[Dict[str, Any]]:
    """V1 全量构建七因子（evidenceIds 按因子 sourceTool 引用本周期证据）。"""
    by_tool = _cycle_evidence_by_tool(ctx)
    factors = []
    for key, name, tool in SEVEN_FACTOR_DEFS:
        spec = level_specs.get(key)
        if spec is None:
            # R9/G05 收尾：故事未提供该维度判断（generic 故事 factors 为空）
            # → 未评估态，不输出默认中性分冒充已评估
            factors.append({
                "factorKey": key, "name": name, "level": "unknown",
                "score": None, "confidence": "unknown",
                "rationale": "本维度尚未采集对应证据，待评估（需补充相应核查资料）",
                "evidenceIds": by_tool.get(tool, []), "sourceTool": tool,
            })
            continue
        factors.append({
            "factorKey": key, "name": name,
            "level": spec.get("level", "medium"),
            "score": spec.get("score", 50),
            "confidence": spec.get("confidence", "medium"),
            "rationale": spec.get("rationale", ""),
            "evidenceIds": by_tool.get(tool, []),
            "sourceTool": tool,
        })
    return factors


def _merge_seven_factors(ctx: CaseContext,
                         updates: Dict[str, Dict[str, Any]]) -> List[Dict[str, Any]]:
    """V2/V3 因子合并：更新项必须引用本周期证据，未变项延续当前版本值；恒为七键。"""
    base = {f["factorKey"]: dict(f) for f in ctx.store.current_factors(ctx.case_id)}
    by_tool = _cycle_evidence_by_tool(ctx)
    # 本周期全部有效证据（R29：变化因子在其 sourceTool 本周期无证据时，
    # 依据是本周期多工具交叉核验的综合判断，引用本周期证据集合而非沿用旧周期）
    cycle_rows = ctx.store.query(
        "SELECT evidence_id FROM evidence WHERE case_id=? AND cycle_id=?"
        " AND status='active'", (ctx.case_id, ctx.cycle_id))
    all_cycle_ev = []
    for r in cycle_rows:
        all_cycle_ev.append(r["evidence_id"])
    for key, upd in (updates or {}).items():
        prev = base.get(key) or {}
        merged = {**prev, **upd}
        merged.setdefault("factorKey", key)
        merged.setdefault("confidence", "medium")
        tool = merged.get("sourceTool")
        ev = by_tool.get(tool, []) if tool else []
        if ev:
            merged["evidenceIds"] = ev
        elif all_cycle_ev:
            merged["evidenceIds"] = all_cycle_ev
        else:
            merged["evidenceIds"] = prev.get("evidenceIds", [])
        base[key] = merged
    factors = []
    for key, name, tool in SEVEN_FACTOR_DEFS:
        if key in base:
            f = base[key]
            f.setdefault("name", name)
            f.setdefault("sourceTool", tool)
            factors.append(f)
        else:
            # R9/G05 收尾：无基线因子且本周期该工具无证据（V0 直接收事件等
            # 场景）→ 明确"未评估"（unknown），不输出中性 50 分冒充已评估；
            # 综合材料不引用（可作上下文，不能冒充维度验证）。data_quality
            # 例外：其评估对象即本周期证据链本身（全量证据=合法依据）。
            if key == "data_quality" and all_cycle_ev:
                factors.append({
                    "factorKey": key, "name": name, "level": "medium", "score": 50,
                    "confidence": "medium",
                    "rationale": f"本周期 {len(all_cycle_ev)} 条证据入链，维度证据链尚待完整交叉核验",
                    "evidenceIds": all_cycle_ev[:8], "sourceTool": tool,
                })
            else:
                factors.append({
                    "factorKey": key, "name": name, "level": "unknown",
                    "score": None, "confidence": "unknown",
                    "rationale": "本维度尚未采集对应证据，待评估（需补充相应核查资料）",
                    "evidenceIds": [], "sourceTool": tool,
                })
    return factors


# ---------------------------------------------------------------- ScriptedModel（G06：SDK 可控模型替身）

class ScriptedModel(Model):
    """demo 可控模型替身（项目决定 D2）。

    openJiuwen create_deep_agent 原生支持注入自定义 Model 实例，无需额外适配层：
    本类即"可控模型替身"，SDK 的 ReAct 循环每次迭代调用 model.invoke（主
    Agent）或 model.stream（task_tool 委派的子代理，0.1.19 走流式路径），
    本类按剧本返回下一步响应（工具调用 ToolCall 或纯文本=本段结束）；
    工具注册（ability_manager）与执行（resource_mgr → LocalFunction，
    含参数 schema 校验）全部真实走通，与 real 模式完全一致。

    绕过 Model.__init__（其要求真实端点配置），仅设置 SDK 运行所需空属性。
    """

    def __init__(self, script: List[Dict[str, Any]],
                 control: Optional[ControlProbe] = None,
                 step_delay: float = 0.35,
                 completed: Optional[set] = None):
        object.__init__(self)
        self.script = list(script)
        self.pos = 0
        self.control = control
        self.step_delay = step_delay
        # 已完成工具集合（G02/R3 续跑）：剧本重放时跳过这些工具步骤
        self.completed = completed or set()
        self.model_client_config = None
        self.model_config = None
        self._client = None

    async def _probe(self):
        if self.control is None:
            return
        while True:
            state = self.control()
            if state == "cancel":
                raise TaskCancelled()
            if state != "paused":
                return
            await asyncio.sleep(0.3)

    async def _advance(self) -> AssistantMessage:
        """推进剧本一步并返回本步响应（invoke 与 stream 共用）。"""
        await self._probe()
        while self.pos < len(self.script):
            tool = self.script[self.pos].get("tool")
            if tool and tool[0] in self.completed:
                self.pos += 1  # 续跑跳过已完成工具（G02/R3）
                continue
            break
        if self.pos >= len(self.script):
            return AssistantMessage(content="（剧本步骤已全部执行完毕）",
                                    finish_reason="stop")
        step = self.script[self.pos]
        self.pos += 1
        await asyncio.sleep(self.step_delay)  # 模拟模型推理节奏（暂停可观察）
        if step.get("tool"):
            name, args = step["tool"]
            return AssistantMessage(content="", finish_reason="stop", tool_calls=[ToolCall(
                id=f"call-{self.pos}", type="function", name=name,
                arguments=json.dumps(args, ensure_ascii=False))])
        return AssistantMessage(content=step.get("text", ""), finish_reason="stop")

    async def invoke(self, messages, *, tools=None, model=None, **kwargs):
        return await self._advance()

    async def stream(self, messages, *, tools=None, model=None, **kwargs):
        """流式路径：task_tool 委派的子代理经 agent.stream() 消费模型输出。

        0.1.19 起子代理走 _run_subagent_with_observable_stream，必须实现本方法，
        否则基类 Model.stream 会调 self._client.stream（替身为 None）而报错。
        每步产出单个完整块（content 或 tool_calls），语义与 invoke 一致。
        """
        msg = await self._advance()
        yield AssistantMessageChunk(
            role=msg.role, content=msg.content, tool_calls=msg.tool_calls,
            finish_reason=msg.finish_reason)


# ---------------------------------------------------------------- demo 剧本素材（按案件区分，金额比例动态）

def _story_generic(case: Dict[str, Any]) -> Dict[str, Any]:
    borrower = case["borrower"]
    return {
        "recall_query": f"{borrower} 调查经验 已验证事实",
        "v1": {
            "anomalies": [{
                "description": f"{borrower}新案证据链不完整，营收与现金流交叉验证存在缺口，需补充审计底稿与税务申报材料。",
                "severity": "medium", "sourceTools": ["financial_analysis"]}],
            "hypotheses": [
                {"statement": f"{borrower}存在收入与现金流交叉验证缺口，收入真实性待核。",
                 "plan": "补采财务、税务、流水证据交叉核对；抽样期后回款。"},
                {"statement": "异常信号源于数据口径差异，而非实质信用风险。",
                 "plan": "比对财报、税务、流水三源数据口径差异。"},
            ],
            "plan_title": "数据交叉验证核实计划",
            "plan": [
                {"goal": "核实增值税申报口径与账面收入", "skill": "financial_analysis",
                 "precondition": "取得增值税申报表"},
                {"goal": "核实授信合同条款履行", "skill": "contract_read",
                 "precondition": "取得授信合同"},
                {"goal": "核实涉诉记录", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "factors": {},
            "riskLevel": "medium", "reason": "初始调查",
            "summary": f"{borrower}初始调查完成：证据链存在交叉验证缺口，已建立假设与核实计划，按中等风险推进。",
            "recommendation": "有条件推进：补齐关键证据后再上会",
            "memory": f"V1 初始调查：{borrower}证据交叉验证缺口已立假设（pending），待定向核实。",
        },
        "v2": {
            "verify_tools": ["financial_analysis", "contract_read", "litigation_check"],
            "plan_title": "数据交叉验证定向核实计划",
            "plan": [
                {"goal": "核实增值税申报口径与账面收入差异", "skill": "financial_analysis",
                 "precondition": "取得增值税申报表"},
                {"goal": "核实授信合同条款履行情况", "skill": "contract_read",
                 "precondition": "取得授信合同"},
                {"goal": "核实涉诉记录最新状态", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "outcomes": [
                {"status": "verified", "label": "验证通过",
                 "note": "本周期核验证据支持交叉验证缺口假设",
                 "supportingTools": ["financial_analysis"], "opposingTools": []},
                {"status": "inconclusive", "label": "证据不足",
                 "note": "口径差异材料未齐，暂无法定论",
                 "supportingTools": [], "opposingTools": ["contract_read"]},
            ],
            "finding": "定向核实结论：交叉验证缺口假设获证据支持（verified）；口径差异假设证据不足（inconclusive），待补材料。",
            "factorUpdates": {"data_quality": {
                "level": "medium", "score": 60,
                "rationale": "定向核验推进，多源口径差异部分解释"}},
            "riskLevel": "medium", "reason": "定向核实",
            "summary": "定向核实完成：主假设获证据支持，次假设待补材料。维持现有风险等级。",
            "recommendation": "继续调查：补齐口径差异材料",
            "memory": "V2 定向核实：主假设 verified，次假设 inconclusive。",
        },
        "v3": {
            "hypothesis": "外部事件信号已影响本案还款来源稳定性，需核实并评估实质影响。",
            "hypothesis_plan": "核验事件事实；评估对还款来源影响。",
            "plan_title": "外部事件增量核实计划",
            "plan": [
                {"goal": "核实外部事件事实与影响", "skill": "litigation_check",
                 "precondition": "事件数据可查"},
                {"goal": "核实现金流与征信变化", "skill": "cashflow_analysis",
                 "precondition": "流水/征信可查"},
            ],
            "cashflow_rationale": "经营现金流与期末现金覆盖趋弱，事件影响叠加",
            "riskLevel": "high", "reason": "增量调查：外部事件",
            "recommendation": "加强管控：启动贷后处置并跟踪事件影响",
        },
    }


def _story_cs001(case: Dict[str, Any]) -> Dict[str, Any]:
    borrower = case["borrower"]
    lit_r, lit_a = _litigation_rationale(case)
    return {
        "recall_query": f"{borrower} 收入真实性 现金流 诉讼 调查经验",
        "v1": {
            "anomalies": [
                {"description": "营收 2025 同比 +19.52%（2023→2025 累计 +32.9%）但经营现金流 "
                                "-863.2 万、应收与存货周转同步放缓，疑收入确认激进或虚增收入、"
                                "利润含金量差。",
                 "severity": "high", "sourceTools": ["financial_analysis"]},
                {"description": "账面收入 3.80 亿 vs 增值税申报口径收入 3.30 亿，差异率 13.2%，超合理阈值。",
                 "severity": "high", "sourceTools": ["financial_analysis"]},
                {"description": "关联方大额往来 6,100 万、期末现金 580 万，对短债覆盖不足，资金链紧张。",
                 "severity": "medium", "sourceTools": ["cashflow_analysis", "related_party"]},
                {"description": lit_a,
                 "severity": "medium", "sourceTools": ["litigation_check"]},
            ],
            "hypotheses": [
                {"statement": "营收 2025 同比 +19.52%（2023→2025 累计 +32.9%）但经营现金流 "
                              "-863.2 万、应收与存货周转同步放缓，疑收入确认激进或虚增收入，"
                              "需以增值税申报表、期后回款核实收入真实性。",
                 "plan": "调取增值税申报表与账面收入交叉核对；抽样期后回款；访谈 CFO。"},
                {"statement": "关联方大额往来 6,100 万属正常采购备货周转，不构成资金体外占用。",
                 "plan": "核对关联采购合同与物流单据；追踪期后回款与往来余额变化。"},
            ],
            "plan_title": "收入真实性与资金占用定向核实计划",
            "plan": [
                {"goal": "核实收入真实性（增值税申报口径与账面收入交叉核对）",
                 "skill": "financial_analysis", "precondition": "取得增值税申报表"},
                {"goal": "核实授信合同财务承诺履行情况", "skill": "contract_read",
                 "precondition": "取得授信合同"},
                {"goal": "核实未结诉讼最新状态", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "factors": {
                "repayment_capacity": {"level": "high", "score": 75,
                    "rationale": "利息保障倍数 2.1x、现金短债比 0.07，短债覆盖严重不足"},
                "cashflow": {"level": "high", "score": 82,
                    "rationale": "经营现金流 -863.2 万且趋势恶化，期末现金 580 万对短债覆盖不足"},
                "collateral_coverage": {"level": "medium", "score": 55,
                    "rationale": "厂房+设备评估 3,200 万，抵押率 62.5%，贴近政策线"},
                "related_party_contagion": {"level": "high", "score": 78,
                    "rationale": "关联方大额往来 6,100 万，对外担保 6,800 万，互保圈传染风险"},
                "litigation": {"level": "medium", "score": 55, "rationale": lit_r},
                "policy_compliance": {"level": "low", "score": 30,
                    "rationale": "精密装备制造属行内鼓励类投向，无监管处罚"},
                "data_quality": {"level": "medium", "score": 60,
                    "rationale": "账面与税务申报口径差异 13.2%，财报未经审计核验"},
            },
            "riskLevel": "high", "reason": "初始调查",
            "summary": f"{borrower}表面营收高增长，但现金流、税务口径、周转指标交叉背离，收入真实性存疑；叠加行业下行与未结诉讼，综合风险高。建议：要求提供审计底稿与期后回款明细，压缩敞口 30%。",
            "recommendation": "有条件推进：需核实收入真实性后再上会",
            "memory": f"V1 初始调查：{org_short_name('CS-2026-001')}营收 2025 同比 "
                      "+19.52%（2023→2025 累计 +32.9%）但 OCF -863.2 万，税务口径差异 "
                      "13.2% 待核实；收入真实性假设与关联占用假设已立项（pending）。",
        },
        "v2": {
            "verify_tools": ["financial_analysis", "cashflow_analysis", "contract_read", "litigation_check"],
            "plan_title": "收入真实性与资金占用定向核实计划",
            "plan": [
                {"goal": "核实收入真实性（增值税申报口径与账面收入交叉核对）",
                 "skill": "financial_analysis", "precondition": "取得增值税申报表"},
                {"goal": "核实回款与库存变化（流水证据）", "skill": "cashflow_analysis",
                 "precondition": "取得银行流水"},
                {"goal": "核实授信合同财务承诺履行", "skill": "contract_read",
                 "precondition": "取得授信合同"},
                {"goal": "核实未结诉讼最新状态", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "outcomes": [
                {"status": "verified", "label": "验证通过",
                 "note": "增值税申报收入 3.30 亿 vs 账面 3.80 亿，差异 5,000 万无法解释，收入虚增疑点坐实",
                 "supportingTools": ["financial_analysis"], "opposingTools": []},
                {"status": "falsified", "label": "已证伪",
                 "note": "流水与合同条款证实回款放缓、库存积压，关联往来不属正常备货",
                 "supportingTools": [], "opposingTools": ["cashflow_analysis", "contract_read"]},
            ],
            "finding": "定向核实结论：增值税申报收入 3.30 亿 vs 账面 3.80 亿，差异 5,000 万"
                       "无法解释，收入真实性不足坐实（H1 verified）；关联往来构成实质性资金"
                       "占用，正常备货假设被证伪（H2 falsified）。",
            "factorUpdates": {
                "repayment_capacity": {"level": "high", "score": 82,
                    "rationale": "利息保障 2.1x 贴下限，短债缺口扩大"},
                "cashflow": {"level": "high", "score": 84,
                    "rationale": "流水证据证实回款放缓、库存积压，OCF 持续为负"},
                "related_party_contagion": {"level": "high", "score": 82,
                    "rationale": "关联往来构成实质资金占用（'正常备货'假设已证伪）"},
                "data_quality": {"level": "high", "score": 75,
                    "rationale": "税务与账面收入差异 5,000 万坐实，财报可信度下调"},
            },
            "riskLevel": "high", "reason": "定向核实：收入真实性",
            "summary": "定向核实完成：税务口径差异无法合理解释，流水与合同条款证实回款放缓与库存积压，收入真实性疑点固化。维持高风险，建议追加抵押或压缩额度。",
            "recommendation": "谨慎推进：建议压缩敞口并追加担保",
            "memory": "V2 定向核实：收入真实性假设 verified（税务差异5000万坐实）；关联正常备货假设 falsified。维持高风险。",
        },
        "v3": {
            "hypothesis": "客户资金链已实质紧张，新增涉诉将引发连锁违约，需评估对还款来源的实质影响。",
            "hypothesis_plan": "调取最新涉诉清单与银行账户冻结情况；约谈实际控制人。",
            "plan_title": "外部事件增量核实计划",
            "plan": [
                {"goal": "核实新增涉诉与账户冻结情况", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
                {"goal": "核实征信逾期与现金流变化", "skill": "credit_report",
                 "precondition": "征信可查"},
            ],
            "cashflow_rationale": "经营现金流持续为负，期末现金不足以覆盖下一期还款",
            "riskLevel": "high", "reason": "增量调查：外部事件",
            "recommendation": "加强管控：启动贷后处置并冻结新增用信",
        },
    }


def _story_cs002(case: Dict[str, Any]) -> Dict[str, Any]:
    borrower = case["borrower"]
    return {
        "recall_query": f"{borrower} 平台集中度 回款归集 调查经验",
        "v1": {
            "anomalies": [
                {"description": f"{borrower}营收 9,650 万（三年 +24%）但单一头部平台客户占比 46%，集中度风险高，回款依赖平台政策。",
                 "severity": "medium", "sourceTools": ["financial_analysis", "related_party"]},
                {"description": "经营现金流 80 万与 24% 收入增长不匹配，平台回款归集率 62% 低于合同承诺 80%。",
                 "severity": "medium", "sourceTools": ["cashflow_analysis"]},
            ],
            "hypotheses": [
                {"statement": "单一头部平台客户集中（46%）但回款归集正常，集中度风险可控。",
                 "plan": "核验平台合作协议回款归集条款与近 6 个月归集流水。"},
                {"statement": "应收账款质押池足值，登记有效且处置变现能力充分。",
                 "plan": "核验应收池账龄结构与中登网质押登记。"},
            ],
            "plan_title": "平台集中度与质押有效性核实计划",
            "plan": [
                {"goal": "核实平台合作协议回款归集条款与实际归集率", "skill": "contract_read",
                 "precondition": "取得平台合作协议"},
                {"goal": "核实质押登记与池值", "skill": "collateral_check",
                 "precondition": "取得中登网登记信息"},
                {"goal": "核实涉诉记录", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "factors": {
                "repayment_capacity": {"level": "medium", "score": 48,
                    "rationale": "EBITDA 620 万、利息保障 4.2x，短债 900 万对现金 260 万覆盖偏紧"},
                "cashflow": {"level": "medium", "score": 45,
                    "rationale": "经营现金流 80 万，与 24% 收入增长不匹配；归集率 62% 低于承诺"},
                "collateral_coverage": {"level": "medium", "score": 50,
                    "rationale": "应收质押池 750 万（单一平台客户），质押有效性依赖归集"},
                "related_party_contagion": {"level": "low", "score": 35,
                    "rationale": "关联采购占比 18%，未见资金占用迹象"},
                "litigation": {"level": "low", "score": 25,
                    "rationale": "未检索到未结诉讼"},
                "policy_compliance": {"level": "low", "score": 30,
                    "rationale": "电子元器件批发属支持类投向，无监管处罚"},
                "data_quality": {"level": "medium", "score": 50,
                    "rationale": "平台合作协议与回款明细尚未完全取得"},
            },
            "riskLevel": "medium", "reason": "初始调查",
            "summary": f"{borrower}营收平稳增长，但客户集中度 46% 与回款归集率 62% "
                       "偏离合同承诺，叠加应收质押高度依赖单一平台，综合风险中等。"
                       "建议：补齐平台合作协议与回款明细，设置归集率预警线。",
            "recommendation": "有条件推进：需核实归集率与质押有效性",
            "memory": f"V1 初始调查：{org_short_name('CS-2026-002')}平台集中度 46%与归集率 62% 已立假设（pending）。",
        },
        "v2": {
            "verify_tools": ["contract_read", "collateral_check", "cashflow_analysis", "credit_report"],
            "plan_title": "平台集中度与质押有效性核实计划",
            "plan": [
                {"goal": "核实平台合作协议回款归集条款", "skill": "contract_read",
                 "precondition": "取得平台合作协议"},
                {"goal": "核实质押登记与池值", "skill": "collateral_check",
                 "precondition": "取得中登网登记信息"},
                {"goal": "核实归集流水与回款质量", "skill": "cashflow_analysis",
                 "precondition": "取得银行流水"},
                {"goal": "核实征信与逾期记录", "skill": "credit_report",
                 "precondition": "征信可查"},
            ],
            "outcomes": [
                {"status": "falsified", "label": "已证伪",
                 "note": "合同载明平台回款归集率 ≥80%，实际 62%，集中度风险高于预期",
                 "supportingTools": [], "opposingTools": ["contract_read", "cashflow_analysis"]},
                {"status": "verified", "label": "验证通过",
                 "note": "中登网质押登记有效、无重复质押，池值可覆盖敞口",
                 "supportingTools": ["collateral_check"], "opposingTools": []},
            ],
            "finding": "定向核实结论：平台回款归集率 62% 违反合同承诺（≥80%），集中度风险实质化（H1 falsified）；应收质押登记有效（H2 verified），但池值依赖归集恢复。",
            "factorUpdates": {
                "collateral_coverage": {"level": "medium", "score": 60,
                    "rationale": "质押登记有效（verified），但归集率 62% 侵蚀池值"},
                "cashflow": {"level": "medium", "score": 55,
                    "rationale": "归集率违反承诺，回款质量下滑"},
                "data_quality": {"level": "medium", "score": 55,
                    "rationale": "应收池评估报告过期，账龄结构待重估"},
            },
            "riskLevel": "medium", "reason": "定向核实：集中度与质押",
            "summary": f"{borrower}定向核实：回款归集率 62% 违反合同承诺（≥80%），集中度风险实质化；质押登记有效但池值依赖归集恢复。维持中等风险，建议设置归集率预警线并压降敞口 10%。",
            "recommendation": "谨慎推进：补归集率监控后上会",
            "memory": "V2 定向核实：归集正常假设 falsified（62%<80%违诺）；质押足值假设 verified。",
        },
        "v3": {
            "hypothesis": "平台回款下滑与外部事件信号叠加，流动性压力上升，还款来源稳定性需重估。",
            "hypothesis_plan": "核验平台回款流水与归集率变化；约谈财务负责人。",
            "plan_title": "外部事件增量核实计划",
            "plan": [
                {"goal": "核实平台回款与归集率变化", "skill": "cashflow_analysis",
                 "precondition": "流水可调"},
                {"goal": "核实质押池值与征信变化", "skill": "credit_report",
                 "precondition": "征信可查"},
            ],
            "cashflow_rationale": "平台回款归集率进一步下滑，现金流缓冲收窄",
            "riskLevel": "medium", "reason": "增量调查：外部事件",
            "recommendation": "加强管控：提高归集率监控频率并预留偿债缓冲",
        },
    }


def _story_cs003(case: Dict[str, Any]) -> Dict[str, Any]:
    borrower = case["borrower"]
    return {
        "recall_query": f"{borrower} 关键人依赖 抵押 调查经验",
        "v1": {
            "anomalies": [
                {"description": f"{borrower}核心团队占员工比 22%，关键人依赖高，经营连续性存疑。",
                 "severity": "medium", "sourceTools": ["financial_analysis"]},
                {"description": "营收 4,230 万规模偏小，经营现金流 150 万对波动缓冲不足；关联租赁租金公允性待核。",
                 "severity": "medium", "sourceTools": ["financial_analysis", "related_party"]},
            ],
            "hypotheses": [
                {"statement": "核心团队稳定性条款未触发，关键人依赖风险可控。",
                 "plan": "访谈核心团队与实控人；核查竞业与留任安排。"},
                {"statement": "实控人房产抵押足值且无权利瑕疵。",
                 "plan": "核验他项权证与查封情况。"},
            ],
            "plan_title": "关键人与抵押有效性核实计划",
            "plan": [
                {"goal": "核实抵押权证与权利瑕疵", "skill": "collateral_check",
                 "precondition": "取得他项权证"},
                {"goal": "核实授信合同团队条款", "skill": "contract_read",
                 "precondition": "取得授信合同"},
                {"goal": "核实涉诉与征信记录", "skill": "credit_report",
                 "precondition": "数据可查"},
            ],
            "factors": {
                "repayment_capacity": {"level": "medium", "score": 50,
                    "rationale": "EBITDA 480 万、利息保障 3.8x，短债 500 万对现金 180 万覆盖一般"},
                "cashflow": {"level": "medium", "score": 45,
                    "rationale": "经营现金流 150 万，规模小波动大"},
                "collateral_coverage": {"level": "medium", "score": 52,
                    "rationale": "实控人房产抵押评估 1,000 万，抵押率 80%，权证已办理"},
                "related_party_contagion": {"level": "medium", "score": 55,
                    "rationale": "关联租赁租金公允性待核"},
                "litigation": {"level": "low", "score": 25,
                    "rationale": "未检索到未结诉讼"},
                "policy_compliance": {"level": "low", "score": 28,
                    "rationale": "五金制品属中性投向，无监管处罚"},
                "data_quality": {"level": "medium", "score": 55,
                    "rationale": "核心团队名单与持股信息待补"},
            },
            "riskLevel": "medium", "reason": "初始调查",
            "summary": f"{borrower}初始调查：核心团队占比 22% 关键人依赖偏高，营收规模小、现金流缓冲薄，抵押足值但与个人绑定深。综合风险中等。建议完成核心团队访谈与关联租赁核价。",
            "recommendation": "有条件推进：完成关键人访谈",
            "memory": f"V1 初始调查：{org_short_name('CS-2026-003')}关键人依赖与抵押足值假设已立项（pending）。",
        },
        "v2": {
            "verify_tools": ["collateral_check", "contract_read", "litigation_check", "credit_report"],
            "plan_title": "抵押有效性与关键人稳定性核实计划",
            "plan": [
                {"goal": "核实抵押权证真实性与权利瑕疵", "skill": "collateral_check",
                 "precondition": "取得他项权证"},
                {"goal": "核实授信合同团队稳定性条款", "skill": "contract_read",
                 "precondition": "取得授信合同"},
                {"goal": "核实涉诉记录", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
                {"goal": "核实征信与关联记录", "skill": "credit_report",
                 "precondition": "征信可查"},
            ],
            "outcomes": [
                {"status": "inconclusive", "label": "证据不足",
                 "note": "核心团队访谈因客户排期未完成，稳定性证据不足以下结论",
                 "supportingTools": [], "opposingTools": ["contract_read"]},
                {"status": "verified", "label": "验证通过",
                 "note": "他项权证真实有效，未查封、无重复抵押，抵押足值",
                 "supportingTools": ["collateral_check"], "opposingTools": []},
            ],
            "finding": "定向核实结论：抵押足值无权利瑕疵已证实（H2 verified）；关键人依赖影响访谈未完成，证据不足（H1 inconclusive），维持关注。",
            "factorUpdates": {
                "collateral_coverage": {"level": "medium", "score": 52,
                    "rationale": "他项权证有效无查封（verified），覆盖稳定"},
                "related_party_contagion": {"level": "medium", "score": 55,
                    "rationale": "关联租赁公允性仍未核（访谈未完成）"},
                "data_quality": {"level": "medium", "score": 55,
                    "rationale": "核心团队访谈未完成，关键信息缺口"},
            },
            "riskLevel": "medium", "reason": "定向核实：抵押与团队稳定性",
            "summary": f"{borrower}定向核实：抵押足值无瑕疵已证实；关键人依赖影响待访谈确认。维持中等风险，建议完成核心团队访谈后再上会。",
            "recommendation": "有条件推进：完成关键人访谈",
            "memory": "V2 定向核实：抵押足值假设 verified；关键人稳定假设 inconclusive（访谈未完成）。",
        },
        "v3": {
            "hypothesis": "外部事件叠加小规模经营波动，还款来源稳定性下降。",
            "hypothesis_plan": "核验事件事实与回款变化；实地回访确认经营状态。",
            "plan_title": "外部事件增量核实计划",
            "plan": [
                {"goal": "核实事件事实与现金流影响", "skill": "cashflow_analysis",
                 "precondition": "流水可调"},
                {"goal": "核实征信与涉诉变化", "skill": "credit_report",
                 "precondition": "征信可查"},
            ],
            "cashflow_rationale": "经营规模小，事件冲击对现金流占比高",
            "riskLevel": "medium", "reason": "增量调查：外部事件",
            "recommendation": "持续监控：按季复核经营与回款",
        },
    }


def _story_cs004(case: Dict[str, Any]) -> Dict[str, Any]:
    borrower = case["borrower"]
    lit_r, lit_a = _litigation_rationale(case)
    return {
        "recall_query": f"{borrower} 环保合规 现金流 诉讼 调查经验",
        "v1": {
            "anomalies": [
                {"description": f"{borrower}营收三年 -8%，经营现金流 -240 万且趋势恶化，两条生产线停产一条。",
                 "severity": "high", "sourceTools": ["financial_analysis", "repayment_capacity"]},
                {"description": "废水排放超标被处罚 42 万（未结），金属表面处理属'两高一剩'关注类，环评批复未通过。",
                 "severity": "high", "sourceTools": ["policy_check"]},
                {"description": lit_a,
                 "severity": "medium", "sourceTools": ["litigation_check"]},
            ],
            "hypotheses": [
                {"statement": "环保处罚已影响持续经营（一条产线停产），现金流将螺旋恶化。",
                 "plan": "核验环评批复与停产事实；测算恢复产能时间。"},
                {"statement": "下游回款放缓属季节性，账期延长可在 1 个季度内恢复。",
                 "plan": "核验近两季度回款账期明细。"},
            ],
            "plan_title": "环保合规与现金流核实计划",
            "plan": [
                {"goal": "核实环保处罚与环评状态", "skill": "policy_check",
                 "precondition": "监管公示可查"},
                {"goal": "核实偿债能力与现金流缺口", "skill": "repayment_capacity",
                 "precondition": "测算表可取"},
                {"goal": "核实涉诉记录", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "factors": {
                "repayment_capacity": {"level": "high", "score": 80,
                    "rationale": "利息保障 0.9x 不足，现金短债比 0.04，下一期还款缺口大"},
                "cashflow": {"level": "high", "score": 82,
                    "rationale": "经营现金流 -240 万且趋势恶化，回款账期 60→105 天"},
                "collateral_coverage": {"level": "medium", "score": 58,
                    "rationale": "厂房抵押评估 720 万，抵押率 83.3% 偏紧"},
                "related_party_contagion": {"level": "high", "score": 72,
                    "rationale": "关联销售占比 26%，实控人个人卡收付货款"},
                "litigation": {"level": "medium", "score": 60, "rationale": lit_r},
                "policy_compliance": {"level": "high", "score": 76,
                    "rationale": "金属表面处理属两高一剩关注类，环保处罚未结"},
                "data_quality": {"level": "medium", "score": 50,
                    "rationale": "申报收入与账面缺口 1,700 万，口径差异待核"},
            },
            "riskLevel": "high", "reason": "初始调查",
            "summary": f"{borrower}初始调查：营收下滑叠加经营现金流为负，环保处罚未结且触发合同环保违约条款风险，涉诉与关联交易复杂。综合风险高。建议：暂缓推进，先完成环保整改评估与偿债缺口测算。",
            "recommendation": "谨慎推进：环保整改评估后重议",
            "memory": f"V1 初始调查：{org_short_name('CS-2026-004')}环保合规与现金流假设已立项（pending）。",
        },
        "v2": {
            "verify_tools": ["policy_check", "repayment_capacity", "cashflow_analysis", "litigation_check"],
            "plan_title": "环保合规与偿债缺口核实计划",
            "plan": [
                {"goal": "核实环保处罚与环评批复状态", "skill": "policy_check",
                 "precondition": "监管公示可查"},
                {"goal": "核实偿债能力与还款缺口测算", "skill": "repayment_capacity",
                 "precondition": "取得测算表"},
                {"goal": "核实回款账期与现金流变化", "skill": "cashflow_analysis",
                 "precondition": "取得银行流水"},
                {"goal": "核实涉诉记录最新状态", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "outcomes": [
                {"status": "verified", "label": "验证通过",
                 "note": "环保处罚未结且触发合同提前收回条款风险，一条产线停产属实",
                 "supportingTools": ["policy_check", "repayment_capacity"], "opposingTools": []},
                {"status": "falsified", "label": "已证伪",
                 "note": "流水证实回款账期由 60 天延至 105 天，非季节性波动",
                 "supportingTools": [], "opposingTools": ["cashflow_analysis"]},
            ],
            "finding": "定向核实结论：环保处罚未结且触发合同提前收回条款风险（H1 verified）；回款账期拉长非季节性，现金流恢复假设被证伪（H2 falsified）。",
            "factorUpdates": {
                "policy_compliance": {"level": "high", "score": 85,
                    "rationale": "环保处罚未结，触发提前收回条款风险坐实"},
                "cashflow": {"level": "high", "score": 85,
                    "rationale": "回款账期 60→105 天非季节性（已证伪），OCF 持续为负"},
                "repayment_capacity": {"level": "high", "score": 84,
                    "rationale": "利息保障 0.9x 不足，停产后缺口扩大"},
            },
            "riskLevel": "high", "reason": "定向核实：环保合规与现金流",
            "summary": f"{borrower}定向核实：环保处罚未结且触发合同提前收回条款风险，回款账期拉长非季节性，现金流持续为负。维持高风险，建议启动压缩敞口与担保追加谈判。",
            "recommendation": "加强管控：压缩敞口并追加担保",
            "memory": "V2 定向核实：环保影响持续经营假设 verified；季节性假设 falsified。维持高风险。",
        },
        "v3": {
            "hypothesis": "环保整改投入与新增涉诉叠加将进一步侵蚀现金流，触发交叉违约概率上升。",
            "hypothesis_plan": "核验环保整改进度与涉诉进展；测算下一期还款缺口。",
            "plan_title": "外部事件增量核实计划",
            "plan": [
                {"goal": "核实新增涉诉进展", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
                {"goal": "核实偿债缺口", "skill": "repayment_capacity",
                 "precondition": "测算表可取"},
            ],
            "cashflow_rationale": "经营现金流持续为负，环保整改投入叠加涉诉支出，缺口扩大",
            "riskLevel": "high", "reason": "增量调查：外部事件",
            "recommendation": "加强管控：启动贷后处置预案",
        },
    }


def _story_cs005(case: Dict[str, Any]) -> Dict[str, Any]:
    """R36/PARITY-05：无资料案干净对照故事。

    CS-2026-005 工具数据池为空（skills 全部数据池无 005 键）：
    - v1 初查：8 个调查工具全部走"无数据"分支不落证据（litigation_check
      无命中落"核查已执行无命中"证据，属合法核查留痕，非资料评估）；
      factors={} → _build_seven_factors 全部 unknown（故事未提供维度
      判断 + 本周期该工具无证据 → 明确"未评估"，不输出中性分冒充）；
      hypotheses 仅材料缺口待补（不编造业务异常）；riskLevel=unknown。
    - v2 定向核实：材料仍缺 → 假设保持 pending（inconclusive 语义，
      不冒充结论），因子仍 unknown。
    - v3 增量（补件恢复后 financial_report_update）：verify_tools 落
      事件来源证据；_merge_seven_factors 未更新因子延续 V1/V2 unknown
      基线（不把未核实事件写成事实）。
    """
    borrower = case["borrower"]
    return {
        "recall_query": f"{borrower} 无资料案 初查 材料缺口",
        "v1": {
            "anomalies": [
                {"description": f"{borrower}申报材料尚未报送：财报、对公流水、征信报告、"
                                "纳税与涉诉核查数据均未取得，各评估维度无法评估。",
                 "severity": "medium", "sourceTools": ["litigation_check"]},
            ],
            "hypotheses": [
                {"statement": f"{borrower}经营与偿债能力待材料补齐后评估"
                              "（当前无可用资料，不预设结论）。",
                 "plan": "取得财报/流水/征信后重跑初查评估七因子；"
                        "材料补齐前维持待补充材料。"},
            ],
            "plan_title": "无资料案材料补齐核实计划",
            "plan": [
                {"goal": "核对企业财报与偿债能力材料", "skill": "financial_analysis",
                 "precondition": "取得财务报表"},
                {"goal": "核验涉诉记录（材料外司法公示可查）", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "factors": {},
            "riskLevel": "unknown", "reason": "初始调查（无资料）",
            "summary": f"{borrower}初始调查：申报材料尚未报送，除司法公示核查无命中外"
                       "无可用评估资料；七个风险维度均保持未评估（unknown），"
                       "不编造结论。已登记材料缺口，转待补充材料。",
            "recommendation": "待补充材料：财报、流水、征信等资料齐备后恢复调查评估",
            "memory": "V1 初始调查（无资料案）：材料未取得，七因子保留 unknown，已登记材料缺口。",
        },
        "v2": {
            "verify_tools": ["litigation_check", "financial_analysis"],
            "plan_title": "材料补齐跟踪核实计划",
            "plan": [
                {"goal": "跟踪财报材料报送并复核偿债能力", "skill": "financial_analysis",
                 "precondition": "取得财务报表"},
                {"goal": "复核涉诉记录有无新增", "skill": "litigation_check",
                 "precondition": "司法数据可查"},
            ],
            "outcomes": [
                {"status": "inconclusive", "label": "证据不足",
                 "note": "财报等核心材料仍未取得，偿债能力命题无法核验，维持 pending",
                 "supportingTools": ["litigation_check"], "opposingTools": []},
            ],
            "finding": "定向核实结论：核心评估材料仍未取得，偿债能力命题维持待核实"
                       "（inconclusive），材料补齐前不作结论。",
            "factorUpdates": {},
            "riskLevel": "unknown", "reason": "定向核实（材料未齐）",
            "summary": f"{borrower}定向核实：核心材料仍未取得，命题维持待核实，"
                       "七因子继续保留 unknown，等待材料补齐后恢复评估。",
            "recommendation": "继续等待材料：补齐后恢复调查评估",
            "memory": "V2 定向核实（材料未齐）：命题 inconclusive，因子维持 unknown。",
        },
        "v3": {
            "hypothesis": "补报材料初步反映的经营与偿债情况需核实后纳入评估"
                          "（事件来源证据尚待交叉核验）。",
            "hypothesis_plan": "核验补报材料真实性与口径；评估对还款来源的影响。",
            "plan_title": "补件恢复后增量核实计划",
            "plan": [
                {"goal": "核实补报财报与偿债能力", "skill": "financial_analysis",
                 "precondition": "补报材料可查"},
                {"goal": "核实现金流与征信变化", "skill": "cashflow_analysis",
                 "precondition": "流水/征信可查"},
            ],
            "cashflow_rationale": "补报材料刚到，交叉核验未完成，影响暂按未评估保留",
            # R36/PARITY-05：无资料对照案专属——补件事件只触发调查恢复，
            # 因子保留 unknown 基线（数据池空、核验工具无数据，事件来源
            # 证据 confidence=low 尚待交叉核验，不把未核实事件写成 high 分）。
            # _v3_texts 默认对全事件注入 cashflow=high/86，此处显式声明
            # 豁免（prudentFactors=True → factorUpdates 为空）。
            "prudentFactors": True,
            "riskLevel": "unknown", "reason": "增量调查：补件恢复",
            "recommendation": "继续调查：补报材料交叉核验后更新评估",
        },
    }


_STORY_BUILDERS = {
    "CS-2026-001": _story_cs001,
    "CS-2026-002": _story_cs002,
    "CS-2026-003": _story_cs003,
    "CS-2026-004": _story_cs004,
    "CS-2026-005": _story_cs005,
}


def _resolve_case_story(case: Dict[str, Any]) -> Dict[str, Any]:
    builder = _STORY_BUILDERS.get(case["case_id"])
    return builder(case) if builder else _story_generic(case)


# 事件类型 → 增量核实工具序列（G05：事件事实驱动核实）
_EVENT_VERIFY_TOOLS: Dict[str, List[str]] = {
    "lawsuit": ["litigation_check", "credit_report", "cashflow_analysis"],
    "transaction_anomaly": ["cashflow_analysis", "related_party", "credit_report"],
    "financial_report_update": ["financial_analysis", "repayment_capacity"],
    "guarantor_downgrade": ["collateral_check", "credit_report"],
    "environmental_penalty": ["policy_check", "repayment_capacity"],
}
_DEFAULT_VERIFY_TOOLS = ["litigation_check", "cashflow_analysis", "credit_report"]

# 事件类型 → 增量"来源证据"的 evidence type
_EVENT_EVIDENCE_TYPE = {
    "lawsuit": "court", "transaction_anomaly": "account_flow",
    "financial_report_update": "financial", "guarantor_downgrade": "credit_report",
    "environmental_penalty": "policy",
}


def _resolve_event_amount(ctx: CaseContext, query: str,
                          ev_row: Optional[Dict[str, Any]]) -> Tuple[Optional[int], str]:
    """事件金额解析（G05）：query → 关联事件 detail → 涉诉数据池兜底。"""
    amt = extract_amount_yuan(query)
    if amt:
        return amt, "query"
    if ev_row:
        amt = extract_amount_yuan(ev_row.get("detail") or "")
        if amt:
            return amt, "event_detail"
    rows = COURT.get(ctx.case_id) or []
    if rows and rows[0].get("amount"):
        return int(rows[0]["amount"]), "court_pool"
    return None, "none"


def _litigation_records(ctx: CaseContext) -> List[Dict[str, Any]]:
    """本周期 litigation_check 证据中的司法登记记录列表。"""
    rows = ctx.store.query(
        "SELECT content FROM evidence WHERE case_id=? AND cycle_id=?"
        " AND source_tool='litigation_check' AND status='active'",
        (ctx.case_id, ctx.cycle_id))
    records: List[Dict[str, Any]] = []
    for r in rows:
        try:
            data = json.loads(r["content"])
        except Exception:
            logger.debug("litigation record parse failed", exc_info=True)
            continue
        if isinstance(data, list):
            records.extend(x for x in data if isinstance(x, dict))
    return records


# R25/P1-1（R24/REQ0005-VERDICT-GATE 回退收口）：诉讼身份核验的**命题限定门**。
# 只有命题陈述本身属于诉讼/司法事件类（案号正则命中或含诉讼语义标记词）
# 才进入司法登记匹配；普通财务金额/日期命题（如"营业收入 380000000 元"
# "财务报表统计截止日期 2026-06-30"）不触发——否则合法财务核实会被
# 误降级 pending（R25 C10/C11 回退根因）。
_LITIGATION_MARKERS = ("诉讼", "立案", "涉诉", "被告", "民初", "案号",
                       "纠纷", "司法", "裁决", "被执行", "法院", "起诉",
                       "保全", "判决")


def _is_litigation_statement(statement: Optional[str]) -> bool:
    """命题是否属于诉讼/司法事件类（身份核验的适用范围判定）。"""
    if not statement:
        return False
    if _CASE_NO_RE.search(statement):
        return True
    return any(m in statement for m in _LITIGATION_MARKERS)


# R40/VERDICT-SCOPE-CONSISTENCY（P2）：复合命题“已证实”范围一致性门。
# 复合命题 = 陈述含显式因果/依赖连接（主要依赖…、不足以支撑…、
# 导致/源于/因为…）；自列关键缺口 = note/statement 中出现
# “未核实/未重算/未取得…”且紧邻数据实体锚点（EBITDA/回款/去化/
# 口径/量价 等）——“未重算EBITDA”是缺口，“未完成调查”泛化措辞
# 不是（避免把所有含“待核”的文本一律拒绝，R40 §5.2 明确边界）。
_SCOPE_COMPOUND_MARKERS = (
    "主要依赖", "主要靠", "主要由于", "主要源于", "不足以支撑",
    "不足以覆盖", "主要因为", "归因于", "导致", "造成", "源于",
    "依赖于",
)
_SCOPE_GAP_VERBS = (
    "未核实", "未重算", "未取得", "未标注", "未量化", "未确认",
    "未复核", "未拆分", "未提供", "未采集", "未取得",
)
_SCOPE_GAP_ANCHORS = (
    "EBITDA", "利息保障", "偿债", "回款", "去化", "口径", "量价",
    "单价", "销量", "结构拆分", "期后", "现金收入比", "营运资金",
    "覆盖率", "周转", "现金流", "收入确认", "申报销售额", "增速",
    "驱动", "收入质量", "贸易背景",
)


def _is_compound_statement(statement: Optional[str]) -> bool:
    """R40：命题是否为复合命题（含因果/依赖结构，需多分支共同支撑）。"""
    if not statement:
        return False
    return any(m in statement for m in _SCOPE_COMPOUND_MARKERS)


def _self_listed_gaps(text: Optional[str]) -> List[str]:
    """R40：从 note/statement 提取“自列关键待核缺口”摘要列表。

    命中条件 = 缺口动词（未核实/未重算…）与数据实体锚点（EBITDA/
    回款/口径…）同句共存（按。，；切分）。仅动词或仅锚点都不算——
    防泛化误伤。返回命中的分句（≤60 字），供审计留痕。
    """
    if not text:
        return []
    hits: List[str] = []
    for seg in re.split(r"[。，；、\n]", text):
        seg = seg.strip()
        if (any(v in seg for v in _SCOPE_GAP_VERBS)
                and any(a in seg for a in _SCOPE_GAP_ANCHORS)):
            hits.append(seg[:60])
    return hits


def _scope_gate_verified(statement: str, note: str
                         ) -> Tuple[bool, List[str]]:
    """R40 第四层门：verified 复合命题与自列关键缺口一致性检查。

    返回 (需降级, 缺口摘要列表)。三条件同时满足才降级：
    verified + 复合命题 + 自列关键缺口（动词×锚点同句）。
    单指标命题、无缺口复合命题、falsified/inconclusive 均不触发。
    """
    if not _is_compound_statement(statement):
        return False, []
    gaps = _self_listed_gaps(note) or _self_listed_gaps(statement)
    if not gaps:
        return False, []
    return True, gaps


def _amount_gate_pool(ctx: CaseContext, cand_evidence_ids: List[str],
                      include_cycle: bool = True) -> List[float]:
    """R41 金额保真门比对池：候选引用证据池 ∪ 本周期 active 证据池。

    保守扩大池降低误报（文本金额与同周期其他证据锚点等价即通过）；
    候选未引用证据时池退化为周期池（include_cycle=True）或空池
    （不判定，缺证不等错值）。
    """
    try:
        pool = list(evidence_amount_pool(ctx, cand_evidence_ids))
        if include_cycle:
            rows = ctx.store.query(
                "SELECT evidence_id FROM evidence"
                " WHERE case_id=? AND cycle_id=? AND status='active'",
                (ctx.case_id, ctx.cycle_id))
            pool.extend(evidence_amount_pool(
                ctx, [r["evidence_id"] for r in rows]))
        return pool
    except Exception as e:  # noqa: BLE001
        logger.warning("amount pool build failed (fail-open): %s", e)
        return []


def _amount_gate_reject(ctx: CaseContext, kind: str, text: str,
                        pool: List[float]) -> List[Dict[str, Any]]:
    """R41 金额保真门判定（fail-safe 保守放行）。

    返回失配列表（空 = 通过或池空不判定）；门异常时返回空列表放行，
    不因校验层故障挡死合法提交（与 R40 第四层门同款模式）。
    R42 缺口 A：推荐经 _amount_gate_bound（语义绑定两段判定）调用；
    本函数保留供纯池判定场景（红绿对照/兼容）。
    """
    try:
        mismatches, _eq = amount_fidelity_gate(text, pool)
        return mismatches
    except Exception as e:  # noqa: BLE001
        logger.warning("amount gate failed (fail-open): %s", e)
        return []


def _amount_gate_bound(ctx: CaseContext, kind: str, text: str,
                       cand_evidence_ids: List[str],
                       allow_unverified: bool = False
                       ) -> List[Dict[str, Any]]:
    """MONEY-FACT-r1：金额事实绑定与精确校验（JSON 收口层）。

    委托 money_facts.validate_text：任何非等值金额均判不一致（不再只识别
    10/100 倍），校验异常按 ERROR 阻断（不再 fail-open）。未核验按出口
    契约处理：假设/异常等候选可保留并留痕 amount.unverified；Finding/
    因子理由/核验结论/版本正文默认阻断。返回阻断问题列表（空 = 通过）。
    """
    try:
        report = money_facts.validate_text(ctx, text, cand_evidence_ids)
    except Exception as e:  # noqa: BLE001
        logger.warning("amount fact gate failed (fail-closed): %s", e)
        return [{"status": money_facts.ERROR,
                 "reason": f"金额校验执行异常：{str(e)[:160]}"}]
    if money_facts.has_blocking_issue(report, allow_unverified):
        return report.get("issues") or [{
            "status": money_facts.ERROR,
            "reason": report.get("error") or "金额校验异常"}]
    if report.get("status") == money_facts.UNVERIFIED:
        try:
            ctx.store.audit(ctx.case_id, "amount.unverified",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id, "kind": kind,
                                     **money_facts.audit_payload(report),
                                     "preview": str(text or "")[:120]})
        except Exception:  # noqa: BLE001
            pass
    return []


def _amount_gate_fields(ctx: CaseContext, kind: str,
                        fields: Dict[str, Optional[str]],
                        cand_evidence_ids: List[str],
                        allow_unverified: bool = False
                        ) -> List[Dict[str, Any]]:
    """同一对象多个金额字段一起过门（JSON 收口层）。

    用于假设 statement + verificationPlan 等“同一对象多字段”场景，避免
    只校验主字段、计划/理由中的错值成为旁路。
    """
    try:
        report = money_facts.validate_fields(ctx, fields, cand_evidence_ids)
    except Exception as e:  # noqa: BLE001
        logger.warning("amount fields gate failed (fail-closed): %s", e)
        return [{"status": money_facts.ERROR,
                 "reason": f"金额校验执行异常：{str(e)[:160]}"}]
    if money_facts.has_blocking_issue(report, allow_unverified):
        return report.get("issues") or [{
            "status": money_facts.ERROR,
            "reason": report.get("error") or "金额校验异常"}]
    if report.get("status") == money_facts.UNVERIFIED:
        try:
            ctx.store.audit(ctx.case_id, "amount.unverified",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id, "kind": kind,
                                     **money_facts.audit_payload(report)})
        except Exception:  # noqa: BLE001
            pass
    return []


def _amount_mismatch_reason(mismatches: List[Dict[str, Any]]) -> str:
    """阻断问题摘要（审计留痕 + 模型修正反馈共用的 reason 文本）。"""
    parts = []
    for mm in (mismatches or [])[:3]:
        expected = mm.get("expected") or []
        exp = "、".join(
            f"{e.get('label') or e.get('metricKey')} "
            f"{money_facts.format_money(money_facts.Decimal(e['value']))}"
            for e in expected[:2]) if expected else ""
        parts.append(f"{mm.get('phrase') or mm.get('reason')}"
                     + (f" 应为 {exp}" if exp else "")
                     + (f"（{mm.get('reason')}）" if mm.get("reason") else ""))
    return ("amount_scale_mismatch: " + ";".join(parts)
            if parts else "amount_scale_mismatch")


def _declared_growth_gate_bound(ctx: CaseContext, text: str,
                                cand_evidence_ids: List[str]
                                ) -> Optional[Dict[str, Any]]:
    """R53/Q1 申报口径增速一致性门（JSON 收口层，fail-safe 放行）。"""
    try:
        return declared_revenue_growth_gate(ctx, text, cand_evidence_ids)
    except Exception as e:  # noqa: BLE001
        logger.warning("declared growth gate failed (fail-open): %s", e)
        return None


def _litigation_case_match(ctx: CaseContext, query: str,
                           event_detail: str,
                           amount_yuan: Optional[int]) -> Dict[str, Any]:
    """司法印证检查（G04/G05/S31）：事件叙述与司法登记做多字段身份匹配。

    只有金额、案号、立案日期均一致（事件提供的字段）才构成"相互印证"；
    金额相同但案号/日期不同 → identity_mismatch（pending + 缺口说明）；
    事件未提供身份字段 → insufficient_identity（不能仅凭金额证实）。
    """
    narrative = f"{query}\n{event_detail or ''}"
    case_no = extract_case_no(narrative)
    filing_date = extract_filing_date(narrative)
    records = _litigation_records(ctx)
    return litigation_identity_match(records, amount_yuan, case_no, filing_date)


def _v3_texts(case: Dict[str, Any], story: Dict[str, Any], event_type: Optional[str],
              event_detail: str, amount_yuan: Optional[int]) -> Dict[str, Any]:
    """V3 增量叙述（金额/比例动态计算，输入变化输出随之变化）。"""
    ratio = _pct(amount_yuan, case["amount"]) if amount_yuan else None
    wan = _fmt_wan(amount_yuan)
    if amount_yuan:
        amount_text = f"{wan} 万"
        ratio_text = f"{ratio:g}%"
        amt_ratio = f"{amount_text}（占授信 {ratio_text}）"
    else:
        amount_text, ratio_text, amt_ratio = None, None, "金额待核实"
    weight = _amount_weight(ratio)
    t = event_type or ""
    if t == "lawsuit" or (not t and amount_yuan):
        anomaly = f"新增未结诉讼 {amt_ratio}（被告），{weight}。"
        finding = f"增量核实确认新增涉诉 {amt_ratio}，事件证据与司法/征信核验相互印证，假设成立（verified）。"
        summary = (f"增量调查确认：新增涉诉 {amt_ratio}，{story['v3']['cashflow_rationale']}，"
                   f"还款来源受损。风险等级 {story['v3']['riskLevel']}，"
                   f"建议：{story['v3']['recommendation']}。")
    elif t == "transaction_anomaly":
        anomaly = f"账户异动 {amt_ratio}，{weight}，资金流向需核实。"
        finding = f"增量核实确认账户异动 {amt_ratio}，流水与关联核验相互印证，假设成立（verified）。"
        summary = (f"增量调查确认：账户异动 {amt_ratio}，{story['v3']['cashflow_rationale']}。"
                   f"风险等级 {story['v3']['riskLevel']}，建议：{story['v3']['recommendation']}。")
    elif t == "environmental_penalty":
        anomaly = f"新增环保处罚{('（' + amt_ratio + '）') if amount_yuan else ''}，合规风险上升。"
        finding = "增量核实确认环保处罚事实，合规与现金流核验相互印证，假设成立（verified）。"
        summary = (f"增量调查确认：新增环保处罚{(' ' + amt_ratio) if amount_yuan else ''}，"
                   f"{story['v3']['cashflow_rationale']}。"
                   f"风险等级 {story['v3']['riskLevel']}，建议：{story['v3']['recommendation']}。")
    elif t == "guarantor_downgrade":
        anomaly = f"担保人评级下调，担保覆盖弱化{('（涉及 ' + amt_ratio + '）') if amount_yuan else ''}。"
        finding = "增量核实确认担保人评级下调，担保覆盖核验印证，假设成立（verified）。"
        summary = (f"增量调查确认：担保人评级下调{('，涉及 ' + amt_ratio) if amount_yuan else ''}，"
                   f"担保覆盖弱化。风险等级 {story['v3']['riskLevel']}，"
                   f"建议：{story['v3']['recommendation']}。")
    else:
        snippet = (event_detail or "外部事件")[:60]
        anomaly = f"外部事件信号：{snippet}{('（' + amt_ratio + '）') if amount_yuan else ''}，需核实。"
        finding = "增量核实确认事件事实与影响路径，假设成立（verified）。"
        summary = (f"增量调查确认：{snippet}{('（' + amt_ratio + '）') if amount_yuan else ''}，"
                   f"{story['v3']['cashflow_rationale']}。"
                   f"风险等级 {story['v3']['riskLevel']}，建议：{story['v3']['recommendation']}。")
    factor_updates: Dict[str, Dict[str, Any]] = {}
    # R36/PARITY-05：无资料对照案（如 CS-2026-005）显式声明
    # prudentFactors=True → 增量事件只恢复调查，不注入默认 high 分
    # （数据池空、核验工具无数据，事件来源证据尚待交叉核验，保留
    # unknown 基线不把未核实事件写成事实）。
    if not story["v3"].get("prudentFactors"):
        if t in ("", "lawsuit", "transaction_anomaly"):
            if t == "transaction_anomaly":
                factor_updates["related_party_contagion"] = {
                    "level": "high", "score": 80,
                    "rationale": f"账户异动 {amt_ratio}，资金流向与关联占用需持续核查"}
            else:
                factor_updates["litigation"] = {
                    "level": "high", "score": 88,
                    "rationale": f"新增重大诉讼 {amt_ratio}，涉诉风险显著上升"}
        if t == "environmental_penalty":
            factor_updates["policy_compliance"] = {
                "level": "high", "score": 88,
                "rationale": f"新增环保处罚{(' ' + amt_ratio) if amount_yuan else ''}，合规风险上升"}
        if t == "guarantor_downgrade":
            factor_updates["collateral_coverage"] = {
                "level": "high", "score": 80,
                "rationale": f"担保人评级下调{('（涉及 ' + amt_ratio + '）') if amount_yuan else ''}，担保覆盖弱化"}
        factor_updates["cashflow"] = {
            "level": "high", "score": 86,
            "rationale": story["v3"]["cashflow_rationale"]}
    return {"anomaly": anomaly, "anomaly_severity": "high" if (ratio or 0) >= 5 else "medium",
            "finding": finding, "summary": summary, "factorUpdates": factor_updates}


# ---------------------------------------------------------------- demo 剧本构建（三周期八段）

def _scenario_chat(ctx: CaseContext, case: Dict[str, Any],
                    story: Dict[str, Any]) -> Dict[str, Any]:
    cid = case["case_id"]
    tool_steps = [
        ("list_cases", {"keyword": ""}),
        ("memory_recall", {"caseId": cid, "query": story["recall_query"], "topK": 5}),
    ]
    main_steps, _sub = _split_steps(cid, tool_steps)
    return {
        "no_version": True,
        "main_script": [{"tool": st} for st in main_steps] + [
            {"text": "问答检索完成，基于当前案件状态回答。"}],
        "sub_scripts": {},
    }


def _scenario_initial(ctx: CaseContext, case: Dict[str, Any],
                      story: Dict[str, Any]) -> Dict[str, Any]:
    cid = case["case_id"]
    v1 = story["v1"]
    tool_steps = [
        ("memory_recall", {"caseId": cid, "query": story["recall_query"], "topK": 5}),
        ("list_cases", {"keyword": ""}),
        ("financial_analysis", {"caseId": cid, "focus": "growth_quality"}),
        ("credit_report", {"caseId": cid}),
        ("cashflow_analysis", {"caseId": cid}),
        ("collateral_check", {"caseId": cid}),
        ("repayment_capacity", {"caseId": cid}),
        ("related_party", {"caseId": cid}),
        ("litigation_check", {"caseId": cid}),
        ("policy_check", {"caseId": cid}),
    ]
    main_steps, sub_steps = _split_steps(cid, tool_steps)
    main_script = [{"tool": st} for st in main_steps] + [
        {"text": "V1 初始调查工具采集完成，证据已入链。"}]
    sub_scripts = {
        key: [{"tool": st} for st in steps] + [{"text": _sub_close_text()}]
        for key, steps in sub_steps.items()}

    def pre(on_event):
        # 调查计划先行（R29 因果顺序：同周期计划须早于工具采集）
        plan_items = [{
            "goal": it["goal"], "skill": it["skill"],
            "precondition": it.get("precondition", ""), "status": "planned",
        } for it in v1["plan"]]
        ctx.save_plan(v1["plan_title"], plan_items)

    def post(on_event):
        # 八段中段：异常 → 假设（pending + verification_plan）→ 落版
        by_tool = _cycle_evidence_by_tool(ctx)
        for an in v1["anomalies"]:
            ids: List[str] = []
            for t in an.get("sourceTools", []):
                ids.extend(by_tool.get(t, []))
            ctx.add_anomaly(an["description"], ids, an.get("severity", "medium"))
            if on_event:
                on_event("anomaly", {"description": an["description"][:60]})
        for h in v1["hypotheses"]:
            ctx.add_hypothesis(h["statement"], h.get("plan"))
            if on_event:
                on_event("hypothesis", {"statement": h["statement"][:60]})
        factors = _build_seven_factors(ctx, v1["factors"])
        if on_event:
            on_event("risk_matrix", {"factorCount": len(factors)})
        evidence_count = ctx.store.query_one(
            "SELECT COUNT(*) AS n FROM evidence WHERE case_id=? AND cycle_id=?",
            (ctx.case_id, ctx.cycle_id))["n"]
        version = ctx.land_version(
            v1["reason"], v1["riskLevel"], v1["summary"], factors,
            agent_recommendation=v1.get("recommendation"))
        # R33/R32-PLAN-EXECUTION-STATUS：与 targeted/real 收口同款接线——
        # 落版后按本周期工具轨迹回写 active 计划（含 playbook 采用计划）
        # 执行状态 + 闭合目标案 playbook_apply 承载周期。采用 Playbook
        # →正常初查路径下，已执行财务/诉讼工具对应采用计划项回写 done，
        # 未执行（合同/人工）项保留 planned，周期不再悬挂 open。
        _sync_plan_execution(ctx, done_status="done")
        _close_playbook_apply_cycles(ctx)
        if on_event:
            on_event("version_landed", {"version": version,
                                        "riskLevel": v1["riskLevel"],
                                        "reason": v1["reason"]})
        return {"version": version, "riskLevel": v1["riskLevel"],
                "output": v1["summary"], "evidenceCount": evidence_count,
                "reason": v1["reason"], "memorySaveContent": v1["memory"],
                "g09": None}

    return {"main_script": main_script, "sub_scripts": sub_scripts,
            "pre": pre, "post": post}


def _targeted_hypothesis_targets(ctx: CaseContext,
                                 story: Dict[str, Any]) -> List[Tuple[Dict[str, Any], Dict[str, Any]]]:
    """定向核实的目标假设（G04/G05 R4：调查范围绑定，不再按全案 pending 顺序消费）。

    - 按 v1 基线故事假设语句绑定：outcomes[i] 对应 v1.hypotheses[i]；
    - 仅更新仍为 pending 的目标（与修复前"只消费 pending"语义一致，
      已结论假设不重复改写）；
    - 历史重查（trigger=recheck）进一步限定为基线版本时点已存在的假设
      （created_at ≤ 基线快照 created_at）：后续事件新增假设不在调查范围，
      状态与证据引用不被改写。
    """
    v1_hyps = (story.get("v1") or {}).get("hypotheses") or []
    if not v1_hyps:
        return []
    by_stmt = {h["statement"]: h for h in ctx.list_hypotheses()}
    baseline_at: Optional[str] = None
    if ctx.task_id:
        t = ctx.store.query_one(
            "SELECT trigger, query FROM tasks WHERE task_id=?", (ctx.task_id,))
        if t and t["trigger"] == "recheck":
            m = re.search(r"以\s*V(\d+)\s*为基线", t["query"] or "")
            if m:
                snap = ctx.store.get_version(ctx.case_id, int(m.group(1)))
                if snap:
                    baseline_at = snap["created_at"]
    pairs: List[Tuple[Dict[str, Any], Dict[str, Any]]] = []
    for i, out in enumerate(story["v2"]["outcomes"]):
        stmt = v1_hyps[i]["statement"] if i < len(v1_hyps) else None
        h = by_stmt.get(stmt) if stmt else None
        if not h or h["status"] != "pending":
            continue
        if baseline_at and (h["created_at"] or "") > baseline_at:
            continue  # 基线时点之后新增的假设不在本次重查范围
        pairs.append((h, out))
    return pairs


def _scenario_targeted(ctx: CaseContext, case: Dict[str, Any],
                       story: Dict[str, Any]) -> Dict[str, Any]:
    cid = case["case_id"]
    v2 = story["v2"]
    tool_steps = [("memory_recall", {"caseId": cid, "query": story["recall_query"], "topK": 5})]
    for t in v2["verify_tools"]:
        if t == "financial_analysis":
            tool_steps.append(("financial_analysis", {"caseId": cid, "focus": "tax_cross_check"}))
        else:
            tool_steps.append((t, {"caseId": cid}))
    main_steps, sub_steps = _split_steps(cid, tool_steps)
    main_script = [{"tool": st} for st in main_steps] + [
        {"text": "V2 定向核实完成，新证据已入链。"}]
    sub_scripts = {
        key: [{"tool": st} for st in steps] + [{"text": _sub_close_text()}]
        for key, steps in sub_steps.items()}

    def pre(on_event):
        # 本周期定向核实计划先行（R05/R29：周期有工具轨迹必须有本周期计划；
        # story 未配置 plan 时由 verify_tools 兜底构建）
        plan_data = v2.get("plan") or [
            {"goal": f"定向核实：{t}", "skill": t, "precondition": "数据可查"}
            for t in v2["verify_tools"]]
        plan_items = [{
            "goal": it["goal"], "skill": it["skill"],
            "precondition": it.get("precondition", ""), "status": "planned",
        } for it in plan_data]
        ctx.save_plan(v2.get("plan_title", "定向核实计划"), plan_items)

    def post(on_event):
        # 八段中段：核验工具新证据 → 假设更新（verified/falsified/inconclusive）→ Finding → 落版
        by_tool = _cycle_evidence_by_tool(ctx)
        # G04/G05（R4）：目标假设绑定基线故事语句（重查再限基线时点），
        # 后续事件新增假设不在调查范围，不被本周期改写
        targets = _targeted_hypothesis_targets(ctx, story)
        first_hyp_id = targets[0][0]["hypothesis_id"] if targets else None
        for h, out in targets:
            sup: List[str] = []
            for t in out.get("supportingTools", []):
                sup.extend(by_tool.get(t, []))
            opp: List[str] = []
            for t in out.get("opposingTools", []):
                opp.extend(by_tool.get(t, []))
            ctx.update_hypothesis(h["hypothesis_id"], out["status"], sup, opp)
            if on_event:
                on_event("hypothesis", {
                    "statement": f"假设{out['label']}：{out['note']}"[:80]})
        ev_rows = ctx.store.query(
            "SELECT evidence_id FROM evidence WHERE case_id=? AND cycle_id=? AND status='active'",
            (ctx.case_id, ctx.cycle_id))
        ev_ids = [r["evidence_id"] for r in ev_rows]
        ctx.add_finding(v2["finding"], hypothesis_id=first_hyp_id, evidence_ids=ev_ids)
        # 计划项状态（REQ-0006）：本周期及历史计划中，skill 属于本次已执行
        # 工具的 planned 项 → done；未执行项保持 planned（等待材料/后续周期）
        # R32/PLAN-EXECUTION-STATUS：与 real 收口共用同一回写函数（本处
        # done 语义兼容 r2 历史断言；real 侧 tool_completed）
        _sync_plan_execution(ctx, done_status="done")
        factors = _merge_seven_factors(ctx, v2["factorUpdates"])
        if on_event:
            on_event("risk_matrix", {"factorCount": len(factors)})
        evidence_count = ctx.store.query_one(
            "SELECT COUNT(*) AS n FROM evidence WHERE case_id=? AND cycle_id=?",
            (ctx.case_id, ctx.cycle_id))["n"]
        version = ctx.land_version(
            v2["reason"], v2["riskLevel"], v2["summary"], factors,
            agent_recommendation=v2.get("recommendation"))
        if on_event:
            on_event("version_landed", {"version": version,
                                        "riskLevel": v2["riskLevel"],
                                        "reason": v2["reason"]})
        return {"version": version, "riskLevel": v2["riskLevel"],
                "output": v2["summary"], "evidenceCount": evidence_count,
                "reason": v2["reason"], "memorySaveContent": v2["memory"],
                "g09": None}

    return {"main_script": main_script, "sub_scripts": sub_scripts,
            "pre": pre, "post": post}


def _scenario_incremental(ctx: CaseContext, case: Dict[str, Any],
                          story: Dict[str, Any], query: str) -> Dict[str, Any]:
    cid = case["case_id"]
    v3 = story["v3"]
    ev_row = ctx.store.query_one(
        "SELECT * FROM external_events WHERE case_id=? AND investigation_task_id=?"
        " ORDER BY rowid DESC", (ctx.case_id, ctx.task_id))
    event_type = ev_row["type"] if ev_row else None
    event_detail = (ev_row["detail"] if ev_row else "") or ""
    amount_yuan, _src = _resolve_event_amount(ctx, query, ev_row)
    texts = _v3_texts(case, story, event_type, event_detail, amount_yuan)
    verify_tools = _EVENT_VERIFY_TOOLS.get(event_type or "", _DEFAULT_VERIFY_TOOLS)

    tool_steps = [("memory_recall", {"caseId": cid, "query": story["recall_query"], "topK": 5})]
    for t in verify_tools:
        tool_steps.append((t, {"caseId": cid}))
    main_steps, sub_steps = _split_steps(cid, tool_steps)
    main_script = [{"tool": st} for st in main_steps] + [
        {"text": "V3 增量核实完成，新证据已入链。"}]
    sub_scripts = {
        key: [{"tool": st} for st in steps] + [{"text": _sub_close_text()}]
        for key, steps in sub_steps.items()}

    pre_state: Dict[str, Any] = {}

    def pre(on_event):
        # 八段前段：外部事件断言先落"尚待核实的来源证据" → 异常 → 假设 → 调查计划
        ev_info = ctx.add_evidence(
            _EVENT_EVIDENCE_TYPE.get(event_type or "", "external"),
            json.dumps({"eventType": event_type, "detail": event_detail or query,
                        "amount": amount_yuan, "creditLine": case["amount"]},
                       ensure_ascii=False),
            source_type="external_event",
            original_source=f"外部事件源/{event_type or 'external'}",
            confidence="low")  # 尚待核实的来源证据
        ev_id = ev_info["evidenceId"]
        ctx.add_anomaly(texts["anomaly"], [ev_id], texts["anomaly_severity"])
        if on_event:
            on_event("anomaly", {"description": texts["anomaly"][:60]})
        hid = ctx.add_hypothesis(v3["hypothesis"], v3["hypothesis_plan"])
        if on_event:
            on_event("hypothesis", {"statement": v3["hypothesis"][:60]})
        plan_items = [{
            "goal": it["goal"], "skill": it["skill"],
            "precondition": it.get("precondition", ""), "status": "planned",
        } for it in v3["plan"]]
        ctx.save_plan(v3["plan_title"], plan_items)
        pre_state.update({"eventEvidenceId": ev_id, "hypothesisId": hid,
                          "eventId": ev_row["event_id"] if ev_row else None})
        return pre_state

    def post(on_event):
        # 八段后段：核实工具新证据 → 假设更新（verified）→ Finding → 七因子 → 落版 → G09
        by_tool = _cycle_evidence_by_tool(ctx)
        sup: List[str] = [pre_state["eventEvidenceId"]]
        for t in verify_tools:
            sup.extend(by_tool.get(t, []))
        # G04/G05/S31：诉讼事件的核实语义——事件与司法登记做多字段
        # 身份匹配（金额+案号+立案日期）；不一致或身份不足时假设保持
        # pending、finding 如实表述缺口，不把保守预警写成事实已核实
        # R36/PARITY-05：prudentFactors 故事（无资料对照案）核验工具无
        # 数据、事件来源证据 confidence=low 尚待交叉核验 → 假设保持
        # pending + finding 如实表述"待交叉核验"，不冒充 verified。
        hyp_status = "verified"
        finding_text = texts["finding"]
        summary = texts["summary"]
        match = None
        if (event_type or "") == "lawsuit":
            match = _litigation_case_match(ctx, query, event_detail, amount_yuan)
        if match is not None and not match["matched"]:
            hyp_status = "pending"
            wan = _fmt_wan(amount_yuan) if amount_yuan else "未知金额"
            finding_text = (
                f"增量核实：事件金额（{wan} 万）与司法登记未能相互印证——"
                f"{match['detail']}。事件事实仅有来源证据单方支持，"
                f"假设维持待核实（pending），建议人工跟进司法登记更新。")
            summary = (
                f"增量调查初步核实：{texts['anomaly']}{match['detail']}，"
                f"事件事实仅有来源证据单方支持，假设维持待核实（pending）；"
                f"按审慎原则评估风险。风险等级 {v3['riskLevel']}，"
                f"建议：{v3['recommendation']}。")
        elif v3.get("prudentFactors"):
            hyp_status = "pending"
            finding_text = (
                "增量核实：补报材料已入链（来源证据，尚待交叉核验），"
                "核验维度暂无可比对数据，假设维持待核实（pending）；"
                "交叉核验完成后更新评估。")
            summary = (
                f"增量调查恢复：{texts['anomaly']}补报材料来源证据已入链，"
                f"交叉核验未完成，七因子保留未评估（unknown）。"
                f"风险等级 {v3['riskLevel']}，建议：{v3['recommendation']}。")
        ctx.update_hypothesis(pre_state["hypothesisId"], hyp_status, sup, [])
        finding_id = ctx.add_finding(finding_text,
                                     hypothesis_id=pre_state["hypothesisId"],
                                     evidence_ids=sup)
        if on_event:
            on_event("finding", {"conclusion": finding_text[:60]})
        factors = _merge_seven_factors(ctx, texts["factorUpdates"])
        if on_event:
            on_event("risk_matrix", {"factorCount": len(factors)})
        evidence_count = ctx.store.query_one(
            "SELECT COUNT(*) AS n FROM evidence WHERE case_id=? AND cycle_id=?",
            (ctx.case_id, ctx.cycle_id))["n"]
        version = ctx.land_version(
            v3["reason"], v3["riskLevel"], summary, factors,
            agent_recommendation=v3.get("recommendation"))
        if on_event:
            on_event("version_landed", {"version": version,
                                        "riskLevel": v3["riskLevel"],
                                        "reason": v3["reason"]})
        # G09：增量落版为 high → 自动贷后处置建议 + 审计（events.suggest_disposition）
        g09 = None
        if v3["riskLevel"] == "high":
            g09 = {"eventId": pre_state.get("eventId"),
                   "findingId": finding_id}
        return {"version": version, "riskLevel": v3["riskLevel"],
                "output": summary, "evidenceCount": evidence_count,
                "reason": v3["reason"],
                "memorySaveContent": f"V{version} 增量调查（{v3['reason']}）：{summary}",
                "g09": g09}

    return {"main_script": main_script, "sub_scripts": sub_scripts,
            "pre": pre, "post": post}


def _build_scenario(ctx: CaseContext, query: str, kind: str) -> Dict[str, Any]:
    case = ctx.store.get_case(ctx.case_id)
    if not case:
        raise KeyError(ctx.case_id)
    story = _resolve_case_story(case)
    if kind == "chat":
        return _scenario_chat(ctx, case, story)
    if kind == "targeted":
        return _scenario_targeted(ctx, case, story)
    if kind == "incremental":
        return _scenario_incremental(ctx, case, story, query)
    return _scenario_initial(ctx, case, story)


# ---------------------------------------------------------------- Agent

class _PersistentLoop:
    """real 模式持久后台事件循环（R24/PARITY-02 缺陷修复）。

    openjiuwen OpenAIModelClient 的 AsyncOpenAI 客户端是**进程级缓存**
    （_client_cache 按 api_key/api_base 桶），其 httpx 连接池绑定创建时
    的 event loop。原先 _run_real 每次 invoke 新建并关闭 loop：第一次
    调查后缓存客户端绑死已关闭的 loop，第二次调查（如初查→定向核验）
    必抛 "Event loop is closed"。改为进程生命周期内单一后台 loop，
    所有 real invoke 经 asyncio.run_coroutine_threadsafe 复用同一 loop，
    缓存客户端连接池稳定可用。
    """

    def __init__(self):
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._thread: Optional[Any] = None
        self._lock = threading.Lock()

    def get(self) -> asyncio.AbstractEventLoop:
        with self._lock:
            if self._loop is None or self._loop.is_closed():
                self._loop = asyncio.new_event_loop()
                self._thread = threading.Thread(
                    target=self._loop.run_forever, daemon=True,
                    name="real-llm-loop")
                self._thread.start()
            return self._loop

    def run(self, coro, timeout: Optional[float] = None):
        loop = self.get()
        fut = asyncio.run_coroutine_threadsafe(coro, loop)
        return fut.result(timeout)


_REAL_LOOP = _PersistentLoop()


# ---------------------------------------------------------------- 模型请求实计
# R25/REQ0036（PARITY-ORACLE 调用口径分列）：真实模型 HTTP 请求数与
# 本地业务 API 轮询数分开计量。openjiuwen OpenAIModelClient 在每次发出
# 网关 HTTP 请求前触发 LLMCallEvents.LLM_INPUT 事件（chat/responses/
# stream 三路径均有），经 Runner.callback_framework 订阅进程级计数。
# ScriptedModel（demo/mock）不经过 OpenAIModelClient，不触发该事件，
# 计数恒 0——两口径天然可区分。
_MODEL_REQUESTS = {"n": 0}
_MODEL_REQUESTS_LOCK = threading.Lock()


def model_request_count() -> int:
    """进程启动以来真实模型网关请求数（LLM_INPUT 事件计数）。"""
    with _MODEL_REQUESTS_LOCK:
        return _MODEL_REQUESTS["n"]


def _install_model_request_counter() -> None:
    """向 openjiuwen 回调框架订阅 LLM_INPUT，累计真实模型请求数。

    幂等：重复调用不会重复订阅（按已注册判定）。回调为 async def，
    在 SDK 事件循环内由 framework.trigger await 执行，仅做非阻塞自增。
    计数异常绝不影响模型调用链（framework 对回调异常吞掉并记日志）。
    """
    try:
        from openjiuwen.core.runner.runner import Runner
        from openjiuwen.core.runner.callback.events import LLMCallEvents

        async def _on_llm_input(**_kwargs):  # pragma: no cover - 计数路径
            with _MODEL_REQUESTS_LOCK:
                _MODEL_REQUESTS["n"] += 1

        fw = Runner.callback_framework
        registered = getattr(fw, "_callbacks", {}).get(
            LLMCallEvents.LLM_INPUT, [])
        for ci in registered:
            if getattr(ci, "callback", None).__name__ == "_on_llm_input":
                return  # 已安装
        fw.register_sync(
            LLMCallEvents.LLM_INPUT, _on_llm_input,
            namespace="loan-agent-model-counter")
    except Exception:  # noqa: BLE001 - 订阅失败不阻断调查链
        logger.warning("install model request counter failed",
                       exc_info=True)


_install_model_request_counter()


class CaseAgent:
    """三模式统一的案件调查智能体。"""

    def __init__(self, store: StateStore, mode: str):
        self.store = store
        self.mode = mode  # mock | demo | real
        self._deep_agents: Dict[str, Any] = {}  # case_id -> DeepAgent（工具闭包绑定 ctx）

    # ------------------------------------------------ real agent lazy init
    def _get_deep_agent(self, ctx: CaseContext):
        cached = self._deep_agents.get(ctx.case_id)
        if cached is not None and cached[0] is ctx:
            return cached[1]
        from openjiuwen.core.foundation.llm import init_model
        from openjiuwen.core.runner.runner import Runner
        conf = _parse_model_conf()
        model = init_model("OpenAI", conf["model_name"],
                           conf["api_key"], conf["api_base"])
        # 同案新 ctx：先注销旧工具实例，避免全局 resource_mgr 冲突
        if cached is not None:
            for tool_id in cached[2]:
                try:
                    Runner.resource_mgr.remove_tool(tool_id)
                except Exception:
                    logger.debug("remove tool %s failed", tool_id, exc_info=True)
                    pass
        agent, tool_ids = _assemble_agent(ctx, model, max_iterations=16)
        self._deep_agents[ctx.case_id] = (ctx, agent, tool_ids)
        return self._deep_agents[ctx.case_id][1]

    # ------------------------------------------------ 入口
    async def run(self, ctx: CaseContext, query: str, kind: str = "initial",
                  on_event: Optional[EventCb] = None,
                  control: Optional[ControlProbe] = None,
                  resume_state: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        """执行一次调查。返回 {output, evidenceCount, version, riskLevel...}"""
        # 登记案件到记忆层（跨案召回遍历用；幂等，按工作空间登记）。
        # R37/MEMORY-AUTHORITY-REBUILD：冷进程（本进程未见该案记忆）登记时
        # 从权威镜像源 case_memories 重建召回层——正常应用流程接线，
        # 重启后旧经验可召回（失败静默降级不阻断调查）。
        # R38/A：register_case → rebuild → JiuwenMemory 同步接口（内部
        # asyncio.run 桥接）不能在运行中事件循环线程执行（原接线在
        # CaseAgent.run 异步上下文直接调用，重建必抛 "asyncio.run()
        # cannot be called from a running event loop"→ 2→0）——改经
        # asyncio.to_thread 线程池边界（与 skills._MEM_POOL 同一边界
        # 原则：在无运行事件循环的线程执行同步接口）。
        try:
            await asyncio.to_thread(
                memory_layer.register_case, ctx.case_id,
                getattr(ctx, "workspace", "business"), store=ctx.store)
        except Exception:
            logger.debug("register_case failed: %s", ctx.case_id, exc_info=True)
            pass
        if self.mode == "mock":
            return await self._run_mock(ctx, query, on_event)
        if self.mode == "demo":
            return await self._run_demo(ctx, query, kind, on_event, control,
                                        resume_state)
        return await self._run_real(ctx, query, on_event, kind, control)

    # ------------------------------------------------ mock
    async def _run_mock(self, ctx: CaseContext, query: str, on_event):
        if on_event:
            on_event("text", {"content": "[mock] 已收到调查指令：" + query[:50]})
        return {"output": "[mock] 调查完成（桩模式，无真实工具执行）",
                "evidenceCount": 0, "version": None}

    # ------------------------------------------------ demo（SDK 可控替身）
    async def _demo_sdk_invoke(self, ctx: CaseContext,
                               main_script: List[Dict[str, Any]],
                               sub_scripts: Dict[str, List[Dict[str, Any]]],
                               query: str,
                               control: Optional[ControlProbe] = None,
                               completed: Optional[set] = None):
        """经 openJiuwen SDK 执行一段剧本。

        ScriptedModel 注入 create_deep_agent 作为模型替身（主 Agent 与每个
        子代理各一份剧本）；工具调用由 DeepAgent/子代理经 LocalFunction 真实
        执行（ability_manager 注册 + resource_mgr 执行 + 参数 schema 校验），
        与 real 模式完全同路径——验收底线：demo 不绕过工具层、不绕过子代理。
        """
        from openjiuwen.core.runner.runner import Runner

        completed = completed or set()

        def _filter_main(steps: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
            """续跑剧本过滤（G02/R3）：已完成工具步剔除；
            子代理全部工具已完成时剔除对应 task_tool 委派步。"""
            out: List[Dict[str, Any]] = []
            for st in steps:
                tool = st.get("tool")
                if not tool:
                    out.append(st)
                    continue
                name, args = tool
                if name == "task_tool":
                    key = args.get("subagent_type")
                    sub_tools = [s["tool"][0] for s in (sub_scripts or {}).get(key, [])
                                 if s.get("tool")]
                    if sub_tools and all(t in completed for t in sub_tools):
                        continue
                elif name in completed:
                    continue
                out.append(st)
            return out

        main_script = _filter_main(main_script)
        model = ScriptedModel(main_script, control=control, completed=completed)
        sub_models: Dict[str, Any] = {}
        for d in SUBAGENT_DEFS:
            steps = (sub_scripts or {}).get(d["key"])
            if not steps:
                steps = [{"text": "（无委派任务）"}]
            sub_models[d["key"]] = ScriptedModel(steps, control=control,
                                                 completed=completed)
        agent, tool_ids = _assemble_agent(
            ctx, model, sub_models, max_iterations=len(main_script) + 6)

        def _invoke():
            loop = asyncio.new_event_loop()
            try:
                asyncio.set_event_loop(loop)
                return loop.run_until_complete(agent.invoke({
                    "query": query or "执行调查剧本",
                    "conversation_id": f"case-{ctx.case_id}"}))
            finally:
                loop.close()

        try:
            return await asyncio.to_thread(_invoke)
        finally:
            # 同案下次运行（demo/real）会重新注册同 id 工具，先注销避免冲突
            for tid in tool_ids:
                try:
                    Runner.resource_mgr.remove_tool(tid)
                except Exception:
                    logger.debug("remove tool %s failed", tid, exc_info=True)
                    pass

    async def _run_demo(self, ctx: CaseContext, query: str, kind: str,
                        on_event, control: Optional[ControlProbe] = None,
                        resume_state: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        scenario = _build_scenario(ctx, query, kind)
        # 续跑状态（G02/R3）：已完成工具集合；pre 重复执行由领域层周期内
        # 幂等兜底（返回既有 id，post 引用不漂移）
        completed = set((resume_state or {}).get("completedTools") or [])
        if on_event:
            on_event("run_status", {"status": "running",
                                    "message": "开始调查（demo 剧本 · SDK 工具层）"})

        async def _probe():
            if control is None:
                return
            while True:
                state = control()
                if state == "cancel":
                    raise TaskCancelled()
                if state != "paused":
                    return
                await asyncio.sleep(0.3)

        # 1) 周期前段（incremental：外部事件来源证据 → 异常 → 假设 → 计划）
        if scenario.get("pre"):
            await _probe()
            scenario["pre"](on_event)

        # 2) SDK 段A：调查工具全部经 LocalFunction 真实执行（与 real 同路径）
        await _probe()
        await self._demo_sdk_invoke(
            ctx, scenario["main_script"], scenario["sub_scripts"], query, control,
            completed=completed)

        # 3) chat 问答：检索完成即返回，不落版本
        if scenario.get("no_version"):
            case = ctx.store.get_case(ctx.case_id)
            evidence_count = ctx.store.query_one(
                "SELECT COUNT(*) AS n FROM evidence WHERE case_id=? AND cycle_id=?",
                (ctx.case_id, ctx.cycle_id))["n"]
            output = (f"【当前案件状态】{case['borrower']}｜阶段：{case['stage']}｜"
                      f"风险版本：V{case['current_version']}（{case['current_risk_level']}）\n"
                      f"建议：{case['agent_recommendation'] or '暂无'}\n"
                      f"（问答模式不产生新版本；如需完整调查请发起 initial/targeted/incremental 任务）")
            # MONEY-FACT-r1：chat 不落版本也不能把旧建议中的错值当可信答复
            safe_output, money_info = _safe_business_text(ctx, output, "demo_chat")
            if on_event:
                evt = {"content": safe_output}
                if (money_info or {}).get("removed"):
                    evt["amountVerification"] = money_facts.audit_payload(
                        money_info)
                on_event("text", evt)
                on_event("run_status", {"status": "completed"})
            return {"output": safe_output, "evidenceCount": evidence_count,
                    "version": None, "riskLevel": case["current_risk_level"],
                    "amountVerification": (money_facts.audit_payload(money_info)
                                           if (money_info or {}).get("removed")
                                           else None)}

        # 4) 周期后段（异常/假设更新/Finding/七因子/落版，确定性领域层迁移）
        await _probe()
        result = scenario["post"](on_event)
        # MONEY-FACT-r1：demo 最终确定性文案同样过统一金额门（不因“确定性
        # 生成”免检；错值句移除并标记部分完成）
        _safe, _info = _safe_business_text(
            ctx, str(result.get("output") or ""), "demo_final")
        result["output"] = _safe
        if (_info or {}).get("removed"):
            result["amountVerification"] = money_facts.audit_payload(_info)

        # 5) G09：增量落版为 high → 自动创建贷后处置建议 + 审计事件
        if result.get("g09"):
            g09 = result["g09"]
            try:
                info = events_mod.suggest_disposition(
                    ctx.store, ctx.case_id, version_id=result["version"],
                    risk_level=result["riskLevel"],
                    event_id=g09.get("eventId"), finding_id=g09.get("findingId"),
                    summary=result["output"])
                if on_event:
                    on_event("post_loan_action", {
                        "actionId": info["actionId"],
                        "type": "disposition_suggestion", "status": "pending"})
            except Exception as e:  # noqa: BLE001
                logger.warning("suggest_disposition failed: %s", e)

        # 6) SDK 段B：memory_save 经工具层沉淀本周期经验（tags 含 cycleId/playbookId）
        await _probe()
        if "memory_save" not in completed:
            save_step = {"tool": ("memory_save", {
                "caseId": ctx.case_id,
                "content": result["memorySaveContent"],
                "tags": [f"cycle:{ctx.cycle_id}", f"kind:{kind}",
                         f"version:V{result['version']}",
                         f"playbook:demo-{kind}-{ctx.case_id}"],
            })}
            await self._demo_sdk_invoke(
                ctx, [save_step, {"text": "本周期经验已沉淀。"}], {}, query,
                control, completed=completed)

        if on_event:
            evt = {"content": result["output"]}
            if result.get("amountVerification"):
                evt["amountVerification"] = result["amountVerification"]
            on_event("text", evt)
            on_event("run_status", {"status": "completed"})
        return {"output": result["output"],
                "evidenceCount": result["evidenceCount"],
                "version": result["version"],
                "riskLevel": result["riskLevel"],
                "reason": result.get("reason"),
                "amountVerification": result.get("amountVerification")}

    # ------------------------------------------------ real
    async def _run_real(self, ctx: CaseContext, query: str, on_event,
                        kind: str = "initial",
                        control: Optional[ControlProbe] = None) -> Dict[str, Any]:
        agent = self._get_deep_agent(ctx)
        if on_event:
            on_event("run_status", {"status": "running", "message": "Case Agent 调查中（真实 LLM）"})

        # R17/B2：real 模式同样接受控制探针——工具事件桥在工具粒度检查
        # pause/cancel（暂停等待、取消抛 TaskCancelled，与 demo 同语义）
        async def _probe():
            if control is None:
                return
            while True:
                state = control()
                if state == "cancel":
                    raise TaskCancelled()
                if state != "paused":
                    return
                await asyncio.sleep(0.3)

        # R8/G05：周期前段——事件来源证据 + 调查计划先行（与 demo pre 同构，
        # 确定性领域层，不依赖 LLM 是否主动落）。增量周期必须有事件断言证据
        # 与核实计划；初查/定向周期必须有基础调查计划（评测 plan_before_tools）。
        await _probe()
        try:
            _real_cycle_pre(ctx, kind, query)
        except Exception as e:  # noqa: BLE001
            logger.warning("_real_cycle_pre failed: %s", e)

        # 组装提示：注入案件编号与任务类型，确保 LLM 无需猜案件；
        # R50 §6.3：定向/增量任务追加待核假设ID清单（原ID优先核验）
        full_query = (
            f"案件编号：{ctx.case_id}\n"
            f"任务：{query or '开展调查'}\n"
            + _pending_hypotheses_block(ctx, kind)
            + f"说明：以上案件编号即你所有工具的 caseId 参数，直接使用即可。"
        )

        def _count() -> int:
            return ctx.store.query_one(
                "SELECT COUNT(*) AS n FROM evidence WHERE case_id=? AND cycle_id=?",
                (ctx.case_id, ctx.cycle_id))["n"]

        # R17/B2：real 模式工具粒度控制探针——每个工具调用/结果经
        # ctx.on_tool_event（worker 侧桥）触发，此处把探针挂进事件桥，
        # 工具间暂停等待、取消抛 TaskCancelled（与 demo 语义一致）。
        # DeepAgent.invoke 是单次长调用，LLM 推理期间无法中断（模型协议
        # 限制）；暂停/取消在工具边界即时生效。工具事件桥是 SDK 线程内
        # 的同步回调（无法 await）：cancel 直接抛；pause 用同步自旋等待
        # （状态在 worker._control 共享 dict，跨线程可见）。
        orig_tool_event = ctx.on_tool_event

        def _tool_event_with_probe(tool: str, args: Dict[str, Any],
                                   status: str):
            if control is not None:
                while True:
                    state = control()
                    if state == "cancel":
                        raise TaskCancelled()
                    if state != "paused":
                        break
                    time.sleep(0.2)
            if orig_tool_event:
                try:
                    orig_tool_event(tool, args, status)
                except Exception:
                    logger.debug("tool event hook failed", exc_info=True)
                    pass

        ctx.on_tool_event = _tool_event_with_probe

        # openjiuwen 消息流：在进程级持久后台事件循环里跑 invoke。
        # R24/PARITY-02 修复：SDK OpenAIModelClient 的 AsyncOpenAI 客户端
        # 是进程级缓存（httpx 连接池绑定创建 loop），原"每次新建并关闭
        # loop"使第二次 real 调查必抛 "Event loop is closed"。持久 loop
        # 让缓存客户端跨调用稳定复用；工具事件桥是同步回调，仍从
        # worker 线程经共享 dict 读取控制状态（无需 await）。
        def _invoke():
            return _REAL_LOOP.run(
                agent.invoke({"query": full_query,
                              "conversation_id": f"case-{ctx.case_id}"}))

        try:
            result = await asyncio.to_thread(_invoke)
        finally:
            ctx.on_tool_event = orig_tool_event
        output = ""
        if isinstance(result, dict):
            output = str(result.get("output", ""))
        else:
            output = str(result)

        evidence_count = _count()

        # real 模式收口：证据经工具落链；异常/假设/Finding 走双通道提交
        # （工具优先 submit_*，收口兜底解析终段 JSON 块——FEAT-09/r4
        # §26.3.2，agent 不再依赖 LLM"口头已提交"）。此处从最终输出提取
        # 风险结论（high/medium/low；证据不足时 LLM 应给 unknown）。
        # R14/REQ0007-UNKNOWN-ANSWER：unknown 是合法出口——未评估案件
        # 不得被默认改写为 medium。
        # - 首轮（案件无版本）→ 落 V1「初始调查」
        # - 后续周期采集到新证据 → 落新版（增量/定向），等级沿用 LLM 结论或现状
        # R18/B2：最终提交边界——收口落版前控制复核。SDK 的 ReAct 循环
        # 会把工具级异常转为错误 ToolMessage 继续推理（AbilityManager
        # _await_tool_task 捕获 BaseException 为返回值），invoke 可能
        # "正常返回"但任务已被取消——此处复核 cancel，取消则不落版，
        # 抛 TaskCancelled 由 worker 落 cancelled 终态。已取消 ctx
        # （trace_tool 已短路）同样在此拦截。
        await _probe()
        if ctx.cancelled:
            raise TaskCancelled()
        # FEAT-09/r4 §26.3.7：收口在 land_version 前提交候选——对象
        # created_at ≤ 版本 created_at，同 cycle_id 关联既有投影链。
        # 定向核验结论（hypothesisVerdicts）状态迁移同在此段完成。
        cand_stats: Dict[str, Any] = {}
        try:
            cand_stats = _real_submit_candidates(ctx, output, kind, on_event)
        except Exception as e:  # noqa: BLE001
            logger.warning("_real_submit_candidates failed: %s", e)
            cand_stats = {"verdictSkipped": []}
        # MONEY-FACT-r1：业务正文只保留已核验金额句；未核验/不一致句移除
        # 并给出可读待核提示（原始模型载荷仍在任务事件/审计中可查）。
        try:
            safe_output, money_info = money_facts.sanitize_business_text(
                ctx, output)
        except Exception as e:  # noqa: BLE001
            logger.warning("amount sanitize failed (fail-closed): %s", e)
            safe_output, money_info = (
                "本次调查的金额事实未通过核验，请以证据与审计记录核对。",
                {"status": money_facts.ERROR, "removed": 1,
                 "issues": [{"status": money_facts.ERROR,
                             "reason": str(e)[:160]}]})
        if money_info.get("removed"):
            try:
                ctx.store.audit(ctx.case_id, "answer.amount_removed",
                                run_id=ctx.run_id, task_id=ctx.task_id,
                                payload={"cycleId": ctx.cycle_id,
                                         "kind": kind,
                                         **money_facts.audit_payload(money_info),
                                         "rawPreview": output[:200]})
            except Exception as e:  # noqa: BLE001
                logger.warning("answer amount audit failed: %s", e)
        version = None
        risk_level = None
        case = ctx.store.get_case(ctx.case_id)
        # R18/B1：结论提取区分作用域——只接受“案件整体”评级结论；
        # 存在明确局部限定词（仅本次事件/本事件/该事件…）的结论行是
        # 局部判断，不覆盖案件整体等级（unknown/low/medium 同口径）。
        risk_level = _extract_overall_risk_level(safe_output)
        cur_ver = case["current_version"] or 0
        cur_level = case["current_risk_level"] or "unknown"
        # MONEY-FACT-r1：有金额句被移除时，版本摘要/建议必须明确“部分完成”，
        # 不能仅因正文非空就显示为完整结论。
        _removed_n = int((money_info or {}).get("removed") or 0)
        _partial_suffix = (f"（部分完成：{_removed_n} 处金额未通过核验，"
                           "详见完整分析与审计）") if _removed_n else ""

        def _summary(reason: str) -> str:
            return (_real_version_summary(safe_output, reason,
                                          evidence_count, ctx)
                    + _partial_suffix)

        def _recommendation() -> str:
            rec = _real_recommendation(safe_output, ctx)
            return (rec + _partial_suffix) if _removed_n else rec

        if evidence_count > 0 and cur_ver == 0:
            # 首轮调查：基于证据确定性落 V1。
            # R14：LLM 无结论时不再默认 medium——由因子层聚合推断
            # （全部维度 unknown → unknown，不冒充已评估）
            factors = _merge_factor_assessments(
                ctx, _factors_from_evidence(ctx), output)
            risk_level = risk_level or _aggregate_factor_level(factors)
            version = ctx.land_version(
                "初始调查", risk_level,
                _summary("初始调查"),
                factors,
                agent_recommendation=_recommendation())
        elif evidence_count > 0:
            # 后续调查周期采集到新证据 → 落新版（无论等级是否变化）
            # R17/B1 + R18/B1：作用域两段式——_extract_overall_risk_level
            # 只返回“案件整体”结论；局部 unknown/low/medium 结论与无结论
            # 同样处理：沿用案件当前权威等级。只有明确且不带局部限定词的
            # 整体评级（high/medium/low）才更新案件整体等级。
            new_level = (risk_level if risk_level in ("high", "medium", "low")
                         else cur_level)
            reason = "增量调查" if kind == "incremental" else "定向核实"
            factors = _merge_factor_assessments(
                ctx, _factors_from_evidence(ctx), output)
            version = ctx.land_version(
                reason, new_level,
                _summary(reason),
                factors,
                agent_recommendation=_recommendation())
            risk_level = new_level
        if version is not None:
            # R32/PLAN-EXECUTION-STATUS：落版后计划衔接——本周期工具
            # 轨迹回写 active 计划执行状态 + 目标案 playbook_apply 周期
            # 闭合（采用计划进入实际执行，周期不再悬挂 open）。
            try:
                _sync_plan_execution(ctx)
                _close_playbook_apply_cycles(ctx)
            except Exception as e:  # noqa: BLE001
                logger.warning("plan execution sync failed: %s", e)

        if on_event:
            if version:
                on_event("version_landed", {"version": version,
                                            "riskLevel": risk_level,
                                            "reason": "调查完成"})
            on_event("text", {"content": safe_output,
                              **({"amountVerification":
                                  money_facts.audit_payload(money_info)}
                                 if money_info.get("removed") else {})})
            on_event("run_status", {"status": "completed"})
        # R15/LA-20261023-R14-REQ0007 尾项：区分「本次分析结论」与「权威
        # 当前案件等级」。已落版 → 返回落版等级；未落版（version=None，
        # 典型 chat/无新证据）→ 返回案件权威等级，模型正文结论只留在
        # output 文本中，不冒充权威状态（R15 组件反例：003 案模型口头
        # medium/low 不得覆盖返回字段中的 unknown）。
        authoritative_level = (
            risk_level if version is not None
            else (case["current_risk_level"] if case else None))
        return {"output": safe_output, "evidenceCount": evidence_count,
                "version": version, "riskLevel": authoritative_level}


# ------------------------------------------------ real 收口辅助（R14）

# 结论行局部限定词（R18/B1）：出现这些短语的“风险结论”行表达的是
# 单次事件/单项证据的局部判断，不是案件整体评级。
# 含两类信号：①局部限定词（仅本次事件…）；②明确否认整体性的表述
# （不是案件整体评级…）。限定词可出现在结论行内任意位置（含
# “风险结论”之前，如“仅本次事件风险结论：low”）。
_LOCAL_SCOPE_MARKERS = (
    "仅本次事件", "仅本事件", "本次事件风险", "本事件风险", "该事件风险",
    "仅此事件", "本次外部事件", "单次事件", "事件风险结论", "局部风险",
    "不是案件整体评级", "不是整体评级", "不应调整整体", "不代表案件整体",
    "非案件整体",
)

# R19/B1：明确整体表述——含这些短语的结论行显式声明为“案件整体”
# 评级（如“案件整体风险结论：high”），优先级最高。
_EXPLICIT_OVERALL_MARKERS = (
    "案件整体", "整体风险", "整体评级", "案件评级", "整体结论",
)

_LEVEL_PATTERN = r"(high|medium|low|unknown|高|中|低|未评估)"
_ZH_LEVEL = {"高": "high", "中": "medium", "低": "low", "未评估": "unknown"}


def _extract_overall_risk_level(output: str) -> Optional[str]:
    """R19/B1：从最终答复提取“案件整体”风险结论。

    四段式作用域判定（R18 整行判定 → R19 明确整体优先 → R20 段级
    传染 → R21 跨段局部声明传染 + 本段整体口径守卫）：
    1. **明确整体优先**：含“案件整体/整体风险/整体评级”等表述的
       结论行显式声明为案件整体评级，优先级最高——跨段书写
       （局部段在前、明确整体段在后，R19 反例）时取明确整体，
       不被前面的裸“风险结论：low”局部段抢先；不受段级局部
       限定传染影响（R20 反例“局部判断如下…\n风险结论：low”+
       后段“案件整体风险结论：high”仍取 high）。
    2. 无局部限定词的“风险结论：X”行（整体结论）作为兜底；
       **段级局部限定传染（R20）**：裸结论行所在段落的前文
       （段首到结论行之间）含局部限定信号时，该结论是“局部段”
       的结论，不作整体兜底（R20 固定反例：限定句在结论行
       前一行——“本次事件的局部判断如下（不代表案件整体）：\\n
       风险结论：low”→ 不降级）。
    3. **跨段局部声明传染（R21）**：裸结论段（段内无局部标记）
       的相邻前段若以局部声明开头（前段前文含局部标记且无明确
       整体声明），该局部声明的作用域覆盖其后隔空行的裸结论段
       （R21 反例：“本次事件的局部判断如下（不代表案件整体）：
       \\n\\n风险结论：low” → None）——排版空行不授予整体评级
       权限。**本段整体口径守卫**：裸结论行所在段前文含明确整体
       口径（如“综合全案证据，案件整体评估如下：”）时是整体段，
       前段局部声明不传染（合法整体降级出口保留）。
    4. 带局部限定词的行不作整体；全部结论行均局部 → 返回 None
       （沿用案件权威等级；V0 初查由因子聚合兜底）。

    SYSTEM_PROMPT 第 5 条已要求结论行只写整体评级；本函数对模型
    不守约的输出（局部结论混入结论行）做确定性防御。作用域按
    整行判定（R18）+ 同段前文传染（R20）+ 相邻前段局部声明传染
    与本段整体口径守卫（R21）。
    """
    if not output:
        return None
    overall: Optional[str] = None
    for m in re.finditer(
            rf"风险结论[:：]?\s*([^\n]{{0,40}}?){_LEVEL_PATTERN}",
            output, re.I):
        line_start = output.rfind("\n", 0, m.start()) + 1
        line_end = output.find("\n", m.end())
        if line_end == -1:
            line_end = len(output)
        line = output[line_start:line_end]
        level = _ZH_LEVEL.get(m.group(2).lower(), m.group(2).lower())
        if any(k in line for k in _LOCAL_SCOPE_MARKERS):
            continue  # 局部结论行，不作整体（局部标记优先于明确
            # 整体标记——同一行同时含两类标记时按局部处理，
            # 如“案件整体维持 high…仅本次事件风险结论：low”）
        if any(k in line for k in _EXPLICIT_OVERALL_MARKERS):
            # 明确整体声明：最高优先级，立即返回（后写的明确整体
            # 覆盖先写的裸结论——R19 反例“案件整体风险结论：high”
            # 在裸“风险结论：low”之后）；不受段级局部限定传染影响
            return level
        # R20/B1：段级局部限定传染——裸结论行向前回溯到段首
        # （最近空行），前文含局部限定信号 → 该行是局部段的结论，
        # 不作整体兜底（无明确整体时不自动降级）。
        para_start = output.rfind("\n\n", 0, line_start)
        para_start = 0 if para_start == -1 else para_start + 2
        para_prefix = output[para_start:line_start]
        if any(k in para_prefix for k in _LOCAL_SCOPE_MARKERS):
            continue
        # R21/B1：本段整体口径守卫——裸结论行所在段前文含明确
        # 整体口径表述（“案件整体评估如下：”等）时，本段是整体段，
        # 前段局部声明不传染，结论行正常兜底（合法整体降级出口）。
        if not any(k in para_prefix for k in _EXPLICIT_OVERALL_MARKERS):
            # R21/B1：跨段局部声明传染——相邻前段含局部限定声明
            # （且该前段无明确整体声明）时，其局部声明作用域覆盖
            # 本隔空行裸结论段，不作整体兜底。前段的“明确整体”
            # 判断须先剥离局部/否认标记——否认短语“不代表案件
            # 整体”含“案件整体”子串，不剥离会误判为整体声明段。
            if para_start > 0:
                prev_end = para_start - 2  # 本段段首前的空行边界
                prev_start = output.rfind("\n\n", 0, prev_end)
                prev_start = 0 if prev_start == -1 else prev_start + 2
                prev_para = output[prev_start:prev_end]
                if any(k in prev_para for k in _LOCAL_SCOPE_MARKERS):
                    prev_clean = prev_para
                    for k in _LOCAL_SCOPE_MARKERS:
                        prev_clean = prev_clean.replace(k, "")
                    if not any(k in prev_clean
                               for k in _EXPLICIT_OVERALL_MARKERS):
                        continue
        if overall is None:
            overall = level  # 裸整体结论：先记录，等可能存在的明确整体
    return overall


def _aggregate_factor_level(factors: List[Dict[str, Any]]) -> str:
    """R14/REQ0007-UNKNOWN-ANSWER：LLM 未给结论时由七因子聚合推断等级。

    最保守可解释规则：任一 high → high；否则按已评估因子的多数档
    （平票取 medium）；全部维度 unknown → unknown（不冒充已评估）。
    """
    levels = [f.get("level") for f in (factors or [])
              if f.get("level") and f.get("level") != "unknown"]
    if not levels:
        return "unknown"
    if "high" in levels:
        return "high"
    if levels.count("low") > levels.count("medium"):
        return "low"
    return "medium"


def _plain_lines(text: str) -> List[str]:
    """提取正文行（跳过空行、markdown 标记与代码围栏内内容）。"""
    lines: List[str] = []
    fence_open = False
    for raw in (text or "").splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("```"):
            fence_open = not fence_open
            continue
        if fence_open:
            continue
        if line.startswith(("#", "-", "*", ">", "|")) or line.startswith("**"):
            continue
        lines.append(line)
    return lines


def _first_plain_line(text: str, max_len: int = 120) -> str:
    """兼容保留（R14/R32 口径）：取首个非空、非 markdown、非围栏正文行。"""
    lines = _plain_lines(text)
    return lines[0][:max_len] if lines else ""


# R50 §6.2：工具调用说明行识别（总览摘要/建议不以工具过程开头）
_TOOL_NARRATION_PREFIXES = (
    "调用", "已调用", "已执行", "执行", "使用", "工具", "🔧", "tool:",
    "evidenceId", "证据ID", "证据 ID")
_TOOL_NARRATION_TOKENS = (
    "financial_analysis", "cashflow_analysis", "credit_report",
    "repayment_capacity", "related_party", "litigation_check", "policy_check",
    "collateral_check", "contract_read", "growth_quality", "tax_cross_check",
    "account_flow", "evidenceId", "evidence_id", "tool.trace")


def _is_tool_narration(line: str) -> bool:
    """是否为工具调用过程说明（不是业务判断）。"""
    s = (line or "").strip()
    if not s:
        return False
    if s.startswith(_TOOL_NARRATION_PREFIXES):
        return True
    return (any(t in s for t in _TOOL_NARRATION_TOKENS)
            and any(k in s for k in ("工具", "调用", "返回", "执行")))


def _business_head_line(text: str, max_len: int = 120) -> str:
    """R50 §6.2：摘要首行取业务判断句，跳过工具调用说明行。

    保持 R14 既有口径（首个正文行、简洁句）不变；仅当首行为工具调用
    说明（调用/已执行/工具名+返回等）时后移到下一条业务正文，工具名与
    evidenceId 仍可在完整分析/来源区查看。全部为工具说明时回退首行。
    """
    lines = _plain_lines(text)
    for line in lines:
        if not _is_tool_narration(line):
            return line[:max_len]
    return lines[0][:max_len] if lines else ""


def _declared_growth_report_guard(ctx: CaseContext, text: Optional[str],
                                 kind: str) -> Optional[str]:
    """R53/Q1 报告出口：摘要/建议含无依据申报口径增速时丢弃并留痕。"""
    if not text:
        return text
    dg = _declared_growth_gate_bound(ctx, text, None)
    if not dg:
        return text
    try:
        ctx.store.audit(ctx.case_id, "report.declared_growth_mismatch",
                        run_id=ctx.run_id, task_id=ctx.task_id,
                        payload={"cycleId": ctx.cycle_id, "kind": kind,
                                 "reason": "declared_growth_basis_missing",
                                 "detail": dg["reason"],
                                 "declaredGrowthClaims": dg["claims"],
                                 "preview": text[:120]})
    except Exception as e:  # noqa: BLE001
        logger.warning("report declared growth audit failed: %s", e)
    return None


def _safe_business_text(ctx: CaseContext, text: str, kind: str
                        ) -> tuple:
    """统一业务正文金额门（fail-closed）：异常时不给原文，给可读阻断句。"""
    try:
        return money_facts.sanitize_business_text(ctx, text)
    except Exception as e:  # noqa: BLE001
        logger.warning("amount sanitize failed (fail-closed, %s): %s", kind, e)
        return ("本次输出的金额事实未通过核验，已阻断业务正文；"
                "请以证据与审计记录核对。",
                {"status": money_facts.ERROR, "removed": 1, "partial": True,
                 "issues": [{"status": money_facts.ERROR,
                             "reason": str(e)[:160]}]})


def _money_report_guard(ctx: CaseContext, text: Optional[str],
                        kind: str) -> Optional[str]:
    """MONEY-FACT-r1 报告/摘要出口：金额未通过精确核验时丢弃该句。

    与 R53 增速门同款：宁可走确定性兜底，也不让未核验/不一致金额进入
    版本摘要、建议或报告字段；丢弃原因留痕 report.amount_mismatch。
    """
    if not text:
        return text
    report = money_facts.validate_text(ctx, text, None)
    if report["status"] == money_facts.VERIFIED:
        return text
    try:
        ctx.store.audit(ctx.case_id, "report.amount_mismatch",
                        run_id=ctx.run_id, task_id=ctx.task_id,
                        payload={"cycleId": ctx.cycle_id, "kind": kind,
                                 **money_facts.audit_payload(report),
                                 "preview": text[:120]})
    except Exception as e:  # noqa: BLE001
        logger.warning("report amount audit failed: %s", e)
    return None


def _real_version_summary(output: str, reason: str, evidence_count: int,
                          ctx: Optional[CaseContext] = None) -> str:
    """R14/REQ0042-SUMMARY：版本摘要为简洁结论句，不再用 output[:500] 原文。

    完整分析已随 version_landed→text 事件持久在 task_events（全文入口
    由总览页跳转读取），摘要只保留首条业务判断 + 原因 + 证据计数；
    R50 §6.2：首行不以工具调用说明开头（工具名/evidenceId 留在来源与
    完整分析），无业务正文时仍走既有兜底句。
    R53/Q1：摘要含无上期同口径收入的申报口径增速表述时丢弃该句并留痕，
    走确定性兜底句（不让错误增速进入版本报告）。
    MONEY-FACT-r1：金额未通过权威事实精确核验时同样丢弃该句，兜底改为
    "已核验金额事实"确定性摘要，避免错误金额进入版本报告。
    """
    head = _business_head_line(output, max_len=4000)
    if head and ctx is not None:
        head = _declared_growth_report_guard(ctx, head, "version_summary")
    if head and ctx is not None:
        head = _money_report_guard(ctx, head, "version_summary")
    if head:
        return f"{head[:120]}（{reason}，新证据 {evidence_count} 条）"
    return f"Case Agent {reason}完成（新证据 {evidence_count} 条）"


def _real_recommendation(output: str,
                         ctx: Optional[CaseContext] = None) -> str:
    """R14/REQ0042-SUMMARY + R50 §6.2：Agent 建议优先取下一行动句。

    在非工具说明的业务正文中优先选含"建议/下一步/下一行动/后续"的行；
    没有行动句时回退业务首行，仍无正文用兜底文案。
    R53/Q1：含无依据申报口径增速的候选句丢弃并留痕，避免进入版本建议。
    MONEY-FACT-r1：金额未核验的候选句同样丢弃并留痕。
    """
    for line in _plain_lines(output):
        if _is_tool_narration(line):
            continue
        if any(k in line for k in ("建议", "下一步", "下一行动", "后续")):
            if ctx is not None:
                line = _declared_growth_report_guard(
                    ctx, line, "version_recommendation")
            if line and ctx is not None:
                line = _money_report_guard(ctx, line, "version_recommendation")
            if line:
                return line[:120]
    head = _business_head_line(output)
    if head and ctx is not None:
        head = _declared_growth_report_guard(
            ctx, head, "version_recommendation")
    if head and ctx is not None:
        head = _money_report_guard(ctx, head, "version_recommendation")
    return head or "调查完成，详见完整分析"


# ---------------------------------------------------------------- real 模式周期前段（R8/G05）

_REAL_BASE_PLAN_TOOLS = ["financial_analysis", "credit_report", "cashflow_analysis",
                         "collateral_check", "repayment_capacity", "related_party",
                         "litigation_check", "policy_check"]


def _real_cycle_pre(ctx: CaseContext, kind: str, query: str) -> None:
    """real 模式周期前段（确定性，与 demo pre 同构）。

    - incremental：落"尚待核实的来源证据"（事件类型映射 evidence type，低置信）
      + 按事件类型落增量核实计划（_EVENT_VERIFY_TOOLS）；
    - initial/targeted：落基础调查计划（调查技能序列模板）。
    保证评测 plan_before_tools（计划先于工具轨迹）与事件证据先于异常可满足。
    """
    if kind == "incremental":
        ev_row = ctx.store.query_one(
            "SELECT * FROM external_events WHERE case_id=? AND investigation_task_id=?"
            " ORDER BY rowid DESC", (ctx.case_id, ctx.task_id))
        event_type = ev_row["type"] if ev_row else None
        event_detail = (ev_row["detail"] if ev_row else "") or (query or "")
        case = ctx.store.get_case(ctx.case_id)
        if ev_row and case:
            amount_yuan, _src = _resolve_event_amount(ctx, query, ev_row)
            ctx.add_evidence(
                _EVENT_EVIDENCE_TYPE.get(event_type or "", "external"),
                json.dumps({"eventType": event_type, "detail": event_detail,
                            "amount": amount_yuan, "creditLine": case["amount"]},
                           ensure_ascii=False),
                source_type="external_event",
                original_source=f"外部事件源/{event_type or 'external'}",
                confidence="low")  # 尚待核实的来源证据
        verify_tools = _EVENT_VERIFY_TOOLS.get(event_type or "",
                                               _DEFAULT_VERIFY_TOOLS)
        ctx.save_plan(
            "外部事件增量核实计划",
            [{"goal": f"增量核实外部事件（{event_type or 'external'}）",
              "skill": t, "precondition": "数据可查", "status": "planned"}
             for t in verify_tools])
    elif kind in ("initial", "targeted"):
        title = ("初始调查计划" if kind == "initial"
                 else "定向核实计划")
        ctx.save_plan(
            title,
            [{"goal": ("全量尽调" if kind == "initial" else "定向核实")
              + f"：{t}", "skill": t, "precondition": "数据可查",
              "status": "planned"}
             for t in _REAL_BASE_PLAN_TOOLS])


def _pending_hypotheses_block(ctx: CaseContext, kind: str) -> str:
    """R50 §6.3：定向/增量任务注入待核假设ID清单。

    R50 真实定向样本中模型改用改写后的 statement 提交，目标无法解析被
    candidate.rejected。把权威 hypothesisId 显式提供给模型，核验结论按
    原ID关联；仍保留 statement 精确匹配兜底（不改变既有调用者）。
    """
    if kind not in ("targeted", "incremental"):
        return ""
    rows = ctx.store.query(
        "SELECT hypothesis_id, statement FROM hypotheses"
        " WHERE case_id=? AND status='pending'"
        " ORDER BY created_at DESC LIMIT 10", (ctx.case_id,))
    if not rows:
        return ""
    lines = ["本案待验证假设（核验结论须用 hypothesisId 指定目标）："]
    for r in rows:
        lines.append(f"- {r['hypothesis_id']}｜{str(r['statement'])[:120]}")
    return "\n".join(lines) + "\n"


# -------------------------------- FEAT-09/r4：real 收口候选解析与提交（§26.3）

_VERDICT_MAP = {"verified": "verified", "falsified": "falsified",
                "inconclusive": "inconclusive"}


def _real_collect_cycle_objects(ctx: CaseContext) -> Dict[str, int]:
    """本周期已有结构化对象计数（工具通道已提交的去重基准）。"""
    def _n(table: str) -> int:
        return ctx.store.query_one(
            f"SELECT COUNT(*) AS n FROM {table}"
            " WHERE case_id=? AND cycle_id=?", (ctx.case_id, ctx.cycle_id))["n"]
    return {"anomaly": _n("anomalies"), "hypothesis": _n("hypotheses"),
            "finding": _n("findings")}


def _sync_plan_execution(ctx: CaseContext,
                         done_status: str = "tool_completed") -> Dict[str, Any]:
    """R32/PLAN-EXECUTION-STATUS：按本周期实际工具轨迹回写计划执行状态。

    - 已执行判定 = 本周期 tool.trace 审计事件中 status='ok' 的工具名集合
      （真实执行留痕，不靠 LLM 自称）；
    - 回写范围 = 本案全部 active 计划（含 playbook 采用计划——采用生成
      的目标计划与后续正常调查衔接，REQ-0006/REQ-0043@r4、§26.7）；
    - 仅 tool 型且 status='planned' 的项 → done_status（real 收口
      tool_completed / demo 剧本 done，REQ-0006 允许等价状态）；
    - manual/system/未执行项不动——"采用成功/创建计划"不冒充"调查完成"，
      已完成项（done/tool_completed）不回退。
    """
    # 本周期成功执行的工具（tool.trace 审计留痕；cycleId 在 payload 内）
    traces = ctx.store.query(
        "SELECT payload FROM audit_events WHERE case_id=? AND"
        " event_type='tool.trace'",
        (ctx.case_id,))
    executed: set = set()
    for t in traces:
        try:
            p = json.loads(t["payload"])
        except Exception:
            logger.debug("tool.trace payload parse failed", exc_info=True)
            continue
        if (p.get("status") == "ok" and p.get("tool")
                and p.get("cycleId") == ctx.cycle_id):
            executed.add(p["tool"])
    if not executed:
        return {"executed": 0, "plans": 0, "items": 0}
    n_plans = 0
    n_items = 0
    for plan_row in ctx.store.query(
            "SELECT * FROM investigation_plans WHERE case_id=?"
            " AND status='active' ORDER BY created_at",
            (ctx.case_id,)):
        try:
            items = json.loads(plan_row["items"])
        except Exception:
            logger.debug("plan items parse failed", exc_info=True)
            continue
        changed = False
        for it in items:
            if (it.get("status") == "planned"
                    and it.get("skill") in executed
                    and it.get("type") in (None, "", "tool")):
                it["status"] = done_status
                changed = True
                n_items += 1
        if changed:
            ctx.store.update_row(
                "investigation_plans", "plan_id", plan_row["plan_id"],
                items=json.dumps(items, ensure_ascii=False))
            n_plans += 1
    return {"executed": len(executed), "plans": n_plans, "items": n_items}


def _close_playbook_apply_cycles(ctx: CaseContext) -> int:
    """R32/PLAN-EXECUTION-STATUS：目标案落版后闭合其 playbook_apply 周期。

    采用周期（kind='playbook_apply'，status='open'）承载采用计划；目标案
    后续任一周期落版（本周期 produced_version 已写入）即代表采用计划
    已进入实际执行，周期不再悬挂 open。不产生新对象、不复制源案事实。
    """
    n = 0
    for row in ctx.store.query(
            "SELECT cycle_id FROM investigation_cycles WHERE case_id=?"
            " AND kind='playbook_apply' AND status='open'",
            (ctx.case_id,)):
        ctx.store.update_row(
            "investigation_cycles", "cycle_id", row["cycle_id"],
            status="closed", finished_at=now_iso(),
            summary="目标案调查周期已落版，采用计划进入实际执行"
            "（工具项按执行轨迹回写，人工环节保留待办）")
        n += 1
    return n


def close_playbook_apply_cycles_for_store(store, case_id: str) -> int:
    """R32/PLAN-EXECUTION-STATUS：app 层入口——采用挂接已落版周期时闭合。

    `apply_playbook` 沿用目标案最近周期落计划；该周期若已 produced_version
    （如采用发生在调查完成之后），采用即挂接到已产出周期，此时承载周期
    不存在 open 悬挂问题，但同案遗留的 open playbook_apply 周期（历史
    采用后调查已完成落版）同样按"已进入实际执行"闭合。
    """
    if not case_id:
        return 0
    n = 0
    for row in store.query(
            "SELECT cycle_id FROM investigation_cycles WHERE case_id=?"
            " AND kind='playbook_apply' AND status='open'",
            (case_id,)):
        store.update_row(
            "investigation_cycles", "cycle_id", row["cycle_id"],
            status="closed", finished_at=now_iso(),
            summary="目标案调查周期已落版，采用计划进入实际执行"
            "（工具项按执行轨迹回写，人工环节保留待办）")
        n += 1
    return n


# R33/R32-FINDING-DUAL-SUBMIT：独立新结论的文本标记——结论自称
# 新增/独立发现、且明确否认转述或声明旧 ID 仅作背景比较。两类信号
# 均须命中（新增类 + 非转述/背景类），避免单个泛词误判。
_NEW_FINDING_MARKERS = ("新增独立发现", "新增发现", "独立发现", "新发现",
                        "新结论", "新增风险", "新识别")
_NON_RESTATEMENT_MARKERS = ("仅用于背景比较", "仅作背景比较", "背景比较",
                            "不是转述", "非转述", "与 fd-", "不同",
                            "区别于", "并非维持", "不同于")


def _is_independent_new_finding(ctx: CaseContext, finding: Dict[str, Any],
                                conclusion: str) -> bool:
    """R33 边界判定：候选是否为"带背景引用的独立新结论"。

    三条件同时满足才跳过引用去重（缺一仍走既有去重/校验）：
    ① hypothesisStatement 解析到本案既有假设（新结论有独立假设支撑）；
    ② evidenceIds 至少一条属本案 active 证据（有独立证据支撑，复用
       validate_evidence_refs 的同案校验口径但只读不写留痕）；
    ③ 结论文本同时含"新增类标记"与"非转述/背景比较类标记"——
       纯转述旧结论（"见 fd-xxx：维持既有判断"）不满足 ③，仍去重。
    """
    if not isinstance(finding, dict):
        return False
    hid, _gap = resolve_hypothesis_ref(
        ctx, finding.get("hypothesisStatement") or "")
    if not hid:
        return False
    ev_ids = finding.get("evidenceIds")
    if not isinstance(ev_ids, list) or not ev_ids:
        return False
    for eid in ev_ids:
        if not isinstance(eid, str) or not eid:
            continue
        row = ctx.store.query_one(
            "SELECT evidence_id FROM evidence"
            " WHERE evidence_id=? AND case_id=? AND status='active'",
            (eid, ctx.case_id))
        if row:
            break
    else:
        return False
    has_new = any(m in conclusion for m in _NEW_FINDING_MARKERS)
    has_non_restate = any(m in conclusion for m in _NON_RESTATEMENT_MARKERS)
    return has_new and has_non_restate


def _real_submit_candidates(ctx: CaseContext, output: str, kind: str,
                            on_event) -> Dict[str, Any]:
    """r4 §26.3.2/§26.3.3：收口兜底——解析终段 JSON 候选并经校验提交。

    工具通道（submit_*）优先：已提交对象周期幂等，JSON 重复提交不产生
    重复对象（domain.add_* 同周期幂等）。无效候选拒绝留痕
    （candidate.rejected），不污染权威状态。

    返回 {anomalies, hypotheses, findings, verdicts, verdictSkipped,
          noObjectsReason}——verdicts 供 hypothesis 状态迁移，
    verdictSkipped 是被拒绝的核验结论（statement/原因），noObjectsReason
    为空产出留痕（有审计 cycle.no_objects）。
    """
    stats: Dict[str, Any] = {"anomalies": 0, "hypotheses": 0, "findings": 0,
                             "verdicts": 0, "verdictSkipped": [],
                             "noObjectsReason": None}
    block = _extract_json_block(output)
    if not isinstance(block, dict):
        # 契约失败但有文本输出 → 不伪造对象；空产出留痕放最后统一判
        stats["noObjectsReason"] = None
        return stats
    # 1) anomalies
    for cand in (block.get("anomalies") or []):
        if not isinstance(cand, dict) or not cand.get("description"):
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id, "kind": "anomaly",
                                     "reason": "invalid_format",
                                     "candidate": json.dumps(
                                         cand, ensure_ascii=False)[:200]})
            continue
        valid, _rej = validate_evidence_refs(
            ctx, cand.get("evidenceIds"), "anomaly",
            cand.get("description"))
        if not valid:
            # 空引用/全无效：留痕 reason=no_valid_evidence_refs
            # （validate_evidence_refs 只对非空 invalid 留痕）
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id, "kind": "anomaly",
                                     "reason": "no_valid_evidence_refs",
                                     "summary": str(cand.get("description"))[:120]})
            continue
        # R41/AMOUNT-EVIDENCE-CONSISTENCY 金额保真门：候选文本货币表述
        # vs 引用证据——量级缩小失配拒绝留痕（模型可修正重提）；
        # R42 缺口 A：语义绑定两段判定（引用池优先，周期池掩蔽不再生效）
        _mm = _amount_gate_bound(ctx, "anomaly", str(cand["description"]),
                                 valid, allow_unverified=True)
        if _mm:
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "anomaly",
                                     "reason": _amount_mismatch_reason(_mm),
                                     "mismatches": _mm[:3],
                                     "summary": str(cand["description"])[:120]})
            continue
        # R53/Q1 申报口径增速一致性门：无上期同口径申报收入时拒绝
        # “申报收入/申报口径增速 X%”表述（含同段自相矛盾），留痕可修正
        _dg = _declared_growth_gate_bound(
            ctx, str(cand["description"]), valid)
        if _dg:
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "anomaly",
                                     "reason": "declared_growth_basis_missing",
                                     "detail": _dg["reason"],
                                     "declaredGrowthClaims": _dg["claims"],
                                     "summary": str(cand["description"])[:120]})
            continue
        ctx.add_anomaly(cand["description"], valid,
                        severity=cand.get("severity", "medium"))
        stats["anomalies"] += 1
    # 2) hypotheses
    for cand in (block.get("hypotheses") or []):
        if (not isinstance(cand, dict) or not cand.get("statement")
                or len(str(cand.get("statement", "")).strip()) < 8):
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "hypothesis",
                                     "reason": "invalid_format"})
            continue
        # R24/REQ0005-SOURCE-LINK：候选 evidenceIds 作为形成线索引用
        # 随对象落库（经 validate_evidence_refs 剔除无效引用；与
        # supporting/opposing 核验依据语义分开，空列表合法）
        statement = str(cand["statement"])
        f_valid, _f_rej = validate_evidence_refs(
            ctx, cand.get("evidenceIds"), "submit_hypothesis", statement)
        # R41 金额保真门（R41 反例主出口：假设命题缩小 10 倍不落库）；
        # R42 缺口 A：语义绑定两段判定（引用池优先，形成线索可为空时
        # 走宽松路径周期池判定）
        _mm = _amount_gate_fields(
            ctx, "hypothesis",
            {"statement": statement,
             "verificationPlan": str(cand.get("verificationPlan") or "")},
            f_valid, allow_unverified=True)
        if _mm:
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "hypothesis",
                                     "reason": _amount_mismatch_reason(_mm),
                                     "mismatches": _mm[:3],
                                     "summary": statement[:120]})
            continue
        # R53/Q1 申报口径增速一致性门（假设命题与验证计划同门）
        _dg = _declared_growth_gate_bound(
            ctx, f"{statement}\n{cand.get('verificationPlan') or ''}", f_valid)
        if _dg:
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "hypothesis",
                                     "reason": "declared_growth_basis_missing",
                                     "detail": _dg["reason"],
                                     "declaredGrowthClaims": _dg["claims"],
                                     "summary": statement[:120]})
            continue
        ctx.add_hypothesis(statement,
                           verification_plan=cand.get("verificationPlan") or None,
                           formation_ids=f_valid)
        stats["hypotheses"] += 1
    # 3) finding（单个或 null）
    finding = block.get("finding")
    if isinstance(finding, dict) and finding.get("conclusion"):
        conclusion = str(finding["conclusion"])
        # R32/FINDING-DUAL-SUBMIT：兜底候选明确引用本周期已有 Finding ID
        # （"见 record_finding fd-xxxx"）→ 不重复建第二条同周期同结论对象。
        # 只按显式 ID 引用去重，不做语义相似度去重；真正新的独立结论
        # 仍允许单独保存（不关闭兜底通道）。
        # R33/R32-FINDING-DUAL-SUBMIT 边界修正：区分"对象引用重放"与
        # "新结论的背景引用"——候选同时携带①解析到本案既有假设的
        # hypothesisStatement、②至少一条本案 active 证据引用、③结论文本
        # 含新增独立类标记（新增独立发现/新发现…非转述/仅用于背景比较）
        # 时，旧 ID 只是背景比较对象，判定为独立新结论，跳过引用去重
        # 走正常校验保存；否则维持既有引用去重（显式转述反例仍拦截）。
        ref_ids = re.findall(r"fd-[0-9a-f]{8}", conclusion)
        existing = None
        if ref_ids:
            independent = _is_independent_new_finding(ctx, finding, conclusion)
            if not independent:
                ph = ",".join("?" * len(ref_ids))
                existing = ctx.store.query_one(
                    "SELECT finding_id FROM findings"
                    f" WHERE case_id=? AND cycle_id=? AND finding_id IN ({ph})",
                    (ctx.case_id, ctx.cycle_id, *ref_ids))
            if existing:
                ctx.store.audit(ctx.case_id, "candidate.dedup",
                                run_id=ctx.run_id, task_id=ctx.task_id,
                                payload={"cycleId": ctx.cycle_id,
                                         "kind": "finding",
                                         "reason": "ref_existing",
                                         "refFindingId": existing["finding_id"],
                                         "summary": conclusion[:120]})
                stats.setdefault("findingsDeduped", 0)
                stats["findingsDeduped"] = (stats["findingsDeduped"] or 0) + 1
            elif independent and ref_ids:
                # 独立新结论带背景引用：留痕说明跳过去重的判定依据
                ctx.store.audit(ctx.case_id, "candidate.dedup_skip",
                                run_id=ctx.run_id, task_id=ctx.task_id,
                                payload={"cycleId": ctx.cycle_id,
                                         "kind": "finding",
                                         "reason": "new_independent_with_background_ref",
                                         "refFindingIds": ref_ids[:4],
                                         "summary": conclusion[:120]})
        if not existing:
            valid, _rej = validate_evidence_refs(
                ctx, finding.get("evidenceIds"), "finding",
                conclusion)
            if valid:
                # R41 金额保真门：Finding"已核实事实"出口（fd-32b4da5d
                # 反例）——错值结论拒绝留痕，不落库；
                # R42 缺口 A：语义绑定两段判定
                _mm = _amount_gate_bound(ctx, "finding", conclusion, valid)
                # R53/Q1 申报口径增速一致性门（Finding 结论出口）
                _dg = (_declared_growth_gate_bound(ctx, conclusion, valid)
                       if not _mm else None)
                if not _mm and not _dg:
                    # R50 §6.3：Finding 关联假设优先用原 hypothesisId；
                    # 无ID时才按 statement 原文精确匹配（不改变旧行为）
                    hid, _gap = resolve_hypothesis_ref(
                        ctx, finding.get("hypothesisStatement") or "",
                        hypothesis_id=finding.get("hypothesisId"))
                    ctx.add_finding(conclusion, hypothesis_id=hid,
                                    evidence_ids=valid)
                    stats["findings"] += 1
                elif _dg:
                    ctx.store.audit(ctx.case_id, "candidate.rejected",
                                    run_id=ctx.run_id, task_id=ctx.task_id,
                                    payload={"cycleId": ctx.cycle_id,
                                             "kind": "finding",
                                             "reason": "declared_growth_basis_missing",
                                             "detail": _dg["reason"],
                                             "declaredGrowthClaims": _dg["claims"],
                                             "summary": conclusion[:120]})
                else:
                    ctx.store.audit(ctx.case_id, "candidate.rejected",
                                    run_id=ctx.run_id, task_id=ctx.task_id,
                                    payload={"cycleId": ctx.cycle_id,
                                             "kind": "finding",
                                             "reason": _amount_mismatch_reason(_mm),
                                             "mismatches": _mm[:3],
                                             "summary": conclusion[:120]})
            else:
                ctx.store.audit(ctx.case_id, "candidate.rejected",
                                run_id=ctx.run_id, task_id=ctx.task_id,
                                payload={"cycleId": ctx.cycle_id, "kind": "finding",
                                         "reason": "no_valid_evidence_refs",
                                         "summary": conclusion[:120]})
    # 4) hypothesisVerdicts（定向核验结论状态迁移，§26.3.5）
    for cand in (block.get("hypothesisVerdicts") or []):
        if not isinstance(cand, dict):
            continue
        verdict = _VERDICT_MAP.get(str(cand.get("verdict", "")).lower())
        statement = cand.get("statement")
        provided_hid = cand.get("hypothesisId")

        def _skip_verdict(reason: str, verdict: Optional[str] = verdict,
                          provided_hid: Any = provided_hid) -> None:
            # R24：被拒核验结论不仅进内存 stats，还落 audit 留痕
            # （candidate.rejected）——拒绝原因可查，不静默丢弃
            stats["verdictSkipped"].append(
                {"statement": str(statement)[:80], "reason": reason})
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "hypothesis_verdict",
                                     "reason": reason,
                                     "verdict": verdict,
                                     "hypothesisId": (str(provided_hid)[:40]
                                                      if provided_hid else None),
                                     "statement": str(statement)[:120]})

        if not verdict or (not statement and not provided_hid):
            _skip_verdict("verdict 或目标假设标识无效")
            continue
        # R50 §6.3：原 hypothesisId 优先（模型改写 statement 不再导致
        # 目标解析失败）；无ID/ID 不存在时回退原文精确匹配，原行为保留
        hid, gap = resolve_hypothesis_ref(ctx, statement, require_pending=True,
                                          hypothesis_id=provided_hid)
        if not hid:
            _skip_verdict(gap or "目标假设未解析")
            continue
        # 核验对象以权威命题原文为准（ID 解析成功时按库内 statement，
        # 后续诉讼身份/范围一致性/金额保真门都针对同一对象）
        _target = ctx.store.query_one(
            "SELECT statement FROM hypotheses"
            " WHERE case_id=? AND hypothesis_id=?", (ctx.case_id, hid))
        target_statement = (_target["statement"] if _target
                            else str(statement or ""))
        sup, sup_rej = validate_evidence_refs(
            ctx, cand.get("supportingEvidenceIds"), "verdict_support",
            target_statement)
        opp, opp_rej = validate_evidence_refs(
            ctx, cand.get("opposingEvidenceIds"), "verdict_opposing",
            target_statement)
        note = str(cand.get("note") or "")
        # §26.3.5：verified 需支持证据非空、falsified 需反证非空——
        # 两种终态都必须指向对应命题的有效依据（R24/REQ0005-VERDICT-GATE）
        if verdict == "verified" and not sup:
            _skip_verdict("verified 需支持证据非空")
            continue
        if verdict == "falsified" and not opp:
            _skip_verdict("falsified 需反证证据非空")
            continue
        # R24/REQ0005-VERDICT-GATE：诉讼身份核实按命题陈述本身执行——
        # statement 提取到任一身份字段（案号/立案日期/金额）即复核与
        # 司法登记匹配，不依赖支持证据里恰好有 type='court' 行
        # （原实现引财务证据可绕开身份校验）。身份不符不得 verified。
        # R25/P1-1 回退收口：先经 `_is_litigation_statement` 命题限定门——
        # 仅诉讼/司法事件类命题进入身份核验；普通财务金额/日期命题
        # （无数讼标记）不触发，避免合法财务核实被误降级（C10/C11）。
        # R26-C15 收口：命题属诉讼类但三身份字段全空时**不得跳过核验**——
        # 原实现 `if case_no or filing or amt` 全空直接沿 verified 更新，
        # 无身份诉讼陈述+无关同案财务引用即可获得 verified。改为仍调用
        # litigation_identity_match(records, None, None, None)：有登记记录
        # → amount_mismatch/insufficient_identity（matched=false）；无登记
        # 记录同样无法印证——均降级 inconclusive（pending）+ note 留痕。
        if verdict == "verified" and _is_litigation_statement(target_statement):
            case_no = extract_case_no(target_statement)
            filing = extract_filing_date(target_statement)
            amt = extract_amount_yuan(target_statement)
            records = _litigation_records(ctx)
            if not records:
                verdict = "inconclusive"
                note = (f"诉讼命题无可印证的司法登记记录（本周期"
                        f"litigation_check 证据为空），按 inconclusive 处理。"
                        f"{note}")
            elif not (case_no or filing or amt):
                match = litigation_identity_match(records, None, None, None)
                verdict = "inconclusive"
                note = (f"诉讼命题未提供案号/立案日期/金额等事件身份字段，"
                        f"司法登记无法印证（{match['verdict']}），"
                        f"按 inconclusive 处理。{note}")
            else:
                match = litigation_identity_match(records, amt, case_no, filing)
                if not match["matched"]:
                    verdict = "inconclusive"
                    note = (f"诉讼身份未印证（{match['verdict']}：{match['detail']}），"
                            f"按 inconclusive 处理。{note}")
        # R40/VERDICT-SCOPE-CONSISTENCY（P2）第四层门：复合命题“已证实”
        # 范围与自列关键缺口一致性——verified 复合命题在 note/statement
        # 自列关键待核缺口（未核实/未重算×EBITDA/口径等锚点同句）时，
        # 完整命题不作已证实，降级 inconclusive（pending+note 留痕）。
        # “指标已取得/疑点增强”不受影响（单指标命题/无缺口复合命题/
        # falsified 均不触发）；fail-safe：门异常保守放行不阻断收口。
        if verdict == "verified":
            try:
                degrade, gaps = _scope_gate_verified(target_statement, note)
                if degrade:
                    gap_txt = ";".join(gaps[:3])
                    verdict = "inconclusive"
                    note = (f"复合命题存在自列关键待核缺口"
                            f"（{gap_txt}），完整命题不作已证实，"
                            f"已核实部分见核验依据。{note}")
            except Exception as e:  # noqa: BLE001
                logger.warning("scope gate failed (fail-open): %s", e)
        # R41/AMOUNT-EVIDENCE-CONSISTENCY 第五层金额保真门：核验结论
        # statement/note 货币表述 vs 依据证据——量级缩小失配整条结论
        # 拒绝（不迁移状态、不落错值 note），留痕可修正重提；
        # fail-safe：门异常保守放行（同第四层门模式）。
        # R42 缺口 A：语义绑定两段判定（sup+opp 引用池优先）
        # MONEY-FACT-r1：目标命题是已落库对象（其金额由读时投影标注），
        # 本门只校验本次新增的核验 note——避免旧命题中的未核验金额把
        # 状态迁移永久锁死；note 不一致/未核验/异常仍整条拒绝。
        _mm = _amount_gate_bound(
            ctx, "hypothesis_verdict", note,
            (sup or []) + (opp or []))
        if _mm:
            _skip_verdict(_amount_mismatch_reason(_mm))
            continue
        status = ("pending" if verdict == "inconclusive" else verdict)
        ctx.update_hypothesis(hid, status, sup or None, opp or None)
        stats["verdicts"] += 1
        if verdict == "inconclusive":
            # REQ-0005 对外映射稳定待验证：保持 pending + 留 note
            ctx.store.audit(ctx.case_id, "hypothesis.inconclusive",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"hypothesisId": hid, "cycleId": ctx.cycle_id,
                                     "note": note[:300],
                                     "supportingIds": sup, "opposingIds": opp})
    # 5) 空产出留痕（§26.3.3 尾句）：JSON 块无候选且工具通道无对象
    before = _real_collect_cycle_objects(ctx)
    produced = (before["anomaly"] + before["hypothesis"] + before["finding"])
    if produced == 0:
        reason = (block.get("noObjectsReason")
                  or "本次调查未形成结构化异常/假设/Finding 候选")
        stats["noObjectsReason"] = reason
        ctx.store.audit(ctx.case_id, "cycle.no_objects", run_id=ctx.run_id,
                        task_id=ctx.task_id,
                        payload={"cycleId": ctx.cycle_id, "kind": kind,
                                 "reason": reason[:300]})
    return stats


# ---------------------------------------------------------------- real 模式七因子（G05：固定七键）

_REAL_FACTOR_TYPE_MAP: Dict[str, List[str]] = {
    "repayment_capacity": ["repayment", "credit_report", "financial"],
    "cashflow": ["account_flow", "financial"],
    "collateral_coverage": ["collateral", "contract"],
    "related_party_contagion": ["related_party", "supply_chain"],
    "litigation": ["court"],
    "policy_compliance": ["policy", "news"],
    "data_quality": [],
}

_NEGATIVE_WORDS = ("逾期", "被告", "处罚", "下滑", "不足", "为负", "违反",
                   "违诺", "下调", "冻结", "停产", "差异")


def _ev_json(r: Dict[str, Any]) -> Dict[str, Any]:
    """证据 content → dict（解析失败返回空，调用方按缺指标处理）。"""
    try:
        data = json.loads(r["content"] or "")
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _wan(v) -> str:
    """数值（元）→ 万元可读字符串；无法精确表示时按“约”标注精度。

    MONEY-FACT-r1（R61/MF-14）：确定性模板也必须通过统一金额门。原实现用
    `:.0f` 把 -863.2 万写成 -863 万且未标约，语义上等于错值；此处保留精确
    小数，只有真正发生舍入时才加“约”并给出一位小数精度。
    """
    if v is None:
        return "待核实"
    try:
        d = Decimal(str(v)) / Decimal(10000)
    except (InvalidOperation, ValueError, TypeError):
        return "待核实"
    if d == d.to_integral_value():
        return format(d, "f")
    q = d.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    if q == d:
        return format(q.normalize(), "f")
    q1 = d.quantize(Decimal("0.1"), rounding=ROUND_HALF_UP)
    if q1 == d:
        return format(q1, "f")
    return "约" + format(q1, "f")


def _factor_rationale_repayment(evs: List[Dict[str, Any]],
                                base: Dict[str, Any]) -> str:
    """偿债能力：利息保障倍数/现金短债比/下一期还款（口径：偿债测算）。"""
    for r in evs:
        if r["type"] == "repayment":
            d = _ev_json(r)
            parts = []
            if d.get("interest_coverage") is not None:
                parts.append(f"利息保障倍数 {d['interest_coverage']} 倍"
                             + ("（低于 1，盈利不足以覆盖利息）"
                                if d["interest_coverage"] < 1 else ""))
            if d.get("cash_to_short_debt") is not None:
                parts.append(f"现金短债比 {d['cash_to_short_debt']}"
                             + ("（期末现金对短债覆盖不足）"
                                if d["cash_to_short_debt"] < 0.1 else ""))
            if d.get("next_payment_amount"):
                parts.append(f"下一期到期 {_wan(d['next_payment_amount'])} 万元"
                             f"（{d.get('next_payment_due', '日期待核')}），"
                             f"期末现金 {_wan(d.get('cash_balance'))} 万")
            if parts:
                return "偿债测算（口径：EBITDA/短债/期末现金）：" + "；".join(parts)
    return ""


def _factor_rationale_cashflow(evs: List[Dict[str, Any]],
                               base: Dict[str, Any]) -> str:
    """现金流：经营现金流/期间月数/期末现金（口径：流水期间，非自然年度）。"""
    for r in evs:
        if r["type"] == "account_flow":
            d = _ev_json(r)
            parts = []
            if d.get("monthCount"):
                parts.append(f"期间 {d.get('periodStart')}~{d.get('periodEnd')}"
                             f"（{d['monthCount']} 个月，首尾月均计入）")
            if d.get("relatedPartyRatio") is not None:
                parts.append(f"关联往来占流入 {d['relatedPartyRatio'] * 100:.2f}%")
            if d.get("cash_balance_end") is not None:
                parts.append(f"期末现金 {_wan(d['cash_balance_end'])} 万")
            if parts:
                return "对公流水核查：" + "；".join(parts)
    for r in evs:
        if r["type"] == "financial":
            d = _ev_json(r)
            if d.get("ocf_2025") is not None:
                trend = {"down": "下滑", "up": "改善", "flat": "持平"}.get(
                    d.get("ocf_trend"), "")
                return (f"2025 年经营现金流 {_wan(d['ocf_2025'])} 万"
                        f"（{trend}），口径：企业财报 2025 年度")
    return ""


def _factor_rationale_collateral(evs: List[Dict[str, Any]],
                                 base: Dict[str, Any]) -> str:
    """担保覆盖：押品评估值/权证状态（口径：评估报告，非授信额度）。

    R25/P2：抵押率超政策线时如实表述"高于审批政策上限 60%"，不引用
    未提供的更高审批上限或例外授权（"贴近/附近"措辞会掩盖"超过"）。
    """
    for r in evs:
        if r["type"] == "collateral":
            d = _ev_json(r)
            cols = d.get("collaterals") or []
            if cols:
                c0 = cols[0]
                note = str(d.get("note") or "")
                # R25/P2：note 含"贴近/附近审批上限"而数值超线 → 改写
                # 为如实超线表述（数据源 note 不再提供该措辞，此处兜底
                # 防旧证据/其他来源回落）
                if ("贴近" in note or "附近" in note) and "高于" not in note:
                    note = (note.replace("贴近审批上限", "高于审批政策上限")
                            .replace("附近）", "）"))
                return (f"押品「{c0.get('type', '')}」评估值 "
                        f"{_wan(c0.get('appraised_value'))} 万，"
                        f"{c0.get('lien_status', '权证状态待核')}"
                        + ("，存在重复抵押" if c0.get("duplicate_lien") else "")
                        + (f"；{note}" if note else ""))
    for r in evs:
        if r["type"] == "contract":
            d = _ev_json(r)
            breaches = d.get("covenant_breaches") or []
            if breaches:
                return "合同审阅：" + "；".join(breaches[:2])
    return ""


def _factor_rationale_related_party(evs: List[Dict[str, Any]],
                                    base: Dict[str, Any]) -> str:
    """关联传染：关联交易/对外担保/互保圈（口径：工商+流水穿透）。"""
    for r in evs:
        if r["type"] == "related_party":
            d = _ev_json(r)
            parts = []
            txs = d.get("related_transactions") or []
            if txs:
                t0 = txs[0]
                parts.append(f"关联交易「{t0.get('counterparty', '')}」"
                             f"{_wan(t0.get('amount'))} 万（{t0.get('nature', '')}）")
            if d.get("guarantees_out"):
                parts.append(f"对外担保 {_wan(d['guarantees_out'])} 万")
            if d.get("mutual_guarantee_circle"):
                parts.append("互保圈：" + "、".join(d["mutual_guarantee_circle"]))
            if parts:
                return "关联核查（工商穿透+流水穿透）：" + "；".join(parts)
    return ""


def _factor_rationale_litigation(evs: List[Dict[str, Any]],
                                 base: Dict[str, Any]) -> str:
    """诉讼：未结诉讼角色/标的/状态（口径：司法登记）。"""
    for r in evs:
        if r["type"] == "court":
            try:
                data = json.loads(r["content"] or "")
            except Exception:
                logger.debug("court evidence parse failed", exc_info=True)
                continue
            if isinstance(data, list) and data:
                rec = data[0]
                return (f"未结诉讼（{rec.get('role', '')}）：标的 "
                        f"{_wan(rec.get('amount'))} 万，{rec.get('status', '')}，"
                        f"{rec.get('summary', '')[:60]}")
            if isinstance(data, dict):
                return str(data.get("note") or "司法核查已执行")[:120]
    return ""


def _factor_rationale_policy(evs: List[Dict[str, Any]],
                             base: Dict[str, Any]) -> str:
    """政策合规：投向/监管处罚/绿色信贷（口径：行内政策+监管公示）。"""
    for r in evs:
        if r["type"] == "policy":
            d = _ev_json(r)
            parts = []
            if d.get("industry_policy"):
                parts.append(str(d["industry_policy"]))
            pens = d.get("regulatory_penalties") or []
            if pens:
                p0 = pens[0]
                if isinstance(p0, dict):
                    parts.append(f"监管处罚：{p0.get('authority', '')}"
                                 f"{p0.get('reason', '')}（{_wan(p0.get('amount'))} 万，"
                                 f"{p0.get('status', '')}）")
                else:
                    parts.append(f"监管处罚：{p0}")
            if d.get("green_finance"):
                parts.append(str(d["green_finance"]))
            if parts:
                return "政策核查（口径：行内政策/监管公示）：" + "；".join(parts)
    return ""


_FACTOR_RATIONALE_BUILDERS: Dict[str, Callable] = {
    "repayment_capacity": _factor_rationale_repayment,
    "cashflow": _factor_rationale_cashflow,
    "collateral_coverage": _factor_rationale_collateral,
    "related_party_contagion": _factor_rationale_related_party,
    "litigation": _factor_rationale_litigation,
    "policy_compliance": _factor_rationale_policy,
}


def _merge_factor_assessments(ctx: CaseContext, factors: List[Dict[str, Any]],
                              output: str) -> List[Dict[str, Any]]:
    """r4 §26.4：LLM factorAssessments 合并——仅采纳业务化 rationale。

    校验：factorKey ∈ 七键、level ∈ 四档、rationale 非空、本维度本周期
    有证据、level 与确定性层一致（LLM 无权改 level/分数——§26.4.4）。
    通过校验的 LLM rationale 覆盖确定性模板文案；否则沿用确定性文案。
    level 不一致时拒绝该候选（LLM 不能借 rationale 偷改等级）。
    """
    block = _extract_json_block(output)
    if not isinstance(block, dict):
        _guard_factor_amounts(ctx, factors)
        return factors
    by_key = {f["factorKey"]: f for f in factors}
    n_cands = 0
    n_accepted = 0
    for cand in (block.get("factorAssessments") or []):
        if not isinstance(cand, dict):
            continue
        n_cands += 1
        key = str(cand.get("factorKey") or "")
        f = by_key.get(key)
        rationale = str(cand.get("rationale") or "").strip()
        if key not in SEVEN_FACTOR_KEYS:
            # R24/REQ0007-FACTOR-CONTRACT：非规范键不静默跳过——留痕可查
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "factor_assessment",
                                     "reason": "factor_key_unknown",
                                     "factorKey": key})
            continue
        if (not f or not rationale or len(rationale) < 10):
            continue
        level = str(cand.get("level") or "").lower()
        if level and level != f.get("level"):
            # LLM level 与确定性层不一致 → 拒绝该 rationale（等级由确定性规则产出）
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "factor_assessment",
                                     "reason": "level_mismatch",
                                     "factorKey": key})
            continue
        if f.get("level") == "unknown":
            continue  # 本维度未评估：LLM 文案不能替代未知态（§26.4.3）
        if not (f.get("evidenceIds") or []):
            continue  # 本维度无证据引用：不接受自由文案
        # R41 金额保真门：LLM rationale 覆盖确定性文案前校验（V1 因子
        # rationale 出口）——失配拒绝该 rationale，沿用确定性文案
        # （确定性文案由证据 JSON 数值生成，天然保真）；
        # R42 缺口 A：语义绑定两段判定（因子 evidenceIds 引用池优先）
        _mm = _amount_gate_bound(
            ctx, "factor_assessment", rationale,
            f.get("evidenceIds") or [])
        if _mm:
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "factor_assessment",
                                     "reason": _amount_mismatch_reason(_mm),
                                     "factorKey": key})
            continue
        # R53/Q1 申报口径增速一致性门（风险理由出口）：无上期同口径
        # 申报收入时，rationale 不得把 vat 字段变动率写成申报收入增速；
        # 拒绝则沿用确定性文案（由证据数值生成，天然保真）。
        _dg = _declared_growth_gate_bound(
            ctx, rationale, f.get("evidenceIds") or [])
        if _dg:
            ctx.store.audit(ctx.case_id, "candidate.rejected",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "factor_assessment",
                                     "reason": "declared_growth_basis_missing",
                                     "detail": _dg["reason"],
                                     "declaredGrowthClaims": _dg["claims"],
                                     "factorKey": key})
            continue
        f["rationale"] = rationale[:300]
        n_accepted += 1
    if n_cands and n_accepted == 0:
        # R24：候选全部被拒（键/等级/unknown/无证据）→ 留痕说明
        # 丢弃反馈不完整的问题（确定性理由仍生成，不算因子失效）
        ctx.store.audit(ctx.case_id, "candidate.rejected",
                        run_id=ctx.run_id, task_id=ctx.task_id,
                        payload={"cycleId": ctx.cycle_id,
                                 "kind": "factor_assessment",
                                 "reason": "factor_merge_no_accept",
                                 "candidates": n_cands})
    _guard_factor_amounts(ctx, factors)
    return factors


def _guard_factor_amounts(ctx: CaseContext, factors: List[Dict[str, Any]]) -> None:
    """确定性/保留文案也必须过统一金额门（R61/MF-14、MF-18）。

    原实现只校验“模型拟覆盖”的 rationale；模型候选被拒或没有候选时保留
    的确定性文案未复验，导致原生 V2 的 -863 万（未标约舍入）直接进入
    风险理由。此处对最终保留的文案统一校验，未通过则清洗并留痕。
    """
    for f in factors:
        text = str(f.get("rationale") or "")
        if not text or not money_facts.has_amount_claim(text):
            continue
        try:
            rep = money_facts.validate_text(
                ctx, text, f.get("evidenceIds") or [])
        except Exception as e:  # noqa: BLE001
            rep = {"status": money_facts.ERROR,
                   "error": str(e)[:160], "issues": []}
        if rep.get("status") == money_facts.VERIFIED:
            continue
        try:
            safe, info = money_facts.sanitize_business_text(ctx, text)
        except Exception as e:  # noqa: BLE001
            safe, info = ("（该维度金额未通过核验，已阻断业务文案）",
                          {"status": money_facts.ERROR, "removed": 1,
                           "issues": [{"status": money_facts.ERROR,
                                       "reason": str(e)[:160]}]})
        f["rationale"] = safe[:600]
        f["amountVerification"] = money_facts.audit_payload(
            {**rep, **(info or {})})
        try:
            ctx.store.audit(ctx.case_id, "report.amount_mismatch",
                            run_id=ctx.run_id, task_id=ctx.task_id,
                            payload={"cycleId": ctx.cycle_id,
                                     "kind": "factor_rationale",
                                     "factorKey": f.get("factorKey"),
                                     **money_facts.audit_payload(rep),
                                     "preview": text[:120]})
        except Exception:  # noqa: BLE001
            pass


def _factors_from_evidence(ctx: CaseContext) -> List[Dict[str, Any]]:
    """从本周期证据确定性构建七因子（real 模式落版用，固定七键）。

    R32/RISK-PARTIAL-REBUILD：维度证据池 = 本周期 active 证据 + 此前
    周期仍 active 的同维度证据（旧周期 account_flow/repayment 依据
    未失效时不得被本周期定向取证的少量证据排除——定向补证取数少
    不能自动把旧指标变成占位文字）。rationale 优先本周期新证据；
    旧周期依据单独成句保留可读表达并携带原 evidenceIds。
    """
    rows = ctx.store.query(
        "SELECT evidence_id, type, source_tool, content, confidence, cycle_id"
        " FROM evidence"
        " WHERE case_id=? AND cycle_id=? AND status='active'"
        " ORDER BY created_at",
        (ctx.case_id, ctx.cycle_id))
    # 旧周期仍 active 的证据（排除本周期；含 seed 初始周期——验证过的
    # 依据不因周期更替失效）
    prior_rows = ctx.store.query(
        "SELECT evidence_id, type, source_tool, content, confidence, cycle_id"
        " FROM evidence"
        " WHERE case_id=? AND cycle_id!=? AND status='active'"
        " ORDER BY created_at",
        (ctx.case_id, ctx.cycle_id))
    by_type: Dict[str, List[Dict[str, Any]]] = {}
    for r in rows:
        by_type.setdefault(r["type"], []).append(r)
    prior_by_type: Dict[str, List[Dict[str, Any]]] = {}
    for r in prior_rows:
        prior_by_type.setdefault(r["type"], []).append(r)
    # R8/G05：既有基线因子（案件 current_version ≥ 1 时），无证据维度延续基线
    base_factors = {f["factorKey"]: f for f in ctx.store.current_factors(ctx.case_id)}
    all_cycle_ev = [r["evidence_id"] for r in rows]
    factors: List[Dict[str, Any]] = []
    for key, name, tool in SEVEN_FACTOR_DEFS:
        evs = [r for t in _REAL_FACTOR_TYPE_MAP[key] for r in by_type.get(t, [])]
        # R32/RISK-PARTIAL-REBUILD：旧周期仍 active 的同维度证据并入池
        prior_evs = [r for t in _REAL_FACTOR_TYPE_MAP[key]
                     for r in prior_by_type.get(t, [])]
        base = base_factors.get(key) or {}
        base_is_high = base.get("level") == "high"
        if key == "data_quality":
            evs = rows
            low_conf = [r for r in rows if r["confidence"] == "low"]
            # R25/P2：data_quality 理由四维分列——引用有效 / 来源置信 /
            # 资料覆盖 / 关键缺口。"0 条低置信"只说明置信维度，不等于
            # "证据链完整"（引用可用与覆盖完整并非同义）。
            covered = set()
            for k, types in _REAL_FACTOR_TYPE_MAP.items():
                if k == "data_quality":
                    continue
                if any(r["type"] in types for r in rows):
                    covered.add(k)
            gaps = [k for k, _, _ in SEVEN_FACTOR_DEFS
                    if k != "data_quality" and k not in covered]
            rationale = (
                f"引用有效 {len(rows)} 条（本周期 active 证据，对象引用"
                "经校验指向本案有效证据）；"
                f"来源置信：低置信 {len(low_conf)} 条"
                + ("，需人工补充核验" if low_conf else "") + "；"
                f"资料覆盖：{len(covered)}/6 维度本周期有证据"
                + (f"；关键缺口：{('、'.join(gaps))} 维度缺资料"
                   if gaps else ""))
            # R14/P1：本周期无任何证据时，数据质量维度同样未评估——
            # 不得落到"low（证据链完整）"冒充已评估（聚合兜底会误判等级）
            if not rows:
                if base:
                    factors.append({**base, "name": name,
                                    "rationale": f"延续基线：{base.get('rationale') or ''}"})
                    continue
                factors.append({
                    "factorKey": key, "name": name, "level": "unknown",
                    "score": None, "confidence": "unknown",
                    "rationale": "本维度尚未采集对应证据，待评估（需补充相应核查资料）",
                    "evidenceIds": [], "sourceTool": tool,
                })
                continue
        elif not evs and not prior_evs:
            if base:
                # R8/G05：本维度无新证据但案件已有基线 → 延续基线判断
                # （level/score/rationale/evidenceIds 沿用既有版本，如实标注）
                factors.append({**base, "name": name,
                                "rationale": f"延续基线：{base.get('rationale') or ''}"})
                continue
            # R9/G05 收尾：无基线也无该维度证据 → 明确"未评估"（unknown），
            # 不输出中性偏保守评分、不引用综合材料冒充维度验证
            factors.append({
                "factorKey": key, "name": name, "level": "unknown",
                "score": None, "confidence": "unknown",
                "rationale": "本维度尚未采集对应证据，待评估（需补充相应核查资料）",
                "evidenceIds": [], "sourceTool": tool,
            })
            continue
        elif not evs and prior_evs and base_is_high:
            # R32/RISK-PARTIAL-REBUILD：本维度本周期无新证据、旧周期证据
            # 也不足独立支撑（rationale 建议优先）且基线 high 是既有
            # 负向结论 → 延续基线（high 不因定向取数少被重算降级）。
            # 旧周期证据仍在引用中（evidenceIds 沿用基线），缓释需新
            # 证据进入合并池重算（negative 全消才降级）。
            prior_rationale = ""
            builder = _FACTOR_RATIONALE_BUILDERS.get(key)
            if builder:
                prior_rationale = builder(prior_evs, base)
            factors.append({
                **base, "name": name,
                "rationale": prior_rationale or f"延续基线：{base.get('rationale') or ''}",
            })
            continue
        else:
            # r4 §26.4.2：业务化 rationale——确定性指标提取（数值/单位/
            # 期间/比较基准），不再用截断 JSON 前 60 字冒充分析。
            # R32/RISK-PARTIAL-REBUILD：本周期证据优先；无标准指标时
            # 回退旧周期依据（不退占位文字），两者都无才如实说明。
            builder = _FACTOR_RATIONALE_BUILDERS.get(key)
            rationale = (builder(evs, base) if builder else "")
            prior_rationale = (builder(prior_evs, base) if builder else "")
            if not rationale and prior_rationale:
                rationale = prior_rationale
            elif rationale and prior_rationale and prior_evs:
                rationale = f"{rationale}；{prior_rationale}"
            if not rationale:
                # 该维度证据无标准指标可提取 → 如实说明，不伪造分析
                rationale = (f"本维度已采集 {len(evs) + len(prior_evs)} 条证据，"
                             "关键指标提取待人工复核（原始工具 JSON 见证据详情）")
        # R14 冒烟发现的原有缺陷：genexp 首个可迭代对象误引用外层循环残留的
        # r（rows 为空时 UnboundLocalError；非空时逐字符比对永不命中负向词，
        # 导致 real 落版因子恒 medium）——修正为对 evs 逐条证据内容检查。
        # R32/RISK-PARTIAL-REBUILD：negative 判定纳入合并池（本周期 +
        # 旧周期 active）——旧依据中的负向事实不因定向取数少而被抹掉；
        # 确有风险缓释（合并池全无负向词）时合法降级路径保留。
        merged_evs = evs + prior_evs
        negative = any(w in (r["content"] or "") for r in merged_evs
                       for w in _NEGATIVE_WORDS)
        level = "high" if (merged_evs and negative) else ("medium" if merged_evs else "low")
        score = 75 if level == "high" else (55 if level == "medium" else 30)
        # 引用合并：本周期优先，旧周期有效引用随后（截 8 条上限不变）
        eids = [r["evidence_id"] for r in merged_evs][:8]
        if not eids:
            eids = (base.get("evidenceIds") or all_cycle_ev)[:8]
        factors.append({
            "factorKey": key, "name": name, "level": level, "score": score,
            "confidence": "medium", "rationale": rationale,
            "evidenceIds": eids,
            "sourceTool": tool,
        })
    return factors
