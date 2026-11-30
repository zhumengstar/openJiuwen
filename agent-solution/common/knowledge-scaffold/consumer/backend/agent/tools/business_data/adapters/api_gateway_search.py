# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Agent-facing adapter for the standard third-party data API gateway."""

from __future__ import annotations

import json
import uuid
from typing import Iterator

from agent.tools.business_data.adapters.base import BusinessDataSearchEvent
from agent.tools.business_data.api_gateway import (
    ApiGatewayPlanningError,
    ResolvedObjectDataResource,
    plan_catalog_query,
)
from shared_capabilities.business_data import ApiGatewayProvider, StructuredProviderQuery


def _project_allowed_data(data, data_resource: ResolvedObjectDataResource):
    if not isinstance(data, dict):
        raise ValueError("Adapter 响应 data 格式无效")
    schema = data.get("schema")
    rows = data.get("rows")
    if not isinstance(schema, list) or not isinstance(rows, list):
        raise ValueError("Adapter 响应缺少 schema 或 rows")
    allowed = set(data_resource.primary_key) | set(data_resource.requested_fields)
    projected_schema = [
        item
        for item in schema
        if isinstance(item, dict) and str(item.get("name") or "") in allowed
    ]
    schema_fields = {str(item.get("name") or "") for item in projected_schema}
    missing = set(data_resource.requested_fields) - schema_fields
    if missing:
        raise ValueError("Adapter 响应缺少目标字段")
    projected_rows = []
    for row in rows:
        if not isinstance(row, dict):
            raise ValueError("Adapter 响应行格式无效")
        projected_rows.append({key: value for key, value in row.items() if key in allowed})
    return {"schema": projected_schema, "rows": projected_rows}


def _error_event(
    *,
    code: str,
    message: str,
    retryable: bool,
    resource: str = "",
    step_id: str = "",
    missing: tuple[str, ...] = (),
) -> BusinessDataSearchEvent:
    payload = {
        "success": False,
        "status": "error",
        "provider": "api_gateway",
        "error_code": str(code or "QUERY_FAILED"),
        "message": str(message or "Adapter 查询失败"),
        "retryable": bool(retryable),
    }
    if str(resource or "").strip():
        payload["resource"] = str(resource).strip()
    if str(step_id or "").strip():
        payload["step_id"] = str(step_id).strip()
    if missing:
        payload["missing"] = list(missing)
    return {
        "type": "error",
        "content": json.dumps(payload, ensure_ascii=False),
        "error_code": payload["error_code"],
        "retryable": payload["retryable"],
    }


class ApiGatewaySearchAdapter:
    name = "api_gateway"

    def __init__(self, connection):
        self._client = ApiGatewayProvider(connection)
        self._max_result_rows = max(1, int(connection.options.get("max_result_rows", 100)))

    def search_stream(
        self,
        *,
        query: str,
        entity: str,
        data_resource: ResolvedObjectDataResource,
    ) -> Iterator[BusinessDataSearchEvent]:
        yield {"type": "start", "content": "开始查询第三方业务数据 API"}
        catalog_result = self._client.get_catalog()
        planned = None
        result = None
        for attempt in range(2):
            if not catalog_result.success or not isinstance(catalog_result.data, dict):
                yield _error_event(
                    code=str(
                        catalog_result.metadata.get("error_code")
                        or "CATALOG_FAILED"
                    ),
                    message=catalog_result.error or "Adapter Catalog 获取失败",
                    retryable=bool(
                        catalog_result.metadata.get("retryable", False)
                    ),
                    resource=data_resource.resource_id,
                )
                return
            try:
                planned = plan_catalog_query(
                    catalog=catalog_result.data,
                    data_resource=data_resource,
                    question=query,
                    consumer_max_rows=self._max_result_rows,
                )
            except ApiGatewayPlanningError as exc:
                yield _error_event(
                    code=exc.code,
                    message=str(exc),
                    retryable=False,
                    resource=data_resource.resource_id,
                    missing=exc.missing,
                )
                return
            request_id = "request_{}".format(uuid.uuid4().hex[:16])
            argument_names = sorted(str(key) for key in planned.arguments)
            yield {
                "type": "intermediate",
                "stage": "provider_plan",
                "content": "Provider计划：{} / {}".format(
                    planned.resource,
                    planned.operation,
                ),
                "resource": planned.resource,
                "operation": planned.operation,
                "argument_names": argument_names,
                "revision": planned.revision,
            }
            result = self._client.query_structured(
                StructuredProviderQuery(
                    resource=planned.resource,
                    operation=planned.operation,
                    arguments=dict(planned.arguments),
                    request_id=request_id,
                    revision=planned.revision,
                    page={"limit": planned.max_rows, "cursor": None},
                )
            )
            error_code = str(
                result.metadata.get("error_code") or ""
            ).strip().lower()
            if (
                result.success
                or error_code != "revision_mismatch"
                or attempt == 1
            ):
                break
            self._client.invalidate_catalog()
            catalog_result = self._client.get_catalog(force_refresh=True)
        if planned is None or result is None:
            yield _error_event(
                code="QUERY_FAILED",
                message="Adapter 查询未生成执行结果",
                retryable=False,
                resource=data_resource.resource_id,
            )
            return
        if not result.success:
            yield _error_event(
                code=str(result.metadata.get("error_code") or "QUERY_FAILED"),
                message=result.error or "Adapter 查询失败",
                retryable=bool(result.metadata.get("retryable", False)),
                resource=planned.resource,
                step_id=str(result.metadata.get("step_id") or "").strip(),
            )
            return
        try:
            projected_data = _project_allowed_data(result.data, data_resource)
        except ValueError as exc:
            yield _error_event(
                code="INVALID_PROVIDER_RESULT",
                message=str(exc),
                retryable=False,
                resource=planned.resource,
            )
            return
        output = {
            "success": True,
            "provider": self.name,
            "entity": entity,
            "resource": planned.resource,
            "operation": planned.operation,
            "data": projected_data,
            "row_count": len(projected_data["rows"]),
            "message": result.message,
        }
        yield {"type": "final", "content": json.dumps(output, ensure_ascii=False)}
        yield {"type": "done", "content": "查询流程结束"}

    def close(self) -> None:
        self._client.close()
