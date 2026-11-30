# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Consumer-side route metrics for declarative knowledge-package evaluators.

This module deliberately mirrors the arithmetic of the standalone solver's
refinery-route engine.  Declarative packages carry no formulas, so the route
fact worker derives ``route_metrics`` here from the same frozen
``refinery_route_context`` that the solver later recomputes.  The verifier
compares both results digit for digit, so every parser and evaluation step
below keeps the engine's operation order and Decimal context.  Plugin backend
production code must not import the engine package; a parity test owns the
equivalence instead, and any engine change must be mirrored here.
"""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import date
from decimal import (
    Context,
    Decimal,
    DecimalException,
    DivisionByZero,
    InvalidOperation,
    Overflow,
    ROUND_HALF_EVEN,
    localcontext,
)
import re
from typing import Any, Mapping


_UNIT_ROLES = ("atmospheric", "diesel", "vgo")
_CONTEXT_SCHEMA = "refinery_route_context.v1"
_PROFILE_ID = "refinery_route.v1"
_METRIC_SCALE = 100
_METRIC_PLACES = 2
_MONTH_RE = re.compile(r"^(?P<year>[0-9]{4})-(?P<month>0[1-9]|1[0-2])$")
_DECIMAL_RE = re.compile(
    r"^[+-]?(?:(?:[0-9]+(?:\.[0-9]*)?)|(?:\.[0-9]+))(?:[eE][+-]?[0-9]+)?$"
)
_INT64_MIN = -(2**63)
_INT64_MAX = 2**63 - 1
# The solver evaluates on a fresh thread's default Decimal context.  Pin the
# same settings so a caller's context can never change the mirrored digits.
_ENGINE_DECIMAL_CONTEXT = Context(
    prec=28,
    rounding=ROUND_HALF_EVEN,
    Emin=-999999,
    Emax=999999,
    capitals=1,
    clamp=0,
    flags=[],
    traps=[InvalidOperation, DivisionByZero, Overflow],
)


class RouteMetricsContextError(ValueError):
    """The frozen refinery context is incomplete or internally inconsistent."""


@dataclass(frozen=True)
class _Item:
    item_id: str
    order: int
    source_id: str
    input_tons: Decimal
    process_days: Decimal


@dataclass(frozen=True)
class _Unit:
    role: str
    daily_capacity: Decimal
    feed_cost: Decimal


@dataclass(frozen=True)
class _Tank:
    tank_id: str
    kind: str
    available_capacity: Decimal
    current_inventory: Decimal
    minimum_inventory: Decimal
    maximum_inventory: Decimal


@dataclass(frozen=True)
class _Context:
    metric_scale: int
    plan_month: str
    calendar_days: int
    items: tuple[_Item, ...]
    option_routes: Mapping[str, str]
    special_tanks: Mapping[str, str]
    batch_unit_policy: str
    correction_factors: Mapping[str, Mapping[str, Decimal]]
    atmospheric_yields: Mapping[str, tuple[Mapping[str, Any], ...]]
    product_yields: Mapping[tuple[str, str], tuple[Mapping[str, Any], ...]]
    units: Mapping[str, _Unit]
    tanks: Mapping[str, _Tank]
    energy_costs: Mapping[str, tuple[tuple[Decimal, Decimal], ...]]


@dataclass(frozen=True)
class _BatchEvaluation:
    item: _Item
    route: str
    profit: Decimal
    atmospheric_input: Decimal
    diesel_raw_feed: Decimal
    diesel_effective_load: Decimal
    vgo_raw_feed: Decimal
    vgo_effective_load: Decimal
    ordinary_tank_daily_inputs: Mapping[str, Decimal]
    batch_unit_loads: Mapping[str, tuple[Decimal, Decimal]]


def _required_text(value: Any, field: str) -> str:
    if not isinstance(value, str) or not value or value != value.strip():
        raise RouteMetricsContextError("{} must be canonical text".format(field))
    return value


def _decimal(
    value: Any,
    field: str,
    *,
    positive: bool = False,
    nonnegative: bool = False,
) -> Decimal:
    if isinstance(value, bool) or not isinstance(value, (str, int)):
        raise RouteMetricsContextError("{} must be a decimal string".format(field))
    text = str(value)
    if len(text) > 96 or _DECIMAL_RE.fullmatch(text) is None:
        raise RouteMetricsContextError("{} must be a decimal string".format(field))
    try:
        parsed = Decimal(text)
    except (DecimalException, ValueError) as exc:
        raise RouteMetricsContextError("{} is invalid".format(field)) from exc
    if not parsed.is_finite():
        raise RouteMetricsContextError("{} must be finite".format(field))
    if positive and parsed <= 0:
        raise RouteMetricsContextError("{} must be positive".format(field))
    if nonnegative and parsed < 0:
        raise RouteMetricsContextError("{} must be nonnegative".format(field))
    return parsed


def _mapping(value: Any, field: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise RouteMetricsContextError("{} must be an object".format(field))
    return value


def _array(value: Any, field: str) -> tuple[Any, ...]:
    if not isinstance(value, (list, tuple)):
        raise RouteMetricsContextError("{} must be an array".format(field))
    return tuple(value)


def _calendar_days(plan_month: str) -> int:
    match = _MONTH_RE.fullmatch(plan_month)
    if match is None:
        raise RouteMetricsContextError("plan_month must use YYYY-MM")
    year = int(match.group("year"))
    month = int(match.group("month"))
    if month == 12:
        following = date(year + 1, 1, 1)
    else:
        following = date(year, month + 1, 1)
    return (following - date(year, month, 1)).days


def _items(raw: Any) -> tuple[_Item, ...]:
    values = _array(raw, "items")
    if not 1 <= len(values) <= 64:
        raise RouteMetricsContextError("items must contain between 1 and 64 entries")
    result: list[_Item] = []
    seen: set[str] = set()
    for expected_order, raw_item in enumerate(values, start=1):
        item = _mapping(raw_item, "item")
        if set(item) != {
            "item_id",
            "item_order",
            "source_id",
            "input_tons",
            "process_days",
        }:
            raise RouteMetricsContextError("item fields are invalid")
        item_id = _required_text(item.get("item_id"), "item_id")
        source_id = _required_text(item.get("source_id"), "source_id")
        order = item.get("item_order")
        if isinstance(order, bool) or not isinstance(order, int) or order != expected_order:
            raise RouteMetricsContextError("item_order must be contiguous from one")
        if item_id in seen:
            raise RouteMetricsContextError("item_id values must be unique")
        seen.add(item_id)
        result.append(
            _Item(
                item_id=item_id,
                order=order,
                source_id=source_id,
                input_tons=_decimal(item.get("input_tons"), "input_tons", positive=True),
                process_days=_decimal(
                    item.get("process_days"), "process_days", positive=True
                ),
            )
        )
    return tuple(result)


def _units(raw: Any) -> Mapping[str, _Unit]:
    values = _array(raw, "tables.units")
    result: dict[str, _Unit] = {}
    for raw_unit in values:
        unit = _mapping(raw_unit, "unit")
        if set(unit) != {
            "unit_role",
            "daily_capacity_tons",
            "feed_cost_per_ton",
        }:
            raise RouteMetricsContextError("unit fields are invalid")
        role = _required_text(unit.get("unit_role"), "unit_role")
        if role not in _UNIT_ROLES or role in result:
            raise RouteMetricsContextError("unit roles are invalid")
        result[role] = _Unit(
            role=role,
            daily_capacity=_decimal(
                unit.get("daily_capacity_tons"),
                "daily_capacity_tons",
                positive=True,
            ),
            feed_cost=_decimal(
                unit.get("feed_cost_per_ton"),
                "feed_cost_per_ton",
                nonnegative=True,
            ),
        )
    if set(result) != set(_UNIT_ROLES):
        raise RouteMetricsContextError("all refinery unit roles are required")
    return result


def _tanks(raw: Any) -> Mapping[str, _Tank]:
    values = _array(raw, "tables.tanks")
    result: dict[str, _Tank] = {}
    for raw_tank in values:
        tank = _mapping(raw_tank, "tank")
        if set(tank) != {
            "tank_id",
            "kind",
            "available_capacity_tons",
            "current_inventory_tons",
            "minimum_inventory_tons",
            "maximum_inventory_tons",
        }:
            raise RouteMetricsContextError("tank fields are invalid")
        tank_id = _required_text(tank.get("tank_id"), "tank_id")
        kind = _required_text(tank.get("kind"), "tank kind")
        if tank_id in result or kind not in {"ordinary", "special"}:
            raise RouteMetricsContextError("tank identity is invalid")
        minimum = _decimal(
            tank.get("minimum_inventory_tons"),
            "minimum_inventory_tons",
            nonnegative=True,
        )
        maximum = _decimal(
            tank.get("maximum_inventory_tons"),
            "maximum_inventory_tons",
            positive=True,
        )
        current = _decimal(
            tank.get("current_inventory_tons"),
            "current_inventory_tons",
            nonnegative=True,
        )
        if maximum <= minimum or current < minimum or current > maximum:
            raise RouteMetricsContextError("tank inventory bounds are invalid")
        result[tank_id] = _Tank(
            tank_id=tank_id,
            kind=kind,
            available_capacity=_decimal(
                tank.get("available_capacity_tons"),
                "available_capacity_tons",
                positive=True,
            ),
            current_inventory=current,
            minimum_inventory=minimum,
            maximum_inventory=maximum,
        )
    if not result:
        raise RouteMetricsContextError("at least one tank is required")
    return result


def _atmospheric_yields(
    raw: Any, tanks: Mapping[str, _Tank]
) -> Mapping[str, tuple[Mapping[str, Any], ...]]:
    values = _array(raw, "tables.atmospheric_yields")
    grouped: dict[str, list[Mapping[str, Any]]] = defaultdict(list)
    seen: set[tuple[str, str]] = set()
    for raw_row in values:
        row = _mapping(raw_row, "atmospheric yield")
        if set(row) != {
            "source_id",
            "product_id",
            "feed_role",
            "yield_percent",
            "tank_id",
        }:
            raise RouteMetricsContextError("atmospheric yield fields are invalid")
        source_id = _required_text(row.get("source_id"), "source_id")
        product_id = _required_text(row.get("product_id"), "product_id")
        feed_role = _required_text(row.get("feed_role"), "feed_role")
        if feed_role not in {"diesel_base", "vgo_base", "route_stream", "other"}:
            raise RouteMetricsContextError("atmospheric feed role is invalid")
        identity = (source_id, product_id)
        if identity in seen:
            raise RouteMetricsContextError("atmospheric yield rows are duplicated")
        seen.add(identity)
        tank_id = row.get("tank_id")
        if tank_id is not None:
            tank_id = _required_text(tank_id, "tank_id")
            if tank_id not in tanks:
                raise RouteMetricsContextError("atmospheric tank is unknown")
        grouped[source_id].append(
            {
                "product_id": product_id,
                "feed_role": feed_role,
                "yield_percent": _decimal(
                    row.get("yield_percent"), "yield_percent", nonnegative=True
                ),
                "tank_id": tank_id,
            }
        )
    return {source: tuple(rows) for source, rows in grouped.items()}


def _product_yields(
    raw: Any, tanks: Mapping[str, _Tank]
) -> Mapping[tuple[str, str], tuple[Mapping[str, Any], ...]]:
    values = _array(raw, "tables.unit_product_yields")
    grouped: dict[tuple[str, str], list[Mapping[str, Any]]] = defaultdict(list)
    seen: set[tuple[str, str, str]] = set()
    for raw_row in values:
        row = _mapping(raw_row, "unit product yield")
        if set(row) != {
            "source_id",
            "unit_role",
            "product_id",
            "tank_id",
            "yield_with_route_percent",
            "yield_without_route_percent",
            "price_per_ton",
            "feeds_vgo",
        }:
            raise RouteMetricsContextError("unit product yield fields are invalid")
        source_id = _required_text(row.get("source_id"), "source_id")
        role = _required_text(row.get("unit_role"), "unit_role")
        product_id = _required_text(row.get("product_id"), "product_id")
        if role not in {"diesel", "vgo"}:
            raise RouteMetricsContextError("product yield unit role is invalid")
        identity = (source_id, role, product_id)
        if identity in seen:
            raise RouteMetricsContextError("unit product yield rows are duplicated")
        seen.add(identity)
        tank_id = row.get("tank_id")
        if tank_id is not None:
            tank_id = _required_text(tank_id, "tank_id")
            if tank_id not in tanks:
                raise RouteMetricsContextError("product tank is unknown")
        feeds_vgo = row.get("feeds_vgo")
        if not isinstance(feeds_vgo, bool):
            raise RouteMetricsContextError("feeds_vgo must be boolean")
        grouped[(source_id, role)].append(
            {
                "product_id": product_id,
                "tank_id": tank_id,
                "yield_with_route": _decimal(
                    row.get("yield_with_route_percent"),
                    "yield_with_route_percent",
                    nonnegative=True,
                ),
                "yield_without_route": _decimal(
                    row.get("yield_without_route_percent"),
                    "yield_without_route_percent",
                    nonnegative=True,
                ),
                "price": _decimal(
                    row.get("price_per_ton"), "price_per_ton", nonnegative=True
                ),
                "feeds_vgo": feeds_vgo,
            }
        )
    return {identity: tuple(rows) for identity, rows in grouped.items()}


def _energy_costs(raw: Any) -> Mapping[str, tuple[tuple[Decimal, Decimal], ...]]:
    values = _array(raw, "tables.energy_costs")
    grouped: dict[str, list[tuple[Decimal, Decimal]]] = defaultdict(list)
    for raw_row in values:
        row = _mapping(raw_row, "energy cost")
        if set(row) != {"unit_role", "consumption_per_ton", "price_per_unit"}:
            raise RouteMetricsContextError("energy cost fields are invalid")
        role = _required_text(row.get("unit_role"), "unit_role")
        if role not in {"diesel", "vgo"}:
            raise RouteMetricsContextError("energy unit role is invalid")
        grouped[role].append(
            (
                # Negative consumption is recovered or exported energy
                # (steam, hot water, condensate) and credits the energy cost.
                _decimal(row.get("consumption_per_ton"), "consumption_per_ton"),
                _decimal(
                    row.get("price_per_unit"),
                    "price_per_unit",
                    nonnegative=True,
                ),
            )
        )
    return {role: tuple(rows) for role, rows in grouped.items()}


def _parse_route_context(raw_context: Any) -> _Context:
    raw = _mapping(raw_context, "domain_evaluation")
    if set(raw) != {
        "schema_version",
        "profile_id",
        "metric_scale",
        "rounding",
        "plan_month",
        "production_condition",
        "items",
        "model",
        "tables",
    }:
        raise RouteMetricsContextError("domain evaluation fields are invalid")
    if raw.get("schema_version") != _CONTEXT_SCHEMA:
        raise RouteMetricsContextError("domain evaluation schema is unsupported")
    if raw.get("profile_id") != _PROFILE_ID:
        raise RouteMetricsContextError("domain evaluation profile is unsupported")
    if raw.get("rounding") != "ROUND_HALF_EVEN":
        raise RouteMetricsContextError("domain rounding mode is unsupported")
    scale = raw.get("metric_scale")
    if isinstance(scale, bool) or not isinstance(scale, int) or not 1 <= scale <= 1_000_000:
        raise RouteMetricsContextError("metric_scale is invalid")
    if raw.get("production_condition") != "NO_JET":
        raise RouteMetricsContextError("production condition is unsupported")
    plan_month = _required_text(raw.get("plan_month"), "plan_month")
    items = _items(raw.get("items"))
    model = _mapping(raw.get("model"), "model")
    if set(model) != {
        "option_routes",
        "special_tanks",
        "constraint_policy",
        "correction_factors",
    }:
        raise RouteMetricsContextError("route model fields are invalid")
    option_routes = dict(_mapping(model.get("option_routes"), "option_routes"))
    if option_routes != {"OPTION_0": "diesel", "OPTION_1": "vgo"}:
        raise RouteMetricsContextError("option route mapping is unsupported")
    special_tanks = dict(_mapping(model.get("special_tanks"), "special_tanks"))
    if set(special_tanks) != {"diesel", "vgo"}:
        raise RouteMetricsContextError("special tank mapping is invalid")
    special_tanks = {
        role: _required_text(tank_id, "special tank")
        for role, tank_id in special_tanks.items()
    }
    policy = _mapping(model.get("constraint_policy"), "constraint_policy")
    if set(policy) != {"batch_unit_load", "monthly_unit_load", "tank_capacity"}:
        raise RouteMetricsContextError("constraint policy fields are invalid")
    if policy.get("batch_unit_load") not in {"hard", "advisory"}:
        raise RouteMetricsContextError("batch unit policy is invalid")
    if policy.get("monthly_unit_load") != "hard" or policy.get("tank_capacity") != "hard":
        raise RouteMetricsContextError("required hard constraints are missing")

    raw_factors = _mapping(model.get("correction_factors"), "correction_factors")
    factors: dict[str, Mapping[str, Decimal]] = {}
    factor_names = {"diesel_load", "diesel_product", "vgo_load", "vgo_product"}
    for source_id, raw_source_factors in raw_factors.items():
        source = _required_text(source_id, "correction source")
        source_factors = _mapping(raw_source_factors, "source correction factors")
        if set(source_factors) != factor_names:
            raise RouteMetricsContextError("source correction factors are incomplete")
        factors[source] = {
            name: _decimal(source_factors[name], name, positive=True)
            for name in factor_names
        }

    tables = _mapping(raw.get("tables"), "tables")
    if set(tables) != {
        "atmospheric_yields",
        "unit_product_yields",
        "units",
        "tanks",
        "energy_costs",
    }:
        raise RouteMetricsContextError("refinery table fields are invalid")
    tanks = _tanks(tables.get("tanks"))
    for role, tank_id in special_tanks.items():
        tank = tanks.get(tank_id)
        if tank is None or tank.kind != "special":
            raise RouteMetricsContextError("{} special tank is unavailable".format(role))
    atmospheric = _atmospheric_yields(tables.get("atmospheric_yields"), tanks)
    products = _product_yields(tables.get("unit_product_yields"), tanks)
    sources = {item.source_id for item in items}
    if any(
        source not in factors
        or source not in atmospheric
        or (source, "diesel") not in products
        or (source, "vgo") not in products
        for source in sources
    ):
        raise RouteMetricsContextError("business facts are missing for an input source")

    return _Context(
        metric_scale=scale,
        plan_month=plan_month,
        calendar_days=_calendar_days(plan_month),
        items=items,
        option_routes=option_routes,
        special_tanks=special_tanks,
        batch_unit_policy=str(policy["batch_unit_load"]),
        correction_factors=factors,
        atmospheric_yields=atmospheric,
        product_yields=products,
        units=_units(tables.get("units")),
        tanks=tanks,
        energy_costs=_energy_costs(tables.get("energy_costs")),
    )


def _energy_cost(context: _Context, role: str, effective_input: Decimal) -> Decimal:
    return sum(
        effective_input * consumption * price
        for consumption, price in context.energy_costs.get(role, ())
    )


def _batch_evaluation(context: _Context, item: _Item, option: str) -> _BatchEvaluation:
    route = context.option_routes[option]
    factors = context.correction_factors[item.source_id]
    atmospheric_outputs: list[tuple[Mapping[str, Any], Decimal]] = []
    diesel_raw_feed = Decimal(0)
    vgo_hc_feed = Decimal(0)
    ordinary_tank_inputs: dict[str, Decimal] = defaultdict(Decimal)
    for row in context.atmospheric_yields[item.source_id]:
        amount = item.input_tons * row["yield_percent"] / Decimal(100)
        atmospheric_outputs.append((row, amount))
        feed_role = row["feed_role"]
        if feed_role == "diesel_base" or (
            feed_role == "route_stream" and route == "diesel"
        ):
            diesel_raw_feed += amount
        elif feed_role == "vgo_base" or (
            feed_role == "route_stream" and route == "vgo"
        ):
            vgo_hc_feed += amount
        elif row["tank_id"] is not None:
            ordinary_tank_inputs[row["tank_id"]] += amount

    diesel_effective_load = diesel_raw_feed / factors["diesel_load"]
    diesel_product_input = diesel_raw_feed / factors["diesel_product"]
    diesel_intermediate = Decimal(0)
    product_value = Decimal(0)
    for row in context.product_yields[(item.source_id, "diesel")]:
        yield_percent = (
            row["yield_with_route"] if route == "diesel" else row["yield_without_route"]
        )
        amount = diesel_product_input * yield_percent / Decimal(100)
        product_value += amount * row["price"]
        if row["feeds_vgo"]:
            diesel_intermediate += amount
        if row["tank_id"] is not None:
            ordinary_tank_inputs[row["tank_id"]] += amount

    vgo_raw_feed = vgo_hc_feed + diesel_intermediate
    vgo_effective_load = vgo_hc_feed / factors["vgo_load"]
    vgo_product_input = vgo_raw_feed / factors["vgo_product"]
    for row in context.product_yields[(item.source_id, "vgo")]:
        yield_percent = (
            row["yield_with_route"] if route == "vgo" else row["yield_without_route"]
        )
        amount = vgo_product_input * yield_percent / Decimal(100)
        product_value += amount * row["price"]
        if row["tank_id"] is not None:
            ordinary_tank_inputs[row["tank_id"]] += amount

    feed_cost = (
        diesel_raw_feed * context.units["diesel"].feed_cost
        + vgo_hc_feed * context.units["vgo"].feed_cost
    )
    energy_cost = _energy_cost(
        context, "diesel", diesel_product_input
    ) + _energy_cost(context, "vgo", vgo_product_input)
    batch_unit_loads = {
        "atmospheric": (
            item.input_tons,
            context.units["atmospheric"].daily_capacity * item.process_days,
        ),
        "diesel": (
            diesel_effective_load,
            context.units["diesel"].daily_capacity * item.process_days,
        ),
        "vgo": (
            vgo_effective_load,
            context.units["vgo"].daily_capacity * item.process_days,
        ),
    }
    return _BatchEvaluation(
        item=item,
        route=route,
        profit=product_value - feed_cost - energy_cost,
        atmospheric_input=item.input_tons,
        diesel_raw_feed=diesel_raw_feed,
        diesel_effective_load=diesel_effective_load,
        vgo_raw_feed=vgo_hc_feed,
        vgo_effective_load=vgo_effective_load,
        ordinary_tank_daily_inputs={
            tank_id: amount / item.process_days
            for tank_id, amount in ordinary_tank_inputs.items()
            if context.tanks[tank_id].kind == "ordinary"
        },
        batch_unit_loads=batch_unit_loads,
    )


def _headroom(load: Decimal, capacity: Decimal) -> Decimal:
    if capacity <= 0:
        raise RouteMetricsContextError("capacity must be positive")
    return (capacity - load) / capacity


def _scaled_int(value: Decimal, scale: int, field: str) -> int:
    try:
        with localcontext() as context:
            context.prec = 80
            result = int(
                (value * Decimal(scale)).quantize(
                    Decimal("1"), rounding=ROUND_HALF_EVEN
                )
            )
    except (DecimalException, ValueError, OverflowError) as exc:
        raise RouteMetricsContextError("{} cannot be scaled".format(field)) from exc
    if not _INT64_MIN <= result <= _INT64_MAX:
        raise RouteMetricsContextError("{} exceeds int64".format(field))
    return result


def _special_tank_margins(
    context: _Context, batches: tuple[_BatchEvaluation, ...]
) -> tuple[list[Decimal], bool]:
    total_days = sum((batch.item.process_days for batch in batches), Decimal(0))
    if total_days <= 0:
        raise RouteMetricsContextError("total processing days must be positive")
    diesel_inflow = Decimal(0)
    diesel_outflow = Decimal(0)
    vgo_inflow = Decimal(0)
    vgo_outflow = Decimal(0)
    for batch in batches:
        diesel_inflow += batch.diesel_raw_feed
        diesel_outflow += batch.diesel_effective_load
        vgo_inflow += batch.vgo_raw_feed
        vgo_outflow += batch.vgo_effective_load
    rates = (
        ("diesel", (diesel_inflow / total_days, diesel_outflow / total_days)),
        ("vgo", (vgo_inflow / total_days, vgo_outflow / total_days)),
    )
    margins: list[Decimal] = []
    valid = True
    for role, (inflow, outflow) in rates:
        tank = context.tanks[context.special_tanks[role]]
        inventory = tank.current_inventory
        span = tank.maximum_inventory - tank.minimum_inventory
        for batch in batches:
            inventory += (inflow - outflow) * batch.item.process_days
            margins.extend(
                (
                    (inventory - tank.minimum_inventory) / span,
                    (tank.maximum_inventory - inventory) / span,
                )
            )
            if inventory < tank.minimum_inventory or inventory > tank.maximum_inventory:
                valid = False
    return margins, valid


def _evaluate_assignment(
    context: _Context,
    assignment: tuple[str, ...],
) -> tuple[bool, Decimal, Decimal]:
    batches = tuple(
        _batch_evaluation(context, item, option)
        for item, option in zip(context.items, assignment)
    )
    margins: list[Decimal] = []
    batch_units_ok = True
    ordinary_tanks_ok = True
    for batch in batches:
        for load, capacity in batch.batch_unit_loads.values():
            margin = _headroom(load, capacity)
            if context.batch_unit_policy == "hard":
                margins.append(margin)
            if load > capacity:
                batch_units_ok = False
        for tank_id, daily_input in batch.ordinary_tank_daily_inputs.items():
            tank = context.tanks[tank_id]
            margins.append(_headroom(daily_input, tank.available_capacity))
            if daily_input > tank.available_capacity:
                ordinary_tanks_ok = False

    monthly_loads = {
        "atmospheric": sum(
            (batch.atmospheric_input for batch in batches), Decimal(0)
        ),
        "diesel": sum(
            (batch.diesel_effective_load for batch in batches), Decimal(0)
        ),
        # Approved monthly VGO capacity uses raw HC feed, not corrected load.
        "vgo": sum((batch.vgo_raw_feed for batch in batches), Decimal(0)),
    }
    monthly_units_ok = True
    for role, load in monthly_loads.items():
        capacity = context.units[role].daily_capacity * context.calendar_days
        margins.append(_headroom(load, capacity))
        if load > capacity:
            monthly_units_ok = False

    special_margins, special_tanks_ok = _special_tank_margins(context, batches)
    margins.extend(special_margins)
    tanks_ok = ordinary_tanks_ok and special_tanks_ok
    eligible = monthly_units_ok and tanks_ok
    if context.batch_unit_policy == "hard":
        eligible = eligible and batch_units_ok
    profit = sum((batch.profit for batch in batches), Decimal(0))
    safety_margin = min(margins) * Decimal(100)
    return eligible, profit, safety_margin


def _metric_text(value: Decimal, field: str) -> str:
    scaled = _scaled_int(value, _METRIC_SCALE, field)
    return format(Decimal(scaled).scaleb(-_METRIC_PLACES), "f")


def route_metrics(
    raw_context: Mapping[str, Any],
    candidates: Iterable[tuple[str, Sequence[str]]],
) -> dict[str, dict[str, Any]]:
    """Return the worker's ``route_metrics`` candidates for one frozen context.

    Scores are two-decimal text whose metric-scale integers equal the solver
    engine's recomputed ``primary_score`` and ``safety_margin``.
    """
    try:
        with localcontext(_ENGINE_DECIMAL_CONTEXT):
            context = _parse_route_context(raw_context)
            if context.metric_scale != _METRIC_SCALE:
                raise RouteMetricsContextError("metric_scale is unsupported")
            result: dict[str, dict[str, Any]] = {}
            for candidate_id, raw_assignment in candidates:
                assignment = tuple(raw_assignment)
                if len(assignment) != len(context.items):
                    raise RouteMetricsContextError("candidate assignment is invalid")
                for option in assignment:
                    if option not in context.option_routes:
                        raise RouteMetricsContextError("candidate assignment is invalid")
                eligible, profit, safety_margin = _evaluate_assignment(context, assignment)
                result[candidate_id] = {
                    "eligible": eligible,
                    "primary_score": _metric_text(profit, "primary_score"),
                    "safety_margin": _metric_text(safety_margin, "safety_margin"),
                }
    except DecimalException as exc:
        raise RouteMetricsContextError("route metrics cannot be computed") from exc
    return result


__all__ = ["RouteMetricsContextError", "route_metrics"]
