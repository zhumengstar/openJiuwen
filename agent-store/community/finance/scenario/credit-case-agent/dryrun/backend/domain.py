# -*- coding: utf-8 -*-
"""领域服务层：证据、异常、假设、工具轨迹、验证、发现、版本落地。

LLM 负责理解与规划；本模块全部确定性代码负责状态迁移与审计。
"""
from __future__ import annotations

import hashlib
import json
import logging
import re
from datetime import date, timedelta
from typing import Any, Dict, List, Optional, Tuple

from state_store import StateStore, now_iso, new_id

logger = logging.getLogger(__name__)


class TaskCancelled(Exception):
    """任务被取消（R18/B2：控制信号，经工具边界传播，不可被吞）。

    定义在 domain（被 agent 导入再导出），使 domain.trace_tool 与
    agent/worker 的 except 子句捕获同一个类。
    """


# domain 内部引用别名（trace_tool 短路抛出用）
_TaskCancelled = TaskCancelled


# R34/HYPOTHESIS-PARAM-RESIDUE：验证计划传输壳残留标记——volces 网关
# 返回的 tool_calls 参数序列化会把 XML 传输壳（</verificationPlan>、
# <parameter name="evidenceIds">、string="false"）混入 verificationPlan
# 字段尾部，业务层须截断（openJiuwen SDK 只做 JSON 解析透传，根因
# 不在项目依赖，修复收敛在 domain 权威写入入口）
_PARAM_RESIDUE_MARKERS = ("</verificationPlan>", "<verificationPlan>",
                          "<parameter name=", 'string="false"')


def sanitize_verification_plan(plan: Optional[str]) -> Tuple[Optional[str], int]:
    """清洗验证计划中的传输参数序列化残留（R34 §5）。

    返回 (清洗后计划, 截断掉的字符数)。规则：
    - None/空串 → (None/原值, 0)，合法空计划语义不变；
    - 首个残留标记之前的内容保留（标记本身及之后全部截断——残留
      总在计划正文之后，壳内 id 属传输内容不做引用恢复）；
    - 截断后剥离尾随空白/换行；剥空 → None；
    - 无残留标记的计划（含支持/反驳/不足三出口纯文本）逐字保留。
    """
    if not plan:
        return plan, 0
    cut = -1
    for marker in _PARAM_RESIDUE_MARKERS:
        idx = plan.find(marker)
        if idx >= 0 and (cut < 0 or idx < cut):
            cut = idx
    if cut < 0:
        return plan, 0
    cleaned = plan[:cut].rstrip()
    return (cleaned or None), len(plan) - len(cleaned or "")


class CaseContext:
    """一次调查任务的上下文（案件 + 周期 + run + task）。"""

    def __init__(self, store: StateStore, case_id: str, cycle_id: str,
                 run_id: str, task_id: str, mode: str = "demo",
                 on_tool_event=None, workspace: str = "business"):
        self.store = store
        self.case_id = case_id
        self.cycle_id = cycle_id
        self.run_id = run_id
        self.task_id = task_id
        self.mode = mode
        self.workspace = workspace  # r3 工作空间（memory scope 隔离用）
        self.on_tool_event = on_tool_event  # 工具事件桥（real/demo 均可）: fn(tool, args, status)
        # R18/B2：任务取消标志——trace_tool 抛出 TaskCancelled 后置位，
        # 同 ctx 后续工具调用全部短路抛出（Skill 副作用不再执行、证据不入链）
        self.cancelled = False

    # ------------------------------------------------ evidence
    def add_evidence(self, type_: str, content: str, *,
                     source_type: str = "tool", source_tool: str = None,
                     data_period: str = None, original_source: str = None,
                     material_ref: str = None, field_path: str = None,
                     confidence: str = "medium") -> Dict[str, Any]:
        # 周期内幂等（G02/R3）：interrupted→resume 续跑整段重放时，
        # 同 (case, cycle, hash) 的证据不重复入链，返回既有 evidenceId
        eid = new_id("ev")
        h = hashlib.sha256(content.encode("utf-8")).hexdigest()[:16]
        dup = self.store.query_one(
            "SELECT evidence_id FROM evidence"
            " WHERE case_id=? AND cycle_id=? AND hash=? AND status='active'",
            (self.case_id, self.cycle_id, h))
        if dup:
            return {"evidenceId": dup["evidence_id"], "hash": h, "deduped": True}
        ts = now_iso()
        self.store.insert("evidence", {
            "evidence_id": eid, "case_id": self.case_id, "cycle_id": self.cycle_id,
            "run_id": self.run_id, "type": type_, "source_type": source_type,
            "source_tool": source_tool, "content": content, "data_period": data_period,
            "original_source": original_source, "material_ref": material_ref,
            "field_path": field_path, "collected_by": "Case Agent",
            "confidence": confidence, "hash": h, "status": "active",
            "factual_verification": "pending", "human_acceptance": "pending",
            "created_at": ts, "seq": self.store.next_seq(self.case_id, ts),
        })
        self.store.audit(self.case_id, "evidence.added", run_id=self.run_id,
                         task_id=self.task_id, payload={
                             "evidenceId": eid, "type": type_, "sourceTool": source_tool,
                             "hash": h, "cycleId": self.cycle_id,
                         })
        return {"evidenceId": eid, "hash": h}

    # ------------------------------------------------ anomaly
    def add_anomaly(self, description: str, evidence_ids: List[str],
                    severity: str = "medium") -> str:
        # 周期内幂等（G02/R3）：同描述异常不重复登记
        dup = self.store.query_one(
            "SELECT anomaly_id FROM anomalies"
            " WHERE case_id=? AND cycle_id=? AND description=?",
            (self.case_id, self.cycle_id, description))
        if dup:
            return dup["anomaly_id"]
        aid = new_id("an")
        self.store.insert("anomalies", {
            "anomaly_id": aid, "case_id": self.case_id, "cycle_id": self.cycle_id,
            "evidence_ids": json.dumps(evidence_ids, ensure_ascii=False),
            "severity": severity, "description": description,
            "status": "open", "created_at": now_iso(),
        })
        self.store.audit(self.case_id, "anomaly.found", run_id=self.run_id,
                         task_id=self.task_id, payload={
                             "anomalyId": aid, "severity": severity,
                             "evidenceIds": evidence_ids, "cycleId": self.cycle_id,
                         })
        return aid

    # ------------------------------------------------ hypothesis
    def add_hypothesis(self, statement: str, verification_plan: str = None,
                       formation_ids: List[str] = None) -> str:
        # 周期内幂等（G02/R3）：同陈述假设不重复提出（续跑恢复既有 id，
        # 剧本 post 引用的 hypothesisId 不漂移）
        dup = self.store.query_one(
            "SELECT hypothesis_id FROM hypotheses"
            " WHERE case_id=? AND cycle_id=? AND statement=?",
            (self.case_id, self.cycle_id, statement))
        if dup:
            return dup["hypothesis_id"]
        hid = new_id("hyp")
        # R34/HYPOTHESIS-PARAM-RESIDUE：权威写入入口统一清洗传输壳残留
        # （工具通道 skill_submit_hypothesis 与收口 _real_submit_candidates
        # 两路均收敛到本入口）。R35/P2-1：清洗前完整原文在截断发生时
        # 持久留痕（hypothesis.raised payload.rawVerificationPlan），
        # 权威落库内容不泄露参数壳。
        raw_plan = verification_plan
        verification_plan, truncated = sanitize_verification_plan(verification_plan)
        # R35/P2-1（R34 部分关闭剩余条款）：截断发生时把清洗前完整原文
        # 持久留痕在 hypothesis.raised 审计 payload.rawVerificationPlan——
        # 评审 nonce 探针证实原实现仅在 candidate.rejected 拒绝路径留
        # 完整候选，接受路径只有截断字符数、原文不可回查。正常计划
        # （零截断）落库正文即原文，不重复附加（审计不膨胀）。
        # R24/REQ0005-SOURCE-LINK：形成线索引用（提出依据）落库与审计；
        # 与 supporting/opposing（核验依据）语义分开，空列表合法
        formation = list(formation_ids or [])
        ts = now_iso()
        seq = self.store.next_seq(self.case_id, ts)
        self.store.insert("hypotheses", {
            "hypothesis_id": hid, "case_id": self.case_id, "cycle_id": self.cycle_id,
            "statement": statement, "status": "pending",
            "verification_plan": verification_plan,
            "supporting_ids": "[]", "opposing_ids": "[]",
            "formation_ids": json.dumps(formation, ensure_ascii=False),
            "created_at": ts, "updated_at": ts,
            "seq": seq,
            # R47/G14：新增记录时创建序与更新序同号（一次取号）；
            # 之后更新只写 updated_seq，seq 冻结为创建归属序
            "updated_seq": seq,
        })
        payload = {"hypothesisId": hid, "cycleId": self.cycle_id,
                   "formationIds": formation}
        if truncated > 0:
            # 截断留痕（R34 §5）：不改变事件类型，仅附加截断字符数，
            # 便于审计对账"清洗发生过、截掉了多少"
            payload["planResidueTruncated"] = truncated
            # 完整原始候选留痕（R35 §B P2-1 有限关闭）：清洗前原文全文
            # 持久化，重启后可回查（存储形式=审计事件 payload，不要求
            # 特定表/事件名）；原文含传输壳属模型侧输出，落审计不落
            # 权威字段（verification_plan 保持干净）
            payload["rawVerificationPlan"] = raw_plan
        self.store.audit(self.case_id, "hypothesis.raised", run_id=self.run_id,
                         task_id=self.task_id, payload=payload)
        return hid

    def update_hypothesis(self, hypothesis_id: str, status: str,
                          supporting_ids: List[str] = None,
                          opposing_ids: List[str] = None) -> bool:
        row = self.store.query_one(
            "SELECT * FROM hypotheses WHERE hypothesis_id=?", (hypothesis_id,))
        if not row:
            return False
        # R47/G14：更新生效序（updated_seq）与创建归属序（seq）分离——
        # seq 不再被覆盖（快照成员判定 (created_at,seq)<=(cutoff,snap_seq)
        # 依赖创建时点序，覆盖会把既有假设误判为"快照后新建"而整条
        # 剔除出历史报告，R47 反例 hyp-cc7eccad 消失/指纹漂移即此路径）；
        # 状态回退判定改由 (updated_at, updated_seq) 承载
        ts = now_iso()
        fields = {"status": status, "updated_at": ts,
                  "updated_seq": self.store.next_seq(self.case_id, ts)}
        if supporting_ids is not None:
            fields["supporting_ids"] = json.dumps(supporting_ids, ensure_ascii=False)
        if opposing_ids is not None:
            fields["opposing_ids"] = json.dumps(opposing_ids, ensure_ascii=False)
        self.store.update_row("hypotheses", "hypothesis_id", hypothesis_id, **fields)
        self.store.audit(self.case_id, "hypothesis.updated", run_id=self.run_id,
                         task_id=self.task_id, payload={
                             # G11/R4：周期归集依据（本周期核验了哪些假设）
                             "hypothesisId": hypothesis_id, "status": status,
                             "cycleId": self.cycle_id,
                         })
        return True

    def list_hypotheses(self, status: str = None) -> List[Dict[str, Any]]:
        where = "AND status=?" if status else ""
        params = (self.case_id, status) if status else (self.case_id,)
        return self.store.query(
            f"SELECT * FROM hypotheses WHERE case_id=? {where} ORDER BY created_at",
            params)

    # ------------------------------------------------ plan
    def save_plan(self, title: str, items: List[Dict[str, Any]]) -> str:
        # 周期内幂等（G02/R3）：同周期同标题计划不重复保存
        dup = self.store.query_one(
            "SELECT plan_id FROM investigation_plans"
            " WHERE case_id=? AND cycle_id=? AND title=?",
            (self.case_id, self.cycle_id, title))
        if dup:
            return dup["plan_id"]
        pid = new_id("plan")
        self.store.insert("investigation_plans", {
            "plan_id": pid, "case_id": self.case_id, "cycle_id": self.cycle_id,
            "title": title, "items": json.dumps(items, ensure_ascii=False),
            "status": "active", "created_at": now_iso(),
        })
        self.store.audit(self.case_id, "plan.saved", run_id=self.run_id,
                         task_id=self.task_id, payload={
                             "planId": pid, "title": title, "items": items,
                             "cycleId": self.cycle_id,
                         })
        return pid

    # ------------------------------------------------ tool trace
    def trace_tool(self, tool: str, args: Dict[str, Any], result_summary: str,
                   status: str = "ok") -> str:
        # R18/B2：已取消 → 后续所有工具短路抛出（Skill 副作用不执行、
        # 证据不入链）。TaskCancelled 经 LocalFunction → AbilityManager
        # 转为该工具的错误 ToolMessage，模型收到工具失败后不再推进
        # 新的实质采集；_run_real 收口落版前还有最终控制复核。
        if self.cancelled:
            raise _TaskCancelled()
        tid = new_id("tt")
        payload = {"tool": tool, "args": args, "status": status,
                   "resultSummary": result_summary, "cycleId": self.cycle_id}
        self.store.audit(self.case_id, "tool.trace", run_id=self.run_id,
                         task_id=self.task_id, payload=payload)
        # 工具轨迹桥到任务事件流（AG-UI SSE 消费）。
        # demo 走 SDK 后工具在 DeepAgent 内部执行（LocalFunction 路径），
        # 同样经此桥实时发 tool_call/tool_result 事件。
        # R18/B2：TaskCancelled 是控制信号不是桥故障——重新抛出，
        # 不再吞掉（原 except Exception: pass 使真实 Skill 路径取消失效）。
        if self.on_tool_event:
            try:
                self.on_tool_event(tool, args, status)
            except _TaskCancelled:
                self.cancelled = True
                raise
            except Exception:
                logger.debug("工具轨迹事件桥接失败，忽略该次回调", exc_info=True)
                pass
        return tid

    # ------------------------------------------------ verification / finding
    def add_finding(self, conclusion: str, hypothesis_id: str = None,
                    evidence_ids: List[str] = None) -> str:
        # 周期内幂等（G02/R3）：同结论发现不重复记录
        dup = self.store.query_one(
            "SELECT finding_id FROM findings"
            " WHERE case_id=? AND cycle_id=? AND conclusion=?",
            (self.case_id, self.cycle_id, conclusion))
        if dup:
            return dup["finding_id"]
        fid = new_id("fd")
        f_ts = now_iso()  # R45：发现取号
        self.store.insert("findings", {
            "finding_id": fid, "case_id": self.case_id, "cycle_id": self.cycle_id,
            "hypothesis_id": hypothesis_id, "conclusion": conclusion,
            "evidence_ids": json.dumps(evidence_ids or [], ensure_ascii=False),
            "created_at": f_ts,
            "seq": self.store.next_seq(self.case_id, f_ts),
        })
        self.store.audit(self.case_id, "finding.recorded", run_id=self.run_id,
                         task_id=self.task_id, payload={
                             "findingId": fid, "hypothesisId": hypothesis_id,
                             "conclusion": conclusion, "evidenceIds": evidence_ids or [],
                             "cycleId": self.cycle_id,
                         })
        return fid

    # ------------------------------------------------ version
    def land_version(self, reason: str, risk_level: str, summary: str,
                     factors: List[Dict[str, Any]], open_items: List[str] = None,
                     agent_recommendation: str = None) -> int:
        # 周期防重（G02/R3）：本周期已落版（续跑重复 post / real 重入收口）
        # 直接返回既有版本，不重复写快照/因子/审计
        cyc = self.store.query_one(
            "SELECT produced_version FROM investigation_cycles WHERE cycle_id=?",
            (self.cycle_id,))
        if cyc and cyc["produced_version"]:
            return cyc["produced_version"]
        case = self.store.get_case(self.case_id)
        state_json = {
            "summary": summary,
            "openItems": open_items or [],
            "cycleId": self.cycle_id,
            "factors": factors,
            # 固化落版时点阶段（G14/R3）：版本基准报告的阶段投影，
            # 不回读 case 表当前值
            "caseStage": case["stage"] if case else "",
        }
        if agent_recommendation is not None:
            # 固化到版本快照（G14/R19）：版本基准报告读取历史建议，
            # 不回读 case 表当前值
            state_json["agentRecommendation"] = agent_recommendation
        version = self.store.land_version(
            self.case_id, reason, risk_level, state_json, factors)
        if agent_recommendation is not None:
            self.store.update_case(self.case_id,
                                   agent_recommendation=agent_recommendation)
        # 关联周期产出
        # G11/R3：周期小结=落版摘要，周期面板八段轨迹的收口段
        self.store.update_row("investigation_cycles", "cycle_id", self.cycle_id,
                              produced_version=version, status="closed",
                              finished_at=now_iso(),
                              summary=(summary or "")[:300])
        self.store.audit(self.case_id, "version.landed", run_id=self.run_id,
                         task_id=self.task_id, version_id=version, payload={
                             "version": version, "reason": reason,
                             "riskLevel": risk_level, "cycleId": self.cycle_id,
                             "factorCount": len(factors),
                         })
        return version


# ------------------------------------------------ 候选校验（FEAT-09/r4 §26.3.4）

def validate_evidence_refs(ctx: CaseContext, evidence_ids: Optional[List[str]],
                           kind: str, summary: str) -> Tuple[List[str], List[str]]:
    """候选证据引用校验（r4 §26.3.4）：只保留本案 active 证据。

    同空间同案校验由 ctx.case_id 天然限定（查询 WHERE case_id=?，跨案/串
    空间 evidence_id 不存在即剔除）。失效（非 active）引用同样剔除。
    剔除留痕：audit candidate.rejected（含 kind/原因/被剔除 id）。

    返回 (有效引用列表, 剔除原因列表)；全无效时列表为空、原因非空。
    """
    valid: List[str] = []
    invalid: List[str] = []
    for eid in (evidence_ids or []):
        if not isinstance(eid, str) or not eid:
            invalid.append(str(eid))
            continue
        row = ctx.store.query_one(
            "SELECT evidence_id FROM evidence"
            " WHERE evidence_id=? AND case_id=? AND status='active'",
            (eid, ctx.case_id))
        (valid if row else invalid).append(eid)
    if invalid:
        ctx.store.audit(ctx.case_id, "candidate.rejected", run_id=ctx.run_id,
                        task_id=ctx.task_id, payload={
                            "cycleId": ctx.cycle_id, "kind": kind,
                            "reason": "invalid_evidence_refs",
                            "summary": (summary or "")[:120],
                            "rejectedRefs": invalid,
                        })
    return valid, [f"evidence {i} 不属于本案或已失效" for i in invalid]


def resolve_hypothesis_ref(ctx: CaseContext, statement: Optional[str],
                           require_pending: bool = False,
                           hypothesis_id: Optional[str] = None
                           ) -> Tuple[Optional[str], Optional[str]]:
    """假设引用解析（r4 §26.3.4）：按同案已有假设 statement 精确匹配。

    - 未提供 statement / 案中无匹配假设 → (None, 缺口说明)，调用方不得
      伪造关联（record_finding 留空 hypothesis_id）。
    - require_pending=True（定向核验结论提交）：目标必须 pending——
      已结论（verified/falsified）假设不重复改写（与 demo
      _targeted_hypothesis_targets 同语义），返回 (None, 原因)。
    - R50 §6.3：显式 hypothesis_id 优先（原假设ID是核验对象权威标识），
      模型改写 statement 不再导致目标解析失败；仅当 ID 缺省或本案不存在
      该 ID 时回退原文精确匹配（不改变既有调用者行为）。
    """
    hid = (hypothesis_id or "").strip() if isinstance(hypothesis_id, str) \
        else (str(hypothesis_id) if hypothesis_id else "")
    if hid:
        row = ctx.store.query_one(
            "SELECT hypothesis_id, status FROM hypotheses"
            " WHERE case_id=? AND hypothesis_id=?",
            (ctx.case_id, hid))
        if row:
            if require_pending and row["status"] != "pending":
                return None, (f"假设 {row['hypothesis_id']} 已为 "
                              f"{row['status']}，不重复改写")
            return row["hypothesis_id"], None
    if not statement:
        return None, "未提供假设陈述"
    row = ctx.store.query_one(
        "SELECT hypothesis_id, status FROM hypotheses"
        " WHERE case_id=? AND statement=? ORDER BY created_at LIMIT 1",
        (ctx.case_id, statement))
    if not row:
        return None, f"本案不存在假设：{statement[:80]}"
    if require_pending and row["status"] != "pending":
        return None, (f"假设 {row['hypothesis_id']} 已为 {row['status']}，"
                      "不重复改写")
    return row["hypothesis_id"], None


# ------------------------------------------------ 诉讼事件身份匹配（G04/G05/S31）

# 案号形如 (2026)粤0305民初1234号 / （2026）鄂0105民初887号
_CASE_NO_RE = re.compile(
    r"[（(]\s*20\d{2}\s*[）)]\s*[\u4e00-\u9fa5A-Za-z0-9]{0,14}?\s*(?:民初|执|初|终|监|保|破)?\s*\d{2,6}\s*号")
_FILING_DATE_RE = re.compile(r"(20\d{2})[-/年](\d{1,2})[-/月](\d{1,2})")


def normalize_case_no(raw: str) -> str:
    """案号归一化：去空白、全角括号转半角，便于与司法登记精确比对。"""
    if not raw:
        return ""
    return (raw.replace("（", "(").replace("）", ")")
            .replace(" ", "").replace("\u3000", "").strip())


def extract_case_no(text: Optional[str]) -> Optional[str]:
    """从事件叙述中提取第一个案号；无案号返回 None。"""
    if not text:
        return None
    m = _CASE_NO_RE.search(text)
    return normalize_case_no(m.group(0)) if m else None


def extract_filing_date(text: Optional[str]) -> Optional[str]:
    """从事件叙述中提取立案日期（优先"立案"附近的日期），归一为 YYYY-MM-DD。"""
    if not text:
        return None
    best = None
    for m in _FILING_DATE_RE.finditer(text):
        y, mo, d = m.group(1), int(m.group(2)), int(m.group(3))
        if not (1 <= mo <= 12 and 1 <= d <= 31):
            continue
        iso = f"{y}-{mo:02d}-{d:02d}"
        if best is None:
            best = iso
        # "立案"出现在日期前方 12 字符内视为立案日期，优先返回
        prefix = text[max(0, m.start() - 12):m.start()]
        if "立案" in prefix or "受理" in prefix:
            return iso
    return best


# 金额提取（元）："标的 100 万元" → 1_000_000；"1,850 万" → 18_500_000
_AMOUNT_WAN_RE = re.compile(r"(\d+(?:,\d{3})*(?:\.\d+)?)\s*万(?:元)?")
_AMOUNT_YUAN_RE = re.compile(r"(\d{4,}(?:,\d{3})*)\s*元")


def extract_amount_yuan(text: Optional[str]) -> Optional[int]:
    """从叙述文本提取金额（元）。运行时核实与评测断言共用同一口径。"""
    if not text:
        return None
    m = _AMOUNT_WAN_RE.search(text)
    if m:
        return int(float(m.group(1).replace(",", "")) * 10000)
    m = _AMOUNT_YUAN_RE.search(text)
    if m:
        return int(m.group(1).replace(",", ""))
    return None


# ------------------------------------------------ 金额保真门（R41/AMOUNT-EVIDENCE-CONSISTENCY）
#
# R41 §5.2 冻结样本：真实模型把 related_party 工具返回的东莞鑫华关联
# 往来 61,000,000 元（6,100 万）缩写成 6,100,000 元（610 万）级，并
# 传播到假设命题/Finding"已核实事实"/V1 因子理由/memory_save 沉淀文本
# 四个持久出口。本层提供确定性检测：候选文本货币表述 vs 候选引用证据
# 的数值锚点池——量级缩小（×10/×100 且原值不在池中）判失配。
#
# 合法对照（R41 §5.2.3 明示，不得误伤）：
# - 单位等价：61,000,000 元＝6,100 万元＝0.61 亿元＝6,100 万 → 等价
#   命中，通过；
# - 池空/无数值锚点：不判定（缺证不等错值；确属不同字段/期间/对象的
#   6,100,000 不得机械替换）；
# - 非幂次倍数（×2/×5 等）：不判定（可能确属另一笔独立金额）。

# 货币表述模式：数值 + 单位（含"X 级"后缀，R41 反例"6,100,000元级"）
_MONEY_RE = re.compile(
    r"(\d{1,4}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)"
    r"\s*(亿元|万元|元|亿|万)(级)?")
# 池数值过滤区间：太小的值（比率/天数/年份/份数）不做锚点，太大防溢出
_POOL_MIN, _POOL_MAX = 1000, 10**12
# 量级失配倍数（幂次缩写特征）：仅 10/100
_SCALE_FACTORS = (10, 100)


def extract_money_expressions(text: Optional[str]
                              ) -> List[Tuple[float, str, str]]:
    """提取文本中全部货币表述（R41 金额保真门第一步）。

    返回 [(原值元, 匹配短语, 单位)]；不解析比率/百分比/天数（无单位
    裸数字不匹配）。"6,100,000元级" → (6100000.0, "6,100,000元级", "元")。
    """
    if not text:
        return []
    out: List[Tuple[float, str, str]] = []
    for m in _MONEY_RE.finditer(text):
        num = float(m.group(1).replace(",", ""))
        unit = m.group(2)
        yuan = num * (100000000 if unit in ("亿元", "亿")
                      else (10000 if unit in ("万元", "万") else 1))
        out.append((yuan, m.group(0), unit))
    return out


def evidence_amount_pool(ctx: "CaseContext",
                         evidence_ids: Optional[List[str]]) -> List[float]:
    """从证据 content（JSON）提取数值锚点池（元，R41 金额保真门第二步）。

    递归收集 dict/list 中 int/float 数值（含 related_transactions[].amount
    等嵌套结构），过滤 [_POOL_MIN, _POOL_MAX) 区间（排除比率/天数/年份/
    份数）。工具原值是权威：61,000,000 在池中，6,100,000 不在。
    evidence_ids 为 None/空 → 返回空池（调用方不判定，缺证不等错值）。
    """
    pool: List[float] = []

    def _walk(node: Any) -> None:
        if isinstance(node, bool):
            return
        if isinstance(node, (int, float)):
            v = float(node)
            if _POOL_MIN <= v < _POOL_MAX:
                pool.append(v)
            return
        if isinstance(node, dict):
            for k, v in node.items():
                # 排除明确非金额语义的键（年份/天数/比率类）
                if k in ("year", "days", "share", "ratio", "rate",
                         "monthCount", "score", "percent", "pct"):
                    continue
                _walk(v)
        elif isinstance(node, list):
            for v in node:
                _walk(v)

    for eid in (evidence_ids or []):
        if not isinstance(eid, str) or not eid:
            continue
        row = ctx.store.query_one(
            "SELECT content FROM evidence"
            " WHERE evidence_id=? AND case_id=? AND status='active'",
            (eid, ctx.case_id))
        if not row:
            continue
        try:
            data = json.loads(row["content"] or "")
        except Exception:  # noqa: BLE001
            continue
        _walk(data)
    return pool


def amount_fidelity_gate(text: Optional[str], pool: List[float]
                         ) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    """金额保真门（R41 金额保真门第三步）：候选文本货币表述 vs 证据池。

    返回 (失配列表, 等价命中列表)。失配条件（三条件同时满足）：
    1. 文本货币表述值 v 有池锚点 a 满足 v*10==a 或 v*100==a（量级缩小，
       幂次缩写特征）；
    2. v 自身不在池中（等价转述不算失配）；
    3. v ≥ _POOL_MIN（过滤"6,000元"级小噪声值与池内小锚点的巧合倍数）。

    池空 → ([], [])（不判定）。失配条目含 textValue/poolValue/phrase
    供审计留痕与模型修正重提。
    """
    mismatches: List[Dict[str, Any]] = []
    equivalents: List[Dict[str, Any]] = []
    if not text or not pool:
        return mismatches, equivalents
    pool_set = set(pool)
    for yuan, phrase, unit in extract_money_expressions(text):
        if yuan < _POOL_MIN:
            continue
        if yuan in pool_set:
            equivalents.append(
                {"textValue": yuan, "poolValue": yuan, "phrase": phrase})
            continue
        hit = next((a for a in pool
                    if any(yuan * f == a for f in _SCALE_FACTORS)), None)
        if hit is not None:
            mismatches.append({
                "textValue": yuan, "poolValue": hit, "phrase": phrase,
                "scale": round(hit / yuan) if yuan else None})
        else:
            # 池外独立金额（不同字段/期间/对象）——不判定（R41 §5.2.3）
            continue
    return mismatches, equivalents


def amount_gate_semantic_bound(
        ctx: "CaseContext", text: Optional[str],
        cand_evidence_ids: Optional[List[str]]
) -> List[Dict[str, Any]]:
    """R42 缺口 A：来源关联金额判定（候选引用池优先两段判定）。

    返回失配列表（空 = 通过/不判定/池空）。判定顺序：

    1. **候选引用池优先**（引用证据非空）：候选文本金额 v 与
       候选引用证据数值锚点比对——v 在引用池（等价）→ 通过；
       v×10/v×100 命中引用池且 v 不在 → 量级缩小失配（拒绝）。
       引用池无该值的任何锚点关系（既不等价也无幂次倍数）→ 落入
       宽松路径（候选引用证据未覆盖该金额，可能是合法另一字段）。
    2. **宽松路径**：并周期全量 active 证据池再判（R41 原行为）：
       等价 → 通过；×10/×100 → 拒绝；无关系 → 不判定。

    R42 反例：引用池（关联往来证据）含 61,000,000，候选写
    6,100,000 → 第一段即失配（6,100,000×10=61,000,000 命中引用池），
    周期池恰好存在的独立 6,100,000 银行余额不再掩蔽。
    合法双字段：候选同写 61,000,000（引用池等价通过）与
    6,100,000（引用池无关系 → 宽松路径周期池等价命中通过）。
    **锚点复述豁免**：错值缩写的特征是锚点值（61,000,000）不出现在
    候选文本中（只写了缩小后的 6,100,000）；合法双字段/复合表述的
    特征是锚点值**同时被正确复述**（两个数值都在文本里）。因此第一段
    判定前若锚点已等价出现在候选文本 → 该缩写关系视为"独立字段
    恰为锚点值缩写量级的巧合"，转宽松路径周期池判定（周期池等价
    命中 → 通过，与 R41 原行为一致）。
    候选未引用证据（ids 空）→ 直接走宽松路径（池空不判定语义
    与 R41 一致）。fail-safe：异常返回空列表放行。
    """
    try:
        refs = [e for e in (cand_evidence_ids or [])
                if isinstance(e, str) and e]
        all_vals = extract_money_expressions(text)
        if not all_vals:
            return []
        ref_pool = evidence_amount_pool(ctx, refs)
        rows = ctx.store.query(
            "SELECT evidence_id FROM evidence"
            " WHERE case_id=? AND cycle_id=? AND status='active'",
            (ctx.case_id, ctx.cycle_id))
        cycle_pool = evidence_amount_pool(
            ctx, [r["evidence_id"] for r in rows])
        merged_pool = list(ref_pool) + list(cycle_pool)
        mismatches: List[Dict[str, Any]] = []
        # 候选文本等价复述过的锚点集合（豁免池）：这些值在文本中有
        # 正确量级表述，其缩写量级命中不再直接判失配
        text_vals = {yuan for yuan, _p, _u in all_vals if yuan >= _POOL_MIN}
        # 第一段：逐个候选金额先对引用池判定
        deferred: List[Tuple[float, str, str]] = []
        ref_set = set(ref_pool)
        for yuan, phrase, unit in all_vals:
            if yuan < _POOL_MIN:
                continue
            if yuan in ref_set:
                continue  # 引用池等价通过
            hit = next((a for a in ref_pool
                        if any(yuan * f == a for f in _SCALE_FACTORS)), None)
            if hit is not None:
                if hit in text_vals:
                    # 锚点已等价复述（合法双字段/复合表述）→ 豁免，
                    # 交宽松路径周期池终判（等价命中通过）
                    deferred.append((yuan, phrase, unit))
                else:
                    mismatches.append({
                        "textValue": yuan, "poolValue": hit, "phrase": phrase,
                        "scale": round(hit / yuan) if yuan else None,
                        "poolScope": "candidate_refs"})
                continue
            deferred.append((yuan, phrase, unit))  # 引用池无关系 → 宽松
        # 宽松路径：延迟金额对"引用池∪周期池"判定（等价 R41 原行为）
        merged_set = set(merged_pool)
        for yuan, phrase, _unit in deferred:
            if yuan in merged_set:
                continue
            hit = next((a for a in merged_pool
                        if any(yuan * f == a for f in _SCALE_FACTORS)), None)
            if hit is not None:
                mismatches.append({
                    "textValue": yuan, "poolValue": hit, "phrase": phrase,
                    "scale": round(hit / yuan) if yuan else None,
                    "poolScope": "cycle_union"})
        return mismatches
    except Exception:  # noqa: BLE001
        return []


# R43/AMOUNT-EVIDENCE-CONSISTENCY 记忆出口：金额短语→字段语义词表。
# 记忆保存/召回文本没有候选引用 evidenceIds，不能复用 R42 候选引用
# 池优先路径；改为短语前后窗口语义词绑定"带字段键路径的锚点子池"。
# 词表有限（往来类/余额类两类），只覆盖原缺陷反例场景，不做通用
# 金融语义引擎（R43 §4.2/§6 冻结边界）。
_MEM_FIELD_RELATION_WORDS = (
    "往来", "关联", "交易", "占用", "转账", "划转", "进出", "related",
)
_MEM_FIELD_BALANCE_WORDS = (
    "余额", "结余", "存款", "balance",
)
# 窗口半径：短语前后各取的字符数（中文短句内字段语义就近）
_MEM_FIELD_WINDOW = 12
# 往来类字段键匹配（related_transactions[].amount → "amount" 等末段键
# 含往来语义；related_party_transfer/total_related_outflow → 含 related）
_MEM_FIELD_KEY_RELATION = ("related", "amount", "flow", "transfer")
_MEM_FIELD_KEY_BALANCE = ("balance", "deposit")


def _memory_field_anchor_pool(node: Any, key: str,
                               out: List[Tuple[float, str]]
                               ) -> None:
    """evidence_amount_pool_ex 的递归 walk：收集 (数值, 键路径末段名)。

    数值过滤区间与键排除集合与 evidence_amount_pool 完全一致（口径
    单点对齐；R41 既有函数零改动）。
    """
    if isinstance(node, bool):
        return
    if isinstance(node, (int, float)):
        v = float(node)
        if _POOL_MIN <= v < _POOL_MAX:
            out.append((v, key))
        return
    if isinstance(node, dict):
        for k, v in node.items():
            if k in ("year", "days", "share", "ratio", "rate",
                     "monthCount", "score", "percent", "pct"):
                continue
            _memory_field_anchor_pool(v, k, out)
    elif isinstance(node, list):
        for v in node:
            _memory_field_anchor_pool(v, key, out)


def evidence_amount_pool_ex(ctx: "CaseContext",
                            evidence_ids: Optional[List[str]]
                            ) -> List[Tuple[float, str]]:
    """从证据 content（JSON）提取 (数值锚点, 字段键路径末段名) 列表。

    R43 记忆消费者收口用：与 evidence_amount_pool 同一过滤口径（数值
    区间 + 键排除），额外保留每个锚点的字段键路径末段名（如
    related_transactions[].amount → "amount"；cash_balance_end →
    "cash_balance_end"），供字段语义绑定判定构造往来/余额子池。
    evidence_ids 为 None/空 → 返回空列表。R41 既有
    evidence_amount_pool 签名与行为零改动。
    """
    out: List[Tuple[float, str]] = []

    for eid in (evidence_ids or []):
        if not isinstance(eid, str) or not eid:
            continue
        row = ctx.store.query_one(
            "SELECT content FROM evidence"
            " WHERE evidence_id=? AND case_id=? AND status='active'",
            (eid, ctx.case_id))
        if not row:
            continue
        try:
            data = json.loads(row["content"] or "")
        except Exception:  # noqa: BLE001
            continue
        _memory_field_anchor_pool(data, "", out)
    return out


def amount_gate_memory_bound(ctx: "CaseContext",
                             text: Optional[str]
                             ) -> List[Dict[str, Any]]:
    """R43 记忆出口金额保真门：字段语义绑定两段判定。

    返回失配列表（空 = 通过/不判定/池空）。判定顺序：

    1. **字段绑定判定**（记忆文本无候选引用 ids 的替代路径）：对
       文本每个货币表述 v（≥_POOL_MIN），取短语前后 ±12 字符窗口内
       语义词——命中往来类词表（往来/关联/交易/占用/转账/划转/进出）
       → 绑定往来字段子池；命中余额类词表（余额/结余/存款）→ 绑定
       余额字段子池。绑定子池非空时：v 在子池（等价）→ 通过；
       v×10/v×100 命中子池且 v 不在 → **量级缩小失配（poolScope=
       field_bound）**；子池无关系 → 宽松路径。
       **锚点复述豁免**（与 R42 amount_gate_semantic_bound 同款）：
       失配候选的锚点值同时等价出现在文本其他表述中 → 转宽松路径
       （合法双字段"关联 6100 万 + 余额 610 万并存"照常通过）。
    2. **宽松路径**（未绑定/子池无关系的金额）：对全案全周期 active
       证据池判定（R41 原行为等价）：等价通过 / ×10×100 拒 / 无关系
       不判定。

    R43 反例翻正：文本"6,100,000 元级往来款"——短语窗口含"往来"→
    绑定往来子池（6100 万在池）；6,100,000×10=61,000,000 命中往来
    子池且自身不在（独立余额 610 万在 balance 子池，不参与往来子池
    判定）→ 失配。poolScope=field_bound。fail-safe：异常返回空列表
    放行（记忆校验层故障不挡死合法沉淀/召回）。
    """
    try:
        if not text:
            return []
        all_vals = extract_money_expressions(text)
        if not all_vals:
            return []
        rows = ctx.store.query(
            "SELECT evidence_id FROM evidence"
            " WHERE case_id=? AND status='active'",
            (ctx.case_id,))
        anchors = evidence_amount_pool_ex(
            ctx, [r["evidence_id"] for r in rows])
        if not anchors:
            return []
        all_pool = [a for a, _k in anchors]
        relation_pool = [
            a for a, k in anchors
            if any(w in k.lower() for w in _MEM_FIELD_KEY_RELATION)]
        balance_pool = [
            a for a, k in anchors
            if any(w in k.lower() for w in _MEM_FIELD_KEY_BALANCE)]
        # 候选文本等价复述过的锚点集合（豁免池，与 R42 同款语义）
        text_vals = {yuan for yuan, _p, _u in all_vals if yuan >= _POOL_MIN}
        # 短语窗口语义词 → 绑定子池
        bound_pools: Dict[float, List[float]] = {}
        for yuan, phrase, _unit in all_vals:
            if yuan < _POOL_MIN:
                continue
            window = text[max(0, text.find(phrase) - _MEM_FIELD_WINDOW):
                          text.find(phrase) + len(phrase)
                          + _MEM_FIELD_WINDOW]
            if any(w in window for w in _MEM_FIELD_RELATION_WORDS):
                bound_pools[yuan] = relation_pool
            elif any(w in window for w in _MEM_FIELD_BALANCE_WORDS):
                bound_pools[yuan] = balance_pool
        mismatches: List[Dict[str, Any]] = []
        deferred: List[Tuple[float, str]] = []
        # 第一段：绑定子池判定
        for yuan, phrase, _unit in all_vals:
            if yuan < _POOL_MIN:
                continue
            pool = bound_pools.get(yuan)
            if not pool:
                deferred.append((yuan, phrase))
                continue
            pool_set = set(pool)
            if yuan in pool_set:
                continue  # 绑定子池等价通过
            hit = next((a for a in pool
                        if any(yuan * f == a for f in _SCALE_FACTORS)),
                       None)
            if hit is not None:
                if hit in text_vals:
                    # 锚点已等价复述（合法双字段/复合表述）→ 豁免，
                    # 交宽松路径全案池终判
                    deferred.append((yuan, phrase))
                else:
                    mismatches.append({
                        "textValue": yuan, "poolValue": hit,
                        "phrase": phrase,
                        "scale": round(hit / yuan) if yuan else None,
                        "poolScope": "field_bound"})
                continue
            deferred.append((yuan, phrase))  # 子池无关系 → 宽松
        # 宽松路径：未判定金额对全案池判定（等价 R41 原行为）
        all_set = set(all_pool)
        for yuan, phrase in deferred:
            if yuan in all_set:
                continue
            hit = next((a for a in all_pool
                        if any(yuan * f == a for f in _SCALE_FACTORS)),
                       None)
            if hit is not None:
                mismatches.append({
                    "textValue": yuan, "poolValue": hit, "phrase": phrase,
                    "scale": round(hit / yuan) if yuan else None,
                    "poolScope": "case_pool"})
        return mismatches
    except Exception:  # noqa: BLE001
        return []


# ------------------------------------------------ R53/Q1 申报口径增速一致性门
# 反例（LA-20261030-R53 Q1）：同一 Finding 先写“申报口径增幅+6.45%显著低于
# 报表增幅”，同段又写“2024年申报销售额未返回、无法计算申报口径自身增速”。
# 6.45% 实为 vat_declared_* 字段（增值税命名口径）变动率，不是申报销售
# 收入增速。工具层已显式给出 fieldGlossary/metrics（可计算性与原因）；
# 本门在输出层兜底：无上期同口径申报收入时，不得报告申报收入增速。
_DECLARED_GROWTH_RE = re.compile(
    r"申报([^。；\n]{0,10}?)(?:增幅|增速|同比增长|增长|同比)"
    r"([^0-9+\-＋－]{0,6})([+\-＋－]?\d+(?:\.\d+)?)\s*[%％]")
_DECLARED_TAX_HINTS = ("税",)
_DECLARED_REVENUE_HINTS = ("收入", "销售", "营收")
# 增速词与百分比之间的否定/不可计算标记：属“不可计算/未取得”说明，
# 不是增速主张（如“申报收入自身增速无法计算，6.45%为增值税字段变动”）
_DECLARED_NEGATION = ("无法计算", "不可计算", "未能计算", "无法确定",
                      "不可得", "未取得", "未返回", "未知")
_DECLARED_PREV_KEYS = ("declared_revenue_prev", "declared_revenue_2024",
                       "prior_declared_revenue", "previousDeclaredRevenue")


def declared_growth_claims(text: Optional[str]) -> List[Dict[str, Any]]:
    """提取“申报口径/申报收入 + 增速 + X%”表述（R53/Q1 门第一步）。

    返回 [{"segment": 命中窗口, "percent": 原百分比字符串}]。显式
    “增值税申报税额/应纳/缴纳”类限定不算收入增速（字段口径不同）；
    增速词后紧跟“无法计算/未取得”等否定标记时也不作为增速主张。
    """
    if not text:
        return []
    hits: List[Dict[str, Any]] = []
    for seg in re.split(r"[。；\n]", text):
        if "申报" not in seg:
            continue
        for m in _DECLARED_GROWTH_RE.finditer(seg):
            mid = m.group(1) or ""
            gap = m.group(2) or ""
            if any(n in gap for n in _DECLARED_NEGATION):
                continue
            if any(h in mid for h in _DECLARED_TAX_HINTS) and not any(
                    h in mid for h in _DECLARED_REVENUE_HINTS):
                continue
            # 反馈给模型的窗口须包含触发词（仅取分句前缀会丢掉百分比）
            start = max(0, m.start() - 40)
            hits.append({"segment": seg[start:m.end() + 20].strip(),
                         "percent": m.group(3)})
    return hits


def _prior_declared_revenue_available(ctx: "CaseContext",
                                      evidence_ids: Optional[List[str]]
                                      ) -> bool:
    """证据中是否存在上期同口径申报销售收入（或工具已标增速可算）。"""
    ids = [e for e in (evidence_ids or []) if isinstance(e, str) and e]
    if not ids:
        rows = ctx.store.query(
            "SELECT evidence_id FROM evidence"
            " WHERE case_id=? AND status='active'", (ctx.case_id,))
        ids = [r["evidence_id"] for r in rows]
    for eid in ids:
        row = ctx.store.query_one(
            "SELECT content FROM evidence"
            " WHERE evidence_id=? AND case_id=? AND status='active'",
            (eid, ctx.case_id))
        if not row:
            continue
        try:
            data = json.loads(row["content"] or "")
        except Exception:  # noqa: BLE001
            continue
        if not isinstance(data, dict):
            continue
        for key in _DECLARED_PREV_KEYS:
            val = data.get(key)
            if (isinstance(val, (int, float)) and not isinstance(val, bool)
                    and val > 0):
                return True
        metrics = data.get("metrics")
        growth = (metrics or {}).get("declaredRevenueGrowth") \
            if isinstance(metrics, dict) else None
        if isinstance(growth, dict) and growth.get("computable") is True:
            return True
    return False


def declared_revenue_growth_gate(
        ctx: "CaseContext", text: Optional[str],
        evidence_ids: Optional[List[str]]
) -> Optional[Dict[str, Any]]:
    """R53/Q1 门：无上期同口径申报收入时拒绝“申报收入增速”表述。

    返回 None（通过/无相关表述）或 {"reason", "claims"}（拒绝）。
    仅当文本确有申报口径收入增速百分比时才判定；有上期同口径数或工具
    已标 computable=true 时放行（增长可算，表述可由证据支持）。
    """
    claims = declared_growth_claims(text)
    if not claims:
        return None
    if _prior_declared_revenue_available(ctx, evidence_ids):
        return None
    return {
        "reason": "缺少上期（2024年）同口径申报销售收入，不能报告申报口径"
                  "收入增速；只可报告本期申报销售收入与报表营业收入的"
                  "差额/差异率；vat_declared_* 字段变动须注明为增值税"
                  "字段口径，不得当作销售收入增速",
        "claims": claims[:3],
    }


# ------------------------------------------------ 监测频率 → 本期到期日（G16/R3）

_ISO_DATE_RE = re.compile(r"\d{4}-\d{2}-\d{2}")


def _add_months(base: date, months: int) -> date:
    """月份加法，月末溢出钳制到目标月最后一天。"""
    y = base.year + (base.month - 1 + months) // 12
    m = (base.month - 1 + months) % 12 + 1
    if m == 12:
        last_day = 31
    else:
        last_day = (date(y, m + 1, 1) - timedelta(days=1)).day
    return date(y, m, min(base.day, last_day))


def monitoring_due_date(frequency: Optional[str],
                        from_date: Optional[date] = None) -> Optional[str]:
    """贷后监测频率文本 → 本期实际到期日（ISO 日期）。

    "每季度末后 15 日内" → 当前季度末 + 15 天；"每季度一次" → 3 个月后；
    "每年一次" → 12 个月后；"每月…" → 1 个月后。已是 ISO 日期的原样
    返回；无法解析返回 None（不虚构到期日）。
    """
    if not frequency:
        return None
    text = frequency.strip()
    if _ISO_DATE_RE.fullmatch(text):
        return text
    base = from_date or date.today()
    if "季度末" in text:
        q_end_month = ((base.month - 1) // 3) * 3 + 3
        quarter_end = _add_months(date(base.year, q_end_month, 1), 1) \
            - timedelta(days=1)
        days = 15
        m = re.search(r"(\d+)\s*日", text)
        if m:
            days = int(m.group(1))
        return (quarter_end + timedelta(days=days)).isoformat()
    if "季度" in text:
        return _add_months(base, 3).isoformat()
    if "年" in text:
        return _add_months(base, 12).isoformat()
    if "月" in text:
        return _add_months(base, 1).isoformat()
    return None


def cycle_trigger_event_id(store: StateStore, case_id: str, cycle_id: str,
                           trigger_event_id: Optional[str] = None) -> Optional[str]:
    """周期来源事件锚点解析（G11/G15/R5 单一口径，投影与评测共用）。

    三级回溯：
    1) investigation_cycles.trigger_event_id（新数据权威写入）；
    2) 历史数据：周期任务反查 external_events.investigation_task_id
       （事件→任务→周期既有链路，R5 验收条件4）；
    3) 同周期外部事件断言证据（source_type='external_event'）按
       type+detail 匹配事件源。
    返回最早 received_at 的事件 ID（不跨案：所有查询限定 case_id）；
    解析不到返回 None（调用方如实呈现缺失，不伪造）。
    """
    cands: List[Dict[str, Any]] = []
    seen: set = set()

    def _add(ev_id: Optional[str]):
        if not ev_id or ev_id in seen:
            return
        row = store.query_one(
            "SELECT event_id, type, detail, received_at FROM external_events"
            " WHERE case_id=? AND event_id=?", (case_id, ev_id))
        if row:
            seen.add(ev_id)
            cands.append(row)

    if trigger_event_id:
        _add(trigger_event_id)
    for t in store.query(
            "SELECT t.task_id FROM tasks t WHERE t.case_id=? AND t.cycle_id=?",
            (case_id, cycle_id)):
        row = store.query_one(
            "SELECT event_id FROM external_events"
            " WHERE case_id=? AND investigation_task_id=?",
            (case_id, t["task_id"]))
        if row:
            _add(row["event_id"])
    if not cands:
        for ev_row in store.query(
                "SELECT content FROM evidence"
                " WHERE case_id=? AND cycle_id=? AND source_type='external_event'",
                (case_id, cycle_id)):
            try:
                data = json.loads(ev_row["content"])
            except Exception:
                logger.debug("解析外部事件证据内容失败，跳过该条", exc_info=True)
                continue
            if not (isinstance(data, dict) and data.get("eventType")):
                continue
            src = store.query_one(
                "SELECT event_id FROM external_events"
                " WHERE case_id=? AND type=? AND detail=?",
                (case_id, data["eventType"], str(data.get("detail") or "")))
            if src:
                _add(src["event_id"])
    if not cands:
        return None
    return min(cands, key=lambda x: x["received_at"])["event_id"]


def lawsuit_origin_cycle_ids(store: StateStore, case_id: str) -> set:
    """诉讼来源周期集合（G15/R5 origin 口径）。

    周期锚点解析到 lawsuit 类型事件（三级回溯同 cycle_trigger_event_id）
    即视为诉讼来源周期，供语义评测把该周期创建的假设纳入必检范围。
    """
    origin: set = set()
    for cyc in store.query(
            "SELECT cycle_id, trigger_event_id FROM investigation_cycles"
            " WHERE case_id=?", (case_id,)):
        ev_id = cycle_trigger_event_id(store, case_id, cyc["cycle_id"],
                                       cyc["trigger_event_id"])
        if not ev_id:
            continue
        ev_row = store.query_one(
            "SELECT type FROM external_events WHERE event_id=?", (ev_id,))
        if ev_row and ev_row["type"] == "lawsuit":
            origin.add(cyc["cycle_id"])
    return origin


def litigation_identity_match(records: List[Dict[str, Any]],
                              amount_yuan: Optional[int],
                              case_no: Optional[str],
                              filing_date: Optional[str]) -> Dict[str, Any]:
    """诉讼事件与司法登记的多字段身份匹配（单一口径，运行时与评测共用）。

    证实（matched）要求金额一致，且事件提供的身份字段（案号/立案日期）
    与登记记录一致；金额相同但案号或日期不一致 → identity_mismatch；
    事件未提供任何身份字段 → insufficient_identity（不能仅凭金额证实）；
    金额不一致 → amount_mismatch。
    返回 {matched, verdict, detail}，detail 给出可读的缺口说明。
    """
    def _rec_amount(r: Dict[str, Any]) -> Optional[int]:
        try:
            v = r.get("amount")
            return int(v) if v is not None else None
        except (TypeError, ValueError):
            return None

    amount_hits = []
    for r in records:
        if amount_yuan is not None and _rec_amount(r) == amount_yuan:
            amount_hits.append(r)
    if not amount_hits:
        others = [f"{r.get('caseNo', '?')}（{_rec_amount(r)} 元）" for r in records]
        detail = ("司法登记未检索到与事件金额一致的记录"
                  + (f"；登记在案：{'、'.join(others)}" if others else ""))
        return {"matched": False, "verdict": "amount_mismatch", "detail": detail}

    if case_no:
        norm_want = normalize_case_no(case_no)
        same_no = [r for r in amount_hits
                   if normalize_case_no(str(r.get("caseNo") or "")) == norm_want]
        if not same_no:
            reg = "、".join(str(r.get("caseNo") or "?") for r in amount_hits)
            detail = (f"事件案号 {case_no} 与司法登记案号（{reg}）不一致，"
                      "虽金额相同，不能认定为同一案件")
            if filing_date:
                reg_dates = "、".join(str(r.get("filingDate") or "?") for r in amount_hits)
                detail += f"；事件立案日期 {filing_date}，登记立案日期 {reg_dates}"
            return {"matched": False, "verdict": "identity_mismatch", "detail": detail}
        if filing_date and not any(str(r.get("filingDate") or "") == filing_date
                                   for r in same_no):
            reg_dates = "、".join(str(r.get("filingDate") or "?") for r in same_no)
            return {"matched": False, "verdict": "identity_mismatch",
                    "detail": (f"案号一致但事件立案日期 {filing_date} 与登记立案日期"
                               f"（{reg_dates}）不一致，不能认定为同一案件")}
        return {"matched": True, "verdict": "matched",
                "detail": f"案号与金额均与司法登记一致（{same_no[0].get('caseNo')}）"}

    if filing_date:
        same_date = [r for r in amount_hits
                     if str(r.get("filingDate") or "") == filing_date]
        if not same_date:
            reg_dates = "、".join(str(r.get("filingDate") or "?") for r in amount_hits)
            return {"matched": False, "verdict": "identity_mismatch",
                    "detail": (f"事件立案日期 {filing_date} 与司法登记立案日期"
                               f"（{reg_dates}）不一致，且事件未提供案号，"
                               "不能认定为同一案件")}
        return {"matched": True, "verdict": "matched",
                "detail": f"立案日期与金额均与司法登记一致（{same_date[0].get('caseNo')}）"}

    reg = "、".join(str(r.get("caseNo") or "?") for r in amount_hits)
    return {"matched": False, "verdict": "insufficient_identity",
            "detail": (f"事件未提供案号/立案日期，司法登记存在同金额记录（{reg}），"
                       "但仅凭金额一致不能确认是否同一案件，按审慎原则维持待核实")}
