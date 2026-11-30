from __future__ import annotations

import pytest

from agent_observe.common.context import (
    RequestContext,
    bind,
    current,
    try_current,
)
from agent_observe.common.errors import ErrorCode, ObserveError


def test_current_without_binding() -> None:
    assert try_current() is None
    with pytest.raises(ObserveError) as err:
        current()
    assert err.value.code is ErrorCode.CONTEXT_MISSING


def test_bind_derives_child_and_restores_parent() -> None:
    parent = RequestContext(project_id="p-1", operator="alice")

    with bind(parent) as ctx:
        assert ctx is parent
        assert current() is parent

        with bind(operator="bob") as child:
            assert child.project_id == "p-1"
            assert child.operator == "bob"
            assert child.trace_id == parent.trace_id

        assert current() is parent

    assert try_current() is None


def test_bind_root_requires_project_id() -> None:
    with pytest.raises(ObserveError) as err:
        with bind(workspace_id="w-1"):
            pass
    assert err.value.code is ErrorCode.CONTEXT_MISSING


def test_context_rejects_empty_project() -> None:
    with pytest.raises(ObserveError) as err:
        RequestContext(project_id="  ")
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_replace_keeps_other_fields() -> None:
    ctx = RequestContext(project_id="p-1", operator="alice")
    other = ctx.replace(operator="bob")
    assert other.project_id == "p-1"
    assert other.trace_id == ctx.trace_id
    assert other.to_dict()["operator"] == "bob"
