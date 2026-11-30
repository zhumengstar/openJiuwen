# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Value objects for one script invocation and its outcome.

Both script entries used to pass roughly thirty positional arguments into the
process runner and to re-derive "did it fail" from the output text.  These two
dataclasses are the only shape the execution core accepts and returns, so an
entry can differ from the other only in the request it builds.
"""

from __future__ import annotations

from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

from agent.script_execution.validation import ScriptOutputStatus


@dataclass(frozen=True)
class SandboxOptions:
    """The sandbox knobs of one invocation, grouped away from the script facts.

    ``required`` is the fail-closed switch: when set, a request the sandbox
    cannot run is refused instead of falling back to local execution.
    """

    prepare_data_connection: bool = True
    include_data_connection_env: bool = True
    network_endpoint: Optional[str] = None
    read_only_paths: Sequence[Path] = ()
    writable_paths: Sequence[Path] = ()
    run_id: Optional[str] = None
    required: bool = False
    restrict_filesystem_to_ontology: bool = False


@dataclass(frozen=True)
class ScriptRunRequest:
    """Everything the execution core needs to run one script.

    ``cli_args`` holds already-converted command-line values; the core only
    coerces them to text.  ``base_path``/``ontology_dir`` are accepted as either
    ``Path`` or string because tool adapters carry them across JSON boundaries,
    and the core normalizes them once at the filesystem boundary.
    """

    script_path: str
    base_path: Any = None
    cli_args: Sequence[Any] = ()
    timeout_seconds: int = 300
    tool_call_id: Optional[str] = None
    caller: Optional[str] = None
    run_id: Optional[str] = None
    session_id: Optional[str] = None
    turn_id: Optional[int] = None
    extra_pythonpath_dirs: Sequence[Path] = ()
    env_overrides: Optional[Mapping[str, str]] = None
    workspace_id: Optional[str] = None
    ontology_id: Optional[str] = None
    ontology_dir: Any = None
    data_access: str = "live"
    clean_env: bool = False
    include_stderr_on_success: bool = True
    stdout_limit_bytes: Optional[int] = None
    stderr_limit_bytes: Optional[int] = None
    file_size_limit_bytes: Optional[int] = None
    cancel_event: Any = None
    sandbox: SandboxOptions = SandboxOptions()

    def with_cli_args(self, cli_args: Sequence[Any]) -> "ScriptRunRequest":
        """Return this request with the CLI arguments owned by the binder."""
        args = list(cli_args)
        if args == list(self.cli_args):
            return self
        return replace(self, cli_args=args)


@dataclass(frozen=True)
class ScriptRunResult:
    """Outcome of one run: the public output text, the verdict, and the timing.

    The verdict is explicit:

    * ``error_code is None`` -- the script ran; the output is its own text.
    * ``error_code`` set -- the run failed and the code names the failure class;
      ``terminal`` says whether a deterministic request may retry it.

    ``is_error`` is therefore derived from the code, never from the output text,
    so downstream code cannot re-classify the same run differently.  Use
    :meth:`succeeded` or :meth:`failed` to build a result with an explicit verdict.
    """

    output: str
    elapsed_ms: int = 0
    error_code: Optional[str] = None
    terminal: bool = False

    @classmethod
    def succeeded(cls, output: str, *, elapsed_ms: int = 0) -> "ScriptRunResult":
        """A run that completed: the output belongs to the script, not to us."""
        return cls(output=output, elapsed_ms=elapsed_ms, error_code=None)

    @classmethod
    def failed(
        cls,
        output: str,
        *,
        error_code: str,
        terminal: bool,
        elapsed_ms: int = 0,
    ) -> "ScriptRunResult":
        """A run that failed: the output is a core-rendered failure message."""
        return cls(
            output=output,
            elapsed_ms=elapsed_ms,
            error_code=error_code,
            terminal=terminal,
        )

    @property
    def is_error(self) -> bool:
        return self.error_code is not None

    @property
    def status(self) -> ScriptOutputStatus:
        """Return the verdict in the shape used by the execution pipeline."""
        return ScriptOutputStatus(
            is_error=self.error_code is not None,
            terminal=self.terminal,
            error_code=self.error_code,
        )
