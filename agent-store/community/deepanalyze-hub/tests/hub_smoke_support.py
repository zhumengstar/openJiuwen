#!/usr/bin/env python3


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

"""Shared helpers for the phase smoke tests."""

import json
import logging
import sys
import urllib.error
import urllib.request


BASE = "http://localhost:22000"
LOGGER = logging.getLogger("deepanalyze-hub-tests")
RESULTS = []


def configure_logging():
    """Keep smoke-test output readable while using the logging framework."""
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)


def test(name, condition, detail=""):
    """Record and log one smoke-test assertion."""
    status = "PASS" if condition else "FAIL"
    RESULTS.append((name, status, detail))
    suffix = f" — {detail}" if detail and not condition else ""
    LOGGER.info("%s: %s%s", status, name, suffix)


def api(method, path, **options):
    """Call the hub API and return a status code and decoded JSON body."""
    url = f"{BASE}{path}"
    headers = {"Content-Type": "application/json"}
    token = options.get("token")
    worker_token = options.get("worker_token")
    api_key = options.get("api_key")
    data = options.get("data")

    if token:
        headers["Authorization"] = f"Bearer {token}"
    if worker_token:
        headers["Authorization"] = f"Bearer {worker_token}"
    if api_key:
        headers["X-API-Key"] = api_key

    body = json.dumps(data).encode() if data else None
    request = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        response = urllib.request.urlopen(request)
        return response.status, json.loads(response.read().decode())
    except urllib.error.HTTPError as error:
        try:
            return error.code, json.loads(error.read().decode())
        except Exception:
            return error.code, {}
    except Exception as error:
        return 0, {"error": str(error)}
