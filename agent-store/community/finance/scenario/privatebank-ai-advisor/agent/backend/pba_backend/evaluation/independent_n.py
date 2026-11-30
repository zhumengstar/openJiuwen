# -*- coding: utf-8 -*-
"""独立 N 统计合同（REQ-0049，规格 §11.3）。

- 独立 N 以稳定的脱敏客户映射 + TaskBinding 确定，按批准设计在客户或客户-任务层聚类。
- 别名、重复 run、多 seed、多 case、同客户多条记录不自动增加独立客户数。
- 身份不确定/无法映射 → pending，不进入正式 N。
- 统计显示：总数、有效数、排除原因、聚类、配对差值及区间占位、任务覆盖和缺失。
- synthetic 记录不进正式 N（分列显示，不冒充真实样本）。

纯函数、可重放：同输入同输出；真实客户映射数据属 M3 影子试点（此处为机制合同）。
"""
from __future__ import annotations

from collections import defaultdict
from typing import Any

from pydantic import BaseModel, Field, model_validator

INDEPENDENT_N_SCHEMA_VERSION = "pba-independent-n-1"
VALID_UNITS = ("client", "client-task")

# 排除原因码（统计必须显示排除原因）
EXCLUSION_CODES = (
    "identity_pending",       # 身份不确定/无法映射
    "synthetic_record",       # 合成演示记录不进正式 N
    "no_positive_adjudication",  # 无有效正向裁决
    "adjudicator_is_collector",  # 自采自裁无效
    "unresolved_dispute",     # 存在未解决争议
    "duplicate_independent_unit",  # 同独立单元重复（已被去重吸收，分列计数）
)


class ClientMapping(BaseModel):
    """稳定的脱敏客户映射：canonical 键 + 别名（REQ-0049）。

    - canonical_id：稳定脱敏键（同一真实客户唯一）
    - aliases：历史/渠道别名，全部折叠到 canonical
    - status：confirmed=映射已核；pending=身份不确定，不进正式 N
    """

    canonical_id: str = Field(min_length=1)
    aliases: list[str] = Field(default_factory=list)
    status: str = "confirmed"

    @model_validator(mode="after")
    def _check(self) -> "ClientMapping":
        if self.status not in ("confirmed", "pending"):
            raise ValueError(f"映射 status 必须是 confirmed/pending，当前 {self.status}")
        if self.canonical_id in self.aliases:
            raise ValueError("canonical_id 不得同时出现在 aliases")
        return self


class UnitRecord(BaseModel):
    """参与独立 N 计算的一条采集记录（来自 Pair/影子采集）。

    - client_mapping_ref：指向 ClientMapping.canonical_id 或其别名
    - task_binding：任务绑定（如 {"task_id": "...", "task_type": "saa"}）
    - 同一 (canonical, unit) 下多 run/多 seed/多 case/多条记录去重吸收
    - adjudication_passed：该记录是否通过独立裁决（调用方按 pair_eligibility 判定后传入）
    """

    record_id: str = Field(min_length=1)
    client_mapping_ref: str = Field(min_length=1)
    task_binding: dict = Field(default_factory=dict)
    run_id: str = ""
    seed: str = ""
    case_id: str = ""
    synthetic: bool = False
    adjudication_passed: bool = False
    exclusion_reason: str = ""  # 可选：上游已判定的排除原因码


def _resolve_canonical(ref: str, alias_index: dict[str, str]) -> str | None:
    """别名 → canonical；无法映射返回 None（→ pending 排除）。"""
    if ref in alias_index:
        return alias_index[ref]
    return None


def independent_n_stats(
    mappings: list[ClientMapping],
    records: list[UnitRecord],
    independent_unit: str = "client",
) -> dict[str, Any]:
    """独立 N 统计（REQ-0049）。

    返回总数/有效数/排除原因分类/聚类/任务覆盖与缺失/配对差值占位。
    independent_unit=client → 独立单元=canonical 客户；
    independent_unit=client-task → 独立单元=(canonical, task_binding 键值)。
    """
    if independent_unit not in VALID_UNITS:
        raise ValueError(f"independent_unit 必须是 {VALID_UNITS}，当前 {independent_unit}")

    # 1. 别名索引：canonical 与所有别名 → canonical
    alias_index: dict[str, str] = {}
    for m in mappings:
        alias_index[m.canonical_id] = m.canonical_id
        for a in m.aliases:
            if a in alias_index and alias_index[a] != m.canonical_id:
                raise ValueError(f"别名 {a!r} 被多个 canonical 声明（映射必须稳定唯一）")
            alias_index[a] = m.canonical_id
    pending_canonicals = {m.canonical_id for m in mappings if m.status == "pending"}
    confirmed_canonicals = {m.canonical_id for m in mappings if m.status == "confirmed"}

    exclusions: dict[str, int] = defaultdict(int)
    # 2. 逐记录归并到独立单元
    units: dict[tuple, dict[str, Any]] = {}  # unit_key -> {canonical, tasks, records}
    for r in records:
        canonical = _resolve_canonical(r.client_mapping_ref, alias_index)
        if canonical is None:
            exclusions["identity_pending"] += 1
            continue
        if canonical in pending_canonicals:
            exclusions["identity_pending"] += 1
            continue
        if r.synthetic:
            exclusions["synthetic_record"] += 1
            continue
        # 记录级裁决有效性（上游 pair_eligibility 结论）
        if not r.adjudication_passed:
            reason = r.exclusion_reason if r.exclusion_reason in EXCLUSION_CODES else "no_positive_adjudication"
            exclusions[reason] += 1
            continue

        task_key = _task_key(r.task_binding)
        unit_key = canonical if independent_unit == "client" else f"{canonical}|{task_key}"
        if unit_key not in units:
            units[unit_key] = {
                "canonical": canonical,
                "task_bindings": defaultdict(int),
                "record_count": 0,
                "runs": set(),
                "seeds": set(),
                "cases": set(),
            }
        u = units[unit_key]
        u["record_count"] += 1
        u["task_bindings"][task_key] += 1
        if r.run_id:
            u["runs"].add(r.run_id)
        if r.seed:
            u["seeds"].add(r.seed)
        if r.case_id:
            u["cases"].add(r.case_id)

    # 3. 去重吸收计数：同单元第 2+ 条记录不增加独立数（分列显示）
    for u in units.values():
        absorbed = u["record_count"] - 1
        if absorbed > 0:
            exclusions["duplicate_independent_unit"] += absorbed

    # 4. 聚类视图：client 层（无论独立单元为何，聚类都按客户显示）
    clustering: dict[str, int] = defaultdict(int)
    for u in units.values():
        clustering[u["canonical"]] += 1

    # 5. 任务覆盖：映射 confirmed 且有有效记录的客户中，每任务绑定覆盖情况
    task_coverage: dict[str, dict[str, int]] = defaultdict(lambda: defaultdict(int))
    for u in units.values():
        for tk, cnt in u["task_bindings"].items():
            task_coverage[u["canonical"]][tk] += cnt

    total_records = len(records)
    valid_n = len(units)
    # 配对差值及区间：机制占位（真实配对差值需 M3 真实数据，不冒充）
    paired_difference = {
        "status": "not_established",
        "note": "配对差值及区间需真实影子试点数据（M3）；机制就绪，不冒充",
    }

    return {
        "schema_version": INDEPENDENT_N_SCHEMA_VERSION,
        "independent_unit": independent_unit,
        "counts": {
            "total_records": total_records,
            "valid_n": valid_n,
            "confirmed_mappings": len(confirmed_canonicals),
            "pending_mappings": len(pending_canonicals),
            "synthetic_records": sum(1 for r in records if r.synthetic),
        },
        "exclusions": dict(exclusions),
        "clustering": dict(clustering),
        "task_coverage": {c: dict(t) for c, t in task_coverage.items()},
        "paired_difference": paired_difference,
    }


def _task_key(task_binding: dict) -> str:
    """任务绑定键：取 task_id/task_type 组成稳定键。"""
    if not task_binding:
        return "unbound"
    parts = [str(task_binding.get(k, "")) for k in ("task_type", "task_id")]
    if not any(parts):
        return "unbound"
    return "/".join(p for p in parts if p)
