# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

from copy import deepcopy
from decimal import ROUND_DOWN, Context, Decimal, localcontext
import random
import re
from typing import Any

import pytest
from solver_coordination.facts.route_metrics import RouteMetricsContextError, route_metrics
from solver_coordination.profiles.ordered_binary_route import scaled_int

from ortools_service.engine.refinery_route import (
    RefineryRouteContextError,
    evaluate_refinery_candidates,
)


SOURCE_IDS = ("SOURCE_A", "SOURCE_B", "SOURCE_C")
FACTOR_NAMES = ("diesel_load", "diesel_product", "vgo_load", "vgo_product")
SOURCE_FACTORS = {
    "SOURCE_A": ("0.97", "1.03", "1.10", "0.95"),
    "SOURCE_B": ("1.04", "0.98", "0.92", "1.07"),
    "SOURCE_C": ("1.01", "1.06", "1.02", "0.99"),
}
SOURCE_PRICES = {
    "SOURCE_A": ("6.75", "8.40"),
    "SOURCE_B": ("5.10", "9.15"),
    "SOURCE_C": ("7.30", "6.20"),
}
ITEM_VALUES = (
    ("120.50", "1.25"),
    ("98.75", "1.00"),
    ("143.20", "1.50"),
    ("110.00", "0.75"),
    ("87.65", "1.10"),
    ("131.40", "1.30"),
)
ATMOSPHERIC_ROWS = (
    ("DIESEL_BASE_STREAM", "diesel_base", "18.40", None),
    ("VGO_BASE_STREAM", "vgo_base", "22.10", None),
    ("ROUTE_STREAM", "route_stream", "27.30", None),
    ("LIGHT_STREAM", "other", "12.20", "TANK_LIGHT_PRODUCT"),
    ("RESIDUE_STREAM", "other", "20.00", None),
)
# Each row: unit role, product, tank, yield with route, yield without route,
# fixed price (None uses the source price), feeds the VGO unit.
PRODUCT_ROWS = (
    ("diesel", "DIESEL_PRODUCT", "TANK_DIESEL_PRODUCT", "62.50", "48.00", None, False),
    ("diesel", "DIESEL_HEAVY_CUT", None, "21.50", "35.00", "2.10", True),
    # Special-tank products never count against ordinary tank capacity.
    ("diesel", "DIESEL_SPECIAL_CUT", "TANK_DIESEL", "4.00", "5.00", "1.00", False),
    ("vgo", "VGO_PRODUCT", "TANK_VGO_PRODUCT", "71.25", "55.50", None, False),
    ("vgo", "VGO_GAS_CUT", None, "9.00", "12.00", "0.80", False),
)
ORDINARY_TANK_IDS = ("TANK_DIESEL_PRODUCT", "TANK_VGO_PRODUCT", "TANK_LIGHT_PRODUCT")
RANDOM_MONTHS = ("2099-01", "2099-02", "2096-02", "2099-04", "2099-12")
METRIC_TEXT = re.compile(r"^-?[0-9]+\.[0-9]{2}$")


def _candidate_assignments(count: int) -> tuple[tuple[str, tuple[str, ...]], ...]:
    assignments = [
        ("ALL_0", ("OPTION_0",) * count),
        ("ALL_1", ("OPTION_1",) * count),
    ]
    for boundary in range(1, count):
        assignments.append(
            (
                "OPTION_0_TO_OPTION_1_K{:04d}".format(boundary),
                ("OPTION_0",) * boundary + ("OPTION_1",) * (count - boundary),
            )
        )
    for boundary in range(1, count):
        assignments.append(
            (
                "OPTION_1_TO_OPTION_0_K{:04d}".format(boundary),
                ("OPTION_1",) * boundary + ("OPTION_0",) * (count - boundary),
            )
        )
    return tuple(assignments)


def _item(index: int, source_id: str, input_tons: str, process_days: str) -> dict[str, Any]:
    return {
        "item_id": "ITEM_SYNTHETIC_{:04d}".format(index),
        "item_order": index,
        "source_id": source_id,
        "input_tons": input_tons,
        "process_days": process_days,
    }


def _atmospheric_row(
    source_id: str,
    product_id: str,
    feed_role: str,
    yield_percent: str,
    tank_id: str | None,
) -> dict[str, Any]:
    return {
        "source_id": source_id,
        "product_id": product_id,
        "feed_role": feed_role,
        "yield_percent": yield_percent,
        "tank_id": tank_id,
    }


def _product_row(
    source_id: str,
    product: tuple[str, str, str | None],
    yields: tuple[str, str],
    price: str,
    feeds_vgo: bool,
) -> dict[str, Any]:
    unit_role, product_id, tank_id = product
    return {
        "source_id": source_id,
        "unit_role": unit_role,
        "product_id": product_id,
        "tank_id": tank_id,
        "yield_with_route_percent": yields[0],
        "yield_without_route_percent": yields[1],
        "price_per_ton": price,
        "feeds_vgo": feeds_vgo,
    }


def _unit(role: str, daily_capacity: str, feed_cost: str) -> dict[str, str]:
    return {
        "unit_role": role,
        "daily_capacity_tons": daily_capacity,
        "feed_cost_per_ton": feed_cost,
    }


def _tank(
    tank_id: str,
    kind: str,
    available: str,
    inventory: tuple[str, str, str],
) -> dict[str, str]:
    current, minimum, maximum = inventory
    return {
        "tank_id": tank_id,
        "kind": kind,
        "available_capacity_tons": available,
        "current_inventory_tons": current,
        "minimum_inventory_tons": minimum,
        "maximum_inventory_tons": maximum,
    }


def _energy(role: str, consumption: str, price: str) -> dict[str, str]:
    return {"unit_role": role, "consumption_per_ton": consumption, "price_per_unit": price}


def _route_context(
    *,
    month: str,
    batch_policy: str,
    items: list[dict[str, Any]],
    factors: dict[str, dict[str, str]],
    tables: dict[str, list[dict[str, Any]]],
) -> dict[str, Any]:
    return {
        "schema_version": "refinery_route_context.v1",
        "profile_id": "refinery_route.v1",
        "metric_scale": 100,
        "rounding": "ROUND_HALF_EVEN",
        "plan_month": month,
        "production_condition": "NO_JET",
        "items": items,
        "model": {
            "option_routes": {"OPTION_0": "diesel", "OPTION_1": "vgo"},
            "special_tanks": {"diesel": "TANK_DIESEL", "vgo": "TANK_VGO"},
            "constraint_policy": {
                "batch_unit_load": batch_policy,
                "monthly_unit_load": "hard",
                "tank_capacity": "hard",
            },
            "correction_factors": factors,
        },
        "tables": tables,
    }


def _context(
    *,
    month: str = "2099-03",
    item_count: int = 4,
    batch_policy: str = "advisory",
    sources: tuple[str, ...] = SOURCE_IDS[:2],
) -> dict[str, Any]:
    items = []
    for index in range(item_count):
        input_tons, process_days = ITEM_VALUES[index]
        items.append(_item(index + 1, sources[index % len(sources)], input_tons, process_days))
    atmospheric = []
    products = []
    factors = {}
    for source_id in sources:
        for product_id, feed_role, yield_percent, tank_id in ATMOSPHERIC_ROWS:
            atmospheric.append(_atmospheric_row(source_id, product_id, feed_role, yield_percent, tank_id))
        diesel_price, vgo_price = SOURCE_PRICES[source_id]
        for role, product_id, tank_id, with_route, without_route, price, feeds_vgo in PRODUCT_ROWS:
            if price is None:
                price = diesel_price if role == "diesel" else vgo_price
            products.append(
                _product_row(source_id, (role, product_id, tank_id), (with_route, without_route), price, feeds_vgo)
            )
        factors[source_id] = dict(zip(FACTOR_NAMES, SOURCE_FACTORS[source_id]))
    tables = {
        "atmospheric_yields": atmospheric,
        "unit_product_yields": products,
        "units": [
            _unit("atmospheric", "900.00", "0.00"),
            _unit("diesel", "450.00", "0.35"),
            _unit("vgo", "500.00", "0.42"),
        ],
        "tanks": [
            _tank("TANK_DIESEL", "special", "100000.00", ("4200.00", "1000.00", "9000.00")),
            _tank("TANK_VGO", "special", "100000.00", ("5100.00", "800.00", "9500.00")),
            _tank("TANK_DIESEL_PRODUCT", "ordinary", "400.00", ("0.00", "0.00", "100000.00")),
            _tank("TANK_VGO_PRODUCT", "ordinary", "450.00", ("0.00", "0.00", "100000.00")),
            _tank("TANK_LIGHT_PRODUCT", "ordinary", "300.00", ("0.00", "0.00", "100000.00")),
        ],
        "energy_costs": [
            _energy("diesel", "0.031", "12.50"),
            _energy("diesel", "0.0042", "88.00"),
            _energy("vgo", "0.027", "12.50"),
        ],
    }
    return _route_context(
        month=month,
        batch_policy=batch_policy,
        items=items,
        factors=factors,
        tables=tables,
    )


def _amount(rng: random.Random, low: int, high: int, places: int = 2) -> str:
    return format(Decimal(rng.randint(low, high)).scaleb(-places), "f")


def _random_context(seed: int) -> dict[str, Any]:
    rng = random.Random(seed)
    sources = SOURCE_IDS[: rng.randint(1, 3)]
    items = []
    for index in range(rng.randint(1, 6)):
        items.append(
            _item(index + 1, rng.choice(sources), _amount(rng, 5000, 20000), _amount(rng, 50, 300))
        )
    price_cap = rng.choice((60, 1200))
    atmospheric = []
    products = []
    factors = {}
    for source_id in sources:
        for product_id, feed_role, _yield_percent, tank_id in ATMOSPHERIC_ROWS:
            if feed_role == "other":
                tank_id = rng.choice((None, "TANK_LIGHT_PRODUCT", "TANK_DIESEL"))
            atmospheric.append(
                _atmospheric_row(source_id, product_id, feed_role, _amount(rng, 0, 4000), tank_id)
            )
        for role, product_id, tank_id, _with_route, _without_route, _price, _feeds in PRODUCT_ROWS:
            yields = (_amount(rng, 0, 8000), _amount(rng, 0, 8000))
            products.append(
                _product_row(
                    source_id,
                    (role, product_id, rng.choice((tank_id, None))),
                    yields,
                    _amount(rng, 0, price_cap),
                    role == "diesel" and rng.random() < 0.5,
                )
            )
        factors[source_id] = {}
        for name in FACTOR_NAMES:
            factors[source_id][name] = _amount(rng, 80, 120)
    tanks = []
    for tank_id in ("TANK_DIESEL", "TANK_VGO"):
        minimum = rng.randint(0, 200000)
        maximum = minimum + rng.randint(1000, 800000)
        current = rng.randint(minimum, maximum)
        inventory = (current, minimum, maximum)
        texts = tuple(format(Decimal(value).scaleb(-2), "f") for value in inventory)
        tanks.append(_tank(tank_id, "special", "100000.00", texts))
    for tank_id in ORDINARY_TANK_IDS:
        tanks.append(_tank(tank_id, "ordinary", _amount(rng, 500, 20000), ("0.00", "0.00", "100000.00")))
    energy = []
    for role in ("diesel", "vgo"):
        for _index in range(rng.randint(0, 3)):
            energy.append(_energy(role, _amount(rng, 0, 500, 4), _amount(rng, 0, 10000)))
    tables = {
        "atmospheric_yields": atmospheric,
        "unit_product_yields": products,
        "units": [
            _unit("atmospheric", _amount(rng, 5000, 40000), _amount(rng, 0, 100)),
            _unit("diesel", _amount(rng, 2000, 20000), _amount(rng, 0, 100)),
            _unit("vgo", _amount(rng, 2000, 20000), _amount(rng, 0, 100)),
        ],
        "tanks": tanks,
        "energy_costs": energy,
    }
    return _route_context(
        month=rng.choice(RANDOM_MONTHS),
        batch_policy=rng.choice(("hard", "advisory")),
        items=items,
        factors=factors,
        tables=tables,
    )


def _problem(context: dict[str, Any]) -> dict[str, Any]:
    item_ids = []
    for item in context["items"]:
        item_ids.append(item["item_id"])
    candidates = []
    for rank, (candidate_id, options) in enumerate(_candidate_assignments(len(item_ids))):
        candidates.append(
            {
                "candidate_id": candidate_id,
                "eligible": True,
                "assignment": dict(zip(item_ids, options)),
                "metrics": {
                    "primary_score": 0,
                    "transition_count": 0,
                    "safety_margin": 0,
                    "candidate_rank": rank,
                },
            }
        )
    return {
        "schema_version": "solver.problem.v1",
        "problem_family": "binary_ordered_route",
        "family_version": "1.0",
        "payload": {
            "parameters": {
                "candidate_selection": {
                    "candidate_count": len(candidates),
                    "candidates": candidates,
                },
                "domain_evaluation": context,
            },
        },
    }


def _engine_candidates(context: dict[str, Any]) -> list[dict[str, Any]]:
    # The solver evaluates on a fresh thread's default Decimal context.
    with localcontext(Context()):
        candidates, _certificate = evaluate_refinery_candidates(_problem(deepcopy(context)))
    return candidates


def _mirror(context: dict[str, Any]) -> dict[str, dict[str, Any]]:
    return route_metrics(deepcopy(context), _candidate_assignments(len(context["items"])))


def _assert_parity(context: dict[str, Any]) -> dict[str, dict[str, Any]]:
    expected = _engine_candidates(context)
    actual = _mirror(context)
    assert list(actual) == [candidate["candidate_id"] for candidate in expected]
    for candidate in expected:
        mirrored = actual[candidate["candidate_id"]]
        assert set(mirrored) == {"eligible", "primary_score", "safety_margin"}
        assert mirrored["eligible"] is candidate["eligible"]
        for field in ("primary_score", "safety_margin"):
            text = mirrored[field]
            assert isinstance(text, str)
            assert METRIC_TEXT.fullmatch(text)
            assert scaled_int(text, scale=100, field_name=field) == candidate["metrics"][field]
    return actual


def _eligibility(metrics: dict[str, dict[str, Any]]) -> dict[str, bool]:
    return {candidate_id: candidate["eligible"] for candidate_id, candidate in metrics.items()}


def _set_factor(context: dict[str, Any], name: str, value: str) -> None:
    for factors in context["model"]["correction_factors"].values():
        factors[name] = value


def _tank_row(context: dict[str, Any], tank_id: str) -> dict[str, Any]:
    for tank in context["tables"]["tanks"]:
        if tank["tank_id"] == tank_id:
            return tank
    raise KeyError(tank_id)


def _unit_row(context: dict[str, Any], role: str) -> dict[str, Any]:
    for unit in context["tables"]["units"]:
        if unit["unit_role"] == role:
            return unit
    raise KeyError(role)


def test_base_context_is_fully_eligible_and_matches_the_engine() -> None:
    metrics = _assert_parity(_context())

    assert set(_eligibility(metrics).values()) == {True}
    assert len({candidate["primary_score"] for candidate in metrics.values()}) > 1


@pytest.mark.parametrize("month", ["2099-02", "2096-02", "2099-04", "2099-12"])
def test_calendar_month_lengths_match_the_engine(month: str) -> None:
    _assert_parity(_context(month=month))


@pytest.mark.parametrize("item_count", [1, 2, 3, 4])
@pytest.mark.parametrize("batch_policy", ["hard", "advisory"])
def test_item_counts_and_batch_policies_match_the_engine(item_count: int, batch_policy: str) -> None:
    metrics = _assert_parity(_context(item_count=item_count, batch_policy=batch_policy))

    assert len(metrics) == 2 * item_count


def test_three_sources_match_the_engine() -> None:
    _assert_parity(_context(sources=SOURCE_IDS))


def test_batch_overload_only_rejects_candidates_under_the_hard_policy() -> None:
    advisory = _context(batch_policy="advisory")
    hard = _context(batch_policy="hard")
    for context in (advisory, hard):
        _unit_row(context, "diesel")["daily_capacity_tons"] = "40.00"

    advisory_eligibility = _eligibility(_assert_parity(advisory))
    hard_eligibility = _eligibility(_assert_parity(hard))

    assert set(advisory_eligibility.values()) == {True}
    assert hard_eligibility["ALL_0"] is False
    assert hard_eligibility["ALL_1"] is True


def test_monthly_vgo_capacity_violation_matches_the_engine() -> None:
    context = _context()
    _unit_row(context, "vgo")["daily_capacity_tons"] = "5.00"

    eligibility = _eligibility(_assert_parity(context))

    assert eligibility["ALL_0"] is True
    assert eligibility["ALL_1"] is False


def test_ordinary_tank_violation_matches_the_engine() -> None:
    context = _context()
    _tank_row(context, "TANK_DIESEL_PRODUCT")["available_capacity_tons"] = "20.00"

    eligibility = _eligibility(_assert_parity(context))

    assert eligibility["ALL_0"] is False
    assert eligibility["ALL_1"] is True


def test_special_tank_below_minimum_matches_the_engine() -> None:
    context = _context()
    _set_factor(context, "diesel_load", "0.80")
    _tank_row(context, "TANK_DIESEL")["current_inventory_tons"] = "1000.50"

    metrics = _assert_parity(context)

    assert set(_eligibility(metrics).values()) == {False}
    assert all(candidate["safety_margin"].startswith("-") for candidate in metrics.values())


def test_special_tank_above_maximum_matches_the_engine() -> None:
    context = _context()
    _set_factor(context, "vgo_load", "1.25")
    _tank_row(context, "TANK_VGO")["current_inventory_tons"] = "9499.50"

    metrics = _assert_parity(context)

    assert set(_eligibility(metrics).values()) == {False}


def test_negative_profit_matches_the_engine() -> None:
    context = _context()
    for row in context["tables"]["unit_product_yields"]:
        row["price_per_ton"] = "0.00"

    metrics = _assert_parity(context)

    assert all(candidate["primary_score"].startswith("-") for candidate in metrics.values())


def test_negative_energy_consumption_credits_the_cost_and_matches_the_engine() -> None:
    """Recovered energy is recorded as negative consumption and lowers the energy cost."""
    baseline = _mirror(_context())
    context = _context()
    context["tables"]["energy_costs"].append(_energy("diesel", "-0.0150", "12.50"))

    metrics = _assert_parity(context)

    for candidate_id, candidate in metrics.items():
        assert Decimal(candidate["primary_score"]) > Decimal(baseline[candidate_id]["primary_score"])


@pytest.mark.parametrize(("price", "expected"), [("0.125", "0.12"), ("0.135", "0.14")])
def test_half_even_ties_match_the_engine(price: str, expected: str) -> None:
    context = _context(item_count=1, sources=("SOURCE_A",))
    context["items"][0]["input_tons"] = "1.00"
    context["model"]["correction_factors"]["SOURCE_A"] = dict.fromkeys(FACTOR_NAMES, "1")
    context["tables"]["atmospheric_yields"] = [
        _atmospheric_row("SOURCE_A", "ROUTE_STREAM", "route_stream", "100", None)
    ]
    context["tables"]["unit_product_yields"] = [
        _product_row("SOURCE_A", ("diesel", "DIESEL_PRODUCT", None), ("100", "0"), price, False),
        _product_row("SOURCE_A", ("vgo", "VGO_PRODUCT", None), ("0", "0"), "0", False),
    ]
    for unit in context["tables"]["units"]:
        unit["feed_cost_per_ton"] = "0"
    context["tables"]["energy_costs"] = []

    metrics = _assert_parity(context)

    assert metrics["ALL_0"]["primary_score"] == expected
    assert metrics["ALL_1"]["primary_score"] == "0.00"


def test_mirror_ignores_the_callers_decimal_context() -> None:
    context = _context()
    expected = _mirror(context)

    with localcontext(Context(prec=6, rounding=ROUND_DOWN)):
        actual = _mirror(context)

    assert actual == expected
    _assert_parity(context)


def test_mirror_rejects_a_metric_scale_the_worker_cannot_publish() -> None:
    context = _context()
    context["metric_scale"] = 1000

    with pytest.raises(RouteMetricsContextError, match="metric_scale"):
        _mirror(context)


@pytest.mark.parametrize(
    "candidates",
    [
        [("ALL_0", ("OPTION_0",) * 3)],
        [("ALL_0", ("OPTION_0",) * 5)],
        [("ALL_0", ("OPTION_2",) * 4)],
    ],
)
def test_mirror_rejects_invalid_candidate_assignments(candidates: list[tuple[str, tuple[str, ...]]]) -> None:
    with pytest.raises(RouteMetricsContextError, match="candidate assignment"):
        route_metrics(_context(), candidates)


@pytest.mark.parametrize(
    ("path", "value"),
    [
        (("plan_month",), "2099-13"),
        (("rounding",), "ROUND_HALF_UP"),
        (("production_condition",), "OTHER"),
        (("items",), []),
        (("model", "special_tanks", "diesel"), "TANK_DIESEL_PRODUCT"),
        (("model", "constraint_policy", "monthly_unit_load"), "advisory"),
        (("model", "correction_factors", "SOURCE_A", "diesel_load"), "0"),
        (("tables", "units"), []),
        (("tables", "energy_costs"), [_energy("atmospheric", "1", "1")]),
        (("tables", "energy_costs"), [_energy("diesel", "1", "-1")]),
        (("tables", "tanks", 0, "current_inventory_tons"), "999999.00"),
    ],
)
def test_mirror_and_engine_reject_the_same_invalid_contexts(path: tuple[Any, ...], value: Any) -> None:
    context = _context()
    target: Any = context
    for key in path[:-1]:
        target = target[key]
    target[path[-1]] = value

    with pytest.raises(RefineryRouteContextError):
        _engine_candidates(context)
    with pytest.raises(RouteMetricsContextError):
        _mirror(context)


@pytest.mark.parametrize("seed", range(200))
def test_seeded_random_contexts_match_the_engine(seed: int) -> None:
    _assert_parity(_random_context(seed))


def test_seeded_random_contexts_cover_both_outcomes_and_negative_scores() -> None:
    eligible_values = set()
    negative_scores = 0
    for seed in range(200):
        for candidate in _mirror(_random_context(seed)).values():
            eligible_values.add(candidate["eligible"])
            if candidate["primary_score"].startswith("-"):
                negative_scores += 1

    assert eligible_values == {True, False}
    assert negative_scores > 0
