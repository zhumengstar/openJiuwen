# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

from collections.abc import Mapping
from typing import Any

import pytest
from agent.tools.business_data.providers.graph.backends.base import GraphBackendError, GraphBackendTimeoutError
from agent.tools.business_data.providers.graph.models import GraphBackendResult
from solver_coordination.facts.declarative_evaluator import parse_declarative_evaluator
from solver_coordination.facts.declarative_tables import (
    MAX_TABLE_ROWS,
    RECORD_ORDER_PROPERTY,
    DeclarativeTableReadError,
    DeclarativeTables,
    declarative_provider_config,
    load_declarative_tables,
)
from solver_declarative_fixtures import (
    declaration_source,
    declaration_values,
    graph_properties,
    graph_tables,
    lookup_declaration_values,
    lookup_graph_properties,
)


_GRAPH_SCOPE = {"workspace_id": "WORKSPACE_1", "ontology_id": "PACKAGE_1"}
_SOURCE_CONFIG = {"url": "bolt://graph.example.com:7687", "database": "neo4j"}


class _FakeBackend:
    def __init__(self, provider_config: Mapping[str, Any], nodes: Mapping[str, list[Any]], error: Exception | None):
        self.provider_config = dict(provider_config)
        self.nodes = nodes
        self.error = error
        self.calls: list[dict[str, Any]] = []
        self.closed = False

    def sorted_search(self, **kwargs: Any) -> GraphBackendResult:
        self.calls.append(kwargs)
        if self.error is not None:
            raise self.error
        records = []
        for index, properties in enumerate(self.nodes.get(kwargs["element_class"], [])[: kwargs["limit"]]):
            records.append(
                {
                    "element_id": "{}:{}".format(kwargs["element_class"], index),
                    "labels": [kwargs["element_class"]],
                    "properties": properties,
                }
            )
        return GraphBackendResult(records=records)

    def close(self) -> None:
        self.closed = True


class _BackendFactory:
    def __init__(self, nodes: Mapping[str, list[Any]] | None = None, *, error: Exception | None = None):
        self.nodes = graph_properties() if nodes is None else nodes
        self.error = error
        self.backends: list[_FakeBackend] = []

    def __call__(self, provider_config: Mapping[str, Any]) -> _FakeBackend:
        backend = _FakeBackend(provider_config, self.nodes, self.error)
        self.backends.append(backend)
        return backend


def _declaration(values: Mapping[str, Any] | None = None):
    return parse_declarative_evaluator(declaration_source(declaration_values() if values is None else values))


def _read(
    factory: _BackendFactory,
    source_config: Mapping[str, Any] | None = None,
    *,
    values: Mapping[str, Any] | None = None,
) -> DeclarativeTables:
    config = declarative_provider_config(_SOURCE_CONFIG if source_config is None else source_config, _GRAPH_SCOPE)
    return load_declarative_tables(_declaration(values), provider_config=config, backend_factory=factory)


def _load(
    factory: _BackendFactory,
    source_config: Mapping[str, Any] | None = None,
    *,
    values: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    return _read(factory, source_config, values=values).tables


def test_tables_are_read_in_record_key_order_within_the_workspace_scope() -> None:
    factory = _BackendFactory()

    tables = _load(factory)

    assert tables == graph_tables()
    assert len(factory.backends) == 1
    backend = factory.backends[0]
    assert backend.closed is True
    assert backend.provider_config["uri"] == "bolt://graph.example.com:7687"
    labels = []
    for call in backend.calls:
        labels.append(call["element_class"])
        assert call["element_type"] == "NODE"
        assert call["filter_dict"] is None
        assert call["return_properties"] is None
        assert call["sort_by"] == [RECORD_ORDER_PROPERTY]
        assert call["ascending"] is True
        assert call["limit"] == MAX_TABLE_ROWS + 1
        assert call["offset"] == 0
        assert call["scope"].workspace_property == "d2o_workspace_id"
        assert call["scope"].workspace_value == "WORKSPACE_1"
        assert call["scope"].ontology_property == ""
    expected_labels = []
    for table in declaration_values()["TABLE_SOURCES"].values():
        expected_labels.append(table["object"])
    assert labels == expected_labels


def test_provider_config_prefers_uri_and_keeps_connection_options() -> None:
    config = declarative_provider_config(
        {"uri": " bolt://primary.example.com ", "url": "bolt://secondary.example.com", "database": "graph"},
        {"workspace_id": " WORKSPACE_1 ", "ontology_id": None},
    )

    assert config["uri"] == "bolt://primary.example.com"
    assert config["url"] == "bolt://secondary.example.com"
    assert config["database"] == "graph"
    assert config["workspace_id"] == "WORKSPACE_1"
    assert config["ontology_id"] == ""


def test_configured_workspace_value_and_ontology_scope_are_honored() -> None:
    factory = _BackendFactory()
    source_config = {
        **_SOURCE_CONFIG,
        "workspace_value": "WORKSPACE_VALUE",
        "ontology_property": "d2o_ontology_id",
    }

    _load(factory, source_config)

    scope = factory.backends[0].calls[0]["scope"]
    assert scope.workspace_value == "WORKSPACE_VALUE"
    assert scope.ontology_property == "d2o_ontology_id"
    assert scope.ontology_value == "PACKAGE_1"


def test_only_declared_fields_are_returned_and_missing_fields_are_empty() -> None:
    nodes = graph_properties()
    nodes["SourceYard"][0]["undeclared_field"] = "ignored"
    del nodes["SourceYard"][1]["source_name"]

    tables = _load(_BackendFactory(nodes))

    assert tables["crude_oil_yard"] == [
        {"OilYardID": "SOURCE_A", "CrudeOilYard Name": "Feed A"},
        {"OilYardID": "SOURCE_B", "CrudeOilYard Name": None},
    ]


def test_a_table_at_the_row_limit_is_accepted() -> None:
    nodes = graph_properties()
    nodes["SecondaryUnit"] = [{"unit_id": "UNIT_VGO", "feed_price": 42}] * MAX_TABLE_ROWS

    tables = _load(_BackendFactory(nodes))

    assert len(tables["vgo_ht_unit"]) == MAX_TABLE_ROWS


def test_a_table_over_the_row_limit_is_rejected_instead_of_truncated() -> None:
    nodes = graph_properties()
    nodes["SecondaryUnit"] = [{"unit_id": "UNIT_VGO", "feed_price": 42}] * (MAX_TABLE_ROWS + 1)
    factory = _BackendFactory(nodes)

    with pytest.raises(DeclarativeTableReadError, match="vgo_ht_unit exceeds {} rows".format(MAX_TABLE_ROWS)):
        _load(factory)

    assert factory.backends[0].closed is True


def test_an_empty_table_is_rejected() -> None:
    nodes = graph_properties()
    nodes["EnergyUse"] = []
    factory = _BackendFactory(nodes)

    with pytest.raises(DeclarativeTableReadError, match="energy_consume is empty"):
        _load(factory)

    assert factory.backends[0].closed is True


def test_a_record_without_properties_is_rejected() -> None:
    nodes = graph_properties()
    nodes["StorageTank"] = [None]

    with pytest.raises(DeclarativeTableReadError, match="logic_tank is invalid"):
        _load(_BackendFactory(nodes))


@pytest.mark.parametrize("error", [GraphBackendError("synthetic"), GraphBackendTimeoutError("synthetic")])
def test_graph_backend_errors_become_table_read_errors(error: Exception) -> None:
    factory = _BackendFactory(error=error)

    with pytest.raises(DeclarativeTableReadError, match="crude_oil_yard could not be read") as raised:
        _load(factory)

    assert raised.value.__cause__ is error
    assert factory.backends[0].closed is True


def test_a_missing_workspace_scope_is_rejected_before_connecting() -> None:
    factory = _BackendFactory()
    config = declarative_provider_config(_SOURCE_CONFIG, {"workspace_id": "", "ontology_id": "PACKAGE_1"})

    with pytest.raises(DeclarativeTableReadError, match="scope is invalid"):
        load_declarative_tables(_declaration(), provider_config=config, backend_factory=factory)

    assert factory.backends == []


def test_lookup_columns_come_from_the_single_matching_related_record() -> None:
    factory = _BackendFactory(lookup_graph_properties())

    tables = _load(factory, values=lookup_declaration_values())

    assert tables == graph_tables()
    calls = factory.backends[0].calls
    labels = [call["element_class"] for call in calls]
    assert labels.count("OutputStream") == 1
    assert labels.index("OutputStream") == labels.index("PrimaryYield") + 1
    lookup_call = calls[labels.index("OutputStream")]
    assert lookup_call["scope"] == calls[0]["scope"]
    assert lookup_call["limit"] == MAX_TABLE_ROWS + 1
    assert lookup_call["sort_by"] == [RECORD_ORDER_PROPERTY]


def test_lookups_may_match_on_several_fields() -> None:
    values = lookup_declaration_values()
    values["TABLE_SOURCES"]["hydrogenation_product_yield"]["fields"]["RefineryUnitID"]["match"] = {
        "source_id": "stream_source",
        "product_name": "stream_name",
    }
    nodes = lookup_graph_properties()
    streams = []
    for source_id in ("SOURCE_A", "SOURCE_B"):
        for stream in nodes["OutputStream"]:
            streams.append({**stream, "stream_source": source_id})
    nodes["OutputStream"] = streams

    tables = _load(_BackendFactory(nodes), values=values)

    assert tables == graph_tables()


def test_a_matched_record_without_the_lookup_field_gives_an_empty_value() -> None:
    nodes = lookup_graph_properties()
    del nodes["OutputStream"][0]["source_unit"]

    tables = _load(_BackendFactory(nodes), values=lookup_declaration_values())

    first_stream = graph_properties()["PrimaryYield"][0]["product_name"]
    for row in tables["hydrogenation_product_yield"]:
        if row["ProductName"] == first_stream:
            assert row["RefineryUnitID"] is None
        else:
            assert row["RefineryUnitID"] is not None


def test_an_object_used_as_table_and_lookup_is_read_once() -> None:
    values = lookup_declaration_values()
    values["TABLE_SOURCES"]["hydrogenation_product_yield"]["fields"]["RefineryUnitID"] = {
        "lookup": "SourceYard",
        "match": {"source_id": "source_id"},
        "field": "source_name",
    }
    factory = _BackendFactory()

    tables = _load(factory, values=values)

    labels = [call["element_class"] for call in factory.backends[0].calls]
    assert labels.count("SourceYard") == 1
    assert len(labels) == len(values["TABLE_SOURCES"])
    assert {row["RefineryUnitID"] for row in tables["hydrogenation_product_yield"]} == {"Feed A", "FEED_B"}


def _drop_first_stream(nodes: dict[str, list[Any]]) -> None:
    del nodes["OutputStream"][0]


def _repeat_first_stream(nodes: dict[str, list[Any]]) -> None:
    nodes["OutputStream"].append(dict(nodes["OutputStream"][0], source_unit="UNIT_OTHER"))


def _clear_first_row_match_value(nodes: dict[str, list[Any]]) -> None:
    del nodes["PrimaryYield"][0]["product_name"]


def _number_first_stream_name(nodes: dict[str, list[Any]]) -> None:
    # The table keeps text "101" while the related record stores number 101.
    first_stream = nodes["PrimaryYield"][0]["product_name"]
    for properties in nodes["PrimaryYield"]:
        if properties["product_name"] == first_stream:
            properties["product_name"] = "101"
    nodes["OutputStream"][0]["stream_name"] = 101


def _empty_streams(nodes: dict[str, list[Any]]) -> None:
    nodes["OutputStream"] = []


def _too_many_streams(nodes: dict[str, list[Any]]) -> None:
    nodes["OutputStream"] = nodes["OutputStream"] + [{"stream_name": "UNUSED"}] * MAX_TABLE_ROWS


@pytest.mark.parametrize("mutate", [_drop_first_stream, _number_first_stream_name])
def test_rows_without_a_matching_related_record_are_left_out(mutate: Any) -> None:
    first_stream = graph_properties()["PrimaryYield"][0]["product_name"]
    nodes = lookup_graph_properties()
    mutate(nodes)

    tables = _load(_BackendFactory(nodes), values=lookup_declaration_values())

    expected = graph_tables()
    expected["hydrogenation_product_yield"] = [
        row for row in expected["hydrogenation_product_yield"] if row["ProductName"] != first_stream
    ]
    assert expected["hydrogenation_product_yield"]
    assert tables == expected


def test_left_out_rows_are_counted_for_every_table_with_a_lookup() -> None:
    first_stream = graph_properties()["PrimaryYield"][0]["product_name"]
    expected = 0
    for row in graph_tables()["hydrogenation_product_yield"]:
        if row["ProductName"] == first_stream:
            expected += 1
    nodes = lookup_graph_properties()
    _drop_first_stream(nodes)

    dropped = _read(_BackendFactory(nodes), values=lookup_declaration_values())
    complete = _read(_BackendFactory(lookup_graph_properties()), values=lookup_declaration_values())
    without_lookups = _read(_BackendFactory())

    assert expected > 0
    assert dropped.left_out_rows == {"hydrogenation_product_yield": expected}
    assert complete.left_out_rows == {"hydrogenation_product_yield": 0}
    assert without_lookups.left_out_rows == {}


def test_a_table_without_any_matching_related_record_is_rejected() -> None:
    nodes = lookup_graph_properties()
    nodes["OutputStream"] = [{"stream_name": "UNUSED", "source_unit": "UNIT_OTHER"}]
    factory = _BackendFactory(nodes)

    with pytest.raises(
        DeclarativeTableReadError,
        match="hydrogenation_product_yield has no row with a matching lookup record",
    ):
        _load(factory, values=lookup_declaration_values())

    assert factory.backends[0].closed is True


@pytest.mark.parametrize(
    ("mutate", "message"),
    [
        (_repeat_first_stream, "has a row matching more than one record"),
        (_clear_first_row_match_value, "has a row without a lookup value"),
        (_empty_streams, "is empty"),
        (_too_many_streams, "exceeds {} rows".format(MAX_TABLE_ROWS)),
    ],
)
def test_lookups_fail_on_missing_match_values_or_ambiguous_records(mutate: Any, message: str) -> None:
    nodes = lookup_graph_properties()
    mutate(nodes)
    factory = _BackendFactory(nodes)

    with pytest.raises(
        DeclarativeTableReadError,
        match="hydrogenation_product_yield lookup RefineryUnitID {}".format(message),
    ):
        _load(factory, values=lookup_declaration_values())

    assert factory.backends[0].closed is True
