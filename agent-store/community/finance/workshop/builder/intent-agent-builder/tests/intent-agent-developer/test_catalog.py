from __future__ import annotations

from io import StringIO

import pytest
from intent_agent import (
    CatalogValidationError,
    IntentCatalog,
    IntentRequest,
    RequestScopeError,
)


def test_loads_valid_catalog_and_preserves_complete_names() -> None:
    catalog = IntentCatalog.from_lines(
        StringIO(
            '{"intent_name":"基金业务.咨询","intent_description":"咨询基金"}\n'
            '{"intent_name":"基金业务.购买","intent_description":"购买基金"}\n'
        )
    )

    assert list(catalog) == ["基金业务.咨询", "基金业务.购买"]
    assert catalog["基金业务.咨询"].intent_description == "咨询基金"
    assert "基金业务" not in catalog


@pytest.mark.parametrize(
    ("content", "message"),
    [
        ("not-json\n", "line 1: invalid JSON"),
        ('{"intent_name":"a"}\n', "missing intent_description"),
        (
            '{"intent_name":"a","intent_description":"A","samples":[]}\n',
            "unknown samples",
        ),
        ('{"intent_name":","intent_description":"A"}\n', "intent_name"),
        ('{"intent_name":"a","intent_description":""}\n', "intent_description"),
        ("\n", "line 1: blank lines"),
        ("[]\n", "line 1: record must be an object"),
    ],
)
def test_rejects_invalid_line_shapes(content: str, message: str) -> None:
    with pytest.raises(CatalogValidationError, match=message):
        IntentCatalog.from_lines(StringIO(content))


def test_rejects_duplicate_names_with_line_and_name() -> None:
    with pytest.raises(
        CatalogValidationError,
        match="line 2: duplicate intent_name 'same'",
    ):
        IntentCatalog.from_lines(
            StringIO(
                '{"intent_name":"same","intent_description":"first"}\n'
                '{"intent_name":"same","intent_description":"second"}\n'
            )
        )


def test_resolves_candidate_and_exclusion_scope(catalog: IntentCatalog) -> None:
    request = IntentRequest(
        query="转账",
        candidate_intents=(
            "资金业务.转账.境内转账",
            "账户业务.余额查询",
        ),
        excluded_intents=("账户业务.余额查询",),
    )

    assert catalog.resolve_scope(request) == {"资金业务.转账.境内转账"}


def test_empty_candidates_mean_full_catalog(catalog: IntentCatalog) -> None:
    assert catalog.resolve_scope(IntentRequest(query="查询")) == set(catalog)


@pytest.mark.parametrize(
    "intent_request",
    [
        IntentRequest(query="x", candidate_intents=("不存在",)),
        IntentRequest(query="x", excluded_intents=("不存在",)),
        IntentRequest(
            query="x",
            candidate_intents=("账户业务.余额查询",),
            excluded_intents=("账户业务.余额查询",),
        ),
    ],
)
def test_rejects_unknown_or_empty_request_scope(
    catalog: IntentCatalog,
    intent_request: IntentRequest,
) -> None:
    with pytest.raises(RequestScopeError):
        catalog.resolve_scope(intent_request)
