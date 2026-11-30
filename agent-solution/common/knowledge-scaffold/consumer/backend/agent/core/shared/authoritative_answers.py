# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Verified answers a turn keeps while the model goes on working.

An authoritative tool used to end the turn with its verified text as the whole
answer, so a request that also asked for something else only ever got the
first part.  When the turn is allowed to continue, that text is pinned here
instead: the model may take on the rest of the user's message, but the answer
the user receives always leads with the pinned text exactly as the tool
rendered it, and no later failure can take it away.
"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from typing import Any

AUTHORITATIVE_ANSWERS_STATE_KEY = "authoritative_answers"
# The turn still completes, because the pinned answers are real results, but
# what followed them did not finish and must not be read as part of the answer.
AUTHORITATIVE_ONLY_INCOMPLETE_REASON = "authoritative_result_only"

CONTINUE_AFTER_AUTHORITATIVE_NOTE = (
    "<runtime-note>This result is verified and final. The platform already shows its summary to the "
    "user verbatim, directly above your reply, so your reply must not repeat, restate, tabulate, "
    "reformat, summarize or recompute it. If the user's message also asks for something else, do that "
    "now in this turn and answer only that part (when the user numbered the requests, continue with the "
    "next one). Otherwise end your turn without further text.</runtime-note>"
)

_ANSWER_SEPARATOR = "\n\n"
_UNFINISHED_SEPARATOR = "\n\n---\n"
_UNFINISHED_NOTICE = "⚠️ 以上是已通过验证的结果；本条消息中的其余要求没有完成。{}"
_DEFAULT_UNFINISHED_REASON = "后续处理出错，请稍后重试。"


def answer_text(final_output: Any) -> str:
    """Read the text a tool or the runtime stored as a turn's final output."""
    if isinstance(final_output, Mapping):
        return str(final_output.get("text") or final_output.get("output") or final_output.get("content") or "").strip()
    return str(final_output or "").strip()


def pinned_answers(state: Mapping[str, Any]) -> list[str]:
    values = state.get(AUTHORITATIVE_ANSWERS_STATE_KEY) if isinstance(state, Mapping) else None
    if not isinstance(values, Sequence) or isinstance(values, (str, bytes)):
        return []
    return [text for text in (str(value or "").strip() for value in values) if text]


def pinned_content(state: Mapping[str, Any]) -> str:
    return _ANSWER_SEPARATOR.join(pinned_answers(state))


def compose_answer(state: Mapping[str, Any], text: Any) -> str:
    """Lead the model's own answer with the verified text pinned this turn."""
    pinned = pinned_content(state)
    own = str(text or "").strip()
    if not pinned:
        return str(text or "")
    return _ANSWER_SEPARATOR.join(part for part in (pinned, own) if part)


def unfinished_answer(pinned: str, detail: str = "") -> str:
    """Keep the verified text and say plainly that the rest did not finish."""
    notice = _UNFINISHED_NOTICE.format(str(detail or "").strip() or _DEFAULT_UNFINISHED_REASON)
    return "{}{}{}".format(pinned.rstrip(), _UNFINISHED_SEPARATOR, notice)


__all__ = [
    "AUTHORITATIVE_ANSWERS_STATE_KEY",
    "AUTHORITATIVE_ONLY_INCOMPLETE_REASON",
    "CONTINUE_AFTER_AUTHORITATIVE_NOTE",
    "answer_text",
    "compose_answer",
    "pinned_answers",
    "pinned_content",
    "unfinished_answer",
]
