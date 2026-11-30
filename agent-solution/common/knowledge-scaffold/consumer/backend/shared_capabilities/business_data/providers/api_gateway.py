# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Standard third-party data API gateway protocol implementation."""

from __future__ import annotations

import copy
import hashlib
import threading
import time
from typing import Any
from urllib.parse import urljoin

import requests

from ..connection import EffectiveConnection
from ..contracts import ProviderCapabilities, ProviderResult, StructuredProviderQuery
from ..transport.http import create_api_gateway_session, extract_error_detail, sanitize_public_text


_CATALOG_CACHE: dict[tuple[str, str, str], tuple[float, dict[str, Any]]] = {}
_CATALOG_CACHE_LOCK = threading.Lock()


class ApiGatewayProvider:
    capabilities = ProviderCapabilities(
        query=False,
        query_sql=False,
        native_streaming=False,
        probe=True,
        structured_query=True,
    )

    def __init__(self, connection: EffectiveConnection, session=None):
        self.connection = connection
        self._session = session or create_api_gateway_session(
            catalog_max_retries=int(
                connection.options.get(
                    "catalog_max_retries",
                    connection.options.get("max_retries", 1),
                )
            ),
        )
        self._owns_session = session is None

    def get_catalog(
        self,
        *,
        timeout_seconds: float | None = None,
        force_refresh: bool = False,
    ) -> ProviderResult:
        profile = str(self.connection.options.get("profile") or "").strip()
        if not profile:
            return ProviderResult(
                success=False,
                error="Adapter Profile 未配置",
                metadata={"error_code": "missing_profile", "retryable": False},
            )
        cache_ttl = max(0, int(self.connection.options.get("catalog_ttl_seconds", 60)))
        cache_key = self._catalog_cache_key(profile)
        if cache_ttl and not force_refresh:
            with _CATALOG_CACHE_LOCK:
                cached = _CATALOG_CACHE.get(cache_key)
                if cached is not None and cached[0] > time.monotonic():
                    payload = copy.deepcopy(cached[1])
                    return ProviderResult(
                        success=True,
                        data=payload,
                        metadata={"revision": payload["revision"], "cache_hit": True},
                    )
        try:
            response = self._session.get(
                self._endpoint_url("v1/catalog"),
                headers=self._headers(),
                params={"profile": profile},
                timeout=timeout_seconds
                or float(
                    self.connection.options.get(
                        "catalog_timeout_seconds",
                        self.connection.options.get("timeout_seconds", 30),
                    )
                ),
            )
        except requests.exceptions.RequestException:
            return ProviderResult(
                success=False,
                error="Connection failed",
                metadata={"error_code": "transport_error", "retryable": True},
            )
        result = self._parse_catalog_response(response, profile=profile)
        if result.success and isinstance(result.data, dict) and cache_ttl:
            with _CATALOG_CACHE_LOCK:
                _CATALOG_CACHE[cache_key] = (
                    time.monotonic() + cache_ttl,
                    copy.deepcopy(result.data),
                )
        return result

    def invalidate_catalog(self) -> None:
        profile = str(self.connection.options.get("profile") or "").strip()
        if not profile:
            return
        with _CATALOG_CACHE_LOCK:
            _CATALOG_CACHE.pop(self._catalog_cache_key(profile), None)

    def query_structured(self, request: StructuredProviderQuery) -> ProviderResult:
        profile = str(self.connection.options.get("profile") or "").strip()
        max_rows = max(1, int(self.connection.options.get("max_result_rows", 100)))
        max_response_bytes = max(
            1024,
            int(self.connection.options.get("max_response_bytes", 4 * 1024 * 1024)),
        )
        body = {
            "protocol_version": "1.0",
            "request_id": request.request_id,
            "profile": profile,
            "catalog_revision": request.revision,
            "resource": request.resource,
            "operation": request.operation,
            "arguments": dict(request.arguments),
            "page": {
                **dict(request.page or {}),
                "limit": min(int(request.page.get("limit") or max_rows), max_rows),
            },
        }
        headers = self._headers()
        headers["Idempotency-Key"] = request.request_id
        try:
            response = self._session.post(
                self._endpoint_url("v1/query"),
                headers=headers,
                json=body,
                timeout=float(
                    self.connection.options.get(
                        "query_timeout_seconds",
                        self.connection.options.get("timeout_seconds", 30),
                    )
                ),
            )
        except requests.exceptions.RequestException:
            return ProviderResult(
                success=False,
                error="Connection failed",
                metadata={"error_code": "transport_error", "retryable": True},
            )
        if len(getattr(response, "content", b"") or b"") > max_response_bytes:
            return ProviderResult(
                success=False,
                error="Adapter 响应超过 Consumer 大小限制",
                metadata={"error_code": "response_too_large", "retryable": False},
            )
        payload = self._json_payload(response)
        if payload is None:
            return ProviderResult(
                success=False,
                error="Invalid JSON response",
                metadata={"error_code": "invalid_json", "retryable": False},
            )
        if payload.get("protocol_version") != "1.0":
            return ProviderResult(
                success=False,
                error="Adapter 响应协议版本无效",
                metadata={"error_code": "invalid_protocol_version", "retryable": False},
            )
        if response.status_code >= 400 or payload.get("status") != "succeeded":
            error = payload.get("error") if isinstance(payload.get("error"), dict) else {}
            code = str(error.get("code") or "http_error")
            message = sanitize_public_text(
                error.get("message") or extract_error_detail(response),
                self.connection.endpoint,
                self.connection.auth.token,
            )
            return ProviderResult(
                success=False,
                error=message or "Adapter 查询失败",
                metadata={
                    "error_code": code,
                    "retryable": bool(error.get("retryable", False)),
                    "http_status": response.status_code,
                    "step_id": str(error.get("step_id") or "").strip(),
                },
            )
        if str(payload.get("request_id") or "") != request.request_id:
            return ProviderResult(
                success=False,
                error="Adapter request_id 不匹配",
                metadata={"error_code": "request_id_mismatch", "retryable": False},
            )
        data = payload.get("data")
        valid_data_shape = (
            isinstance(data, dict)
            and isinstance(data.get("schema"), list)
            and isinstance(data.get("rows"), list)
        )
        if not valid_data_shape:
            return ProviderResult(
                success=False,
                error="Adapter 响应数据格式无效",
                metadata={"error_code": "invalid_payload", "retryable": False},
            )
        schema_names = []
        for item in data["schema"]:
            if not isinstance(item, dict) or not str(item.get("name") or "").strip():
                return ProviderResult(
                    success=False,
                    error="Adapter 响应 Schema 格式无效",
                    metadata={"error_code": "invalid_schema", "retryable": False},
                )
            name = str(item["name"]).strip()
            if name in schema_names:
                return ProviderResult(
                    success=False,
                    error="Adapter 响应 Schema 字段重复",
                    metadata={"error_code": "invalid_schema", "retryable": False},
                )
            schema_names.append(name)
        schema_set = set(schema_names)
        for row in data["rows"]:
            if not isinstance(row, dict) or not set(row).issubset(schema_set):
                return ProviderResult(
                    success=False,
                    error="Adapter 响应行字段不在 Schema 中",
                    metadata={"error_code": "invalid_payload", "retryable": False},
                )
        rows = data["rows"]
        if len(rows) > max_rows:
            return ProviderResult(
                success=False,
                error="Adapter 响应超过 Consumer 行数限制",
                metadata={"error_code": "response_too_large", "retryable": False},
            )
        raw_metadata = payload.get("metadata")
        if not isinstance(raw_metadata, dict):
            return ProviderResult(
                success=False,
                error="Adapter 响应 metadata 格式无效",
                metadata={"error_code": "invalid_payload", "retryable": False},
            )
        metadata = dict(raw_metadata)
        response_revision = str(metadata.get("config_revision") or "").strip()
        if response_revision != request.revision:
            return ProviderResult(
                success=False,
                error="Adapter 响应配置版本不一致",
                metadata={"error_code": "revision_mismatch", "retryable": False},
            )
        if "row_count" in metadata and metadata.get("row_count") != len(rows):
            return ProviderResult(
                success=False,
                error="Adapter 响应行数元数据不一致",
                metadata={"error_code": "invalid_payload", "retryable": False},
            )
        page = payload.get("page")
        if page is not None:
            if not isinstance(page, dict) or not isinstance(page.get("truncated"), bool):
                return ProviderResult(
                    success=False,
                    error="Adapter 响应 page 格式无效",
                    metadata={"error_code": "invalid_payload", "retryable": False},
                )
            next_cursor = page.get("next_cursor")
            if next_cursor is not None and not isinstance(next_cursor, str):
                return ProviderResult(
                    success=False,
                    error="Adapter 响应分页游标格式无效",
                    metadata={"error_code": "invalid_payload", "retryable": False},
                )
        metadata["row_count"] = len(rows)
        metadata["operation"] = request.operation
        metadata["resource"] = request.resource
        return ProviderResult(
            success=True,
            data=data,
            message="查询成功，返回 {} 行数据".format(len(rows)) if rows else "查询成功，无数据返回",
            metadata=metadata,
        )

    def probe(self, timeout_seconds: float | None = None) -> ProviderResult:
        try:
            response = self._session.get(
                self._endpoint_url("v1/health"),
                headers=self._headers(),
                timeout=timeout_seconds or 10,
            )
        except requests.exceptions.RequestException:
            return ProviderResult(success=False, error="Connection failed")
        if response.status_code >= 400:
            return ProviderResult(success=False, error="Adapter 健康检查失败")
        catalog = self.get_catalog(timeout_seconds=timeout_seconds or 10)
        if not catalog.success:
            return catalog
        resources = catalog.data.get("resources") if isinstance(catalog.data, dict) else []
        resource_count = len(resources) if isinstance(resources, list) else 0
        operation_count = sum(
            len(item.get("operations") or [])
            for item in resources
            if isinstance(item, dict) and isinstance(item.get("operations"), list)
        )
        return ProviderResult(
            success=True,
            message="第三方数据 API Adapter 连接正常",
            metadata={
                "revision": str(catalog.data.get("revision") or ""),
                "resource_count": resource_count,
                "operation_count": operation_count,
            },
        )

    def close(self) -> None:
        if self._owns_session:
            self._session.close()

    def _headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self.connection.auth.type == "bearer" and self.connection.auth.token:
            headers["Authorization"] = "Bearer {}".format(self.connection.auth.token)
        return headers

    def _parse_catalog_response(self, response: Any, *, profile: str) -> ProviderResult:
        payload = self._json_payload(response)
        if payload is None:
            return ProviderResult(
                success=False,
                error="Invalid JSON response",
                metadata={"error_code": "invalid_json", "retryable": False},
            )
        if response.status_code >= 400:
            return ProviderResult(
                success=False,
                error=sanitize_public_text(
                    extract_error_detail(response),
                    self.connection.endpoint,
                    self.connection.auth.token,
                ),
                metadata={"error_code": "http_error", "retryable": response.status_code >= 500},
            )
        if not self._catalog_header_is_valid(payload, profile):
            return ProviderResult(
                success=False,
                error="Adapter Catalog 格式无效",
                metadata={"error_code": "invalid_catalog", "retryable": False},
            )
        seen_resources = set()
        for resource in payload["resources"]:
            if not isinstance(resource, dict) or not str(resource.get("id") or "").strip():
                return ProviderResult(
                    success=False,
                    error="Adapter Catalog Resource 格式无效",
                    metadata={"error_code": "invalid_catalog", "retryable": False},
                )
            resource_id = str(resource["id"]).strip()
            if resource_id in seen_resources or not isinstance(resource.get("operations"), list):
                return ProviderResult(
                    success=False,
                    error="Adapter Catalog Resource 重复或缺少 Operation",
                    metadata={"error_code": "invalid_catalog", "retryable": False},
                )
            seen_resources.add(resource_id)
            seen_operations = set()
            for operation in resource["operations"]:
                if not self._catalog_operation_is_valid(operation):
                    return ProviderResult(
                        success=False,
                        error="Adapter Catalog Operation 格式无效",
                        metadata={"error_code": "invalid_catalog", "retryable": False},
                    )
                operation_id = str(operation["id"]).strip()
                if operation_id in seen_operations:
                    return ProviderResult(
                        success=False,
                        error="Adapter Catalog Operation 重复",
                        metadata={"error_code": "invalid_catalog", "retryable": False},
                    )
                seen_operations.add(operation_id)
        return ProviderResult(success=True, data=payload, metadata={"revision": payload["revision"]})

    @staticmethod
    def _json_payload(response: Any) -> dict[str, Any] | None:
        try:
            payload = response.json()
        except (TypeError, ValueError):
            return None
        return payload if isinstance(payload, dict) else None

    @staticmethod
    def _catalog_header_is_valid(payload: dict[str, Any], profile: str) -> bool:
        if payload.get("protocol_version") != "1.0":
            return False
        if str(payload.get("profile") or "") != profile:
            return False
        if not str(payload.get("revision") or "").strip():
            return False
        return isinstance(payload.get("resources"), list)

    @staticmethod
    def _catalog_operation_is_valid(operation: Any) -> bool:
        if not isinstance(operation, dict):
            return False
        if not str(operation.get("id") or "").strip():
            return False
        if not isinstance(operation.get("input_schema"), dict):
            return False
        output_fields = operation.get("output_fields")
        return isinstance(output_fields, list) and bool(output_fields)

    def _endpoint_url(self, path: str) -> str:
        endpoint = "{}/".format(self.connection.endpoint.rstrip("/"))
        return urljoin(endpoint, str(path or "").lstrip("/"))

    def _catalog_cache_key(self, profile: str) -> tuple[str, str, str]:
        token_digest = hashlib.sha256(
            str(self.connection.auth.token or "").encode("utf-8")
        ).hexdigest()[:16]
        return (self.connection.endpoint, profile, token_digest)
