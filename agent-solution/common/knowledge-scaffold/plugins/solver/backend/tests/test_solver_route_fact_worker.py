# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from typing import Any

import pytest
from solver_coordination.facts.declarative_evaluator import parse_declarative_evaluator
from solver_coordination.facts.route_fact_worker import (
    PackageSolverContractError,
    _candidate_assignments,
    _validate_case_consistency,
    _safety_margin,
    evaluate_declarative_payload,
    evaluate_payload,
)
from solver_coordination.profiles.ordered_binary_route import scaled_int
from solver_declarative_fixtures import declaration_source, declaration_values, declarative_payload, graph_tables

from ortools_service.engine.refinery_route import evaluate_refinery_candidates


@dataclass
class _BatchPlan:
    batch_no: str
    crude_name: str
    input_weight_tons: float
    process_days: float
    vgo_route: str
    diesel_unit_no: str


class _EvaluatorModule:
    BatchPlan = _BatchPlan
    ATMOS_UNIT_ID = "ATMOS"
    DIESEL_UNIT_IDS = {"1#": "DIESEL_1", "2#": "DIESEL_2"}
    DEFAULT_DIESEL_UNIT_ID = "DIESEL_1"
    VGO_UNIT_ID = "VGO"
    RULE_DAILY_CAPACITIES = {
        "UNIT_ATMOS": 1000,
        "UNIT_DIESEL_1": 500,
        "UNIT_DIESEL_2": 500,
        "UNIT_VGO": 600,
    }
    SOLVER_CONTEXT = {
        "option_routes": {
            "OPTION_0": "SYNTHETIC_ROUTE_A",
            "OPTION_1": "SYNTHETIC_ROUTE_B",
        },
        "route_stream_products": ["ROUTE_STREAM"],
        "atmospheric_product_tanks": {},
        "special_tanks": {"diesel": "TANK_D", "vgo": "TANK_V"},
        "unit_capacity_keys": {
            "atmospheric": "UNIT_ATMOS",
            "diesel_by_unit": {
                "1#": "UNIT_DIESEL_1",
                "2#": "UNIT_DIESEL_2",
            },
            "vgo": "UNIT_VGO",
        },
        "correction_factor_prefix_by_unit": {
            "1#": "diesel_1",
            "2#": "diesel_2",
        },
        "production_condition": "NO_JET",
    }
    CORRECTION_FACTORS = {
        source: {
            "diesel_1_load_a": 1,
            "diesel_1_product_b": 1,
            "diesel_2_load_a": 1,
            "diesel_2_product_b": 1,
            "vgo_load_a": 1,
            "vgo_product_b": 1,
        }
        for source in ("SYNTHETIC_FEED_A", "SYNTHETIC_FEED_B")
    }
    YIELD_ATMOS = "yield_atmos"
    YIELD_DIESEL_WITH_VGO = "yield_diesel_with"
    YIELD_DIESEL_WITHOUT_VGO = "yield_diesel_without"
    YIELD_VGO_WITH_VGO = "yield_vgo_with"
    YIELD_VGO_WITHOUT_VGO = "yield_vgo_without"
    ATMOS_DIESEL_FEED = ("DIESEL_BASE",)
    ATMOS_HC_FEED = ("VGO_BASE",)
    VGO_INTERMEDIATE_NAMES = set()

    @staticmethod
    def normalize_crude_name(value: str) -> str:
        return value.replace(" ", "")

    @staticmethod
    def load_tables() -> dict[str, list[dict[str, Any]]]:
        sources = [
            {"OilYardID": "SOURCE_A", "CrudeOilYard Name": "SYNTHETIC_FEED_A"},
            {"OilYardID": "SOURCE_B", "CrudeOilYard Name": "SYNTHETIC_FEED_B"},
        ]
        atmospheric = []
        diesel_products = []
        vgo_products = []
        for source in sources:
            source_id = source["OilYardID"]
            atmospheric.append(
                {
                    "OilYardID": source_id,
                    "RefineryUnitID": "ATMOS",
                    "ProductName": "ROUTE_STREAM",
                    "yield_atmos": 100,
                }
            )
            diesel_products.append(
                {
                    "OilYardID": source_id,
                    "RefineryUnitID": "DIESEL_2",
                    "ProductName": "DIESEL_PRODUCT",
                    "LogicTankID": "TANK_PRODUCT_A",
                    "yield_diesel_with": 100,
                    "yield_diesel_without": 0,
                    "price_per_unit": 10 if source_id == "SOURCE_A" else 1,
                }
            )
            vgo_products.append(
                {
                    "OilYardID": source_id,
                    "VGOUnitID": "VGO",
                    "ProductName": "VGO_PRODUCT",
                    "LogicTankID": "TANK_PRODUCT_B",
                    "yield_vgo_with": 100,
                    "yield_vgo_without": 0,
                    "price_per_unit": 1 if source_id == "SOURCE_A" else 10,
                }
            )
        return {
            "crude_oil_yard": sources,
            "refinery_unit": [{"RefineryUnitID": "DIESEL_2", "price_per_unit": 0}],
            "vgo_ht_unit": [{"VGOUnitID": "VGO", "price_per_unit": 0}],
            "hydrogenation_product_yield": atmospheric + diesel_products,
            "vgo_product_yield": vgo_products,
            "logic_tank": [
                {
                    "LogicTankID": tank_id,
                    "AvailableCapacity_Tons": 100000,
                    "CurrentCapacity_Tons": 50000 if tank_id in {"TANK_D", "TANK_V"} else 0,
                    "LowSafetyThrd_Tons": 0,
                    "SafetyStockThrd_Tons": 100000,
                }
                for tank_id in ("TANK_D", "TANK_V", "TANK_PRODUCT_A", "TANK_PRODUCT_B")
            ],
            "energy_consume": [
                {
                    "RefineryUnitID": "DIESEL_2",
                    "UnitConsume_Value": 0,
                    "price_per_unit": 0,
                }
            ],
        }

    @staticmethod
    def build_report(
        _tables: dict[str, Any],
        plans: list[_BatchPlan],
        *,
        plan_month: str,
    ) -> dict[str, Any]:
        route_bonus = sum(1000 if plan.vgo_route == "SYNTHETIC_ROUTE_B" else 100 for plan in plans)
        month_capacity = 280000 if plan_month.endswith("-02") else 310000
        total_input = sum(plan.input_weight_tons for plan in plans)
        batches = [
            {
                "unit_loads": {
                    "unit": {
                        "input_tons": plan.input_weight_tons,
                        "capacity_tons": plan.input_weight_tons + 1000,
                    }
                },
                "tank_status": {
                    "1": {
                        "daily_input_tons": 1,
                        "available_capacity_tons": 10,
                    }
                },
            }
            for plan in plans
        ]
        special_batches = [
            {
                "TANK_D": {
                    "low_safety_threshold_tons": 0,
                    "safety_stock_threshold_tons": 100,
                    "end_capacity_tons": 50,
                },
                "TANK_V": {
                    "low_safety_threshold_tons": 0,
                    "safety_stock_threshold_tons": 100,
                    "end_capacity_tons": 50,
                },
            }
            for _plan in plans
        ]
        return {
            "cases": [
                {
                    "profit_yuan": total_input + route_bonus,
                    "pass_core_constraints": total_input <= month_capacity,
                    "batches": batches,
                    "monthly_unit_load": {
                        "units": {
                            "unit": {
                                "monthly_input_tons": total_input,
                                "monthly_capacity_tons": month_capacity,
                            }
                        }
                    },
                    "special_tank_status": {"batches": special_batches},
                }
            ]
        }


class _MissingOrdinaryTankModule(_EvaluatorModule):
    @staticmethod
    def load_tables() -> dict[str, list[dict[str, Any]]]:
        tables = _EvaluatorModule.load_tables()
        tables["logic_tank"] = [row for row in tables["logic_tank"] if row["LogicTankID"] in {"TANK_D", "TANK_V"}]
        return tables


class _MissingSpecialTankModule(_EvaluatorModule):
    @staticmethod
    def load_tables() -> dict[str, list[dict[str, Any]]]:
        tables = _EvaluatorModule.load_tables()
        tables["logic_tank"] = [row for row in tables["logic_tank"] if row["LogicTankID"] != "TANK_V"]
        return tables


def _payload(*, month: str, first_quantity: str) -> dict[str, Any]:
    item_count = 7
    candidates = [
        {"candidate_id": candidate_id, "assignments": list(assignments)}
        for candidate_id, assignments in _candidate_assignments(item_count)
    ]
    return {
        "normalized_input": {
            "plan_month": month,
            "diesel_unit_no": "2#",
            "items": [
                {
                    "item_order": index,
                    "item_id": "BATCH_{:03d}".format(index),
                    "crude_origin": "SYNTHETIC_FEED_A" if index % 2 else "SYNTHETIC_FEED_B",
                    "quantity_wan_tons": first_quantity if index == 1 else "1.000",
                    "process_days": "1.00",
                }
                for index in range(1, item_count + 1)
            ],
        },
        "candidates": candidates,
    }


def _engine_problem(context: dict[str, Any], payload_candidates: list[dict[str, Any]]) -> dict[str, Any]:
    item_ids = [item["item_id"] for item in context["items"]]
    candidates = [
        {
            "candidate_id": candidate["candidate_id"],
            "eligible": True,
            "assignment": dict(zip(item_ids, candidate["assignments"])),
            "metrics": {
                "primary_score": 0,
                "transition_count": 0,
                "safety_margin": 0,
                "candidate_rank": rank,
            },
        }
        for rank, candidate in enumerate(payload_candidates)
    ]
    return {
        "schema_version": "solver.problem.v1",
        "problem_family": "binary_ordered_route",
        "family_version": "1.0",
        "payload": {
            "decision_space": {"variables": item_ids},
            "parameters": {
                "candidate_selection": {
                    "profile_id": "ordered_binary_route.v1",
                    "candidate_count": len(candidates),
                    "candidate_evaluation_digest": ("sha256:solver-coordination.v1:" + "0" * 64),
                    "candidates": candidates,
                },
                "domain_evaluation": context,
            },
            "constraints": [{"kind": "select_exactly_one_candidate"}],
            "objectives": [
                {"metric": "primary_score", "sense": "maximize"},
                {"metric": "transition_count", "sense": "minimize"},
                {"metric": "safety_margin", "sense": "maximize"},
                {"metric": "candidate_rank", "sense": "minimize"},
            ],
            "limits": {"max_candidates": 128},
        },
    }


class _TableLoader:
    def __init__(self, tables: dict[str, list[dict[str, Any]]] | None = None) -> None:
        self.tables = graph_tables() if tables is None else tables
        self.calls = 0

    def __call__(self) -> dict[str, list[dict[str, Any]]]:
        self.calls += 1
        return self.tables


def _evaluate_declarative(
    payload: dict[str, Any] | None = None,
    loader: _TableLoader | None = None,
    *,
    values: dict[str, Any] | None = None,
) -> dict[str, Any]:
    return evaluate_declarative_payload(
        parse_declarative_evaluator(declaration_source(values)),
        declarative_payload() if payload is None else payload,
        load_tables=_TableLoader() if loader is None else loader,
    )


def test_worker_evaluates_all_candidates_for_any_month() -> None:
    february = evaluate_payload(
        _EvaluatorModule,
        _payload(month="2099-02", first_quantity="2.500"),
    )
    march = evaluate_payload(
        _EvaluatorModule,
        _payload(month="2099-03", first_quantity="2.500"),
    )

    assert len(february["route_metrics"]["candidates"]) == 14
    assert len(march["route_metrics"]["candidates"]) == 14
    assert february["route_metrics"]["candidates"]["ALL_0"]["eligible"] is True
    assert march["route_metrics"]["candidates"]["ALL_0"]["eligible"] is True


def test_worker_emits_frozen_refinery_context_from_the_same_provider_read() -> None:
    result = evaluate_payload(
        _EvaluatorModule,
        _payload(month="2099-02", first_quantity="2.500"),
    )

    context = result["refinery_route_context"]
    assert context["schema_version"] == "refinery_route_context.v1"
    assert context["profile_id"] == "refinery_route.v1"
    assert context["plan_month"] == "2099-02"
    assert len(context["items"]) == 7
    assert context["items"][0] == {
        "item_id": "BATCH_001",
        "item_order": 1,
        "source_id": "SOURCE_A",
        "input_tons": "25000",
        "process_days": "1",
    }
    assert context["model"]["option_routes"] == {
        "OPTION_0": "diesel",
        "OPTION_1": "vgo",
    }
    assert {row["source_id"] for row in context["tables"]["atmospheric_yields"]} == {
        "SOURCE_A",
        "SOURCE_B",
    }
    assert "expected_candidate_id" not in str(context)


def test_february_seven_batch_context_runs_as_fourteen_solver_candidates() -> None:
    payload = _payload(month="2099-02", first_quantity="2.500")
    context = evaluate_payload(_EvaluatorModule, payload)["refinery_route_context"]

    evaluated, certificate = evaluate_refinery_candidates(_engine_problem(context, payload["candidates"]))

    assert len(evaluated) == 14
    assert certificate["candidate_count"] == 14
    assert certificate["calendar_days"] == 28


def test_worker_preserves_legacy_untracked_ordinary_tank_semantics() -> None:
    result = evaluate_payload(
        _MissingOrdinaryTankModule,
        _payload(month="2099-02", first_quantity="2.500"),
    )

    context = result["refinery_route_context"]
    assert {row["tank_id"] for row in context["tables"]["unit_product_yields"]} == {None}
    assert {row["tank_id"] for row in context["tables"]["tanks"]} == {
        "TANK_D",
        "TANK_V",
    }


def test_worker_rejects_a_missing_required_special_tank() -> None:
    with pytest.raises(ValueError, match="special tank"):
        evaluate_payload(
            _MissingSpecialTankModule,
            _payload(month="2099-02", first_quantity="2.500"),
        )


def test_worker_classifies_a_missing_solver_context_as_package_contract_incompatible() -> None:
    with pytest.raises(PackageSolverContractError):
        evaluate_payload(
            object(),
            _payload(month="2099-02", first_quantity="2.500"),
        )


def test_worker_recomputes_different_inputs_in_the_same_month() -> None:
    first = evaluate_payload(
        _EvaluatorModule,
        _payload(month="2099-02", first_quantity="2.500"),
    )
    second = evaluate_payload(
        _EvaluatorModule,
        _payload(month="2099-02", first_quantity="8.750"),
    )

    first_metrics = first["route_metrics"]["candidates"]["ALL_0"]
    second_metrics = second["route_metrics"]["candidates"]["ALL_0"]
    assert first_metrics["primary_score"] != second_metrics["primary_score"]
    assert first_metrics["eligible"] is True
    assert second_metrics["eligible"] is True


def test_worker_excludes_advisory_batch_load_from_safety_margin() -> None:
    margin = _safety_margin(
        {
            "constraint_policy": {
                "batch_unit_load": "advisory",
                "monthly_unit_load": "hard",
                "tank_capacity": "hard",
            },
            "batches": [
                {
                    "unit_loads": {"unit": {"input_tons": 20, "capacity_tons": 10}},
                    "tank_status": {
                        "1": {
                            "daily_input_tons": 1,
                            "available_capacity_tons": 10,
                        }
                    },
                }
            ],
            "monthly_unit_load": {
                "units": {
                    "unit": {
                        "monthly_input_tons": 5,
                        "monthly_capacity_tons": 10,
                    }
                }
            },
            "special_tank_status": {
                "batches": [
                    {
                        "TANK_D": {
                            "low_safety_threshold_tons": 0,
                            "safety_stock_threshold_tons": 100,
                            "end_capacity_tons": 50,
                        },
                        "TANK_V": {
                            "low_safety_threshold_tons": 0,
                            "safety_stock_threshold_tons": 100,
                            "end_capacity_tons": 50,
                        },
                    }
                ]
            },
        }
    )

    assert margin == 50


def test_worker_rejects_monthly_load_that_does_not_match_batch_totals() -> None:
    case = {
        "batches": [
            {"wax_feed_tons": 120, "unit_loads": {"wax": {"input_tons": 120}}, "tank_status": {}},
            {"wax_feed_tons": 80, "unit_loads": {"wax": {"input_tons": 80}}, "tank_status": {}},
        ],
        "monthly_unit_load": {
            "units": {"wax": {"monthly_input_tons": 199, "monthly_capacity_tons": 250,
                              "batch_basis_field": "wax_feed_tons"}}
        },
    }

    with pytest.raises(ValueError, match="monthly load is inconsistent"):
        _validate_case_consistency(case)


def test_worker_accepts_monthly_adjustment_ledger_when_totals_are_explained() -> None:
    case = {
        "batches": [
            {"wax_feed_tons": 120, "unit_loads": {"wax": {"input_tons": 120}}, "tank_status": {}},
            {"wax_feed_tons": 80, "unit_loads": {"wax": {"input_tons": 80}}, "tank_status": {}},
        ],
        "monthly_unit_load": {
            "units": {"wax": {"monthly_input_tons": 199, "monthly_capacity_tons": 250,
                              "batch_basis_field": "wax_feed_tons"}}
        },
        "adjustment_ledger": [
            {"unit": "wax", "tons": -1, "reason": "planned maintenance"}
        ],
    }

    _validate_case_consistency(case)


def test_worker_compares_monthly_load_only_on_the_declared_batch_basis() -> None:
    case = {
        "batches": [
            {
                "wax_raw_feed_tons": 90,
                "unit_loads": {"wax": {"input_tons": 100}},
                "tank_status": {},
            },
            {
                "wax_raw_feed_tons": 90,
                "unit_loads": {"wax": {"input_tons": 100}},
                "tank_status": {},
            },
        ],
        "monthly_unit_load": {
            "units": {
                "wax": {"monthly_input_tons": 180, "batch_basis_field": "wax_raw_feed_tons"},
                "undeclared": {"monthly_input_tons": 1},
            }
        },
    }

    _validate_case_consistency(case)


def test_worker_rejects_a_declared_batch_basis_missing_from_a_batch() -> None:
    case = {
        "batches": [
            {"wax_feed_tons": 120, "unit_loads": {}, "tank_status": {}},
            {"unit_loads": {}, "tank_status": {}},
        ],
        "monthly_unit_load": {
            "units": {"wax": {"monthly_input_tons": 120, "batch_basis_field": "wax_feed_tons"}}
        },
    }

    with pytest.raises(ValueError, match="batch basis wax_feed_tons is missing"):
        _validate_case_consistency(case)


def test_worker_accepts_batch_identifier_in_special_tank_status() -> None:
    margin = _safety_margin(
        {
            "constraint_policy": {
                "batch_unit_load": "advisory",
                "monthly_unit_load": "hard",
                "tank_capacity": "hard",
            },
            "batches": [
                {
                    "unit_loads": {},
                    "tank_status": {},
                }
            ],
            "monthly_unit_load": {"units": {}},
            "special_tank_status": {
                "batches": [
                    {
                        "batch_no": "1",
                        "TANK_D": {
                            "low_safety_threshold_tons": 0,
                            "safety_stock_threshold_tons": 100,
                            "end_capacity_tons": 50,
                        },
                        "TANK_V": {
                            "low_safety_threshold_tons": 0,
                            "safety_stock_threshold_tons": 100,
                            "end_capacity_tons": 50,
                        },
                    }
                ]
            },
        }
    )

    assert margin == 50


def test_legacy_worker_keeps_package_business_evidence() -> None:
    result = evaluate_payload(
        _EvaluatorModule,
        _payload(month="2099-02", first_quantity="2.500"),
    )

    assert result["source_evidence"] == [{"kind": "package_business_evaluation", "ref": "package-evaluator"}]


@pytest.mark.parametrize(
    ("month", "item_count", "calendar_days"),
    [("2099-02", 4, 28), ("2096-02", 1, 29), ("2099-03", 7, 31)],
)
def test_declarative_worker_metrics_match_the_engine_for_every_candidate(
    month: str,
    item_count: int,
    calendar_days: int,
) -> None:
    payload = declarative_payload(month=month, item_count=item_count)
    loader = _TableLoader()

    result = _evaluate_declarative(payload, loader)

    assert loader.calls == 1
    assert result["source_evidence"] == [
        {"kind": "package_declarative_evaluation", "ref": "declarative-evaluator"}
    ]
    assert result["route_metrics"]["metric_scale"] == 100
    assert result["route_metrics"]["rounding"] == "ROUND_HALF_EVEN"
    metrics = result["route_metrics"]["candidates"]
    assert list(metrics) == [candidate["candidate_id"] for candidate in payload["candidates"]]
    assert len(metrics) == 2 * item_count
    evaluated, certificate = evaluate_refinery_candidates(
        _engine_problem(result["refinery_route_context"], payload["candidates"])
    )
    assert certificate["candidate_count"] == len(metrics)
    assert certificate["calendar_days"] == calendar_days
    for candidate in evaluated:
        mirrored = metrics[candidate["candidate_id"]]
        assert mirrored["eligible"] is candidate["eligible"]
        for field in ("primary_score", "safety_margin"):
            assert scaled_int(mirrored[field], scale=100, field_name=field) == candidate["metrics"][field]


def test_declarative_worker_builds_the_context_from_declared_constants_and_tables() -> None:
    context = _evaluate_declarative()["refinery_route_context"]

    assert context["items"][0] == {
        "item_id": "BATCH_001",
        "item_order": 1,
        "source_id": "SOURCE_A",
        "input_tons": "110.5",
        "process_days": "1.25",
    }
    assert context["items"][1]["source_id"] == "SOURCE_B"
    # Declared option_routes only label the package's routes; the engine keeps its fixed route roles.
    assert context["model"]["option_routes"] == {"OPTION_0": "diesel", "OPTION_1": "vgo"}
    assert context["model"]["special_tanks"] == {"diesel": "TANK_D", "vgo": "TANK_V"}
    assert context["model"]["correction_factors"] == {
        "SOURCE_A": {"diesel_load": "1.05", "diesel_product": "1.05", "vgo_load": "1.05", "vgo_product": "1.05"},
        "SOURCE_B": {"diesel_load": "0.95", "diesel_product": "0.95", "vgo_load": "0.95", "vgo_product": "0.95"},
    }
    assert context["tables"]["units"] == [
        {"unit_role": "atmospheric", "daily_capacity_tons": "1000", "feed_cost_per_ton": "0"},
        {"unit_role": "diesel", "daily_capacity_tons": "450.5", "feed_cost_per_ton": "35.5"},
        {"unit_role": "vgo", "daily_capacity_tons": "600", "feed_cost_per_ton": "42"},
    ]
    light_rows = [row for row in context["tables"]["atmospheric_yields"] if row["product_id"] == "LIGHT_STREAM"]
    assert {row["tank_id"] for row in light_rows} == {"TANK_LIGHT"}
    assert {row["tank_id"] for row in context["tables"]["tanks"]} == {
        "TANK_D",
        "TANK_V",
        "TANK_DIESEL_OUT",
        "TANK_VGO_OUT",
        "TANK_LIGHT",
    }


@pytest.mark.parametrize(
    ("normalized_input", "message"),
    [
        ({"plan_month": "2099-13"}, "plan_month"),
        ({"diesel_unit_no": "UNIT_3"}, "diesel_unit_no is unsupported"),
        ({"production_condition": "OTHER"}, "production_condition"),
    ],
)
def test_declarative_worker_rejects_an_invalid_request_before_reading_tables(
    normalized_input: dict[str, Any],
    message: str,
) -> None:
    payload = declarative_payload()
    payload["normalized_input"].update(normalized_input)
    loader = _TableLoader()

    with pytest.raises(ValueError, match=message):
        _evaluate_declarative(payload, loader)

    assert loader.calls == 0


def test_declarative_worker_rejects_tables_without_a_requested_source() -> None:
    tables = graph_tables()
    tables["crude_oil_yard"] = tables["crude_oil_yard"][:1]

    with pytest.raises(ValueError, match="missing for crude origins: FEED_B"):
        _evaluate_declarative(loader=_TableLoader(tables))


_YIELD_COLUMNS = {
    "hydrogenation_product_yield": ("yield_atmos", "yield_diesel_with", "yield_diesel_without"),
    "vgo_product_yield": ("yield_vgo_with", "yield_vgo_without"),
}


def _row(tables: dict[str, list[dict[str, Any]]], table: str, **match: Any) -> dict[str, Any]:
    rows = [row for row in tables[table] if all(row.get(key) == value for key, value in match.items())]
    assert len(rows) == 1
    return rows[0]


def test_declarative_worker_reads_fraction_yields_as_percent() -> None:
    tables = graph_tables()
    for table, columns in _YIELD_COLUMNS.items():
        for row in tables[table]:
            for column in columns:
                if row[column] is not None:
                    row[column] = str(Decimal(str(row[column])) / 100)
    values = declaration_values()
    values["SOLVER_CONTEXT"]["yield_unit"] = "fraction"

    fraction = _evaluate_declarative(loader=_TableLoader(tables), values=values)

    assert fraction["refinery_route_context"] == _evaluate_declarative()["refinery_route_context"]


def test_declarative_worker_reads_an_unmapped_optional_column_as_zero() -> None:
    tables = graph_tables()
    for row in tables["vgo_product_yield"]:
        del row["price_per_unit"]

    context = _evaluate_declarative(loader=_TableLoader(tables))["refinery_route_context"]

    vgo_rows = [row for row in context["tables"]["unit_product_yields"] if row["unit_role"] == "vgo"]
    assert {row["price_per_ton"] for row in vgo_rows} == {"0"}


def test_declarative_worker_assigns_energy_rows_by_unit_value() -> None:
    tables = graph_tables()
    vgo_energy = _row(tables, "energy_consume", VGOUnitID="UNIT_VGO")
    vgo_energy.update(RefineryUnitID="UNIT_VGO", VGOUnitID=None)

    context = _evaluate_declarative(loader=_TableLoader(tables))["refinery_route_context"]

    assert context["tables"]["energy_costs"] == _evaluate_declarative()["refinery_route_context"]["tables"][
        "energy_costs"
    ]


def _clear(table: str, column: str, value: Any = None, **match: Any) -> Any:
    def mutate(tables: dict[str, list[dict[str, Any]]]) -> None:
        _row(tables, table, **match)[column] = value

    return mutate


def _repeat(table: str, **match: Any) -> Any:
    def mutate(tables: dict[str, list[dict[str, Any]]]) -> None:
        tables[table].append(dict(_row(tables, table, **match)))

    return mutate


def _remove(table: str, **match: Any) -> Any:
    def mutate(tables: dict[str, list[dict[str, Any]]]) -> None:
        tables[table].remove(_row(tables, table, **match))

    return mutate


def _rename_product(old: str, new: str) -> Any:
    def mutate(tables: dict[str, list[dict[str, Any]]]) -> None:
        for row in tables["hydrogenation_product_yield"]:
            if row["ProductName"] == old:
                row["ProductName"] = new

    return mutate


_SOURCE_A = {"OilYardID": "SOURCE_A"}


@pytest.mark.parametrize(
    ("mutate", "message"),
    [
        (
            _clear("hydrogenation_product_yield", "yield_atmos", ProductName="DIESEL_BASE", **_SOURCE_A),
            "atmospheric yield is empty for source SOURCE_A product DIESEL_BASE",
        ),
        (
            _clear("hydrogenation_product_yield", "price_per_unit", "", ProductName="DIESEL_PRODUCT", **_SOURCE_A),
            "diesel product price is empty for source SOURCE_A product DIESEL_PRODUCT",
        ),
        (
            _clear("vgo_product_yield", "yield_vgo_with", OilYardID="SOURCE_B"),
            "VGO yield with route is empty for source SOURCE_B product VGO_PRODUCT",
        ),
        (
            _clear("refinery_unit", "price_per_unit", RefineryUnitID="DIESEL_2"),
            "diesel feed cost is empty for the diesel unit",
        ),
        (
            _clear("energy_consume", "UnitConsume_Value", VGOUnitID="UNIT_VGO"),
            "energy consumption is empty for the VGO unit",
        ),
        (
            _clear("logic_tank", "LowSafetyThrd_Tons", LogicTankID="TANK_V"),
            "LowSafetyThrd_Tons is empty for tank TANK_V",
        ),
        (
            _clear("logic_tank", "AvailableCapacity_Tons", LogicTankID="TANK_LIGHT"),
            "AvailableCapacity_Tons is empty for tank TANK_LIGHT",
        ),
        (
            _clear("hydrogenation_product_yield", "LogicTankID", "TANK_X", ProductName="DIESEL_PRODUCT", **_SOURCE_A),
            "logic_tank has no row for tank TANK_X",
        ),
        (
            _clear("hydrogenation_product_yield", "RefineryUnitID", ProductName="DIESEL_PRODUCT", **_SOURCE_A),
            "hydrogenation_product_yield has a row without RefineryUnitID",
        ),
        (
            _clear("vgo_product_yield", "VGOUnitID", **_SOURCE_A),
            "vgo_product_yield has a row without VGOUnitID",
        ),
        (
            _clear("energy_consume", "VGOUnitID", "UNIT_VGO", RefineryUnitID="DIESEL_2"),
            "energy_consume has a row naming two different units",
        ),
        (
            _clear("hydrogenation_product_yield", "yield_atmos", 0, ProductName="ROUTE_STREAM", OilYardID="SOURCE_B"),
            "route stream yield is missing for input source FEED_B",
        ),
        (
            _repeat("hydrogenation_product_yield", ProductName="DIESEL_BASE", **_SOURCE_A),
            "hydrogenation_product_yield repeats atmospheric source SOURCE_A product DIESEL_BASE",
        ),
        (_repeat("logic_tank", LogicTankID="TANK_D"), "logic_tank repeats tank TANK_D"),
        (_repeat("refinery_unit", RefineryUnitID="DIESEL_2"), "refinery_unit repeats unit DIESEL_2"),
        (_repeat("vgo_ht_unit", VGOUnitID="UNIT_VGO"), "vgo_ht_unit repeats unit UNIT_VGO"),
        (_remove("refinery_unit", RefineryUnitID="DIESEL_2"), "processing unit facts are missing"),
        (_remove("energy_consume", VGOUnitID="UNIT_VGO"), "energy facts are missing for the VGO unit"),
        (
            _rename_product("VGO_BASE", "VGO_BASE_RENAMED"),
            "ATMOS_HC_FEED lists products without yield rows: VGO_BASE",
        ),
        (
            _rename_product("DIESEL_HEAVY_CUT", "HEAVY_CUT_RENAMED"),
            "VGO_INTERMEDIATE_NAMES lists products without yield rows: DIESEL_HEAVY_CUT",
        ),
    ],
)
def test_declarative_worker_rejects_facts_it_would_otherwise_misread(mutate: Any, message: str) -> None:
    tables = graph_tables()
    mutate(tables)

    with pytest.raises(ValueError, match=message):
        _evaluate_declarative(loader=_TableLoader(tables))
