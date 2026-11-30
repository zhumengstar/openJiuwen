"""R41/C1：底层敞口核验状态的唯一转换器。

权威快照（``api/clients.py``）已经为每个类别产出 ``completeness`` /
``verified``。历史下游（REST 分析、Agent 工具、复核冻结/报告重建）各自
复制了一段"只识别字符串 unknown"的适配，导致 ``assumed_equal_split``
（产品多底层且无显式权重，按等分假定）与 ``verified=false`` 的类别被
当成已核验放行。

本模块把"快照类别状态 → 引擎约束 + 可采纳性"收敛为单一转换。所有消费者
必须走这里，不再各自判断字符串：

- 只有 ``verified is True`` 且 ``completeness == "complete"`` 才算已核验；
- 缺失、``unknown``、``assumed_equal_split``、``verified=false`` 一律进入
  未核验集合（不升级为已验证）；
- 未核验类别在存在底层集中度上限时由引擎 fail-closed（不按等分假设判定）；
- 同时保留 ``assumed_equal_split_classes`` 明细，报告可区分"未知构成"与
  "假定均分"，而不是把两者混成一个字符串。
"""

from __future__ import annotations

from dataclasses import dataclass, field

COMPLETE = "complete"
ASSUMED_EQUAL_SPLIT = "assumed_equal_split"
UNKNOWN = "unknown"


def class_verified(entry: object) -> bool:
    """快照单个类别是否为已核验的完整底层构成。

    只有快照显式声明 ``verified is True`` 且 ``completeness == complete``
    才算已核验。缺失、``unknown``、``assumed_equal_split``、显式 false、
    未知枚举值一律不升级为已核验。
    """
    if not isinstance(entry, dict):
        return False
    if entry.get("verified") is not True:
        return False
    return str(entry.get("completeness") or "") == COMPLETE


@dataclass
class ExposureState:
    """快照类别敞口的统一解析结果。"""

    underlying_exposure: dict[str, dict[str, float]] = field(default_factory=dict)
    locked_underlying_exposure: dict[str, float] = field(default_factory=dict)
    unverified_classes: list[str] = field(default_factory=list)
    assumed_equal_split_classes: list[str] = field(default_factory=list)
    unknown_classes: list[str] = field(default_factory=list)

    @property
    def adoptable(self) -> bool:
        """存在未核验类别时，底层集中度约束不得作为已核验结果采纳。"""
        return not self.unverified_classes

    def engine_fields(self) -> dict:
        """引擎 ``SAAConstraints`` 字段（同一合同，所有消费者共用）。"""
        return {
            "underlying_exposure": {k: dict(v) for k, v in self.underlying_exposure.items()},
            "locked_underlying_exposure": dict(self.locked_underlying_exposure),
            # 引擎未核验集合：完整超集（unknown + assumed + 缺失 + 显式 false）
            "unknown_underlying_classes": list(self.unverified_classes),
            # 明细：区分"假定均分"与其他未核验原因
            "assumed_equal_split_classes": list(self.assumed_equal_split_classes),
        }

    def report_payload(self) -> dict:
        """复核/冻结材料中固化的核验状态（与引擎同一转换结果）。"""
        return {
            "underlying_exposure": {k: dict(v) for k, v in self.underlying_exposure.items()},
            "locked_underlying_exposure": dict(self.locked_underlying_exposure),
            "unknown_underlying_classes": list(self.unverified_classes),
            "assumed_equal_split_classes": list(self.assumed_equal_split_classes),
            "exposure_verified": self.adoptable,
        }


def _num(value: object) -> float | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        return float(value)
    return None


def resolve_exposure_state(c1_inputs: dict | None) -> ExposureState:
    """从权威快照 ``c1_inputs`` 解析统一敞口状态。

    - ``underlying_exposure``：类别 → {底层: 类内占比}（按产品市值加权）；
    - ``locked_underlying_exposure``：底层 → 锁定最低组合敞口；
    - ``unverified_classes``：凡非 complete/verified 的类别（fail-closed 输入）；
    - ``assumed_equal_split_classes``：其中按假定均分折算的类别（可区分报告）。
    """
    c1_inputs = c1_inputs or {}
    if not isinstance(c1_inputs, dict):
        raise TypeError("c1_inputs 必须是字典（权威快照 c1_inputs）")

    exposure: dict[str, dict[str, float]] = {}
    unverified: list[str] = []
    assumed: list[str] = []
    unknown: list[str] = []

    class_exposures = c1_inputs.get("class_exposures") or {}
    if isinstance(class_exposures, dict):
        for cls_name, entry in class_exposures.items():
            cls = str(cls_name)
            if not isinstance(entry, dict):
                # 非字典条目本身无法核验
                unverified.append(cls)
                unknown.append(cls)
                continue
            fractions = entry.get("underlyings") or {}
            if isinstance(fractions, dict):
                exposure[cls] = {
                    str(u): float(f) for u, f in fractions.items() if _num(f) is not None
                }
            completeness = str(entry.get("completeness") or "")
            if class_verified(entry):
                continue
            unverified.append(cls)
            if completeness == ASSUMED_EQUAL_SPLIT:
                assumed.append(cls)
            else:
                unknown.append(cls)

    locked: dict[str, float] = {}
    raw_locked = c1_inputs.get("locked_underlying_exposure") or {}
    if isinstance(raw_locked, dict):
        for u, v in raw_locked.items():
            fv = _num(v)
            if fv is not None:
                locked[str(u)] = fv

    return ExposureState(
        underlying_exposure=exposure,
        locked_underlying_exposure=locked,
        unverified_classes=unverified,
        assumed_equal_split_classes=assumed,
        unknown_classes=unknown,
    )
