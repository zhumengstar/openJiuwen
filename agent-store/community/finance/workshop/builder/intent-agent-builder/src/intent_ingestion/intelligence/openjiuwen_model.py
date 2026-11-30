"""openJiuwen Model implementations for the two semantic-analysis stages."""

from __future__ import annotations

import json
from collections import deque
from collections.abc import Sequence
from datetime import UTC, datetime
from itertools import combinations, combinations_with_replacement
from typing import Any
from uuid import uuid4

from openjiuwen.core.foundation.llm import JsonOutputParser, Model

from ..feedback import FindingFeedback
from ..models import IntentRecord
from ..revision import (
    CatalogChange,
    CatalogRevisionProposal,
    apply_catalog_revision,
)
from ..validation import StructureCheckResult
from ..validation.semantic.models import (
    CoverageSummary,
    SemanticCandidate,
    SemanticFinding,
)

_CONFLICT_TYPES = {
    "synonym_or_duplicate",
    "description_boundary_overlap",
    "layer_or_dimension_mismatch",
}
_STATUSES = {"conflict", "not_conflict", "needs_review"}
_MODEL_OUTPUT_ATTEMPTS = 2


class OpenJiuwenCandidateDiscoverer:
    """Use one configured openJiuwen Model to find broad conflict candidates."""

    def __init__(
        self,
        model: Model,
        *,
        max_candidates: int = 60,
        batch_size: int = 80,
        max_candidates_per_batch: int = 12,
    ) -> None:
        if max_candidates < 1:
            raise ValueError("max_candidates must be positive")
        if batch_size < 2:
            raise ValueError("batch_size must be at least two")
        if max_candidates_per_batch < 1:
            raise ValueError("max_candidates_per_batch must be positive")
        self._model = model
        self._max_candidates = max_candidates
        self._batch_size = batch_size
        self._max_candidates_per_batch = max_candidates_per_batch

    async def discover(
        self,
        intents: Sequence[IntentRecord],
        structure: StructureCheckResult,
    ) -> tuple[Sequence[SemanticCandidate], CoverageSummary]:
        del structure
        groups = tuple(
            tuple(intents[offset: offset + self._batch_size]) for offset in range(0, len(intents), self._batch_size)
        )
        batch_candidates: list[tuple[SemanticCandidate, ...]] = []
        for left_index, right_index in combinations_with_replacement(range(len(groups)), 2):
            left = groups[left_index]
            right = groups[right_index]
            raw_candidates = await _discover_batch_candidates(
                self._model,
                _candidate_prompt(
                    left,
                    right,
                    same_group=left_index == right_index,
                    max_candidates=self._max_candidates_per_batch,
                ),
            )
            allowed_pairs = _allowed_pairs(left, right, left_index == right_index)
            batch_candidates.append(
                _parse_candidates(
                    raw_candidates,
                    allowed_pairs,
                    self._max_candidates_per_batch,
                )
            )

        candidates = _round_robin_candidates(
            batch_candidates,
            self._max_candidates,
        )

        pair_scope = len(intents) * (len(intents) - 1) // 2
        return candidates, CoverageSummary(
            stage="candidate_discovery",
            scope_size=pair_scope,
            evaluated_size=pair_scope,
        )


async def _discover_batch_candidates(model: Model, prompt: str) -> list[Any]:
    """Retry one batch only when the model output cannot satisfy its JSON shape."""
    last_error: ValueError | None = None
    for _attempt in range(_MODEL_OUTPUT_ATTEMPTS):
        try:
            payload = await _invoke_json(model, prompt)
            raw_candidates = payload.get("candidates")
            if not isinstance(raw_candidates, list):
                raise ValueError("candidates must be a list")
            return raw_candidates
        except ValueError as exc:
            last_error = exc
    if last_error is None:
        raise RuntimeError("model candidate discovery exhausted without an error")
    raise last_error


def _candidate_prompt(
    left: Sequence[IntentRecord],
    right: Sequence[IntentRecord],
    *,
    same_group: bool,
    max_candidates: int,
) -> str:
    comparison = (
        "比较 group_a 内所有不同 Intent 对"
        if same_group
        else "只比较 group_a 与 group_b 之间的 Intent 对，不比较组内对象"
    )
    material: dict[str, object] = {"group_a": _catalog_rows(left)}
    if not same_group:
        material["group_b"] = _catalog_rows(right)
    return (
        "你是意图体系设计期的候选冲突发现器。"
        f"本批范围：{comparison}。不得遗漏输入后部，也不得返回范围外的组合。"
        "只发现三类设计问题：同义或重复、描述边界重叠、分层或分类维度混合。"
        "本阶段优先降低漏检，最多返回 "
        f"{max_candidates} 对。只返回 JSON："
        '{"candidates":[{"intent_paths":["原路径1","原路径2"],'
        '"conflict_type":"synonym_or_duplicate|description_boundary_overlap|'
        'layer_or_dimension_mismatch","evidence":["候选依据"]}]}。'
        "路径必须从输入原样复制。批次目录：\n" + json.dumps(material, ensure_ascii=False, separators=(",", ":"))
    )


def _catalog_rows(intents: Sequence[IntentRecord]) -> list[dict[str, str]]:
    return [
        {
            "intent_path": item.layer,
            "name": item.intent_name,
            "description": item.intent_description,
        }
        for item in intents
    ]


def _allowed_pairs(
    left: Sequence[IntentRecord],
    right: Sequence[IntentRecord],
    same_group: bool,
) -> set[tuple[str, str]]:
    if same_group:
        pairs: set[tuple[str, str]] = set()
        for first, second in combinations(left, 2):
            pairs.add(tuple(sorted((first.layer, second.layer))))
        return pairs
    pairs = set()
    for left_item in left:
        for right_item in right:
            pairs.add(tuple(sorted((left_item.layer, right_item.layer))))
    return pairs


def _parse_candidates(
    raw_candidates: Sequence[object],
    allowed_pairs: set[tuple[str, str]],
    limit: int,
) -> tuple[SemanticCandidate, ...]:
    candidates: list[SemanticCandidate] = []
    seen: set[tuple[str, str]] = set()
    for raw in raw_candidates:
        if not isinstance(raw, dict):
            continue
        paths = raw.get("intent_paths")
        if not isinstance(paths, list) or len(paths) != 2:
            continue
        exact_paths = tuple(str(path) for path in paths)
        key = tuple(sorted(exact_paths))
        has_two_distinct_paths = len(set(exact_paths)) == 2
        is_allowed_pair = key in allowed_pairs
        is_duplicate = key in seen
        if not all((has_two_distinct_paths, is_allowed_pair, not is_duplicate)):
            continue
        conflict_type = str(raw.get("conflict_type", ""))
        if conflict_type not in _CONFLICT_TYPES:
            conflict_type = "description_boundary_overlap"
        evidence = _non_empty_strings(raw.get("evidence"))
        if not evidence:
            evidence = ("模型发现两个 Intent 的语义边界可能重叠",)
        candidates.append(
            SemanticCandidate(
                intent_paths=(exact_paths[0], exact_paths[1]),
                conflict_type=conflict_type,
                evidence=evidence,
            )
        )
        seen.add(key)
        if len(candidates) >= limit:
            break
    return tuple(candidates)


def _round_robin_candidates(
    batches: Sequence[Sequence[SemanticCandidate]],
    limit: int,
) -> tuple[SemanticCandidate, ...]:
    queues = [deque(batch) for batch in batches if batch]
    selected: list[SemanticCandidate] = []
    seen: set[tuple[str, str]] = set()
    while queues and len(selected) < limit:
        remaining = []
        for queue in queues:
            candidate = queue.popleft()
            key = tuple(sorted(candidate.intent_paths))
            if key not in seen:
                selected.append(candidate)
                seen.add(key)
                if len(selected) >= limit:
                    break
            if queue:
                remaining.append(queue)
        queues = remaining
    return tuple(selected)


class OpenJiuwenConflictReviewer:
    """Strictly review every supplied candidate with original Intent evidence."""

    def __init__(self, model: Model, *, batch_size: int = 12) -> None:
        if batch_size < 1:
            raise ValueError("batch_size must be positive")
        self._model = model
        self._batch_size = batch_size

    async def review(
        self,
        candidates: Sequence[SemanticCandidate],
        intents: Sequence[IntentRecord],
        structure: StructureCheckResult,
    ) -> tuple[Sequence[SemanticFinding], CoverageSummary]:
        del structure
        if not candidates:
            return (), CoverageSummary("conflict_review", 0, 0)

        by_path = {item.layer: item for item in intents}
        raw_reviews: list[object] = []
        for offset in range(0, len(candidates), self._batch_size):
            batch = candidates[offset: offset + self._batch_size]
            raw_reviews.extend(await _review_batch_candidates(self._model, batch, by_path))

        candidate_by_key = {tuple(sorted(item.intent_paths)): item for item in candidates}
        parsed: dict[tuple[str, str], dict[str, Any]] = {}
        for raw in raw_reviews:
            if not isinstance(raw, dict):
                continue
            paths = raw.get("intent_paths")
            if not isinstance(paths, list) or len(paths) != 2:
                continue
            key = tuple(sorted(str(path) for path in paths))
            if key in candidate_by_key and key not in parsed:
                parsed[key] = raw

        findings = []
        for key, candidate in candidate_by_key.items():
            left, right = (by_path[path] for path in candidate.intent_paths)
            raw = parsed.get(key, {})
            status = str(raw.get("status", "needs_review"))
            if status not in _STATUSES:
                status = "needs_review"
            conflict_type = str(raw.get("conflict_type", candidate.conflict_type))
            if conflict_type not in _CONFLICT_TYPES:
                conflict_type = candidate.conflict_type
            # 候选证据可能包含用户/上游给出的目标业务边界。模型复核结论可以
            # 补充证据，但不得把原始证据覆盖掉，否则审计记录无法解释本轮为何
            # 指定这对 Intent 重新复核。
            evidence = tuple(dict.fromkeys((*candidate.evidence, *_non_empty_strings(raw.get("evidence")))))
            reason = str(raw.get("reason", "")).strip()
            if not reason:
                reason = "模型未返回充分理由，需要人工复核"
            findings.append(
                SemanticFinding(
                    intent_paths=candidate.intent_paths,
                    conflict_type=conflict_type,
                    status=status,
                    intent_names=(left.intent_name, right.intent_name),
                    descriptions=(
                        left.intent_description,
                        right.intent_description,
                    ),
                    evidence=evidence,
                    reason=reason,
                )
            )
        return tuple(findings), CoverageSummary(
            stage="conflict_review",
            scope_size=len(candidates),
            evaluated_size=len(candidates),
        )


async def _review_batch_candidates(
    model: Model,
    candidates: Sequence[SemanticCandidate],
    by_path: dict[str, IntentRecord],
) -> list[Any]:
    """Review one bounded batch and retry only malformed model output."""

    material = []
    for candidate in candidates:
        left, right = (by_path[path] for path in candidate.intent_paths)
        targeted_boundary = any(
            evidence.startswith("Targeted review boundary evidence:") for evidence in candidate.evidence
        )
        material.append(
            {
                "intent_paths": list(candidate.intent_paths),
                "candidate_type": candidate.conflict_type,
                "review_mode": ("target_boundary_compliance" if targeted_boundary else "catalog_conflict"),
                "candidate_evidence": list(candidate.evidence),
                "left": {
                    "name": left.intent_name,
                    "description": left.intent_description,
                },
                "right": {
                    "name": right.intent_name,
                    "description": right.intent_description,
                },
            }
        )
    prompt = (
        "你是意图体系设计期的严格冲突复核器。逐项复核候选，不得新增候选。"
        "共同出现相同业务词不自动构成冲突；若仍能依靠对象、动作或范围稳定区分，"
        "应判为 not_conflict。扁平 Intent 目录允许聚合入口与具体子功能同时存在；"
        "当聚合入口只承接未指定具体功能或多项组合需求，并且用户明确指定子功能时"
        "会直达具体 Intent，这种可执行的分流规则不属于层级冲突。只有同一条用户请求"
        "在现有描述下仍会同时命中两者，才可判为 conflict；证据不足必须判为 "
        "needs_review。candidate_evidence 也可能包含本轮待验证的目标业务边界；"
        "它是复核证据而不是预设结论。此时必须比较左右描述能否共同执行该边界："
        "任一描述与目标边界矛盾，或两者会把目标边界中的同一场景导向不同 Intent，"
        "应判为 conflict；目标边界含义不足以判断时判为 needs_review；两者均满足时"
        "才判为 not_conflict。对 review_mode=target_boundary_compliance 的候选，上述"
        "目标边界合规检查优先于“当前描述内部可以稳定区分”的一般规则：不得仅因"
        "两段当前描述彼此排斥就判 not_conflict；如果当前描述明确把目标规则要求归"
        "左侧的场景导向右侧（或反向），必须判 conflict，并在 evidence 中列出冲突"
        "条款。只返回 JSON："
        '{"reviews":[{"intent_paths":["原路径1","原路径2"],'
        '"status":"conflict|not_conflict|needs_review",'
        '"conflict_type":"synonym_or_duplicate|description_boundary_overlap|'
        'layer_or_dimension_mismatch","evidence":["证据"],"reason":"理由"}]}。'
        "候选：\n" + json.dumps(material, ensure_ascii=False, separators=(",", ":"))
    )
    last_error: ValueError | None = None
    for _attempt in range(_MODEL_OUTPUT_ATTEMPTS):
        try:
            payload = await _invoke_json(model, prompt)
            raw_reviews = payload.get("reviews")
            if not isinstance(raw_reviews, list):
                raise ValueError("reviews must be a list")
            return raw_reviews
        except ValueError as exc:
            last_error = exc
    if last_error is None:
        raise RuntimeError("model review exhausted without an error")
    raise last_error


class OpenJiuwenCatalogReviser:
    """Use the configured model to propose changes, never to write task state."""

    def __init__(self, model: Model) -> None:
        self._model = model

    async def propose(
        self,
        intents: Sequence[IntentRecord],
        findings: Sequence[FindingFeedback],
        *,
        source_version: int,
        source_baseline: int,
    ) -> CatalogRevisionProposal:
        """分块生成修订提案：每块独立出分析并翻译为 change、独立预检
        与带反馈重试。

        全部块的 change 合并为一份提案，仍走 service 既有守卫与结构
        复验——一次 revise = 一个版本 = 一条审计的契约不变。跨块消除
        的 finding 依赖隐式消除语义放行；跨块重复修改同一行由合并预检
        显式拒绝。
        """
        findings_map = {item.finding_id: item for item in findings}
        changes: list[CatalogChange] = []
        for cluster in _clustered_findings(findings):
            changes.extend(
                await self._propose_chunk(
                    intents,
                    cluster,
                    source_version=source_version,
                    source_baseline=source_baseline,
                )
            )
        proposal = CatalogRevisionProposal(
            proposal_id=uuid4().hex,
            source_version=source_version,
            source_baseline=source_baseline,
            changes=tuple(changes),
            created_at=datetime.now(UTC).isoformat(),
        )
        apply_catalog_revision(intents, proposal, findings_map)
        return proposal

    async def _propose_chunk(
        self,
        intents: Sequence[IntentRecord],
        chunk_findings: Sequence[FindingFeedback],
        *,
        source_version: int,
        source_baseline: int,
    ) -> tuple[CatalogChange, ...]:
        """分析/执行分离：LLM 出修改方向分析，代码翻译成精确 change。

        LLM 只做语义判断（改哪行、改成什么、为什么），不再构造结构化
        change——finding 绑定、before 复制、行单写由 _translate_analyses
        确定性完成。真机 62f7ec2f 跨 3 种模型 7 轮都无法稳定产出同时
        满足守卫三重约束的 change 数组，但语义判断本身可靠。分析
        schema 不合格或全部分析项不可译时，把拒绝原因回灌重出，至多
        三轮。
        """
        revision_catalog = _revision_catalog(intents, chunk_findings)
        chunk_map = {item.finding_id: item for item in chunk_findings}
        prompt = self._revision_prompt(revision_catalog, chunk_findings)
        last_rejection: str | None = None
        for _attempt in range(3):
            payload = await _invoke_json(self._model, prompt)
            rejection = _analyses_schema_error(payload)
            changes: tuple[CatalogChange, ...] = ()
            if rejection is None:
                dropped: dict[str, int] = {}
                changes = _translate_analyses(intents, chunk_findings, payload["analyses"], dropped)
                if not changes:
                    tally = "; ".join(f"{reason} x{count}" for reason, count in sorted(dropped.items()))
                    rejection = "analysis produced no applicable change: every item was dropped" + (
                        f" — {tally}" if tally else ""
                    )
            if rejection is None:
                sub_proposal = CatalogRevisionProposal(
                    proposal_id=uuid4().hex,
                    source_version=source_version,
                    source_baseline=source_baseline,
                    changes=changes,
                    created_at=datetime.now(UTC).isoformat(),
                )
                # 块级预演与 service 守卫同款；证据行映射与行单写已在
                # 翻译层成立，这里主要兜底删空目录等目录级约束。
                try:
                    apply_catalog_revision(intents, sub_proposal, chunk_map)
                except ValueError as exc:
                    rejection = str(exc).strip() or "revision proposal rejected"
                    if dropped:
                        tally = "; ".join(f"{reason} x{count}" for reason, count in sorted(dropped.items()))
                        rejection += f"；analysis dropped — {tally}"
            if rejection is None:
                return sub_proposal.changes
            last_rejection = rejection
            prompt = self._revision_prompt(revision_catalog, chunk_findings, prior_failure=rejection)
        raise ValueError("revision chunk rejected after analysis retry: " + (last_rejection or "unknown rejection"))

    @staticmethod
    def _revision_prompt(
        revision_catalog: tuple[IntentRecord, ...],
        findings: Sequence[FindingFeedback],
        *,
        prior_failure: str | None = None,
    ) -> str:
        material = {
            "catalog": [item.to_dict() for item in revision_catalog],
            "confirmed_findings": [item.to_dict() for item in findings],
        }
        prompt = (
            "你是 Intent 目录受控修订器。只处理 confirmed_findings，不得新增没有 Finding "
            "依据的业务含义。你不直接产出 change：你输出修改方向分析（analyses），"
            "由确定性代码查找目录行、绑定 finding_id、构造 before/after 并校验约束。\n"
            "每条分析包含：target_layer（要修改的行的 layer，逐字复制材料 catalog 中的值）、"
            "action（replace=改名或改描述，remove=删除该行）、new_intent_name 与 "
            "new_description（action=replace 时返回修改后的完整新值，不修改的字段原值返回）、"
            "reason（一句话业务理由）。\n"
            "策略选项（按业务含义选择）：\n"
            "a) 同名/同义冲突：对其中一行 replace，intent_name 追加业务限定词消歧，"
            "或改写 intent_description 使两行边界清晰、名称不重复；\n"
            "b) 一行是冗余入口或含义完全被另一行覆盖：对该行 action=remove，"
            "保留覆盖面更完整的一行；\n"
            "c) 两行描述部分重叠但核心不同：分别对两行 replace 澄清 intent_description "
            "的边界表述，名称可保持不变。\n"
            "某 Finding 指出的冲突会被你对其他行的修改消除时（典型：同名 Intent 冲突"
            "只需重命名其中一行），不要为它单独出分析；结构类 Finding（Layer 结构问题）"
            "可因此省略，语义类 Finding（描述边界等）若未被其他分析覆盖必须逐项给出。"
            "无有效差异的分析项会被丢弃。target_layer 只能取自 confirmed_findings 的 "
            "locations 覆盖的行。\n"
            "Finding evidence 中以 `Confirmed user decision:` 开头的内容是用户已确认的"
            "修订约束，必须完整执行，不得擅自收缩成模型认为足够的最小修改："
            "要求双边改写/两者都改或逐项指定两个 Intent 的新边界时，必须对两个 locations "
            "分别给出分析，只改其中一行属于未完成裁决。\n"
            "只返回 JSON："
            '{"analyses":[{"target_layer":"...","action":"replace|remove",'
            '"new_intent_name":"...","new_description":"...","reason":"..."}]}。\n'
        )
        if prior_failure:
            prompt += (
                "上一次分析被确定性校验拒绝，原因："
                + prior_failure
                + "。请对照上述绑定关系修正后重新给出完整 analyses；仅结构类 finding "
                "可因被其他分析消除而省略，语义类 finding 必须逐项覆盖。\n"
            )
        prompt += "材料：\n" + json.dumps(material, ensure_ascii=False, separators=(",", ":"))
        return prompt


# 证据行重叠的 finding 归入同一簇：同一行的修订只能由一个簇产出，否则
# 合并预检会报同一 Intent 被改两次（真机任务 62f7ec2f：相邻语义
# finding 共享证据行，机械按数量切块导致跨块行冲突）。
# 簇按 _PROPOSAL_CHUNK_SIZE 有界切分：顺序贪心——finding 携带的新键
# 加入当前子块、写满即开新子块。常规路径保证每块 finding 数 ≤ 上限、
# 键不被两个子块认领（行单写）、链式重叠中每条 finding 至少有一个
# 自有键。例外：**零新键** finding（其全部键均已被当前子块认领，
# 不限于单行星型）不会触发切分，只会追加到当前子块使其超出上限——
# 探针实证这类超限块在块级预检即早夭（"revision proposal requires
# changes" → failed 审计），不会以超限块形式存活到合并。
_PROPOSAL_CHUNK_SIZE = 4


def _clustered_findings(
    findings: Sequence[FindingFeedback],
) -> list[list[FindingFeedback]]:
    clusters: list[list[FindingFeedback]] = []
    claimed: list[set[str]] = []
    for finding in findings:
        keys = set(finding.locations) | {"*" + name for name in finding.affected_intents}
        joined = [index for index, owned in enumerate(claimed) if keys & owned]
        if not joined:
            clusters.append([finding])
            claimed.append(set(keys))
            continue
        first = joined[0]
        clusters[first].append(finding)
        for index in reversed(joined[1:]):
            clusters[first].extend(clusters.pop(index))
            claimed[first] |= claimed.pop(index)
        claimed[first] |= keys
    # 第一步：超限簇按键贪心切分（链式重叠可切；单行星型簇保持整簇，
    # 其规模上限是语义契约的既有边界，不因切块放大）。
    groups: list[list[FindingFeedback]] = []
    for cluster in clusters:
        if len(cluster) <= _PROPOSAL_CHUNK_SIZE:
            groups.append(cluster)
            continue
        current: list[FindingFeedback] = []
        current_keys: set[str] = set()
        for finding in cluster:
            keys = set(finding.locations) | {"*" + name for name in finding.affected_intents}
            if len(current) >= _PROPOSAL_CHUNK_SIZE and keys - current_keys:
                groups.append(current)
                current, current_keys = [], set()
            current.append(finding)
            current_keys |= keys

        if current:
            groups.append(current)
    # 第二步：小簇按序装箱到 ≤ 上限的块（不同簇键集天然不相交，
    # 装箱不破坏行单写），把 14 条互不重叠退化成 14 次调用的失败面收回。
    bounded: list[list[FindingFeedback]] = []
    packed: list[FindingFeedback] = []
    for group in groups:
        if packed and len(packed) + len(group) > _PROPOSAL_CHUNK_SIZE:
            bounded.append(packed)
            packed = []
        packed.extend(group)
    if packed:
        bounded.append(packed)
    return bounded


def _analyses_schema_error(payload: dict[str, Any]) -> str | None:
    """分析输出的 schema 校验；返回拒绝原因，合格返回 None。"""

    analyses = payload.get("analyses")
    if not isinstance(analyses, list):
        return "revision analyses must be a list"
    if not all(isinstance(item, dict) for item in analyses):
        return "every analysis item must be an object"
    for index, item in enumerate(analyses):
        for field in ("target_layer", "action"):
            if not isinstance(item.get(field), str):
                return f"analysis item {index} field {field} must be a string"
        for field in ("new_intent_name", "new_description", "reason"):
            value = item.get(field)
            if value is not None and not isinstance(value, str):
                return f"analysis item {index} field {field} must be a string or null"
    return None


def _match_finding(
    chunk_findings: Sequence[FindingFeedback],
    layer: str,
    addressed: set[str],
) -> str | None:
    """返回 locations 覆盖目标行的 finding id，优先尚未被寻址的一条。

    链式重叠（f0=甲乙、f1=乙丙）中中间行两条 finding 都能覆盖，先绑定
    已有 change 的 finding 会让另一条语义 finding 漏覆盖；优先未寻址的
    一条使逐 finding 覆盖在翻译层即成立。
    """
    candidates = [item for item in chunk_findings if layer in item.locations]
    if not candidates:
        return None
    unaddressed = [item for item in candidates if item.finding_id not in addressed]
    return (unaddressed or candidates)[0].finding_id


def _translate_analyses(
    intents: Sequence[IntentRecord],
    chunk_findings: Sequence[FindingFeedback],
    analyses: Sequence[dict[str, Any]],
    dropped_out: dict[str, int] | None = None,
) -> tuple[CatalogChange, ...]:
    """确定性翻译：修改方向分析 → 满足守卫约束的 change 序列。

    证据行映射（finding_id 取 locations 覆盖目标行的 finding）、行单写
    （changed 集合）、before 与目录当前值逐字一致都在此构造成立。此外
    拦截两类模型不可见（块材料只有证据行）的结构后果：删除仍存在子行
    的层会产生 missing_parent，改名撞上全目录已有 Intent 名会产生
    same_intent_multiple_paths——结构复验按 name 唯一判定，当前目录
    名全集即禁用名集。不可译项按原因计数丢弃；dropped_out 不为 None
    时把计数写出，供调用方在全不可译时回灌重试。
    """
    by_layer = {item.layer: item for item in intents}
    taken_names = {item.intent_name for item in intents}
    changes: list[CatalogChange] = []
    changed: set[str] = set()
    addressed: set[str] = set()
    claimed_names: set[str] = set()
    dropped: dict[str, int] = {}

    def _drop(reason: str) -> None:
        dropped[reason] = dropped.get(reason, 0) + 1

    for analysis in analyses:
        layer_value = analysis.get("target_layer")
        if not isinstance(layer_value, str):
            _drop("target_layer must be a string")
            continue
        layer = layer_value.strip()
        if not layer:
            _drop("empty target_layer")
            continue
        if layer in changed:
            _drop("target already modified by an earlier analysis")
            continue
        row = by_layer.get(layer)
        if row is None:
            _drop("unknown target_layer")
            continue
        finding_id = _match_finding(chunk_findings, layer, addressed)
        if finding_id is None:
            _drop("no covering finding")
            continue
        action_value = analysis.get("action")
        if not isinstance(action_value, str):
            _drop("action must be a string")
            continue
        action = action_value.strip()
        if action not in {"replace", "remove"}:
            _drop("unknown action")
            continue
        reason_value = analysis.get("reason")
        if reason_value is not None and not isinstance(reason_value, str):
            _drop("reason must be a string or null")
            continue
        reason = (reason_value or "").strip() or "语义消歧"
        if action == "remove":
            if any(item.layer.startswith(layer + ".") for item in intents):
                _drop("target layer has child rows and cannot be removed")
                continue
            changes.append(
                CatalogChange(
                    finding_id=finding_id,
                    action="remove",
                    reason=reason,
                    before=row,
                )
            )
            changed.add(layer)
            addressed.add(finding_id)
            continue
        new_name_value = analysis.get("new_intent_name")
        if new_name_value is not None and not isinstance(new_name_value, str):
            _drop("new_intent_name must be a string or null")
            continue
        new_description_value = analysis.get("new_description")
        if new_description_value is not None and not isinstance(new_description_value, str):
            _drop("new_description must be a string or null")
            continue
        new_name = (new_name_value or "").strip() or row.intent_name
        new_description = (new_description_value or "").strip() or row.intent_description
        if new_name == row.intent_name and new_description == (row.intent_description):
            _drop("no effective difference")
            continue
        name_changed = new_name != row.intent_name
        is_taken_name = new_name in taken_names
        is_claimed_name = new_name in claimed_names
        if name_changed and any((is_taken_name, is_claimed_name)):
            _drop("new intent name already exists in the catalog")
            continue
        changes.append(
            CatalogChange(
                finding_id=finding_id,
                action="replace",
                reason=reason,
                before=row,
                after=IntentRecord(
                    intent_name=new_name,
                    intent_description=new_description,
                    layer=row.layer,
                ),
            )
        )
        changed.add(layer)
        addressed.add(finding_id)
        claimed_names.add(new_name)
        if new_name != row.intent_name:
            # 改名腾出的旧名在批内即可复用（目录名唯一，旧名仅本行持有）
            taken_names.discard(row.intent_name)
    if dropped_out is not None:
        dropped_out.update(dropped)
    return tuple(changes)


def _revision_catalog(
    intents: Sequence[IntentRecord],
    findings: Sequence[FindingFeedback],
) -> tuple[IntentRecord, ...]:
    """Keep model context focused while domain validation retains full authority."""

    locations: set[str] = set()
    names: set[str] = set()
    for finding in findings:
        locations.update(finding.locations)
        names.update(finding.affected_intents)
    selected = tuple(item for item in intents if item.layer in locations or item.intent_name in names)
    if not selected:
        raise ValueError("confirmed findings do not reference current catalog records")
    return selected


async def _invoke_json(model: Model, prompt: str) -> dict[str, Any]:
    response = await model.invoke(
        [{"role": "user", "content": prompt}],
        max_tokens=8000,
        output_parser=JsonOutputParser(),
        response_format={"type": "json_object"},
        extra_body={"thinking": {"type": "disabled"}},
    )
    payload = getattr(response, "parser_content", None)
    if not isinstance(payload, dict):
        raise ValueError("model response is not a JSON object")
    return dict(payload)


def _non_empty_strings(value: Any) -> tuple[str, ...]:
    if not isinstance(value, list):
        return ()
    texts: list[str] = []
    for item in value:
        text = str(item).strip()
        if text:
            texts.append(text)
    return tuple(texts)
