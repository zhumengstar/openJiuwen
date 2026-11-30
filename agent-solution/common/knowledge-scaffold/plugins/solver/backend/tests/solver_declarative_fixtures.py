# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Fully synthetic declarative evaluator fixtures shared by solver tests."""

from __future__ import annotations

from typing import Any, Mapping

from solver_coordination.facts.route_fact_worker import _candidate_assignments


FACTOR_NAMES = (
    "diesel_1_load_a",
    "diesel_1_product_b",
    "diesel_2_load_a",
    "diesel_2_product_b",
    "vgo_load_a",
    "vgo_product_b",
)
SOURCE_NAMES = ("Feed A", "FEED_B")


def correction_factors(value: Any = 1) -> dict[str, Any]:
    return dict.fromkeys(FACTOR_NAMES, value)


def declaration_values() -> dict[str, Any]:
    return {
        "ATMOS_UNIT_ID": "UNIT_ATMOS",
        "DIESEL_UNIT_IDS": {"UNIT_1": "DIESEL_1", "UNIT_2": "DIESEL_2"},
        "DEFAULT_DIESEL_UNIT_ID": "DIESEL_1",
        "VGO_UNIT_ID": "UNIT_VGO",
        "YIELD_ATMOS": "yield_atmos",
        "YIELD_DIESEL_WITH_VGO": "yield_diesel_with",
        "YIELD_DIESEL_WITHOUT_VGO": "yield_diesel_without",
        "YIELD_VGO_WITH_VGO": "yield_vgo_with",
        "YIELD_VGO_WITHOUT_VGO": "yield_vgo_without",
        "ATMOS_DIESEL_FEED": ["DIESEL_BASE"],
        "ATMOS_HC_FEED": ["VGO_BASE"],
        "VGO_INTERMEDIATE_NAMES": ["DIESEL_HEAVY_CUT"],
        "RULE_DAILY_CAPACITIES": {
            "CAP_ATMOS": 1000,
            "CAP_DIESEL_1": 500,
            "CAP_DIESEL_2": 450.5,
            "CAP_VGO": "600",
        },
        "CORRECTION_FACTORS": {
            "Feed A": correction_factors("1.05"),
            "FEED_B": correction_factors("0.95"),
        },
        "SOLVER_CONTEXT": {
            "option_routes": {"OPTION_0": "ROUTE_A", "OPTION_1": "ROUTE_B"},
            "route_stream_products": ["ROUTE_STREAM"],
            "atmospheric_product_tanks": {"LIGHT_STREAM": "TANK_LIGHT"},
            "special_tanks": {"diesel": "TANK_D", "vgo": "TANK_V"},
            "unit_capacity_keys": {
                "atmospheric": "CAP_ATMOS",
                "diesel_by_unit": {"UNIT_1": "CAP_DIESEL_1", "UNIT_2": "CAP_DIESEL_2"},
                "vgo": "CAP_VGO",
            },
            "correction_factor_prefix_by_unit": {"UNIT_1": "diesel_1", "UNIT_2": "diesel_2"},
            "production_condition": "NO_JET",
            "yield_unit": "percent",
        },
        "TABLE_SOURCES": {
            "crude_oil_yard": {
                "object": "SourceYard",
                "fields": {"OilYardID": "source_id", "CrudeOilYard Name": "source_name"},
            },
            "refinery_unit": {
                "object": "PrimaryUnit",
                "fields": {"RefineryUnitID": "unit_id", "price_per_unit": "feed_price"},
            },
            "vgo_ht_unit": {
                "object": "SecondaryUnit",
                "fields": {"VGOUnitID": "unit_id", "price_per_unit": "feed_price"},
            },
            "hydrogenation_product_yield": {
                "object": "PrimaryYield",
                "fields": {
                    "OilYardID": "source_id",
                    "RefineryUnitID": "unit_id",
                    "ProductName": "product_name",
                    "LogicTankID": "tank_id",
                    "price_per_unit": "product_price",
                    "yield_atmos": "atmos_yield",
                    "yield_diesel_with": "yield_with",
                    "yield_diesel_without": "yield_without",
                },
            },
            "vgo_product_yield": {
                "object": "SecondaryYield",
                "fields": {
                    "OilYardID": "source_id",
                    "VGOUnitID": "unit_id",
                    "ProductName": "product_name",
                    "LogicTankID": "tank_id",
                    "price_per_unit": "product_price",
                    "yield_vgo_with": "yield_with",
                    "yield_vgo_without": "yield_without",
                },
            },
            "logic_tank": {
                "object": "StorageTank",
                "fields": {
                    "LogicTankID": "tank_id",
                    "AvailableCapacity_Tons": "available_tons",
                    "CurrentCapacity_Tons": "current_tons",
                    "LowSafetyThrd_Tons": "low_tons",
                    "SafetyStockThrd_Tons": "high_tons",
                },
            },
            "energy_consume": {
                "object": "EnergyUse",
                "fields": {
                    "RefineryUnitID": "primary_unit_id",
                    "VGOUnitID": "secondary_unit_id",
                    "UnitConsume_Value": "consumption",
                    "price_per_unit": "energy_price",
                },
            },
        },
    }


def declaration_source(
    values: Mapping[str, Any] | None = None,
    *,
    raw: Mapping[str, str] | None = None,
    suffix: str = "",
) -> bytes:
    """Render declarations as the literal-only module a package would ship."""
    lines = ['"""Synthetic declarative solver evaluator."""', "", "from __future__ import annotations", ""]
    expressions = dict(raw or {})
    for name, value in (declaration_values() if values is None else values).items():
        lines.append("{} = {}".format(name, expressions.pop(name, repr(value))))
    for name, expression in expressions.items():
        lines.append("{} = {}".format(name, expression))
    return ("\n".join(lines) + "\n" + suffix).encode("utf-8")


def _source_rows(source_id: str) -> list[dict[str, Any]]:
    offset = 1 if source_id == "SOURCE_A" else -1
    rows: list[dict[str, Any]] = [
        {"source_id": source_id, "unit_id": "UNIT_ATMOS", "product_name": "DIESEL_BASE", "atmos_yield": 20 + offset},
        {"source_id": source_id, "unit_id": "UNIT_ATMOS", "product_name": "VGO_BASE", "atmos_yield": 25.5},
        {"source_id": source_id, "unit_id": "UNIT_ATMOS", "product_name": "ROUTE_STREAM", "atmos_yield": 30},
        {"source_id": source_id, "unit_id": "UNIT_ATMOS", "product_name": "LIGHT_STREAM", "atmos_yield": 10},
    ]
    rows.append(
        {
            "source_id": source_id,
            "unit_id": "DIESEL_2",
            "product_name": "DIESEL_PRODUCT",
            "tank_id": "TANK_DIESEL_OUT",
            "product_price": 6.5 + offset,
            "yield_with": 60,
            "yield_without": 45.25,
        }
    )
    rows.append(
        {
            "source_id": source_id,
            "unit_id": "DIESEL_2",
            "product_name": "DIESEL_HEAVY_CUT",
            "product_price": 3.2,
            "yield_with": 20,
            "yield_without": 30,
        }
    )
    return rows


def _tank(tank_id: str, current: Any, low: Any, high: Any) -> dict[str, Any]:
    return {
        "tank_id": tank_id,
        "available_tons": 100000,
        "current_tons": current,
        "low_tons": low,
        "high_tons": high,
    }


def graph_properties() -> dict[str, list[dict[str, Any]]]:
    """Synthetic graph node properties keyed by the declared object labels."""
    yields: list[dict[str, Any]] = []
    vgo_yields: list[dict[str, Any]] = []
    for source_id in ("SOURCE_A", "SOURCE_B"):
        yields.extend(_source_rows(source_id))
        vgo_yields.append(
            {
                "source_id": source_id,
                "unit_id": "UNIT_VGO",
                "product_name": "VGO_PRODUCT",
                "tank_id": "TANK_VGO_OUT",
                "product_price": 5.75 if source_id == "SOURCE_A" else 7.25,
                "yield_with": 70,
                "yield_without": 52.5,
            }
        )
    return {
        "SourceYard": [
            {"source_id": "SOURCE_A", "source_name": SOURCE_NAMES[0]},
            {"source_id": "SOURCE_B", "source_name": SOURCE_NAMES[1]},
        ],
        "PrimaryUnit": [
            {"unit_id": "DIESEL_1", "feed_price": 30},
            {"unit_id": "DIESEL_2", "feed_price": 35.5},
        ],
        "SecondaryUnit": [{"unit_id": "UNIT_VGO", "feed_price": 42}],
        "PrimaryYield": yields,
        "SecondaryYield": vgo_yields,
        "StorageTank": [
            _tank("TANK_D", 50000, 0, 100000),
            _tank("TANK_V", 40000, 1000, 90000),
            _tank("TANK_DIESEL_OUT", 0, None, None),
            _tank("TANK_VGO_OUT", 0, None, None),
            _tank("TANK_LIGHT", 0, None, None),
        ],
        "EnergyUse": [
            {"primary_unit_id": "DIESEL_2", "consumption": 0.031, "energy_price": 12.5},
            {"secondary_unit_id": "UNIT_VGO", "consumption": 0.027, "energy_price": 12.5},
        ],
    }


def graph_tables() -> dict[str, list[dict[str, Any]]]:
    """The logical tables a declaration maps from ``graph_properties``."""
    values = declaration_values()
    nodes = graph_properties()
    tables: dict[str, list[dict[str, Any]]] = {}
    for table_name, table in values["TABLE_SOURCES"].items():
        rows = []
        for properties in nodes[table["object"]]:
            row = {}
            for logical_column, field_key in table["fields"].items():
                row[logical_column] = properties.get(field_key)
            rows.append(row)
        tables[table_name] = rows
    return tables


def lookup_declaration_values() -> dict[str, Any]:
    """Declarations whose primary yield unit comes from a related stream object."""
    values = declaration_values()
    values["TABLE_SOURCES"]["hydrogenation_product_yield"]["fields"]["RefineryUnitID"] = {
        "lookup": "OutputStream",
        "match": {"product_name": "stream_name"},
        "field": "source_unit",
    }
    return values


def lookup_graph_properties() -> dict[str, list[dict[str, Any]]]:
    """``graph_properties`` with the primary yield unit moved onto stream records.

    Loading these with ``lookup_declaration_values`` yields ``graph_tables``.
    """
    nodes = graph_properties()
    source_units: dict[str, str] = {}
    for properties in nodes["PrimaryYield"]:
        source_units[properties["product_name"]] = properties.pop("unit_id")
    nodes["OutputStream"] = [
        {"stream_name": stream_name, "source_unit": source_unit}
        for stream_name, source_unit in source_units.items()
    ]
    return nodes


def declarative_payload(
    *,
    month: str = "2099-02",
    item_count: int = 4,
    diesel_unit_no: str = "UNIT_2",
) -> dict[str, Any]:
    items = []
    for index in range(1, item_count + 1):
        items.append(
            {
                "item_order": index,
                "item_id": "BATCH_{:03d}".format(index),
                "crude_origin": SOURCE_NAMES[(index - 1) % 2],
                "input_weight_tons": "{}.50".format(100 + 10 * index),
                "process_days": "1.25",
            }
        )
    candidates = []
    for candidate_id, assignments in _candidate_assignments(item_count):
        candidates.append({"candidate_id": candidate_id, "assignments": list(assignments)})
    return {
        "normalized_input": {
            "plan_month": month,
            "diesel_unit_no": diesel_unit_no,
            "items": items,
        },
        "candidates": candidates,
    }
