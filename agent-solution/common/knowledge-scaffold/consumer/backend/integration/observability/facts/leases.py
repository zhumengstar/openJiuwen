# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Live-run leases shared by every process that records run facts.

Runs are recorded by the backend process (the standalone MCP service forwards
chat runs to it), but two backend processes can share the runtime directory
for a while, e.g. when a restarting instance overlaps the new one. Each
process publishes the runs it is executing and refreshes that lease every few
seconds; crash recovery skips runs listed in
another process's fresh lease, so a run that is still executing elsewhere is
never backfilled as interrupted. A dead process's lease goes stale after
``LEASE_TTL_S`` and its runs become recoverable.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Iterable
import uuid

from utils.logging import get_logger

logger = get_logger("observability.facts.leases")

LEASE_HEARTBEAT_S = 5
LEASE_TTL_S = 15
_SUFFIX = ".json"


def publish_lease(lease_dir: Path, instance_id: str, run_ids: Iterable[str], *, now_ms: int) -> None:
    lease_dir.mkdir(parents=True, exist_ok=True)
    path = lease_dir / (instance_id + _SUFFIX)
    temporary = path.with_name("{}.{}.tmp".format(path.name, uuid.uuid4().hex))
    payload = {"instance_id": instance_id, "updated_ms": now_ms, "run_ids": sorted(run_ids)}
    try:
        temporary.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def withdraw_lease(lease_dir: Path, instance_id: str) -> None:
    (lease_dir / (instance_id + _SUFFIX)).unlink(missing_ok=True)


def runs_leased_elsewhere(lease_dir: Path, instance_id: str, *, now_ms: int) -> set[str]:
    """Runs another live process is executing."""
    leased: set[str] = set()
    if not lease_dir.is_dir():
        return leased
    for path in lease_dir.glob("*" + _SUFFIX):
        if path.name == instance_id + _SUFFIX:
            continue
        try:
            payload = json.loads(path.read_text(encoding="utf-8"))
            fresh = now_ms - int(payload["updated_ms"]) <= LEASE_TTL_S * 1000
            run_ids = [str(run_id) for run_id in payload["run_ids"]]
        except (OSError, ValueError, KeyError, TypeError):
            continue
        if fresh:
            leased.update(run_ids)
        else:
            path.unlink(missing_ok=True)
    return leased
