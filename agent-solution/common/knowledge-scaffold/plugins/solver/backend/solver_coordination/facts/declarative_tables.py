# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Read declarative evaluator tables from the selected Neo4j business data source.

Each logical table is one ontology object label.  Rows are read in record-key
order inside the workspace scope, and only the declared fields are returned,
renamed to the logical columns the route fact worker reads.  A lookup column
comes from the single record of a related object matching the row; related
objects are read in the same scope and under the same row limit.  Rows with no
matching related record are left out, like an inner join; the count per table
is returned with the tables so it can be shown as evaluation evidence.
"""

from __future__ import annotations

import logging
from collections.abc import Callable, Iterable, Mapping
from dataclasses import dataclass
from typing import Any

from plugin_api.business_data import GraphBackendError, build_graph_scope, open_neo4j_graph_backend

from solver_coordination.facts.declarative_evaluator import DeclarativeEvaluator, FieldLookup, TableSource


MAX_TABLE_ROWS = 5000
RECORD_ORDER_PROPERTY = "_d2o_record_key"

logger = logging.getLogger(__name__)
_UNMATCHED = object()


class DeclarativeTableReadError(RuntimeError):
    """Raised when the declared evaluator tables cannot be read completely."""


@dataclass(frozen=True)
class DeclarativeTables:
    """Rows of every declared table, and how many rows each lookup left out.

    ``left_out_rows`` has an entry, possibly zero, for every table with a lookup.
    """

    tables: dict[str, list[dict[str, Any]]]
    left_out_rows: Mapping[str, int]


def declarative_provider_config(
    source_config: Mapping[str, Any],
    graph_scope: Mapping[str, str],
) -> dict[str, Any]:
    """Build the graph provider config for one selected business data source.

    Neo4j sources registered through the control plane store their endpoint as
    ``url``; the graph backend reads ``uri``.  Either one is accepted.
    """
    config = dict(source_config)
    return {
        **config,
        "uri": str(config.get("uri") or config.get("url") or "").strip(),
        "workspace_id": str(graph_scope.get("workspace_id") or "").strip(),
        "ontology_id": str(graph_scope.get("ontology_id") or "").strip(),
    }


def _object_properties(
    backend: Any,
    scope: Any,
    object_label: str,
    subject: str,
) -> list[Mapping[str, Any]]:
    try:
        result = backend.sorted_search(
            element_class=object_label,
            element_type="NODE",
            filter_dict=None,
            return_properties=None,
            sort_by=[RECORD_ORDER_PROPERTY],
            ascending=True,
            limit=MAX_TABLE_ROWS + 1,
            offset=0,
            scope=scope,
        )
    except GraphBackendError as exc:
        raise DeclarativeTableReadError("{} could not be read".format(subject)) from exc
    records = list(getattr(result, "records", None) or ())
    if not records:
        raise DeclarativeTableReadError("{} is empty".format(subject))
    # Silently truncating a table would change route metrics without notice.
    if len(records) > MAX_TABLE_ROWS:
        raise DeclarativeTableReadError("{} exceeds {} rows".format(subject, MAX_TABLE_ROWS))
    properties_list: list[Mapping[str, Any]] = []
    for record in records:
        properties = record.get("properties") if isinstance(record, Mapping) else None
        if not isinstance(properties, Mapping):
            raise DeclarativeTableReadError("{} is invalid".format(subject))
        properties_list.append(properties)
    return properties_list


class _ObjectReader:
    """Reads each object label at most once per table load."""

    def __init__(self, backend: Any, scope: Any) -> None:
        self._backend = backend
        self._scope = scope
        self._properties: dict[str, list[Mapping[str, Any]]] = {}

    def properties(self, object_label: str, subject: str) -> list[Mapping[str, Any]]:
        if object_label not in self._properties:
            self._properties[object_label] = _object_properties(
                self._backend, self._scope, object_label, subject
            )
        return self._properties[object_label]


def _match_key(properties: Mapping[str, Any], field_keys: Iterable[str]) -> tuple[Any, ...] | None:
    # Matching is exact: text "0101" never equals number 101.
    key = []
    for field_key in field_keys:
        value = properties.get(field_key)
        if isinstance(value, bool) or not isinstance(value, (str, int, float)):
            return None
        key.append(value)
    return tuple(key)


def _lookup_column(
    rows_properties: list[Mapping[str, Any]],
    lookup: FieldLookup,
    lookup_properties: list[Mapping[str, Any]],
    subject: str,
) -> list[Any]:
    """Return each row's looked-up value, or ``_UNMATCHED`` when no record matches."""
    matches: dict[tuple[Any, ...], list[Any]] = {}
    for properties in lookup_properties:
        key = _match_key(properties, lookup.match.values())
        if key is not None:
            matches.setdefault(key, []).append(properties.get(lookup.field))
    values: list[Any] = []
    for properties in rows_properties:
        key = _match_key(properties, lookup.match.keys())
        if key is None:
            raise DeclarativeTableReadError("{} has a row without a lookup value".format(subject))
        found = matches.get(key, [])
        if not found:
            values.append(_UNMATCHED)
            continue
        if len(found) > 1:
            raise DeclarativeTableReadError("{} has a row matching more than one record".format(subject))
        values.append(found[0])
    return values


def _read_table(
    reader: _ObjectReader, table_name: str, table: TableSource
) -> tuple[list[dict[str, Any]], int]:
    subject = "business data table {}".format(table_name)
    rows_properties = reader.properties(table.object_label, subject)
    rows: list[dict[str, Any]] = []
    for properties in rows_properties:
        row: dict[str, Any] = {}
        for logical_column, field_key in table.fields.items():
            row[logical_column] = properties.get(field_key)
        rows.append(row)
    unmatched: set[int] = set()
    for logical_column, lookup in table.lookups.items():
        lookup_subject = "{} lookup {}".format(subject, logical_column)
        lookup_properties = reader.properties(lookup.object_label, lookup_subject)
        values = _lookup_column(rows_properties, lookup, lookup_properties, lookup_subject)
        for index, value in enumerate(values):
            if value is _UNMATCHED:
                unmatched.add(index)
            else:
                rows[index][logical_column] = value
    if not unmatched:
        return rows, 0
    # Rows whose related record is not in the data (for example yields of a unit
    # whose streams were never registered) cannot carry the lookup column.  The
    # worker still rejects facts it needs but cannot find.
    kept = [row for index, row in enumerate(rows) if index not in unmatched]
    if not kept:
        raise DeclarativeTableReadError("{} has no row with a matching lookup record".format(subject))
    logger.warning("%s left out %d rows without a matching lookup record", subject, len(unmatched))
    return kept, len(unmatched)


def load_declarative_tables(
    declaration: DeclarativeEvaluator,
    *,
    provider_config: Mapping[str, Any],
    backend_factory: Callable[[Mapping[str, Any]], Any] = open_neo4j_graph_backend,
) -> DeclarativeTables:
    """Read every declared table, or fail without returning partial tables."""
    try:
        scope = build_graph_scope(provider_config)
    except ValueError as exc:
        raise DeclarativeTableReadError("business data scope is invalid") from exc
    backend = backend_factory(provider_config)
    try:
        reader = _ObjectReader(backend, scope)
        tables: dict[str, list[dict[str, Any]]] = {}
        left_out_rows: dict[str, int] = {}
        for table_name, table in declaration.table_sources.items():
            tables[table_name], left_out = _read_table(reader, table_name, table)
            if table.lookups:
                left_out_rows[table_name] = left_out
        return DeclarativeTables(tables, left_out_rows)
    finally:
        backend.close()


__all__ = [
    "DeclarativeTableReadError",
    "DeclarativeTables",
    "MAX_TABLE_ROWS",
    "RECORD_ORDER_PROPERTY",
    "declarative_provider_config",
    "load_declarative_tables",
]
