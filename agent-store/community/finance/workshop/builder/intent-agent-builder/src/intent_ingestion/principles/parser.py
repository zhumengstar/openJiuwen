"""Parse the small Markdown contract used to describe Layer levels."""

from __future__ import annotations

import re
from dataclasses import dataclass
from importlib.resources import files

from ..models import InputIssue

_LEVEL = re.compile(r"^L([1-9][0-9]*)$")
_SEPARATOR = re.compile(r"^:?-{3,}:?$")
_REQUIRED_COLUMNS = ("层级", "名称", "定义")
_DEFAULT_RESOURCE = "layer-principles-0.1.0.md"


@dataclass(frozen=True, slots=True)
class LayerDefinition:
    """One declared level in a Layer hierarchy."""

    level: int
    name: str
    definition: str


@dataclass(frozen=True, slots=True)
class LayerPrinciples:
    """Validated levels and the material from which they were read."""

    source: str
    levels: tuple[LayerDefinition, ...]

    @property
    def depth(self) -> int:
        return len(self.levels)


def load_default_layer_principles() -> LayerPrinciples:
    """Load and validate the 0.1.0 default bundled with the package."""

    resource = files("intent_ingestion.defaults").joinpath(_DEFAULT_RESOURCE)
    return parse_layer_principles(
        resource.read_text(encoding="utf-8"),
        source="builtin://intent-ingestion/layer-principles/0.1.0",
    )


def parse_layer_principles(text: str, *, source: str) -> LayerPrinciples:
    """Parse the first Markdown table with 层级、名称、定义 columns."""

    lines = text.splitlines()
    header_index = _find_header(lines)
    if header_index is None:
        raise _principle_issue(
            source,
            "Markdown table is missing required columns: 层级, 名称, 定义",
            "add one table whose header contains 层级、名称、定义",
        )

    if header_index + 1 >= len(lines):
        raise _principle_issue(
            source,
            f"line {header_index + 1}: Markdown table has no separator row",
            "add the separator row immediately below the table header",
        )

    header = _cells(lines[header_index])
    separator = _cells(lines[header_index + 1])
    if len(separator) < len(header) or not all(
        _SEPARATOR.fullmatch(cell.replace(" ", "")) for cell in separator[: len(header)]
    ):
        raise _principle_issue(
            source,
            f"line {header_index + 2}: invalid Markdown table separator",
            "use cells such as --- below every table header",
        )

    column_indexes = {name: header.index(name) for name in _REQUIRED_COLUMNS}
    definitions: list[LayerDefinition] = []
    seen_names: set[str] = set()
    row_index = header_index + 2
    while row_index < len(lines):
        raw = lines[row_index]
        if not raw.strip():
            if definitions:
                break
            row_index += 1
            continue
        if "|" not in raw:
            break

        cells = _cells(raw)
        required_width = max(column_indexes.values()) + 1
        if len(cells) < required_width:
            raise _principle_issue(
                source,
                f"line {row_index + 1}: table row is missing required values",
                "provide a level, unique name, and non-empty definition",
            )

        level_text = cells[column_indexes["层级"]].strip()
        name = cells[column_indexes["名称"]].strip()
        definition = cells[column_indexes["定义"]].strip()
        match = _LEVEL.fullmatch(level_text)
        expected_level = len(definitions) + 1
        if match is None or int(match.group(1)) != expected_level:
            raise _principle_issue(
                source,
                f"line {row_index + 1}: expected L{expected_level}, got {level_text or 'empty'}",
                f"number levels continuously from L1; change this row to L{expected_level}",
            )
        if not name:
            raise _principle_issue(
                source,
                f"line {row_index + 1}: layer name is empty",
                "provide a unique name for this layer",
            )
        if name in seen_names:
            raise _principle_issue(
                source,
                f"line {row_index + 1}: duplicate layer name: {name}",
                "use a different name for each layer",
            )
        if not definition:
            raise _principle_issue(
                source,
                f"line {row_index + 1}: definition is empty",
                "describe what an Intent at this layer represents",
            )
        definitions.append(
            LayerDefinition(
                level=expected_level,
                name=name,
                definition=definition,
            )
        )
        seen_names.add(name)
        row_index += 1

    if not definitions:
        raise _principle_issue(
            source,
            f"line {header_index + 1}: Layer table contains no definitions",
            "add at least an L1 definition row",
        )
    return LayerPrinciples(source=source, levels=tuple(definitions))


def _find_header(lines: list[str]) -> int | None:
    for index, line in enumerate(lines):
        cells = _cells(line)
        if all(column in cells for column in _REQUIRED_COLUMNS):
            return index
    return None


def _cells(line: str) -> list[str]:
    stripped = line.strip()
    if stripped.startswith("|"):
        stripped = stripped[1:]
    if stripped.endswith("|"):
        stripped = stripped[:-1]
    return [cell.strip() for cell in stripped.split("|")] if "|" in line else []


def _principle_issue(source: str, reason: str, action: str) -> InputIssue:
    return InputIssue(
        material="layer_principles",
        location=source,
        reason=reason,
        action=action,
    )
