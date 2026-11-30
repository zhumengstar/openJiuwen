# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Verified answers pinned while a turn goes on after an authoritative result."""

from __future__ import annotations

from agent.core.shared.authoritative_answers import (
    AUTHORITATIVE_ANSWERS_STATE_KEY,
    answer_text,
    compose_answer,
    pinned_answers,
    pinned_content,
    unfinished_answer,
)
from agent.core.shared.state_updates import apply_state_updates_to_state, merge_tool_state_updates


def test_model_answer_follows_the_pinned_answers_verbatim():
    state = {AUTHORITATIVE_ANSWERS_STATE_KEY: ["Plan title:  \nline one", " second plan "]}

    assert compose_answer(state, "  Check report  ") == "Plan title:  \nline one\n\nsecond plan\n\nCheck report"
    assert compose_answer(state, "") == "Plan title:  \nline one\n\nsecond plan"


def test_answer_is_untouched_when_nothing_was_pinned():
    assert compose_answer({}, "  model answer\n") == "  model answer\n"
    assert compose_answer({AUTHORITATIVE_ANSWERS_STATE_KEY: ["", None]}, "answer") == "answer"
    assert pinned_answers({AUTHORITATIVE_ANSWERS_STATE_KEY: "not a list"}) == []


def test_unfinished_answer_keeps_the_verified_text_and_names_what_did_not_finish():
    text = unfinished_answer("Plan line", "「check_plan」未成功执行。")

    assert text.startswith("Plan line\n\n---\n")
    assert text.endswith("本条消息中的其余要求没有完成。「check_plan」未成功执行。")
    assert unfinished_answer("Plan line").endswith("后续处理出错，请稍后重试。")


def test_answer_text_reads_plain_and_structured_final_output():
    assert answer_text(" plan ") == "plan"
    assert answer_text({"text": "plan"}) == "plan"
    assert answer_text(None) == ""


def test_answers_pinned_across_tool_batches_accumulate():
    state = {}
    apply_state_updates_to_state(state, {AUTHORITATIVE_ANSWERS_STATE_KEY: ["first"]})
    apply_state_updates_to_state(state, {AUTHORITATIVE_ANSWERS_STATE_KEY: ["second"]})
    merged = merge_tool_state_updates(
        {AUTHORITATIVE_ANSWERS_STATE_KEY: ["first"]},
        {AUTHORITATIVE_ANSWERS_STATE_KEY: ["second"]},
    )

    assert pinned_content(state) == "first\n\nsecond"
    assert merged[AUTHORITATIVE_ANSWERS_STATE_KEY] == ["first", "second"]
