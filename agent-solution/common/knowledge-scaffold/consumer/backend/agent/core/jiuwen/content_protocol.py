# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Normalize inline reasoning protocol markers in model content."""

from __future__ import annotations

from collections.abc import Mapping
from typing import Any, Optional

_PROTOCOL_END_TAG = "</think>"
_PROTOCOL_START_TAG = "<think>"
_PROTOCOL_TAG_PREFIXES = tuple(
    sorted({_PROTOCOL_END_TAG, _PROTOCOL_START_TAG}, key=len, reverse=True)
)


class _ProtocolContentNormalizer:
    """Remove leaked think protocol markers from ordinary streamed content.

    Providers may split a marker over any number of stream chunks. The parser
    therefore keeps only a possible marker prefix between calls. Markdown code
    fences and quoted text are passed through, because a user can legitimately
    ask the model to show protocol syntax as an example.
    """

    _QUOTE_PAIRS = {"“": "”", "‘": "’"}

    def __init__(self, *, preserve_tags: bool = False, capture_orphan_prefix: bool = False) -> None:
        self.preserve_tags = bool(preserve_tags)
        self.capture_orphan_prefix = bool(capture_orphan_prefix)
        self._pending = ""
        self._in_fence = False
        self._inline_code = False
        self._think_text: str | None = None
        self._reasoning_ready: list[str] = []
        self._seen_protocol_tag = False
        self._quote: str | None = None
        self._escaped = False
        self._previous_char = ""

    @property
    def protected(self) -> bool:
        return self._in_fence or self._inline_code or self._quote is not None

    def feed(self, text: str) -> str:
        if not text:
            return ""
        source = "{}{}".format(self._pending, str(text))
        self._pending = ""
        output: list[str] = []
        index = 0
        while index < len(source):
            if self._think_text is not None:
                if source.startswith(_PROTOCOL_END_TAG, index):
                    self._reasoning_ready.append(self._think_text)
                    self._think_text = None
                    self._seen_protocol_tag = True
                    index += len(_PROTOCOL_END_TAG)
                    continue
                if source[index] == "<" and _PROTOCOL_END_TAG.startswith(source[index:]):
                    self._pending = source[index:]
                    break
                self._think_text += source[index]
                index += 1
                continue
            if source[index] == "`" and len(source) - index < 3:
                self._pending = source[index:]
                break
            can_toggle_fence = self._in_fence or (
                not self._inline_code and self._quote is None
            )
            if source.startswith("```", index) and can_toggle_fence:
                output.append("```")
                self._in_fence = not self._in_fence
                self._previous_char = "`"
                index += 3
                continue
            if not self.preserve_tags and not self.protected and source[index] == "<":
                matched = next(
                    (tag for tag in _PROTOCOL_TAG_PREFIXES if source.startswith(tag, index)),
                    None,
                )
                if matched == _PROTOCOL_END_TAG:
                    if self.capture_orphan_prefix and not self._seen_protocol_tag:
                        self._reasoning_ready.append("".join(output))
                        output.clear()
                    self._seen_protocol_tag = True
                    index += len(matched)
                    continue
                if matched == _PROTOCOL_START_TAG:
                    # Hold the opener until a matching closer confirms it is
                    # protocol syntax. Unmatched text stays in the answer.
                    self._think_text = ""
                    index += len(matched)
                    continue
                if any(tag.startswith(source[index:]) for tag in _PROTOCOL_TAG_PREFIXES):
                    self._pending = source[index:]
                    break

            char = source[index]
            if not self._in_fence and self._quote is None and char == "`":
                output.append(char)
                self._inline_code = not self._inline_code
                self._previous_char = char
                index += 1
                continue

            output.append(char)
            self._update_quote_state(char)
            index += 1
        return "".join(output)

    def finish(self) -> str:
        pending = self._pending
        self._pending = ""
        if self._think_text is not None:
            pending = "{}{}{}".format(_PROTOCOL_START_TAG, self._think_text, pending)
            self._think_text = None
        return pending

    def discard_pending(self) -> None:
        self._pending = ""
        self._think_text = None

    def take_reasoning(self) -> str:
        text = "".join(self._reasoning_ready)
        self._reasoning_ready.clear()
        return text

    def _update_quote_state(self, char: str) -> None:
        if self._in_fence or self._inline_code or self._escaped:
            self._escaped = False
        elif char == "\\":
            self._escaped = True
        elif self._quote is None:
            if char in self._QUOTE_PAIRS:
                self._quote = self._QUOTE_PAIRS[char]
            elif char == '"':
                self._quote = char
            elif char == "'" and not self._previous_char.isalnum():
                self._quote = char
        elif char == self._quote:
            self._quote = None
        self._previous_char = char


def _content_normalizer_for_stream(stream_state: Optional[Mapping[str, Any]]) -> _ProtocolContentNormalizer | None:
    if not isinstance(stream_state, Mapping):
        return None
    normalizer = stream_state.get("content_normalizer")
    return normalizer if isinstance(normalizer, _ProtocolContentNormalizer) else None


def _normalize_stream_content_delta(stream_state: Optional[Mapping[str, Any]], text: str) -> str:
    normalizer = _content_normalizer_for_stream(stream_state)
    if normalizer is None:
        return _normalize_protocol_content(text)
    return normalizer.feed(text)


def _normalize_protocol_content(text: str, *, preserve_tags: bool = False) -> str:
    content, _reasoning = _normalize_protocol_message(text, preserve_tags=preserve_tags)
    return content


def _normalize_protocol_message(
    text: str,
    *,
    preserve_tags: bool = False,
    capture_orphan_prefix: bool = False,
) -> tuple[str, str]:
    normalizer = _ProtocolContentNormalizer(
        preserve_tags=preserve_tags,
        capture_orphan_prefix=capture_orphan_prefix,
    )
    content = "{}{}".format(normalizer.feed(str(text or "")), normalizer.finish())
    return content, normalizer.take_reasoning()


def _should_preserve_protocol_tags(state: Optional[Mapping[str, Any]]) -> bool:
    """Honor requests that explicitly ask the model to display think syntax."""
    if not isinstance(state, Mapping):
        return False
    request = str(state.get("user_request") or "")
    if not request:
        for message in reversed(list(state.get("messages") or [])):
            if isinstance(message, Mapping) and message.get("role") == "user":
                request = str(message.get("content") or "")
                break
    return _PROTOCOL_END_TAG in request or _PROTOCOL_START_TAG in request
