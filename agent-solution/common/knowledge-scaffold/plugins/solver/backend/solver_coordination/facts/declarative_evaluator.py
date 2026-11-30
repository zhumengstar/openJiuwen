# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Literal-only solver evaluator declarations for knowledge packages.

A declarative evaluator names the package route constants, the solver context
and the ontology objects that back each logical evaluator table.  The file is
read with ``ast.literal_eval`` only: package code is never imported or
executed, and every route formula stays inside the Consumer.
"""

from __future__ import annotations

import ast
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
import hashlib
from types import MappingProxyType, SimpleNamespace
from typing import Any
import unicodedata


MAX_EVALUATOR_SOURCE_BYTES = 2 * 1024 * 1024
LEGACY_EVALUATOR_KIND = "legacy"
DECLARATIVE_EVALUATOR_KIND = "declarative"
LEGACY_EVALUATOR_SYMBOLS = frozenset(
    {"BatchPlan", "build_report", "load_tables", "normalize_crude_name"}
)
SOLVER_CONTEXT_NAME = "SOLVER_CONTEXT"
TABLE_SOURCES_NAME = "TABLE_SOURCES"
ROUTE_CONSTANT_NAMES = (
    "ATMOS_UNIT_ID",
    "DIESEL_UNIT_IDS",
    "DEFAULT_DIESEL_UNIT_ID",
    "VGO_UNIT_ID",
    "YIELD_ATMOS",
    "YIELD_DIESEL_WITH_VGO",
    "YIELD_DIESEL_WITHOUT_VGO",
    "YIELD_VGO_WITH_VGO",
    "YIELD_VGO_WITHOUT_VGO",
    "ATMOS_DIESEL_FEED",
    "ATMOS_HC_FEED",
    "VGO_INTERMEDIATE_NAMES",
    "RULE_DAILY_CAPACITIES",
    "CORRECTION_FACTORS",
)
DECLARATION_NAMES = ROUTE_CONSTANT_NAMES + (SOLVER_CONTEXT_NAME, TABLE_SOURCES_NAME)
MAX_DECLARED_TEXT_LENGTH = 128

_UNIT_ID_NAMES = ("ATMOS_UNIT_ID", "DEFAULT_DIESEL_UNIT_ID", "VGO_UNIT_ID")
_YIELD_NAMES = (
    "YIELD_ATMOS",
    "YIELD_DIESEL_WITH_VGO",
    "YIELD_DIESEL_WITHOUT_VGO",
    "YIELD_VGO_WITH_VGO",
    "YIELD_VGO_WITHOUT_VGO",
)
_FEED_NAMES = ("ATMOS_DIESEL_FEED", "ATMOS_HC_FEED", "VGO_INTERMEDIATE_NAMES")
_SOLVER_CONTEXT_REQUIRED_KEYS = frozenset(
    {
        "option_routes",
        "route_stream_products",
        "special_tanks",
        "unit_capacity_keys",
        "correction_factor_prefix_by_unit",
        "production_condition",
        "yield_unit",
    }
)
_SOLVER_CONTEXT_OPTIONAL_KEYS = frozenset({"atmospheric_product_tanks"})
# The route engine and its problem schema accept no other production condition.
SUPPORTED_PRODUCTION_CONDITION = "NO_JET"
# How the mapped yield columns are written; the worker converts to percent.
YIELD_UNITS = ("percent", "fraction")
# A product listed in two of these groups would silently take the first role.
_DISJOINT_PRODUCT_GROUPS = ("ATMOS_DIESEL_FEED", "ATMOS_HC_FEED", "SOLVER_CONTEXT.route_stream_products")
_UNIT_CAPACITY_KEYS = frozenset({"atmospheric", "diesel_by_unit", "vgo"})
_SHARED_CORRECTION_FACTORS = ("vgo_load_a", "vgo_product_b")
_TABLE_SOURCE_KEYS = frozenset({"object", "fields"})
_FIELD_LOOKUP_KEYS = frozenset({"lookup", "match", "field"})


class DeclarativeEvaluatorContractError(ValueError):
    """Raised when a declarative evaluator does not satisfy its contract."""


@dataclass(frozen=True)
class TableColumns:
    """Closed logical column set one evaluator table may map onto object fields."""

    required: tuple[str, ...]
    optional: tuple[str, ...] = ()
    any_of: tuple[str, ...] = ()
    yield_constants: tuple[str, ...] = ()

    def fixed_columns(self) -> frozenset[str]:
        return frozenset(self.required + self.optional + self.any_of)


# The route fact worker reads exactly these columns. Keep this list in sync
# with the modeling-side checker so generated declarations stay loadable.
TABLE_COLUMNS: Mapping[str, TableColumns] = MappingProxyType(
    {
        "crude_oil_yard": TableColumns(required=("OilYardID", "CrudeOilYard Name")),
        "refinery_unit": TableColumns(
            required=("RefineryUnitID",),
            optional=("price_per_unit",),
        ),
        "vgo_ht_unit": TableColumns(
            required=("VGOUnitID",),
            optional=("price_per_unit",),
        ),
        "hydrogenation_product_yield": TableColumns(
            required=("OilYardID", "RefineryUnitID", "ProductName"),
            optional=("LogicTankID", "price_per_unit"),
            yield_constants=(
                "YIELD_ATMOS",
                "YIELD_DIESEL_WITH_VGO",
                "YIELD_DIESEL_WITHOUT_VGO",
            ),
        ),
        "vgo_product_yield": TableColumns(
            required=("OilYardID", "VGOUnitID", "ProductName"),
            optional=("LogicTankID", "price_per_unit"),
            yield_constants=("YIELD_VGO_WITH_VGO", "YIELD_VGO_WITHOUT_VGO"),
        ),
        "logic_tank": TableColumns(
            required=("LogicTankID",),
            optional=("CurrentCapacity_Tons", "LowSafetyThrd_Tons"),
            any_of=("AvailableCapacity_Tons", "SafetyStockThrd_Tons"),
        ),
        "energy_consume": TableColumns(
            required=("UnitConsume_Value",),
            optional=("price_per_unit",),
            any_of=("RefineryUnitID", "VGOUnitID"),
        ),
    }
)


@dataclass(frozen=True)
class FieldLookup:
    """One-hop lookup of a column the table object itself does not carry.

    Every table row must equal exactly one ``object_label`` record on all
    ``match`` fields (table field -> lookup object field); the column takes
    that record's ``field``.
    """

    object_label: str
    match: Mapping[str, str]
    field: str


@dataclass(frozen=True)
class TableSource:
    """One ontology object and the fields backing a logical evaluator table.

    ``fields`` maps logical columns onto the object's own fields; ``lookups``
    maps the remaining declared columns through one related object.
    """

    object_label: str
    fields: Mapping[str, str]
    lookups: Mapping[str, FieldLookup]


@dataclass(frozen=True)
class DeclarativeEvaluator:
    """Validated declaration of the constants a legacy evaluator module defines.

    Each field is the lower-case name of the declared module constant;
    ``as_evaluator_module`` restores the constant names read by the route
    fact worker, so a declaration can stand in for a legacy evaluator module.
    """

    atmos_unit_id: str
    diesel_unit_ids: Mapping[str, str]
    default_diesel_unit_id: str
    vgo_unit_id: str
    yield_atmos: str
    yield_diesel_with_vgo: str
    yield_diesel_without_vgo: str
    yield_vgo_with_vgo: str
    yield_vgo_without_vgo: str
    atmos_diesel_feed: tuple[str, ...]
    atmos_hc_feed: tuple[str, ...]
    vgo_intermediate_names: tuple[str, ...]
    rule_daily_capacities: Mapping[str, Any]
    correction_factors: Mapping[str, Mapping[str, Any]]
    solver_context: Mapping[str, Any]
    table_sources: Mapping[str, TableSource]
    source_digest: str

    def as_evaluator_module(self) -> SimpleNamespace:
        """Return the declaration under the evaluator module-constant protocol."""
        constants = {name: getattr(self, name.lower()) for name in DECLARATION_NAMES}
        return SimpleNamespace(normalize_crude_name=normalize_crude_name, **constants)


def normalize_crude_name(value: Any) -> str:
    """Default source-name normalization: NFKC without any whitespace."""
    text = unicodedata.normalize("NFKC", str(value))
    return "".join(character for character in text if not character.isspace())


def _parse_module(source: bytes) -> ast.Module | None:
    if not source or len(source) > MAX_EVALUATOR_SOURCE_BYTES:
        return None
    try:
        return ast.parse(source.decode("utf-8"))
    except (SyntaxError, ValueError, RecursionError):
        return None


def _assigned_name(node: ast.stmt) -> str | None:
    if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
        return node.targets[0].id
    return None


def classify_evaluator_source(source: bytes) -> str | None:
    """Return the evaluator kind of one package script, or ``None``.

    A module that defines the legacy evaluator symbols stays legacy even when
    it also assigns ``TABLE_SOURCES``.
    """
    module = _parse_module(source)
    if module is None:
        return None
    symbols = set()
    for node in module.body:
        if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
            symbols.add(node.name)
    if LEGACY_EVALUATOR_SYMBOLS.issubset(symbols):
        return LEGACY_EVALUATOR_KIND
    for node in module.body:
        if _assigned_name(node) == TABLE_SOURCES_NAME:
            return DECLARATIVE_EVALUATOR_KIND
    return None


def _is_docstring(node: ast.stmt) -> bool:
    return isinstance(node, ast.Expr) and isinstance(node.value, ast.Constant) and isinstance(node.value.value, str)


def _is_future_annotations(node: ast.stmt) -> bool:
    if not isinstance(node, ast.ImportFrom) or node.module != "__future__":
        return False
    aliases = [(alias.name, alias.asname) for alias in node.names]
    return node.level == 0 and aliases == [("annotations", None)]


def _reject_duplicate_keys(node: ast.expr, name: str) -> None:
    # ``literal_eval`` keeps the last duplicate silently; a declaration must
    # never hide an earlier value that a reviewer may have read.
    for child in ast.walk(node):
        if not isinstance(child, ast.Dict):
            continue
        seen: set[Any] = set()
        for key in child.keys:
            value = ast.literal_eval(key)
            if value in seen:
                raise DeclarativeEvaluatorContractError(
                    "{} contains a duplicate key".format(name)
                )
            seen.add(value)


def _literal_value(node: ast.expr, name: str) -> Any:
    try:
        value = ast.literal_eval(node)
    except (ValueError, TypeError, SyntaxError, MemoryError, RecursionError) as exc:
        raise DeclarativeEvaluatorContractError(
            "{} must be a literal value".format(name)
        ) from exc
    _reject_duplicate_keys(node, name)
    return value


def _literal_assignments(module: ast.Module) -> dict[str, Any]:
    values: dict[str, Any] = {}
    for index, node in enumerate(module.body):
        if index == 0 and _is_docstring(node):
            continue
        if _is_future_annotations(node):
            continue
        name = _assigned_name(node)
        if name not in DECLARATION_NAMES:
            raise DeclarativeEvaluatorContractError(
                "declarative evaluator line {} is not a supported literal assignment".format(
                    node.lineno
                )
            )
        if name in values:
            raise DeclarativeEvaluatorContractError(
                "{} is assigned more than once".format(name)
            )
        values[name] = _literal_value(node.value, name)
    return values


def _has_control_character(value: str) -> bool:
    return any(unicodedata.category(character).startswith("C") for character in value)


def _text(value: Any, field: str) -> str:
    if not isinstance(value, str) or not value or value != value.strip():
        raise DeclarativeEvaluatorContractError("{} must be canonical text".format(field))
    if len(value) > MAX_DECLARED_TEXT_LENGTH or _has_control_character(value):
        raise DeclarativeEvaluatorContractError("{} must be canonical text".format(field))
    return value


def _graph_name(value: Any, field: str) -> str:
    text = _text(value, field)
    if "`" in text:
        raise DeclarativeEvaluatorContractError("{} must not contain backticks".format(field))
    return text


def _text_mapping(value: Any, field: str) -> Mapping[str, str]:
    if not isinstance(value, Mapping) or not value:
        raise DeclarativeEvaluatorContractError("{} must be a non-empty object".format(field))
    result: dict[str, str] = {}
    for key, item in value.items():
        result[_text(key, field)] = _text(item, field)
    return MappingProxyType(result)


def _text_collection(value: Any, field: str) -> tuple[str, ...]:
    if isinstance(value, (set, frozenset)):
        items = sorted(value, key=str)
    elif isinstance(value, (list, tuple)):
        items = list(value)
    else:
        raise DeclarativeEvaluatorContractError("{} must be a list of names".format(field))
    return tuple(_text(item, field) for item in items)


def _positive_number(value: Any, field: str) -> Any:
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        raise DeclarativeEvaluatorContractError("{} must be a positive number".format(field))
    try:
        parsed = Decimal(str(value))
    except (InvalidOperation, ValueError) as exc:
        raise DeclarativeEvaluatorContractError(
            "{} must be a positive number".format(field)
        ) from exc
    if not parsed.is_finite() or parsed <= 0:
        raise DeclarativeEvaluatorContractError("{} must be a positive number".format(field))
    return value


def _freeze(value: Any) -> Any:
    if isinstance(value, Mapping):
        frozen: dict[Any, Any] = {}
        for key, item in value.items():
            frozen[key] = _freeze(item)
        return MappingProxyType(frozen)
    if isinstance(value, (list, tuple)):
        return tuple(_freeze(item) for item in value)
    if isinstance(value, set):
        return frozenset(value)
    return value


def _capacities(value: Any) -> Mapping[str, Any]:
    if not isinstance(value, Mapping) or not value:
        raise DeclarativeEvaluatorContractError("RULE_DAILY_CAPACITIES must be a non-empty object")
    result: dict[str, Any] = {}
    for key, item in value.items():
        result[_text(key, "RULE_DAILY_CAPACITIES")] = _positive_number(
            item, "RULE_DAILY_CAPACITIES"
        )
    return MappingProxyType(result)


def _solver_context(
    value: Any,
    diesel_unit_ids: Mapping[str, str],
    capacities: Mapping[str, Any],
) -> tuple[Mapping[str, Any], Mapping[str, str]]:
    """Check the parts of SOLVER_CONTEXT that other declarations depend on.

    The route fact worker still applies its full solver-context validation;
    this only guarantees that later lookups by unit cannot miss.
    """
    if not isinstance(value, Mapping):
        raise DeclarativeEvaluatorContractError("SOLVER_CONTEXT must be an object")
    keys = set(value)
    allowed = _SOLVER_CONTEXT_REQUIRED_KEYS | _SOLVER_CONTEXT_OPTIONAL_KEYS
    if not _SOLVER_CONTEXT_REQUIRED_KEYS.issubset(keys) or not keys.issubset(allowed):
        raise DeclarativeEvaluatorContractError("SOLVER_CONTEXT keys are invalid")
    # Rejecting it here names the problem instead of failing later as an
    # invalid route context.
    if value["production_condition"] != SUPPORTED_PRODUCTION_CONDITION:
        raise DeclarativeEvaluatorContractError(
            "SOLVER_CONTEXT.production_condition must be {}".format(
                SUPPORTED_PRODUCTION_CONDITION
            )
        )
    if value["yield_unit"] not in YIELD_UNITS:
        raise DeclarativeEvaluatorContractError(
            "SOLVER_CONTEXT.yield_unit must be one of: {}".format(", ".join(YIELD_UNITS))
        )
    capacity_keys = value["unit_capacity_keys"]
    if not isinstance(capacity_keys, Mapping) or set(capacity_keys) != _UNIT_CAPACITY_KEYS:
        raise DeclarativeEvaluatorContractError("SOLVER_CONTEXT.unit_capacity_keys is invalid")
    diesel_capacity_keys = _text_mapping(
        capacity_keys["diesel_by_unit"],
        "SOLVER_CONTEXT.unit_capacity_keys.diesel_by_unit",
    )
    referenced = [
        _text(capacity_keys["atmospheric"], "SOLVER_CONTEXT.unit_capacity_keys.atmospheric"),
        _text(capacity_keys["vgo"], "SOLVER_CONTEXT.unit_capacity_keys.vgo"),
        *diesel_capacity_keys.values(),
    ]
    for capacity_key in referenced:
        if capacity_key not in capacities:
            raise DeclarativeEvaluatorContractError(
                "SOLVER_CONTEXT.unit_capacity_keys must name RULE_DAILY_CAPACITIES entries"
            )
    prefixes = _text_mapping(
        value["correction_factor_prefix_by_unit"],
        "SOLVER_CONTEXT.correction_factor_prefix_by_unit",
    )
    for unit in diesel_unit_ids:
        if unit not in diesel_capacity_keys or unit not in prefixes:
            raise DeclarativeEvaluatorContractError(
                "every DIESEL_UNIT_IDS key needs a capacity key and a correction factor prefix"
            )
    return _freeze(value), prefixes


def _require_disjoint_product_groups(groups: Mapping[str, tuple[str, ...]]) -> None:
    owners: dict[str, str] = {}
    for group, names in groups.items():
        for name in names:
            owner = owners.setdefault(name, group)
            if owner != group:
                raise DeclarativeEvaluatorContractError(
                    "{} and {} both list {}".format(owner, group, name)
                )


def _correction_factors(value: Any, prefixes: Iterable[str]) -> Mapping[str, Mapping[str, Any]]:
    expected = set(_SHARED_CORRECTION_FACTORS)
    for prefix in prefixes:
        expected.update(("{}_load_a".format(prefix), "{}_product_b".format(prefix)))
    if not isinstance(value, Mapping) or not value:
        raise DeclarativeEvaluatorContractError("CORRECTION_FACTORS must be a non-empty object")
    result: dict[str, Mapping[str, Any]] = {}
    for raw_name, raw_factors in value.items():
        name = normalize_crude_name(_text(raw_name, "CORRECTION_FACTORS key"))
        if not name or name in result:
            raise DeclarativeEvaluatorContractError(
                "CORRECTION_FACTORS keys collide after normalization"
            )
        if not isinstance(raw_factors, Mapping) or set(raw_factors) != expected:
            raise DeclarativeEvaluatorContractError(
                "CORRECTION_FACTORS entries must define exactly the load and product factors "
                "of every correction prefix and the VGO unit"
            )
        factors: dict[str, Any] = {}
        for factor_name in sorted(expected):
            factors[factor_name] = _positive_number(
                raw_factors[factor_name], "CORRECTION_FACTORS factor"
            )
        result[name] = MappingProxyType(factors)
    return MappingProxyType(result)


def _field_lookup(raw: Mapping[Any, Any], field: str) -> FieldLookup:
    if set(raw) != _FIELD_LOOKUP_KEYS:
        raise DeclarativeEvaluatorContractError(
            "{} lookup must define lookup, match and field".format(field)
        )
    raw_match = raw["match"]
    if not isinstance(raw_match, Mapping) or not raw_match:
        raise DeclarativeEvaluatorContractError("{}.match must be a non-empty object".format(field))
    match: dict[str, str] = {}
    for table_key, lookup_key in raw_match.items():
        match[_graph_name(table_key, "{}.match".format(field))] = _graph_name(
            lookup_key, "{}.match".format(field)
        )
    return FieldLookup(
        object_label=_graph_name(raw["lookup"], "{}.lookup".format(field)),
        match=MappingProxyType(match),
        field=_graph_name(raw["field"], "{}.field".format(field)),
    )


def _table_source(
    table_name: str,
    raw: Any,
    columns: TableColumns,
    yield_columns: Mapping[str, str],
) -> TableSource:
    field = "{}.{}".format(TABLE_SOURCES_NAME, table_name)
    if not isinstance(raw, Mapping) or set(raw) != _TABLE_SOURCE_KEYS:
        raise DeclarativeEvaluatorContractError("{} must define object and fields".format(field))
    label = _graph_name(raw["object"], "{}.object".format(field))
    raw_fields = raw["fields"]
    if not isinstance(raw_fields, Mapping) or not raw_fields:
        raise DeclarativeEvaluatorContractError("{}.fields must be a non-empty object".format(field))
    fixed = columns.fixed_columns()
    yields = {yield_columns[name] for name in columns.yield_constants}
    if fixed & yields:
        raise DeclarativeEvaluatorContractError(
            "{} yield columns collide with fixed columns".format(field)
        )
    allowed = fixed | yields
    fields: dict[str, str] = {}
    lookups: dict[str, FieldLookup] = {}
    for logical_column, field_spec in raw_fields.items():
        if logical_column not in allowed:
            raise DeclarativeEvaluatorContractError("{} maps an unsupported column".format(field))
        if isinstance(field_spec, Mapping):
            lookups[logical_column] = _field_lookup(field_spec, "{}.fields".format(field))
        else:
            fields[logical_column] = _graph_name(field_spec, "{}.fields".format(field))
    mapped = set(fields) | set(lookups)
    missing = sorted((set(columns.required) | yields) - mapped)
    if missing:
        raise DeclarativeEvaluatorContractError(
            "{} is missing columns: {}".format(field, ", ".join(missing))
        )
    if columns.any_of and not set(columns.any_of) & mapped:
        raise DeclarativeEvaluatorContractError(
            "{} must map one of: {}".format(field, ", ".join(columns.any_of))
        )
    sources: list[Any] = list(fields.values())
    for lookup in lookups.values():
        sources.append((lookup.object_label, tuple(lookup.match.items()), lookup.field))
    if len(set(sources)) != len(sources):
        raise DeclarativeEvaluatorContractError("{} maps one field more than once".format(field))
    return TableSource(
        object_label=label,
        fields=MappingProxyType(fields),
        lookups=MappingProxyType(lookups),
    )


def _table_sources(value: Any, yield_columns: Mapping[str, str]) -> Mapping[str, TableSource]:
    if not isinstance(value, Mapping) or set(value) != set(TABLE_COLUMNS):
        raise DeclarativeEvaluatorContractError(
            "{} must declare exactly: {}".format(TABLE_SOURCES_NAME, ", ".join(TABLE_COLUMNS))
        )
    result: dict[str, TableSource] = {}
    for table_name, columns in TABLE_COLUMNS.items():
        result[table_name] = _table_source(table_name, value[table_name], columns, yield_columns)
    return MappingProxyType(result)


def parse_declarative_evaluator(source: bytes) -> DeclarativeEvaluator:
    """Validate one declarative evaluator without executing any package code."""
    module = _parse_module(source)
    if module is None:
        raise DeclarativeEvaluatorContractError("declarative evaluator source is invalid")
    values = _literal_assignments(module)
    missing = [name for name in DECLARATION_NAMES if name not in values]
    if missing:
        raise DeclarativeEvaluatorContractError(
            "declarative evaluator is missing: {}".format(", ".join(missing))
        )
    texts: dict[str, str] = {}
    for name in _UNIT_ID_NAMES:
        texts[name] = _text(values[name], name)
    for name in _YIELD_NAMES:
        texts[name] = _graph_name(values[name], name)
    feeds: dict[str, tuple[str, ...]] = {}
    for name in _FEED_NAMES:
        feeds[name] = _text_collection(values[name], name)
    diesel_unit_ids = _text_mapping(values["DIESEL_UNIT_IDS"], "DIESEL_UNIT_IDS")
    capacities = _capacities(values["RULE_DAILY_CAPACITIES"])
    solver_context, prefixes = _solver_context(
        values[SOLVER_CONTEXT_NAME], diesel_unit_ids, capacities
    )
    route_streams = _text_collection(
        solver_context["route_stream_products"], "SOLVER_CONTEXT.route_stream_products"
    )
    _require_disjoint_product_groups(
        dict(
            zip(
                _DISJOINT_PRODUCT_GROUPS,
                (feeds["ATMOS_DIESEL_FEED"], feeds["ATMOS_HC_FEED"], route_streams),
            )
        )
    )
    constants = {**texts, **feeds}
    return DeclarativeEvaluator(
        **{name.lower(): value for name, value in constants.items()},
        diesel_unit_ids=diesel_unit_ids,
        rule_daily_capacities=capacities,
        correction_factors=_correction_factors(values["CORRECTION_FACTORS"], prefixes.values()),
        solver_context=solver_context,
        table_sources=_table_sources(values[TABLE_SOURCES_NAME], texts),
        source_digest=hashlib.sha256(source).hexdigest(),
    )


__all__ = [
    "DECLARATIVE_EVALUATOR_KIND",
    "DECLARATION_NAMES",
    "DeclarativeEvaluator",
    "DeclarativeEvaluatorContractError",
    "FieldLookup",
    "LEGACY_EVALUATOR_KIND",
    "LEGACY_EVALUATOR_SYMBOLS",
    "MAX_EVALUATOR_SOURCE_BYTES",
    "ROUTE_CONSTANT_NAMES",
    "TABLE_COLUMNS",
    "TableColumns",
    "TableSource",
    "YIELD_UNITS",
    "classify_evaluator_source",
    "normalize_crude_name",
    "parse_declarative_evaluator",
]
