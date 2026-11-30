# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

from copy import deepcopy
import hashlib
from typing import Any

import pytest
from solver_coordination.facts.declarative_evaluator import (
    DECLARATIVE_EVALUATOR_KIND,
    DECLARATION_NAMES,
    LEGACY_EVALUATOR_KIND,
    MAX_EVALUATOR_SOURCE_BYTES,
    TABLE_COLUMNS,
    DeclarativeEvaluatorContractError,
    classify_evaluator_source,
    normalize_crude_name,
    parse_declarative_evaluator,
)
from solver_coordination.facts.route_fact_worker import _solver_context_config
from solver_declarative_fixtures import (
    correction_factors,
    declaration_source,
    declaration_values,
    lookup_declaration_values,
)


_DELETE = object()
_LOOKUP_PATH = ("TABLE_SOURCES", "hydrogenation_product_yield", "fields", "RefineryUnitID")
_LEGACY_DEFINITIONS = (
    "class BatchPlan:\n    pass\n\n\n"
    "def build_report(tables, plans, *, plan_month):\n    return {}\n\n\n"
    "def load_tables():\n    return {}\n\n\n"
    "def normalize_crude_name(value):\n    return value\n"
)


def _mutated(path: tuple[str, ...], value: Any) -> dict[str, Any]:
    values = declaration_values()
    target: Any = values
    for key in path[:-1]:
        target = target[key]
    if value is _DELETE:
        del target[path[-1]]
    else:
        target[path[-1]] = deepcopy(value)
    return values


def test_valid_declaration_is_classified_and_frozen() -> None:
    source = declaration_source(declaration_values())

    declaration = parse_declarative_evaluator(source)

    assert classify_evaluator_source(source) == DECLARATIVE_EVALUATOR_KIND
    assert declaration.source_digest == hashlib.sha256(source).hexdigest()
    assert declaration.atmos_unit_id == "UNIT_ATMOS"
    assert declaration.atmos_diesel_feed == ("DIESEL_BASE",)
    assert dict(declaration.diesel_unit_ids) == {"UNIT_1": "DIESEL_1", "UNIT_2": "DIESEL_2"}
    assert declaration.rule_daily_capacities["CAP_DIESEL_2"] == 450.5
    assert set(declaration.correction_factors) == {"FeedA", "FEED_B"}
    assert declaration.solver_context["route_stream_products"] == ("ROUTE_STREAM",)
    assert set(declaration.table_sources) == set(TABLE_COLUMNS)
    yard = declaration.table_sources["crude_oil_yard"]
    assert yard.object_label == "SourceYard"
    assert dict(yard.fields) == {"OilYardID": "source_id", "CrudeOilYard Name": "source_name"}
    with pytest.raises(TypeError):
        declaration.diesel_unit_ids["UNIT_3"] = "DIESEL_3"
    with pytest.raises(TypeError):
        declaration.solver_context["special_tanks"]["diesel"] = "TANK_OTHER"


def test_module_view_exposes_every_declared_constant() -> None:
    declaration = parse_declarative_evaluator(declaration_source(declaration_values()))

    module = declaration.as_evaluator_module()

    for name in DECLARATION_NAMES:
        assert getattr(module, name) is getattr(declaration, name.lower())


def test_declaration_exposes_default_source_name_normalization() -> None:
    module = parse_declarative_evaluator(declaration_source(declaration_values())).as_evaluator_module()

    assert module.normalize_crude_name(" \uff26eed\u3000A ") == "FeedA"
    assert normalize_crude_name("Feed\tA\n") == "FeedA"


def test_set_collections_are_sorted_into_tuples() -> None:
    values = declaration_values()

    declaration = parse_declarative_evaluator(
        declaration_source(values, raw={"VGO_INTERMEDIATE_NAMES": "{'CUT_B', 'CUT_A'}"})
    )

    assert declaration.vgo_intermediate_names == ("CUT_A", "CUT_B")


def test_legacy_symbols_win_over_table_sources() -> None:
    source = declaration_source(declaration_values(), suffix="\n\n" + _LEGACY_DEFINITIONS)

    assert classify_evaluator_source(source) == LEGACY_EVALUATOR_KIND


def test_partial_legacy_symbols_do_not_make_a_legacy_evaluator() -> None:
    partial = "def load_tables():\n    return {}\n"

    assert classify_evaluator_source(partial.encode("utf-8")) is None
    assert classify_evaluator_source(b"TABLE_SOURCES = {}\n" + partial.encode("utf-8")) == (
        DECLARATIVE_EVALUATOR_KIND
    )


@pytest.mark.parametrize(
    "source",
    [
        b"",
        b"VALUE = 1\n",
        b"TABLE_SOURCES = {\n",
        b"\xff\xfeTABLE_SOURCES = {}\n",
        b"TABLE_SOURCES = {}\n" + b"#" * MAX_EVALUATOR_SOURCE_BYTES,
        b"TABLE_SOURCES: dict = {}\n",
    ],
)
def test_unrelated_or_unreadable_sources_are_not_classified(source: bytes) -> None:
    assert classify_evaluator_source(source) is None


@pytest.mark.parametrize(
    "suffix",
    [
        "import os\n",
        "def helper():\n    return 1\n",
        "OTHER_VALUE = 1\n",
        "ATMOS_UNIT_ID: str = 'UNIT_ATMOS'\n",
        "ATMOS_UNIT_ID = VGO_UNIT_ID = 'UNIT_ATMOS'\n",
        "'''A docstring that is not the first statement.'''\n",
        "from __future__ import division\n",
    ],
)
def test_declarations_reject_statements_other_than_literal_assignments(suffix: str) -> None:
    with pytest.raises(DeclarativeEvaluatorContractError, match="not a supported literal assignment"):
        parse_declarative_evaluator(declaration_source(declaration_values(), suffix=suffix))


def test_declarations_reject_repeated_assignments() -> None:
    source = declaration_source(declaration_values(), suffix="ATMOS_UNIT_ID = 'UNIT_ATMOS'\n")

    with pytest.raises(DeclarativeEvaluatorContractError, match="assigned more than once"):
        parse_declarative_evaluator(source)


def test_declarations_reject_non_literal_values() -> None:
    source = declaration_source(declaration_values(), raw={"ATMOS_UNIT_ID": "str('UNIT_ATMOS')"})

    with pytest.raises(DeclarativeEvaluatorContractError, match="ATMOS_UNIT_ID must be a literal value"):
        parse_declarative_evaluator(source)


def test_declarations_reject_duplicate_dictionary_keys() -> None:
    source = declaration_source(
        declaration_values(),
        raw={"DIESEL_UNIT_IDS": "{'UNIT_1': 'DIESEL_1', 'UNIT_1': 'DIESEL_2'}"},
    )

    with pytest.raises(DeclarativeEvaluatorContractError, match="DIESEL_UNIT_IDS contains a duplicate key"):
        parse_declarative_evaluator(source)


@pytest.mark.parametrize("name", DECLARATION_NAMES)
def test_declarations_require_every_declared_name(name: str) -> None:
    values = declaration_values()
    del values[name]

    with pytest.raises(DeclarativeEvaluatorContractError, match="missing: {}".format(name)):
        parse_declarative_evaluator(declaration_source(values))


def test_invalid_source_is_rejected() -> None:
    with pytest.raises(DeclarativeEvaluatorContractError, match="source is invalid"):
        parse_declarative_evaluator(b"TABLE_SOURCES = {\n")


@pytest.mark.parametrize(
    ("path", "value", "message"),
    [
        (("ATMOS_UNIT_ID",), " UNIT_ATMOS", "canonical text"),
        (("ATMOS_UNIT_ID",), "U" * 129, "canonical text"),
        (("ATMOS_UNIT_ID",), "UNIT\x07ATMOS", "canonical text"),
        (("ATMOS_UNIT_ID",), 7, "canonical text"),
        (("YIELD_ATMOS",), "yield`atmos", "backticks"),
        (("YIELD_ATMOS",), "ProductName", "collide with fixed columns"),
        (("ATMOS_DIESEL_FEED",), "DIESEL_BASE", "list of names"),
        (("DIESEL_UNIT_IDS",), {}, "non-empty object"),
        (("RULE_DAILY_CAPACITIES", "CAP_VGO"), 0, "positive number"),
        (("RULE_DAILY_CAPACITIES", "CAP_VGO"), _DELETE, "must name RULE_DAILY_CAPACITIES entries"),
        (("SOLVER_CONTEXT", "unexpected"), 1, "SOLVER_CONTEXT keys are invalid"),
        (("SOLVER_CONTEXT", "option_routes"), _DELETE, "SOLVER_CONTEXT keys are invalid"),
        (("SOLVER_CONTEXT", "production_condition"), "CONDITION_A", "production_condition must be NO_JET"),
        (("SOLVER_CONTEXT", "yield_unit"), _DELETE, "SOLVER_CONTEXT keys are invalid"),
        (("SOLVER_CONTEXT", "yield_unit"), "per_mille", "yield_unit must be one of: percent, fraction"),
        (
            ("SOLVER_CONTEXT", "route_stream_products"),
            ["VGO_BASE"],
            "ATMOS_HC_FEED and SOLVER_CONTEXT.route_stream_products both list VGO_BASE",
        ),
        (("ATMOS_HC_FEED",), ["DIESEL_BASE"], "ATMOS_DIESEL_FEED and ATMOS_HC_FEED both list DIESEL_BASE"),
        (("SOLVER_CONTEXT", "unit_capacity_keys", "extra"), "CAP_VGO", "unit_capacity_keys is invalid"),
        (("SOLVER_CONTEXT", "correction_factor_prefix_by_unit", "UNIT_2"), _DELETE, "every DIESEL_UNIT_IDS key"),
        (
            ("SOLVER_CONTEXT", "unit_capacity_keys", "diesel_by_unit", "UNIT_2"),
            _DELETE,
            "every DIESEL_UNIT_IDS key",
        ),
        (("CORRECTION_FACTORS", "FEED_B", "vgo_load_a"), _DELETE, "exactly the load and product factors"),
        (("CORRECTION_FACTORS", "FEED_B", "extra_load_a"), 1, "exactly the load and product factors"),
        (("CORRECTION_FACTORS", "FEED_B", "vgo_load_a"), 0, "positive number"),
        (("CORRECTION_FACTORS", "FEED_B", "vgo_load_a"), "-1", "positive number"),
        (("CORRECTION_FACTORS", "FEED_B", "vgo_load_a"), "NaN", "positive number"),
        (("CORRECTION_FACTORS", "FEED_B", "vgo_load_a"), True, "positive number"),
        (("CORRECTION_FACTORS", "FeedA"), correction_factors(), "collide after normalization"),
        (("CORRECTION_FACTORS",), {}, "non-empty object"),
        (("TABLE_SOURCES", "energy_consume"), _DELETE, "must declare exactly"),
        (("TABLE_SOURCES", "extra_table"), {"object": "Extra", "fields": {"A": "a"}}, "must declare exactly"),
        (("TABLE_SOURCES", "logic_tank", "label"), "StorageTank", "must define object and fields"),
        (("TABLE_SOURCES", "vgo_ht_unit", "object"), "Secondary`Unit", "backticks"),
        (("TABLE_SOURCES", "vgo_ht_unit", "fields"), {}, "non-empty object"),
        (("TABLE_SOURCES", "refinery_unit", "fields", "UnknownColumn"), "unknown", "unsupported column"),
        (("TABLE_SOURCES", "crude_oil_yard", "fields", "OilYardID"), _DELETE, "missing columns: OilYardID"),
        (("TABLE_SOURCES", "vgo_product_yield", "fields", "VGOUnitID"), _DELETE, "missing columns: VGOUnitID"),
        (
            ("TABLE_SOURCES", "hydrogenation_product_yield", "fields", "yield_atmos"),
            _DELETE,
            "missing columns: yield_atmos",
        ),
        (("TABLE_SOURCES", "refinery_unit", "fields", "price_per_unit"), "unit_id", "more than once"),
    ],
)
def test_declarations_reject_contract_violations(path: tuple[str, ...], value: Any, message: str) -> None:
    with pytest.raises(DeclarativeEvaluatorContractError, match=message):
        parse_declarative_evaluator(declaration_source(_mutated(path, value)))


def test_tables_with_alternative_columns_require_one_of_them() -> None:
    values = declaration_values()
    fields = values["TABLE_SOURCES"]["logic_tank"]["fields"]
    del fields["AvailableCapacity_Tons"]
    del fields["SafetyStockThrd_Tons"]

    with pytest.raises(DeclarativeEvaluatorContractError, match="must map one of"):
        parse_declarative_evaluator(declaration_source(values))


def test_optional_columns_may_be_left_unmapped() -> None:
    values = declaration_values()
    del values["TABLE_SOURCES"]["vgo_product_yield"]["fields"]["price_per_unit"]
    del values["TABLE_SOURCES"]["energy_consume"]["fields"]["VGOUnitID"]

    declaration = parse_declarative_evaluator(declaration_source(values))

    assert "price_per_unit" not in declaration.table_sources["vgo_product_yield"].fields
    assert "VGOUnitID" not in declaration.table_sources["energy_consume"].fields


def test_a_column_may_be_looked_up_through_a_related_object() -> None:
    declaration = parse_declarative_evaluator(declaration_source(lookup_declaration_values()))

    table = declaration.table_sources["hydrogenation_product_yield"]
    assert "RefineryUnitID" not in table.fields
    lookup = table.lookups["RefineryUnitID"]
    assert lookup.object_label == "OutputStream"
    assert dict(lookup.match) == {"product_name": "stream_name"}
    assert lookup.field == "source_unit"
    assert dict(declaration.table_sources["refinery_unit"].lookups) == {}
    with pytest.raises(TypeError):
        lookup.match["source_id"] = "source_id"


def test_one_related_object_may_supply_several_columns() -> None:
    values = lookup_declaration_values()
    fields = values["TABLE_SOURCES"]["hydrogenation_product_yield"]["fields"]
    fields["LogicTankID"] = {**fields["RefineryUnitID"], "field": "tank_id"}

    declaration = parse_declarative_evaluator(declaration_source(values))

    assert set(declaration.table_sources["hydrogenation_product_yield"].lookups) == {
        "RefineryUnitID",
        "LogicTankID",
    }


def _lookup(**changes: Any) -> dict[str, Any]:
    values = lookup_declaration_values()
    lookup = values["TABLE_SOURCES"]["hydrogenation_product_yield"]["fields"]["RefineryUnitID"]
    for key, value in changes.items():
        if value is _DELETE:
            del lookup[key]
        else:
            lookup[key] = value
    return lookup


@pytest.mark.parametrize(
    ("lookup", "message"),
    [
        (_lookup(field=_DELETE), "lookup must define lookup, match and field"),
        (_lookup(default="UNIT_1"), "lookup must define lookup, match and field"),
        ({}, "lookup must define lookup, match and field"),
        (_lookup(match={}), "match must be a non-empty object"),
        (_lookup(match=[("product_name", "stream_name")]), "match must be a non-empty object"),
        (_lookup(match={"product_name": "stream`name"}), "backticks"),
        (_lookup(match={" product_name": "stream_name"}), "canonical text"),
        (_lookup(lookup="Output`Stream"), "backticks"),
        (_lookup(lookup=7), "canonical text"),
        (_lookup(field=""), "canonical text"),
        (_lookup(field={"lookup": "UnitAlias", "match": {"a": "b"}, "field": "c"}), "canonical text"),
    ],
)
def test_lookups_reject_contract_violations(lookup: dict[str, Any], message: str) -> None:
    with pytest.raises(DeclarativeEvaluatorContractError, match=message):
        parse_declarative_evaluator(declaration_source(_mutated(_LOOKUP_PATH, lookup)))


def test_the_same_lookup_cannot_back_two_columns() -> None:
    values = lookup_declaration_values()
    fields = values["TABLE_SOURCES"]["hydrogenation_product_yield"]["fields"]
    fields["LogicTankID"] = deepcopy(fields["RefineryUnitID"])

    with pytest.raises(DeclarativeEvaluatorContractError, match="more than once"):
        parse_declarative_evaluator(declaration_source(values))


def test_frozen_solver_context_satisfies_the_route_worker_contract() -> None:
    declaration = parse_declarative_evaluator(declaration_source(declaration_values()))

    config = _solver_context_config(declaration.as_evaluator_module())

    assert config["route_stream_products"] == ("ROUTE_STREAM",)
    assert config["special_tanks"] == {"diesel": "TANK_D", "vgo": "TANK_V"}
    assert config["unit_capacity_keys"]["diesel_by_unit"] == {
        "UNIT_1": "CAP_DIESEL_1",
        "UNIT_2": "CAP_DIESEL_2",
    }
    assert config["correction_factor_prefix_by_unit"] == {"UNIT_1": "diesel_1", "UNIT_2": "diesel_2"}
