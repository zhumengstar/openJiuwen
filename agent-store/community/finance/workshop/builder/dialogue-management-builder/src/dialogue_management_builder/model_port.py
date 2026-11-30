"""受保护环境配置的真实聊天模型端口，凭据不进入回执。"""

from __future__ import annotations

from dataclasses import dataclass, field
import json
import os
import time
from urllib.parse import urlparse
from urllib.request import Request, build_opener, HTTPRedirectHandler, ProxyHandler


class ModelFailure(ValueError):
    def __init__(self, code: str, receipt: dict):
        super().__init__(code)
        self.receipt = receipt


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


@dataclass
class ChatModel:
    base_url: str
    model: str
    api_key: str = field(default="", repr=False)
    headers: dict = field(default_factory=dict, repr=False)
    timeout_seconds: float = 20.0

    @classmethod
    def from_environment(cls):
        base = os.environ.get("DIALOGUE_MODEL_BASE_URL", "")
        model = os.environ.get("DIALOGUE_MODEL_NAME", "")
        key = os.environ.get("DIALOGUE_MODEL_API_KEY", "")
        if not base or not model or not key:
            return None
        header_bindings = json.loads(
            os.environ.get("DIALOGUE_MODEL_HEADER_ENV_BINDINGS", "{}")
        )
        headers = {}
        for name, env_name in header_bindings.items():
            value = os.environ.get(env_name, "")
            if not value:
                raise ValueError("model-header-binding-missing")
            headers[name] = value
        return cls(
            base,
            model,
            key,
            headers,
            float(os.environ.get("DIALOGUE_MODEL_TIMEOUT_SECONDS", "20")),
        )

    def __post_init__(self):
        parsed = urlparse(self.base_url)
        if (
            parsed.scheme not in {"http", "https"}
            or not parsed.hostname
        ):
            raise ValueError("invalid-model-address")
        if parsed.username or parsed.password:
            raise ValueError("invalid-model-address")
        if parsed.scheme == "http" and parsed.hostname not in {"127.0.0.1", "::1"}:
            raise ValueError("invalid-model-address")
        if "pro" in self.model.lower() or not self.model.strip():
            raise ValueError("model-not-approved")
        if not 0 < self.timeout_seconds <= 120:
            raise ValueError("invalid-model-budget")
        for name, value in self.headers.items():
            if (
                not isinstance(name, str)
                or not isinstance(value, str)
                or any(c in name + value for c in "\r\n")
            ):
                raise ValueError("invalid-model-header")

    def complete(self, messages: list[dict]) -> tuple[dict, dict]:
        start = time.perf_counter()
        receipt = {
            "provider": "compatible-chat",
            "requested_model": self.model,
            "actual_model": None,
            "calls": 1,
            "status": "failed",
        }
        headers = {
            "Content-Type": "application/json",
            "Authorization": "Bearer " + self.api_key,
            **self.headers,
        }
        endpoint = self.base_url.rstrip("/")
        if not endpoint.endswith("/chat/completions"):
            endpoint += "/chat/completions"
        payload = {
            "model": self.model,
            "messages": messages,
            "temperature": 0.2,
            "max_tokens": 1800,
            "response_format": {"type": "json_object"},
            "thinking": {"type": "disabled"},
        }
        code = "model-unavailable"
        try:
            request = Request(
                endpoint,
                data=json.dumps(payload, ensure_ascii=False).encode(),
                headers=headers,
                method="POST",
            )
            if urlparse(endpoint).hostname in {"127.0.0.1", "::1"}:
                opener = build_opener(ProxyHandler({}), NoRedirect())
            else:
                opener = build_opener(NoRedirect())
            with opener.open(request, timeout=self.timeout_seconds) as response:
                raw = response.read(2_000_001)
            if len(raw) > 2_000_000:
                raise ValueError("model-response-too-large")
            body = json.loads(raw)
            receipt["actual_model"] = body.get("model", self.model)
            usage = body.get("usage", {})
            receipt["usage"] = {
                key: usage[key]
                for key in ("prompt_tokens", "completion_tokens", "total_tokens")
                if isinstance(usage.get(key), int)
            }
            if "pro" in str(receipt["actual_model"]).lower():
                raise ValueError("model-not-approved")
            result = json.loads(body["choices"][0]["message"]["content"])
            if not isinstance(result, dict):
                raise ValueError("model-output-invalid")
            receipt["status"] = "complete"
            receipt["elapsed_ms"] = round((time.perf_counter() - start) * 1000, 2)
            return result, receipt
        except (
            OSError,
            ValueError,
            KeyError,
            IndexError,
            TypeError,
        ) as exc:
            if isinstance(exc, (TimeoutError,)) or isinstance(
                getattr(exc, "reason", None), TimeoutError
            ):
                code = "model-timeout"
            elif isinstance(exc, (ValueError, KeyError, IndexError, TypeError)):
                code = "model-output-invalid"
            receipt["elapsed_ms"] = round((time.perf_counter() - start) * 1000, 2)
            raise ModelFailure(code, receipt) from None
