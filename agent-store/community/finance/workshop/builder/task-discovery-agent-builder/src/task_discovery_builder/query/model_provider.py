"""Pluggable, receipt-producing model inference boundary for Deep Search."""

from __future__ import annotations

import hashlib
import json
import socket
import time
import urllib.error
import urllib.request
from collections.abc import Callable, Mapping
from typing import Any, Protocol

from pydantic import Field, StrictFloat, StrictStr, model_validator

from task_discovery_builder.candidate.revision_config import (
    AgentRevisionConfig, AnswerRevisionConfig, RoutingRevisionConfig,
)

from .models import (
    ModelInvocationReceipt,
    ModelInvocationStatus,
    StrictModel,
)

_MAX_MODEL_RESPONSE_BYTES = 4 * 1024 * 1024


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Reject redirects so bearer credentials never cross endpoint boundaries."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):  # type: ignore[no-untyped-def]
        return None


class ModelInferenceRequest(StrictModel):
    invocation_id: str
    run_id: str
    node_id: str
    task_kind: str
    prompt_version: str
    schema_version: str
    model: str
    locale: str = "zh-CN"
    deadline_ms: int = Field(default=8000, ge=500, le=120000)
    token_budget: int = Field(default=2048, ge=64, le=32768)
    cost_budget: float | None = Field(default=None, ge=0.0)
    connection_level: str
    authorized_payload: dict[str, Any]
    system_prompt_override: StrictStr | None = None
    temperature_override: StrictFloat | None = Field(default=None, ge=0, le=1, allow_inf_nan=False)

    @model_validator(mode="after")
    def bounded_guidance(self) -> ModelInferenceRequest:
        if self.system_prompt_override is not None:
            if self.task_kind == "answer-synthesis":
                AnswerRevisionConfig(system_prompt=self.system_prompt_override)
            elif self.task_kind == "source-selection":
                RoutingRevisionConfig(system_prompt=self.system_prompt_override)
            else:
                raise ValueError("guidance cannot override other model tasks")
        return self

    @property
    def input_digest(self) -> str:
        projection = self.authorized_payload
        if self.system_prompt_override is not None or self.temperature_override is not None:
            projection = {
                "authorized_payload": self.authorized_payload,
                "system_prompt_override": self.system_prompt_override,
                "temperature_override": self.temperature_override,
            }
        material = json.dumps(
            projection,
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        return hashlib.sha256(material.encode("utf-8")).hexdigest()


class ModelInferenceResult(StrictModel):
    status: ModelInvocationStatus
    output: dict[str, Any] | None = None
    message: str = ""
    receipt: ModelInvocationReceipt


class ModelInferenceProvider(Protocol):
    """A model can propose typed structures but can never grant authority."""

    def invoke(
        self,
        request: ModelInferenceRequest,
        *,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> ModelInferenceResult:
        ...


def _receipt(
    request: ModelInferenceRequest,
    *,
    provider: str,
    status: ModelInvocationStatus,
    total_ms: int,
    network_ms: int = 0,
    reason_code: str = "ok",
    input_tokens: int | None = None,
    output_tokens: int | None = None,
    cached_tokens: int | None = None,
    retry_count: int = 0,
) -> ModelInvocationReceipt:
    material = "|".join(
        (
            request.run_id,
            request.node_id,
            request.invocation_id,
            request.task_kind,
            request.schema_version,
            request.prompt_version,
            request.model,
            request.input_digest,
            str(status),
        )
    )
    return ModelInvocationReceipt(
        receipt_id="model-receipt-" + hashlib.sha256(material.encode()).hexdigest()[:20],
        invocation_id=request.invocation_id,
        run_id=request.run_id,
        node_id=request.node_id,
        task_kind=request.task_kind,
        provider=provider,
        model=request.model,
        prompt_version=request.prompt_version,
        schema_version=request.schema_version,
        connection_level=request.connection_level,
        status=status,
        network_ms=network_ms,
        total_ms=total_ms,
        input_tokens=input_tokens,
        output_tokens=output_tokens,
        cached_tokens=cached_tokens,
        retry_count=retry_count,
        reason_code=reason_code,
    )


def _cached_token_count(usage: Mapping[str, Any]) -> int | None:
    """Read cache usage from common OpenAI-compatible response shapes."""

    direct = usage.get("prompt_cache_hit_tokens", usage.get("cached_tokens"))
    if direct is not None:
        return int(direct)
    for detail_key in ("prompt_tokens_details", "input_tokens_details"):
        details = usage.get(detail_key)
        if isinstance(details, Mapping) and details.get("cached_tokens") is not None:
            return int(details["cached_tokens"])
    return None


class UnavailableModelProvider:
    """Fail-closed provider used when a trusted deployment binding is absent."""

    provider_name = "unavailable"
    connection_level = "unavailable"

    def invoke(
        self,
        request: ModelInferenceRequest,
        *,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> ModelInferenceResult:
        status = (
            ModelInvocationStatus.CANCELLED
            if cancel_requested and cancel_requested()
            else ModelInvocationStatus.UNAVAILABLE
        )
        reason = "cancel-requested" if status == ModelInvocationStatus.CANCELLED else "binding-missing"
        return ModelInferenceResult(
            status=status,
            message="模型调用已取消。" if status == ModelInvocationStatus.CANCELLED else "当前未配置可信模型服务。",
            receipt=_receipt(
                request,
                provider=self.provider_name,
                status=status,
                total_ms=0,
                reason_code=reason,
            ),
        )


class ReferenceModelProvider:
    """Deterministic test provider with the same public receipt contract."""

    provider_name = "reference-structured-model"
    connection_level = "reference"

    def __init__(self, responder: Callable[[ModelInferenceRequest], Mapping[str, Any]]) -> None:
        self._responder = responder

    def invoke(
        self,
        request: ModelInferenceRequest,
        *,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> ModelInferenceResult:
        started = time.monotonic_ns()
        if cancel_requested and cancel_requested():
            status = ModelInvocationStatus.CANCELLED
            output = None
            reason = "cancel-requested"
        else:
            try:
                proposed = self._responder(request)
                if not isinstance(proposed, Mapping):
                    raise TypeError("model output must be an object")
                output = dict(proposed)
                status = ModelInvocationStatus.COMPLETE
                reason = "ok"
            except (TypeError, ValueError):
                output = None
                status = ModelInvocationStatus.INVALID_OUTPUT
                reason = "invalid-structured-output"
        elapsed = max(0, (time.monotonic_ns() - started) // 1_000_000)
        return ModelInferenceResult(
            status=status,
            output=output,
            message="结构化候选已生成。" if output is not None else "模型未返回可用结构。",
            receipt=_receipt(
                request,
                provider=self.provider_name,
                status=status,
                total_ms=elapsed,
                reason_code=reason,
            ),
        )


class CandidateRevisionModelProvider:
    """Host-bound data-only guidance; original provider and safety gates remain."""

    def __init__(self, provider: ModelInferenceProvider, config: AgentRevisionConfig) -> None:
        self.config = AgentRevisionConfig.model_validate(config.model_dump(mode="json"))
        self.provider = provider
        self.provider_name = getattr(provider, "provider_name", type(provider).__name__)
        self.connection_level = getattr(provider, "connection_level", None)

    def invoke(
        self, request: ModelInferenceRequest, *,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> ModelInferenceResult:
        updates = {}
        if self.config.model.temperature is not None:
            updates["temperature_override"] = self.config.model.temperature
        if request.task_kind == "answer-synthesis" and self.config.answer.system_prompt is not None:
            updates["system_prompt_override"] = self.config.answer.system_prompt
        if request.task_kind == "source-selection" and self.config.routing.system_prompt is not None:
            updates["system_prompt_override"] = self.config.routing.system_prompt
        if updates:
            request = ModelInferenceRequest.model_validate({
                **request.model_dump(mode="python"), **updates,
            })
        return self.provider.invoke(request, cancel_requested=cancel_requested)


class JsonHttpModelProvider:
    """Minimal OpenAI-compatible JSON provider using only the Python standard library."""

    def __init__(
        self,
        *,
        endpoint: str,
        api_key_provider: Callable[[], str],
        provider_name: str,
        connection_level: str,
        system_prompt: str,
        thinking_mode: str | None = None,
    ) -> None:
        if connection_level == "production" and not endpoint.lower().startswith("https://"):
            raise ValueError("production model endpoint must use HTTPS")
        if thinking_mode not in {None, "enabled", "disabled"}:
            raise ValueError("thinking_mode must be enabled, disabled or unset")
        self._endpoint = endpoint
        self._api_key_provider = api_key_provider
        self.provider_name = provider_name
        self.connection_level = connection_level
        self._system_prompt = system_prompt
        self._thinking_mode = thinking_mode
        self._opener = urllib.request.build_opener(_NoRedirectHandler())

    def invoke(
        self,
        request: ModelInferenceRequest,
        *,
        cancel_requested: Callable[[], bool] | None = None,
    ) -> ModelInferenceResult:
        if request.connection_level != self.connection_level:
            return ModelInferenceResult(
                status=ModelInvocationStatus.DENIED,
                message="模型连接级别与运行配置不一致。",
                receipt=_receipt(
                    request,
                    provider=self.provider_name,
                    status=ModelInvocationStatus.DENIED,
                    total_ms=0,
                    reason_code="connection-level-mismatch",
                ),
            )
        if cancel_requested and cancel_requested():
            return ModelInferenceResult(
                status=ModelInvocationStatus.CANCELLED,
                message="模型调用已取消。",
                receipt=_receipt(
                    request,
                    provider=self.provider_name,
                    status=ModelInvocationStatus.CANCELLED,
                    total_ms=0,
                    reason_code="cancel-requested",
                ),
            )

        started = time.monotonic_ns()
        status = ModelInvocationStatus.UNAVAILABLE
        output: dict[str, Any] | None = None
        reason = "provider-unavailable"
        input_tokens: int | None = None
        output_tokens: int | None = None
        cached_tokens: int | None = None
        payload = {
            "model": request.model,
            "messages": (
                {"role": "system", "content": (
                    self._system_prompt + "\n\nCandidate "
                    + ("routing" if request.task_kind == "source-selection" else "answer")
                    + " guidance:\n" + request.system_prompt_override
                    if request.system_prompt_override is not None else self._system_prompt
                )},
                {
                    "role": "user",
                    "content": json.dumps(request.authorized_payload, ensure_ascii=False),
                },
            ),
            "response_format": {"type": "json_object"},
            "max_tokens": request.token_budget,
            "temperature": request.temperature_override if request.temperature_override is not None else 0,
        }
        if self._thinking_mode is not None:
            payload["thinking"] = {"type": self._thinking_mode}
        try:
            api_key = self._api_key_provider()
            if not api_key:
                raise PermissionError("model credential is unavailable")
            http_request = urllib.request.Request(
                self._endpoint,
                data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                headers={
                    "Authorization": f"Bearer {api_key}",
                    "Content-Type": "application/json",
                },
                method="POST",
            )
            with self._opener.open(
                http_request,
                timeout=request.deadline_ms / 1000,
            ) as response:
                response_body = response.read(_MAX_MODEL_RESPONSE_BYTES + 1)
            if len(response_body) > _MAX_MODEL_RESPONSE_BYTES:
                raise ValueError("model response exceeds size limit")
            envelope = json.loads(response_body.decode("utf-8"))
            content = envelope["choices"][0]["message"]["content"]
            parsed = json.loads(content) if isinstance(content, str) else content
            if not isinstance(parsed, dict):
                raise ValueError("structured response must be an object")
            output = parsed
            usage = envelope.get("usage", {})
            input_tokens = usage.get("prompt_tokens")
            output_tokens = usage.get("completion_tokens")
            cached_tokens = _cached_token_count(usage)
            status = ModelInvocationStatus.COMPLETE
            reason = "ok"
        except urllib.error.HTTPError as error:
            status = (
                ModelInvocationStatus.RATE_LIMITED
                if error.code == 429
                else ModelInvocationStatus.UNAVAILABLE
            )
            reason = f"http-{error.code}"
        except TimeoutError:
            status = ModelInvocationStatus.TIMEOUT
            reason = "deadline-exceeded"
        except (KeyError, TypeError, ValueError):
            status = ModelInvocationStatus.INVALID_OUTPUT
            reason = "invalid-structured-output"
        except OSError:
            status = ModelInvocationStatus.UNAVAILABLE
            reason = "provider-unavailable"

        elapsed = max(1, (time.monotonic_ns() - started) // 1_000_000)
        return ModelInferenceResult(
            status=status,
            output=output,
            message="结构化候选已生成。" if output is not None else "模型调用未产生可用结构。",
            receipt=_receipt(
                request,
                provider=self.provider_name,
                status=status,
                network_ms=elapsed,
                total_ms=elapsed,
                reason_code=reason,
                input_tokens=input_tokens,
                output_tokens=output_tokens,
                cached_tokens=cached_tokens,
            ),
        )
