# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Test helpers for driving the shared script execution core directly.

The production code exposes only :func:`agent.script_execution.process.execute_script_process`,
which takes a :class:`~agent.script_execution.models.ScriptRunRequest`.  These
helpers let tests keep their flat keyword call style while still exercising the
same single core.
"""

from __future__ import annotations

from pathlib import Path
from typing import Any, Optional, Sequence

from agent.script_execution import process as process_module
from agent.script_execution.models import SandboxOptions, ScriptRunRequest


def run_script_process(
    script_path: str,
    *,
    args: Sequence[Any] = (),
    base_path: Any = None,
    sandbox_required: bool = False,
    sandbox_read_only_paths: Sequence[Path] = (),
    sandbox_writable_paths: Sequence[Path] = (),
    sandbox_network_endpoint: Optional[str] = None,
    **request_kwargs: Any,
) -> str:
    """Run one script through the core and return its public output text."""
    request = ScriptRunRequest(
        script_path=str(script_path),
        base_path=Path(base_path) if base_path is not None else None,
        cli_args=tuple(args),
        sandbox=SandboxOptions(
            required=sandbox_required,
            read_only_paths=tuple(sandbox_read_only_paths),
            writable_paths=tuple(sandbox_writable_paths),
            network_endpoint=sandbox_network_endpoint,
        ),
        **request_kwargs,
    )
    return process_module.execute_script_process(request).output


__all__ = ["run_script_process"]
