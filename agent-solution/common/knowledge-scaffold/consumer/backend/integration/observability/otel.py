# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""OpenTelemetry as trace context only.

The tracer provider gives requests and runs W3C trace ids, honours inbound
``traceparent`` headers and lets the client instrumentations propagate it on
outbound calls. No span processor or exporter is installed: run facts are the
only recorded data, so spans are never exported anywhere.
"""

from __future__ import annotations

import importlib
import os
import threading
from typing import Any

from utils.logging import get_logger

logger = get_logger("observability.otel")

_lock = threading.RLock()
_provider_initialized = False
_client_instrumentation_initialized = False
_instrumented_apps: set[int] = set()


def initialize_open_telemetry(app: Any = None) -> None:
    """Install the tracer provider and supported instrumentation once per process."""
    global _provider_initialized, _client_instrumentation_initialized

    with _lock:
        try:
            from opentelemetry import trace
            from opentelemetry.sdk.resources import Resource
            from opentelemetry.sdk.trace import TracerProvider
            from opentelemetry.sdk.trace.sampling import ALWAYS_ON
        except ImportError:
            logger.warning("OpenTelemetry SDK is not installed; requests will not carry trace context")
            return

        if not _provider_initialized:
            if not callable(getattr(trace.get_tracer_provider(), "add_span_processor", None)):
                resource = Resource.create(
                    {
                        "service.name": os.getenv("OTEL_SERVICE_NAME", "consumer-backend"),
                        "service.namespace": "onto",
                    }
                )
                trace.set_tracer_provider(TracerProvider(resource=resource, sampler=ALWAYS_ON))
            _provider_initialized = True

        if app is not None:
            _instrument_fastapi(app)
        if not _client_instrumentation_initialized:
            _instrument_clients()
            _client_instrumentation_initialized = True


def _instrument_fastapi(app: Any) -> None:
    app_id = id(app)
    if app_id in _instrumented_apps:
        return
    try:
        from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor

        FastAPIInstrumentor.instrument_app(app)
        _instrumented_apps.add(app_id)
    except ImportError:
        logger.info("FastAPI OpenTelemetry instrumentation is not installed")
    except Exception:
        logger.warning("Failed to instrument FastAPI", exc_info=True)


def _instrument_clients() -> None:
    instrumentors = (
        ("requests", "opentelemetry.instrumentation.requests", "RequestsInstrumentor"),
        ("httpx", "opentelemetry.instrumentation.httpx", "HTTPXClientInstrumentor"),
        ("aiohttp", "opentelemetry.instrumentation.aiohttp_client", "AioHttpClientInstrumentor"),
    )
    for name, module_name, class_name in instrumentors:
        try:
            module = importlib.import_module(module_name)
            getattr(module, class_name)().instrument()
        except ImportError:
            logger.info("%s OpenTelemetry instrumentation is not installed", name)
        except Exception:
            logger.warning("Failed to instrument %s", name, exc_info=True)
