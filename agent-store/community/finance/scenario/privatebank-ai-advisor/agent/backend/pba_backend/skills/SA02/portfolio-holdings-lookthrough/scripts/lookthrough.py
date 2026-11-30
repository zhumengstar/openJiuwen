# -*- coding: utf-8 -*-
"""持仓穿透与集中度（REQ-0017）。

- 限深（max_depth）、防循环（路径检测）
- 重复敞口识别（同底层多路径）
- 未知敞口显式标志（不得视为零风险）
"""
from __future__ import annotations

from dataclasses import dataclass, field

ENGINE_VERSION = "lookthrough-1"


@dataclass
class LookthroughInput:
    # {asset_id, asset_class, quantity, price_amount, underlying_refs, unknown_underlying, illiquid, tradable}
    holdings: list[dict] = field(default_factory=list)
    # asset_id -> [{asset_id, weight, asset_class, unknown}]
    underlying_map: dict[str, list[dict]] = field(default_factory=dict)
    max_depth: int = 5


@dataclass
class LookthroughResult:
    engine_version: str = ENGINE_VERSION
    exposures: list[dict] = field(default_factory=list)  # 穿透后敞口 {asset_id, amount, asset_class, depth, paths}
    total_value: float = 0.0
    concentration: dict[str, float] = field(default_factory=dict)  # asset_class -> 占比
    duplicate_exposures: list[dict] = field(default_factory=list)
    unknown_exposure_amount: float = 0.0
    illiquid_ratio: float = 0.0
    cycle_detected: bool = False
    depth_truncated: bool = False


def run_lookthrough(data: LookthroughInput) -> LookthroughResult:
    result = LookthroughResult()
    exposure_acc: dict[str, dict] = {}

    def _walk(asset_id: str, amount: float, asset_class: str,
              depth: int, path: list[str], illiquid_chain: bool) -> None:
        if depth > data.max_depth:
            result.depth_truncated = True
            return
        if asset_id in path:  # 循环依赖
            result.cycle_detected = True
            return
        new_path = path + [asset_id]
        children = data.underlying_map.get(asset_id)
        if not children:
            node = exposure_acc.setdefault(
                asset_id, {"asset_id": asset_id, "amount": 0.0, "asset_class": asset_class,
                           "depth": depth, "paths": [], "illiquid": illiquid_chain}
            )
            node["amount"] += amount
            node["paths"].append(new_path)
            return
        for child in children:
            _walk(
                child["asset_id"],
                amount *
                float(
                    child.get(
                        "weight",
                        1.0)),
                child.get(
                    "asset_class",
                    asset_class),
                depth +
                1,
                new_path,
                illiquid_chain or bool(
                    child.get(
                        "illiquid",
                        False)))

    for h in data.holdings:
        amount = float(h.get("quantity", 0)) * float(h.get("price_amount", 0))
        result.total_value += amount
        if h.get("unknown_underlying"):
            # 未知底层：显式计入 unknown，不猜资产类别
            result.unknown_exposure_amount += amount
            node = exposure_acc.setdefault(
                h["asset_id"], {"asset_id": h["asset_id"], "amount": 0.0, "asset_class": "unknown",
                                "depth": 0, "paths": [], "illiquid": bool(h.get("illiquid"))}
            )
            node["amount"] += amount
            continue
        _walk(h["asset_id"], amount, h.get("asset_class", "other"), 0, [], bool(h.get("illiquid", False)))

    # 重复敞口：同底层经多路径到达
    for node in exposure_acc.values():
        if len(node["paths"]) > 1:
            result.duplicate_exposures.append(
                {"asset_id": node["asset_id"], "paths": node["paths"], "amount": node["amount"]})

    result.exposures = list(exposure_acc.values())
    denom = result.total_value or 1.0
    by_class: dict[str, float] = {}
    illiquid_amount = 0.0
    for node in exposure_acc.values():
        by_class[node["asset_class"]] = by_class.get(node["asset_class"], 0.0) + node["amount"]
        if node.get("illiquid"):
            illiquid_amount += node["amount"]
    result.concentration = {k: v / denom for k, v in by_class.items()}
    result.illiquid_ratio = illiquid_amount / denom
    return result
