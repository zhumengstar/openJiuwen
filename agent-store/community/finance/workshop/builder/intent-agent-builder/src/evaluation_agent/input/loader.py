"""测试集与标准 Intent 清单加载：工作区相对路径、URL 或内联 File/Data Part。

加载即固定内容：返回的内容与摘要进入不可变快照，之后修改来源文件不影响本次 Run。
只读原始输入，不覆盖 ``requirements/``、``testsets/``、``agents/`` 任何内容。
"""

from __future__ import annotations

import csv
import io
import json
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
from typing import Any

import httpx
import yaml
from finance_builder_base.contracts import ErrorDetail
from finance_builder_base.runtime import UnsafeWorkspacePath, resolve_workspace_path
from pydantic import ValidationError

from evaluation_agent.input.models import (
    ClarificationItem,
    EvaluationInputError,
    IntentCatalog,
    MaterialSource,
    TestSet,
)

_HTTP_TIMEOUT_SECONDS = 10.0


@dataclass(frozen=True)
class LoadedMaterial:
    """已加载材料：解析后的内容、内容摘要与公共安全来源描述。"""

    content: Any
    digest: str
    origin: str


def _parse_document(raw: bytes, *, field: str) -> Any:
    """按材料后缀解析 JSON/YAML 或确定性 CSV 行。"""
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.material.unreadable",
                message="material is not valid UTF-8 text",
                field=field,
            ),
            (ClarificationItem(field=field, reason="材料不是可读取的文本文件"),),
        ) from exc
    if field.casefold().split("?", maxsplit=1)[0].endswith(".csv"):
        reader = csv.DictReader(io.StringIO(text))
        if not reader.fieldnames:
            raise EvaluationInputError(
                ErrorDetail(
                    code="evaluation.material.unreadable",
                    message="CSV material has no header",
                    field=field,
                ),
                (ClarificationItem(field=field, reason="CSV 材料缺少表头"),),
            )
        return [dict(row) for row in reader]
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        try:
            return yaml.safe_load(text)
        except yaml.YAMLError as exc:
            raise EvaluationInputError(
                ErrorDetail(
                    code="evaluation.material.unreadable",
                    message="material is neither valid JSON nor YAML",
                    field=field,
                ),
                (ClarificationItem(field=field, reason="材料内容不是有效的 JSON 或 YAML"),),
            ) from exc


async def load_material(source: MaterialSource, workspace_root: Path) -> LoadedMaterial:
    """按来源类型加载材料；不可访问/不可读时给出反问项。"""
    if source.kind == "file-part":
        if source.content is None:
            raise EvaluationInputError(
                ErrorDetail(
                    code="evaluation.material.invalid",
                    message="file part has no content",
                    field="content",
                ),
                (ClarificationItem(field="content", reason="File Part 缺少内容"),),
            )
        canonical = json.dumps(source.content, sort_keys=True, ensure_ascii=False).encode("utf-8")
        return LoadedMaterial(
            content=source.content,
            digest=sha256(canonical).hexdigest(),
            origin=f"file-part:{source.name or 'inline'}",
        )

    if source.locator is None:
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.material.invalid",
                message="material reference has no locator",
                field="locator",
            ),
            (ClarificationItem(field="locator", reason="材料引用缺少地址"),),
        )
    if source.kind == "workspace-path":
        try:
            path = resolve_workspace_path(workspace_root, source.locator, required_type="file")
        except UnsafeWorkspacePath as exc:
            raise EvaluationInputError(
                ErrorDetail(
                    code="evaluation.material.inaccessible",
                    message="workspace material is not accessible",
                    field=source.locator,
                ),
                (
                    ClarificationItem(
                        field=source.locator,
                        reason=f"工作区材料不可访问（{exc.code}），请确认相对路径",
                    ),
                ),
            ) from exc
        raw = path.read_bytes()
        return LoadedMaterial(
            content=_parse_document(raw, field=source.locator),
            digest=sha256(raw).hexdigest(),
            origin=source.locator,
        )

    try:
        async with httpx.AsyncClient(timeout=_HTTP_TIMEOUT_SECONDS) as client:
            response = await client.get(source.locator)
            response.raise_for_status()
    except httpx.HTTPError as exc:
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.material.inaccessible",
                message="remote material is not accessible",
                field=source.locator,
            ),
            (
                ClarificationItem(
                    field=source.locator,
                    reason="URL 材料不可访问，请确认地址与网络",
                ),
            ),
        ) from exc
    raw = response.content
    return LoadedMaterial(
        content=_parse_document(raw, field=source.locator),
        digest=sha256(raw).hexdigest(),
        origin=source.locator,
    )


def _parse_typed(model: type, content: Any, *, origin: str, what: str) -> Any:
    try:
        return model.model_validate(content)
    except ValidationError as exc:
        items = tuple(
            ClarificationItem(
                field=".".join(str(part) for part in error.get("loc", ())) or "(root)",
                reason=(
                    "缺少必填输入项" if error.get("type") == "missing" else str(error.get("msg", "内容无效"))[:200]
                ),
            )
            for error in exc.errors()
        )
        raise EvaluationInputError(
            ErrorDetail(
                code="evaluation.material.invalid",
                message=f"{what} content failed validation",
                field=origin,
            ),
            items,
        ) from exc


async def load_testset(source: MaterialSource, workspace_root: Path) -> tuple[TestSet, str]:
    """加载并校验测试集；返回（测试集, 内容摘要）。版本缺失时以摘要代替。"""
    material = await load_material(source, workspace_root)
    testset = _parse_typed(TestSet, material.content, origin=material.origin, what="testset")
    return testset, material.digest


async def load_intent_catalog(source: MaterialSource, workspace_root: Path) -> tuple[IntentCatalog, str]:
    """加载并校验标准 Intent 清单；返回（清单, 内容摘要）。"""
    material = await load_material(source, workspace_root)
    content = material.content
    if isinstance(content, list):
        content = {
            "intents": [
                {
                    "name": row.get("name") or row.get("intent_name") or "",
                    "description": (row.get("description") or row.get("intent_description") or ""),
                    "boundary": row.get("boundary") or row.get("layer") or None,
                }
                for row in content
                if isinstance(row, dict)
            ]
        }
    catalog = _parse_typed(IntentCatalog, content, origin=material.origin, what="intent catalog")
    return catalog, material.digest
