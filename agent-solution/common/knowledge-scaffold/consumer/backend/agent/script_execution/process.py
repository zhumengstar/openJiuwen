# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Single sandbox/local process execution core for ontology scripts.

Both script entries (the agent tool and the direct/deterministic branch) run
every operation through :func:`execute_script_process`, so script path
admission, child environment construction, the sandbox decision with its
fallback policy, process spawning, output limits, cancellation and public error
rendering exist exactly once.  Callers keep their own admission and
observability responsibilities; the core owns the process.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence

from agent.script_execution.environment import BACKEND_DIR
from agent.script_execution.models import ScriptRunRequest, ScriptRunResult
from agent.script_execution.validation import (
    SCRIPT_ERROR_CODE_ERROR as _SCRIPT_ERROR_CODE_ERROR,
    SCRIPT_EXECUTION_INTERNAL_ERROR as _SCRIPT_EXECUTION_INTERNAL_ERROR,
    classify_script_output,
    combine_process_output,
    extract_public_argparse_error,
    extract_public_python_exception_type,
    extract_public_script_error,
    extract_public_script_stdout_error,
)
from agent.tools.business_data.script_env import SCRIPT_BUSINESS_DATA_CONNECTION_ENV
from integration.sandbox.alerts import log_sandbox_security_fallback
from integration.sandbox.config import load_sandbox_config
from integration.sandbox.errors import (
    SandboxExecError,
    SandboxUnavailableError,
    SandboxUnsupportedProviderError,
)
from integration.sandbox.executor import SandboxScriptExecutor
from utils.logging import get_logger

logger = get_logger("script_execution.process")

# Linux ARG_MAX is typically 2 MB. When env + cmdline exceeds this,
# we offload CLI args to a temp file to bypass the kernel limit.
_MAX_ARG_SAFE_TOTAL = 1_500_000

# Windows CreateProcess command-line limit is 32,767 characters.
# When CLI args alone exceed this, also use the tempfile path.
_MAX_CLI_ARGS_SIZE = 25_000

_SANDBOX_TOOL_MISSING_MARKERS = (
    "can't open file",
    "cannot open file",
    "no module named",
    "modulenotfounderror",
    "command not found",
    "executable file not found",
)
_SANDBOX_POLICY_FAILURE_MARKERS = (
    "policy denied",
    "denied by policy",
    "policy rejected",
    "policy validation",
    "invalid policy",
    "policy error",
    "not allowed by policy",
    "landlock",
    "seccomp",
    "mount denied",
)
_SANDBOX_PERMISSION_FAILURE_MARKERS = (
    "permission denied",
    "operation not permitted",
    "access denied",
)

SCRIPT_LIVE_LOG_ENABLED = os.getenv("SCRIPT_LIVE_LOG_ENABLED", "false").strip().lower() in {
    "1",
    "true",
    "yes",
    "y",
    "on",
}


class _ScriptOutputLimitExceeded(RuntimeError):
    def __init__(self, stream_name: str) -> None:
        super().__init__("{} output exceeds limit".format(stream_name))
        self.stream_name = stream_name


class _ScriptExecutionCancelled(RuntimeError):
    pass


def _format_call_context(
    *,
    tool_call_id: Optional[str],
    caller: Optional[str],
    run_id: Optional[str],
    session_id: Optional[str],
    turn_id: Optional[int],
) -> str:
    parts: List[str] = []
    if tool_call_id:
        parts.append("tool_call_id={}".format(tool_call_id))
    if caller:
        parts.append("caller={}".format(caller))
    if run_id:
        parts.append("run_id={}".format(run_id))
    if session_id:
        parts.append("session_id={}".format(session_id))
    if turn_id is not None:
        parts.append("turn_id={}".format(turn_id))
    return " ".join(parts) if parts else "tool_call_id=n/a"


def _fallback_or_error(
    *,
    fallback_local: bool,
    mode: str = "prefer",
    reason: str,
    blocked_message: str,
    call_context: str,
    script_path: str,
    run_id: Optional[str],
    error: Any = None,
    provider: str = "",
    workspace_id: Optional[str] = None,
    ontology_id: Optional[str] = None,
) -> Optional[str]:
    """Authorize one explicit transition from sandbox to local execution."""
    if not fallback_local:
        return blocked_message
    log_sandbox_security_fallback(
        reason=reason,
        call_context=call_context,
        script_path=script_path,
        run_id=run_id,
        error=type(error).__name__ if error is not None else None,
        mode=mode,
        provider=provider,
        workspace_id=workspace_id,
        ontology_id=ontology_id,
    )
    return None


def _classify_sandbox_failure_text(value: Any) -> Optional[str]:
    """Classify sandbox exceptions, which already use the fallback gate."""
    text = str(value or "").strip().lower()
    if not text:
        return None
    sandbox_failure_markers = (*_SANDBOX_POLICY_FAILURE_MARKERS, *_SANDBOX_PERMISSION_FAILURE_MARKERS)
    if any(marker in text for marker in sandbox_failure_markers):
        return "sandbox_policy_unavailable"
    if any(marker in text for marker in _SANDBOX_TOOL_MISSING_MARKERS):
        return "sandbox_tool_missing"
    return None


def _classify_sandbox_result_failure(
    completed: subprocess.CompletedProcess[str],
) -> Optional[str]:
    """Classify only unambiguous sandbox startup/policy process failures."""
    if completed.returncode == 0:
        return None
    stderr = str(completed.stderr or "").strip().lower()
    if not stderr:
        return None
    if any(marker in stderr for marker in _SANDBOX_POLICY_FAILURE_MARKERS):
        return "sandbox_policy_unavailable"
    if completed.returncode == 126 and any(marker in stderr for marker in _SANDBOX_PERMISSION_FAILURE_MARKERS):
        return "sandbox_policy_unavailable"
    if (
        any(marker in stderr for marker in ("can't open file", "cannot open file"))
        and "no such file or directory" in stderr
    ):
        return "sandbox_tool_missing"
    if "modulenotfounderror" in stderr and "no module named" in stderr:
        return "sandbox_tool_missing"
    if completed.returncode == 127 and any(
        marker in stderr for marker in ("command not found", "executable file not found")
    ):
        return "sandbox_tool_missing"
    return None


def _estimate_cmdline_size(env: Dict[str, str], *cmdline_parts: str) -> int:
    """Estimate total size of env + command line for ARG_MAX checking."""
    total = sum(len(k) + len(v) + 1 for k, v in env.items())
    for part in cmdline_parts:
        total += len(part) + 1
    return total


def _strip_child_environ(src: Dict[str, str]) -> Dict[str, str]:
    """Keep only env vars the child process actually needs.

    Uses a strict allowlist: essential vars (PATH, PYTHONPATH, HOME, …)
    plus project config variables (LLM_*, AUTH_*, …).  Everything else
    is Windows Docker noise that serves no purpose inside the container
    but can push the total past ARG_MAX.
    """
    always_allowed = frozenset(
        {
            "PATH",
            "PYTHONPATH",
            "HOME",
            "USER",
            "LANG",
            "TMPDIR",
            "TEMP",
            "TMP",
            "SHELL",
            "HOSTNAME",
        }
    )
    config_prefixes = (
        "LLM_",
        "TASK_LLM_",
        "AUTH_",
        "MINDSDB_",
        "NL2SQL_",
        "PROJECT_",
        "ONTOLOGY_",
        "MEMORY_",
        "RAG_",
        "AGENT_",
        "APP_",
        "FLASK_",
        "OPENAI_",
        "DOCKER_",
    )
    return {k: v for k, v in src.items() if k in always_allowed or k.startswith(config_prefixes)}


def _run_with_live_logging(
    cmd: List[str],
    *,
    cwd: str,
    env: Dict[str, str],
    timeout_seconds: int,
    script_name: str = "",
) -> subprocess.CompletedProcess:
    """Run subprocess, stream stdout/stderr line-by-line to logger.

    Uses Popen with per-line reading threads so the server log reflects
    script progress in real time.  Callers still get a CompletedProcess
    with accumulated full output — the return value is unchanged.
    """
    proc = subprocess.Popen(
        cmd,
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )

    stdout_lines: List[str] = []
    stderr_lines: List[str] = []

    label = " [{}]".format(script_name) if script_name else ""

    def _read_stdout() -> None:
        stdout = proc.stdout
        if stdout is None:
            logger.error("[script:stdout]%s stream is unavailable", label)
            return
        for line in stdout:
            stdout_lines.append(line)
            logger.info(
                "[script:stdout]%s line_chars=%s",
                label,
                len(line.rstrip("\n\r")),
            )

    def _read_stderr() -> None:
        stderr = proc.stderr
        if stderr is None:
            logger.error("[script:stderr]%s stream is unavailable", label)
            return
        for line in stderr:
            stderr_lines.append(line)
            logger.info(
                "[script:stderr]%s line_chars=%s",
                label,
                len(line.rstrip("\n\r")),
            )

    t_out = threading.Thread(target=_read_stdout, daemon=True)
    t_err = threading.Thread(target=_read_stderr, daemon=True)
    t_out.start()
    t_err.start()

    try:
        proc.wait(timeout=max(1, int(timeout_seconds)))
    except subprocess.TimeoutExpired as exc:
        proc.kill()
        t_out.join(timeout=5)
        t_err.join(timeout=5)
        raise subprocess.TimeoutExpired(
            cmd=cmd,
            timeout=timeout_seconds,
            output="".join(stdout_lines),
            stderr="".join(stderr_lines),
        ) from exc

    t_out.join(timeout=10)
    t_err.join(timeout=10)

    return subprocess.CompletedProcess(
        args=cmd,
        returncode=proc.returncode or 0,
        stdout="".join(stdout_lines),
        stderr="".join(stderr_lines),
    )


def _validated_python_argv(command: Sequence[str]) -> list[str]:
    """Return a shell-free argv restricted to the current Python executable."""
    argv = list(command)
    if not argv:
        raise ValueError("script command is required")
    for argument in argv:
        if not isinstance(argument, str):
            raise ValueError("script command contains an invalid argument")
        if "\x00" in argument:
            raise ValueError("script command contains an invalid argument")
    requested_executable = os.path.normcase(os.path.realpath(argv[0]))
    trusted_executable = os.path.normcase(os.path.realpath(sys.executable))
    if requested_executable != trusted_executable:
        raise ValueError("script command must use the trusted Python interpreter")
    return argv


def _run_with_bounded_output(
    cmd: List[str],
    *,
    cwd: str,
    env: Dict[str, str],
    timeout_seconds: int,
    stdout_limit_bytes: int,
    stderr_limit_bytes: int,
    cancel_event: Optional[threading.Event] = None,
) -> subprocess.CompletedProcess[str]:
    """Capture deterministic script output without unbounded allocation."""
    argv = _validated_python_argv(cmd)
    # Security review: argv is restricted to this process's Python interpreter,
    # is passed as a sequence, and is never parsed by a shell.
    proc = subprocess.Popen(  # NOSONAR(S4721)
        argv,
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=False,
        shell=False,
        close_fds=True,
    )
    outputs = {"stdout": bytearray(), "stderr": bytearray()}
    limits = {
        "stdout": max(1, int(stdout_limit_bytes)),
        "stderr": max(1, int(stderr_limit_bytes)),
    }
    overflow: list[str] = []
    overflow_event = threading.Event()

    def read_stream(stream_name: str, pipe: Any) -> None:
        limit = limits.get(stream_name)
        output = outputs.get(stream_name)
        if limit is None or output is None:
            raise RuntimeError("script output stream is invalid")
        try:
            while True:
                chunk = pipe.read(8192)
                if not chunk:
                    return
                remaining = limit + 1 - len(output)
                if remaining > 0:
                    output.extend(chunk[:remaining])
                if len(output) > limit:
                    if not overflow:
                        overflow.append(stream_name)
                    overflow_event.set()
                    try:
                        proc.terminate()
                    except OSError:
                        pass
                    return
        finally:
            try:
                pipe.close()
            except OSError:
                pass

    stdout_pipe = proc.stdout
    stderr_pipe = proc.stderr
    if stdout_pipe is None or stderr_pipe is None:
        proc.terminate()
        raise RuntimeError("script output pipes are unavailable")
    threads = [
        threading.Thread(target=read_stream, args=("stdout", stdout_pipe), daemon=True),
        threading.Thread(target=read_stream, args=("stderr", stderr_pipe), daemon=True),
    ]
    for thread in threads:
        thread.start()

    deadline = time.monotonic() + max(1, int(timeout_seconds))
    cancelled = False
    timed_out = False
    while proc.poll() is None:
        if cancel_event is not None and cancel_event.is_set():
            cancelled = True
            proc.terminate()
            break
        if overflow_event.is_set():
            break
        if time.monotonic() >= deadline:
            timed_out = True
            proc.terminate()
            break
        time.sleep(0.02)

    if proc.poll() is None:
        try:
            proc.wait(timeout=1)
        except subprocess.TimeoutExpired:
            proc.kill()
    try:
        proc.wait(timeout=2)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=2)
    for thread in threads:
        thread.join(timeout=2)

    stdout = bytes(outputs["stdout"]).decode("utf-8", errors="replace")
    stderr = bytes(outputs["stderr"]).decode("utf-8", errors="replace")
    if cancelled:
        raise _ScriptExecutionCancelled("script execution cancelled")
    if timed_out:
        raise subprocess.TimeoutExpired(
            cmd=cmd,
            timeout=timeout_seconds,
            output=stdout,
            stderr=stderr,
        )
    if overflow:
        raise _ScriptOutputLimitExceeded(overflow[0])
    return subprocess.CompletedProcess(
        args=cmd,
        returncode=int(proc.returncode or 0),
        stdout=stdout,
        stderr=stderr,
    )


def _spawn_with_args_file(
    resolved_path: Path,
    cli_args: List[str],
    env: Dict[str, str],
    cwd: str,
    bounded_output: Optional[Mapping[str, Any]] = None,
    **kwargs: Any,
) -> subprocess.CompletedProcess:
    """Write oversize CLI args to a temp file and run a loader script.

    The loader reads the file, patches ``sys.argv`` to match what the target
    script would have received on the command line, then execs the target.
    This is **transparent** to the target script.

    When the environment itself is too large, we strip oversized or
    non-essential variables — the loader only needs stdlib imports and
    project config.
    """
    # Write CLI args to a temp JSON file
    args_fd, args_path = tempfile.mkstemp(suffix=".args.json")
    os.close(args_fd)
    with open(args_path, "w", encoding="utf-8") as f:
        json.dump(cli_args, f)

    # Write a tiny loader script
    loader_fd, loader_path = tempfile.mkstemp(suffix=".py")
    os.close(loader_fd)
    target = str(resolved_path)
    try:
        with open(loader_path, "w", encoding="utf-8") as f:
            f.write(
                "import json,os,sys,runpy\n"
                "with open({!r}) as _f:\n"
                "  sys.argv = [{!r}] + json.load(_f)\n"
                "os.unlink({!r})\n"
                # Like `python script.py`: the script directory comes first on
                # sys.path, so the script can import its sibling modules.
                "sys.path.insert(0, os.path.dirname({!r}))\n"
                'runpy.run_path({!r}, run_name="__main__")\n'.format(args_path, target, args_path, target, target)
            )

        # Strip oversized env vars — the loader doesn't need them and they
        # can push the total past ARG_MAX even with minimal CLI args.
        child_env = _strip_child_environ(env)

        logger.info(
            "CLI args too large (%d bytes), using tempfile loader: %s -> %s",
            _estimate_cmdline_size(env, sys.executable, str(resolved_path), *cli_args),
            loader_path,
            target,
        )

        try:
            if bounded_output is not None:
                return _run_with_bounded_output(
                    [sys.executable, "-u", loader_path],
                    cwd=cwd,
                    env=child_env,
                    timeout_seconds=int(kwargs.get("timeout", 300)),
                    stdout_limit_bytes=int(bounded_output["stdout_limit_bytes"]),
                    stderr_limit_bytes=int(bounded_output["stderr_limit_bytes"]),
                    cancel_event=bounded_output.get("cancel_event"),
                )
            if SCRIPT_LIVE_LOG_ENABLED:
                timeout_seconds = int(kwargs.get("timeout", 300))
                return _run_with_live_logging(
                    [sys.executable, "-u", loader_path],
                    cwd=cwd,
                    env=child_env,
                    timeout_seconds=timeout_seconds,
                    script_name=resolved_path.name,
                )
            return subprocess.run(
                [sys.executable, loader_path],
                env=child_env,
                cwd=cwd,
                **kwargs,
            )
        finally:
            try:
                os.unlink(args_path)
            except OSError:
                pass
    finally:
        try:
            os.unlink(loader_path)
        except OSError:
            pass

class _ScriptSuccess(str):
    """Output produced by the script itself after it exited successfully.

    A ``str`` subclass so every existing string consumer keeps working while the
    core can still tell a completed run apart from a failure message it rendered.
    """


def execute_script_process(request: ScriptRunRequest) -> ScriptRunResult:
    """Run one script request through the shared execution core.

    This is the single boundary where a process outcome becomes a verdict.
    ``_run_script_request`` marks the output of a completed run with
    :class:`_ScriptSuccess` and returns plain text for every failure it renders
    itself, so a script that prints ``error: ...`` and exits 0 is still a
    success and no caller has to guess from the text.
    """
    started_at = time.monotonic()
    returned = _run_script_request(request)
    elapsed_ms = int((time.monotonic() - started_at) * 1000)
    output = str(returned)
    if isinstance(returned, _ScriptSuccess):
        return ScriptRunResult.succeeded(output, elapsed_ms=elapsed_ms)
    status = classify_script_output(output)
    if not status.is_error:
        logger.error(
            "Script execution core returned unclassified text: caller=%s script_path=%s",
            request.caller,
            request.script_path,
        )
        output = _SCRIPT_EXECUTION_INTERNAL_ERROR
        status = classify_script_output(output)
    return ScriptRunResult.failed(
        output,
        error_code=status.error_code or _SCRIPT_ERROR_CODE_ERROR,
        terminal=status.terminal,
        elapsed_ms=elapsed_ms,
    )


def _run_script_request(request: ScriptRunRequest) -> str:
    """Run a Python script relative to project root and return its output.

    ``extra_pythonpath_dirs`` -- additional directories appended to ``PYTHONPATH``
    so that scripts can import sibling packages (e.g., an ontology directory
    containing a ``scripts/`` package).
    """
    script_path = request.script_path
    args = request.cli_args
    base_path = request.base_path
    timeout_seconds = request.timeout_seconds
    tool_call_id = request.tool_call_id
    caller = request.caller
    run_id = request.run_id
    session_id = request.session_id
    turn_id = request.turn_id
    extra_pythonpath_dirs = request.extra_pythonpath_dirs
    env_overrides = request.env_overrides
    workspace_id = request.workspace_id
    ontology_id = request.ontology_id
    ontology_dir = request.ontology_dir
    data_access = request.data_access
    clean_env = request.clean_env
    include_stderr_on_success = request.include_stderr_on_success
    stdout_limit_bytes = request.stdout_limit_bytes
    stderr_limit_bytes = request.stderr_limit_bytes
    file_size_limit_bytes = request.file_size_limit_bytes
    cancel_event = request.cancel_event
    sandbox = request.sandbox
    sandbox_prepare_data_connection = sandbox.prepare_data_connection
    sandbox_include_data_connection_env = sandbox.include_data_connection_env
    sandbox_network_endpoint = sandbox.network_endpoint
    sandbox_read_only_paths = sandbox.read_only_paths
    sandbox_writable_paths = sandbox.writable_paths
    sandbox_run_id = sandbox.run_id
    sandbox_required = sandbox.required
    sandbox_restrict_filesystem_to_ontology = sandbox.restrict_filesystem_to_ontology
    if data_access not in {"live", "frozen_snapshot"}:
        return "Error: Unsupported script data access mode"
    call_context = _format_call_context(
        tool_call_id=tool_call_id,
        caller=caller,
        run_id=run_id,
        session_id=session_id,
        turn_id=turn_id,
    )

    if not base_path:
        logger.warning(
            "execute_script missing project root (%s): script_path=%s",
            call_context,
            script_path,
        )
        return "Error: Project base path not configured"
    # Tool adapters may carry the project root as a string (especially across
    # JSON/provider boundaries); normalize once at the filesystem boundary.
    base_path = Path(base_path)

    cli_args: List[str] = []
    if args:
        for item in args:
            if item is None:
                continue
            cli_args.append(str(item))

    logger.info(
        "execute_script request received (%s): script_path=%s arg_count=%s",
        call_context,
        script_path,
        len(cli_args),
    )

    resolved_path: Optional[Path] = None
    try:
        base_resolved = base_path.resolve()
        requested_path = Path(script_path)

        if requested_path.is_absolute():
            logger.warning(
                "Blocked absolute script path (%s): script_path=%s",
                call_context,
                script_path,
            )
            return "Error: Absolute paths not allowed. Use paths relative to project root."

        if ".." in requested_path.parts:
            logger.warning(
                "Blocked script path traversal (%s): script_path=%s",
                call_context,
                script_path,
            )
            return "Error: Path traversal ('..') not allowed."

        resolved_path = (base_resolved / requested_path).resolve()
        try:
            resolved_path.relative_to(base_resolved)
        except ValueError:
            logger.warning(
                "Blocked script escape attempt (%s): %s resolved to %s outside %s",
                call_context,
                script_path,
                resolved_path,
                base_resolved,
            )
            return "Error: Access denied - path must be within project directory"

        if ontology_dir is not None:
            ontology_root = Path(ontology_dir).resolve()
            ontology_scripts_root = (ontology_root / "scripts").resolve()
            try:
                ontology_scripts_root.relative_to(ontology_root)
                resolved_path.relative_to(ontology_scripts_root)
            except ValueError:
                logger.warning(
                    "Blocked script outside ontology scripts (%s): script_path=%s resolved_path=%s ontology_dir=%s",
                    call_context,
                    script_path,
                    resolved_path,
                    ontology_root,
                )
                return "Error: Access denied - script must be within current ontology scripts directory"
            if caller != "deterministic_service":
                try:
                    from ontology.operation_execution import (
                        protected_handler_paths,
                    )

                    protected_paths = protected_handler_paths(ontology_root)
                except Exception:
                    logger.exception(
                        "Failed to classify deterministic handler protection (%s)",
                        call_context,
                    )
                    return "Error: deterministic_operation_protection_unavailable"
                if resolved_path in protected_paths:
                    logger.warning(
                        "Blocked deterministic handler bypass (%s): script_path=%s",
                        call_context,
                        script_path,
                    )
                    return "Error: deterministic_operation_protected"

        if resolved_path.suffix.lower() != ".py":
            logger.warning(
                "Blocked non-python script (%s): script_path=%s resolved_path=%s",
                call_context,
                script_path,
                resolved_path,
            )
            return "Error: Only .py scripts can be executed"

        if not resolved_path.exists():
            logger.warning(
                "Python script not found (%s): script_path=%s resolved_path=%s",
                call_context,
                script_path,
                resolved_path,
            )
            return "Error: File not found: {}".format(script_path)

        if not resolved_path.is_file():
            logger.warning(
                "Python script path is not a file (%s): script_path=%s resolved_path=%s",
                call_context,
                script_path,
                resolved_path,
            )
            return "Error: '{}' is not a file".format(script_path)

        if clean_env:
            allowed_host_names = {
                "PATH",
                "SYSTEMROOT",
                "WINDIR",
                "TEMP",
                "TMP",
                "TMPDIR",
                "SSL_CERT_FILE",
                "SSL_CERT_DIR",
            }
            child_env = {key: value for key, value in os.environ.items() if key in allowed_host_names}
        else:
            child_env = os.environ.copy()
        if data_access == "frozen_snapshot":
            child_env.pop(SCRIPT_BUSINESS_DATA_CONNECTION_ENV, None)
        pythonpath_parts: List[str] = [str(BACKEND_DIR)]
        if extra_pythonpath_dirs:
            for d in extra_pythonpath_dirs:
                resolved_p = d.resolve()
                if resolved_p.is_dir():
                    pythonpath_parts.append(str(resolved_p))
        existing_pp = child_env.get("PYTHONPATH", "")
        if existing_pp:
            pythonpath_parts.append(existing_pp)
        child_env["PYTHONPATH"] = os.pathsep.join(pythonpath_parts)
        child_env.setdefault("PYTHONIOENCODING", "utf-8")
        child_env.setdefault("PYTHONUTF8", "1")
        # Ontology packages are runtime inputs, not Python cache directories.
        # A generic/legacy script may later coexist with a locked deterministic
        # operation, so never let imports mutate the installed package tree.
        child_env["PYTHONDONTWRITEBYTECODE"] = "1"
        if env_overrides and data_access == "live":
            child_env.update({str(key): str(value) for key, value in env_overrides.items()})

        logger.info(
            "Launching python script (%s): resolved_path=%s cwd=%s timeout_seconds=%s",
            call_context,
            resolved_path,
            base_resolved,
            timeout_seconds,
        )

        started_at = time.monotonic()
        total_size = _estimate_cmdline_size(child_env, sys.executable, str(resolved_path), *cli_args)
        # CLI args alone — catches cases where env is small but args are huge
        # (e.g., native Windows with 32 KB cmdline limit)
        cli_args_size = _estimate_cmdline_size({}, *cli_args)
        oversize_args = total_size > _MAX_ARG_SAFE_TOTAL or cli_args_size > _MAX_CLI_ARGS_SIZE

        completed: Optional[subprocess.CompletedProcess[str]] = None
        sandbox_config = load_sandbox_config()
        execution_mode = str(
            getattr(
                sandbox_config,
                "execution_mode",
                "prefer" if sandbox_config.enabled else "legacy",
            )
        )
        run_locally = not sandbox_config.enabled
        fallback_reason: Optional[str] = None
        fallback_error: Any = None
        fallback_blocked_message = ""

        if sandbox_required and not sandbox_config.enabled:
            logger.error(
                "Sandbox is required for this script execution (%s): script_path=%s",
                call_context,
                script_path,
            )
            return "Error: Sandbox required for deterministic execution."

        if sandbox_config.enabled:
            if sys.platform != "linux":
                fallback_reason = "unsupported_platform"
                fallback_blocked_message = (
                    "Error: Sandbox unavailable: sandbox execution requires Linux (current platform: {})".format(
                        sys.platform
                    )
                )
            elif not run_id:
                fallback_reason = "missing_run_id"
                fallback_blocked_message = "Error: Sandbox unavailable: run_id is required for sandbox execution"
            elif oversize_args:
                fallback_reason = "oversize_args"
                fallback_blocked_message = (
                    "Error: Sandbox unavailable: oversized script arguments are not supported by sandbox execution"
                )
            else:
                try:
                    completed = SandboxScriptExecutor().run_script(
                        script_path=script_path.replace("\\", "/"),
                        cli_args=cli_args,
                        project_root=base_resolved,
                        ontology_dir=ontology_dir,
                        run_id=str(sandbox_run_id or run_id),
                        workspace_id=workspace_id,
                        ontology_id=ontology_id,
                        timeout_seconds=max(1, int(timeout_seconds)),
                        env_overrides=env_overrides,
                        prepare_data_connection=sandbox_prepare_data_connection,
                        include_data_connection_env=sandbox_include_data_connection_env,
                        network_endpoint=sandbox_network_endpoint,
                        read_only_paths=sandbox_read_only_paths,
                        writable_paths=sandbox_writable_paths,
                        stdout_limit_bytes=stdout_limit_bytes,
                        stderr_limit_bytes=stderr_limit_bytes,
                        file_size_limit_bytes=file_size_limit_bytes,
                        cancel_event=cancel_event,
                        restrict_filesystem_to_ontology=(sandbox_restrict_filesystem_to_ontology),
                    )
                except SandboxUnsupportedProviderError as exc:
                    fallback_reason = "unsupported_provider"
                    fallback_error = exc
                    fallback_blocked_message = "Error: Sandbox provider is not supported."
                except SandboxUnavailableError as exc:
                    fallback_reason = "sandbox_unavailable"
                    fallback_error = exc
                    fallback_blocked_message = "Error: Sandbox unavailable."
                except SandboxExecError as exc:
                    if "timed out" in str(exc).lower():
                        return "Error: Script execution timed out after {} seconds.".format(timeout_seconds)
                    fallback_reason = _classify_sandbox_failure_text(exc) or "sandbox_exec_failed"
                    fallback_error = exc
                    fallback_blocked_message = (
                        "Error: Sandbox policy unavailable."
                        if fallback_reason == "sandbox_policy_unavailable"
                        else "Error: Sandbox execution failed."
                    )
                except Exception as exc:
                    fallback_reason = _classify_sandbox_failure_text(exc) or "sandbox_execution_error"
                    fallback_error = exc
                    fallback_blocked_message = (
                        "Error: Sandbox policy unavailable."
                        if fallback_reason == "sandbox_policy_unavailable"
                        else "Error: Sandbox execution failed."
                    )

            if completed is not None:
                result_failure_reason = _classify_sandbox_result_failure(completed)
                if result_failure_reason:
                    fallback_reason = result_failure_reason
                    fallback_error = SandboxExecError(result_failure_reason)
                    fallback_blocked_message = (
                        "Error: Sandbox policy unavailable."
                        if result_failure_reason == "sandbox_policy_unavailable"
                        else "Error: Sandbox tool is unavailable."
                    )
                    completed = None

            if completed is None:
                if cancel_event is not None and cancel_event.is_set():
                    return "Error: Script execution cancelled."
                if fallback_reason is None:
                    logger.error(
                        "Sandbox executor returned no process result (%s): script_path=%s",
                        call_context,
                        script_path,
                    )
                    return _SCRIPT_EXECUTION_INTERNAL_ERROR
                blocked = _fallback_or_error(
                    fallback_local=(sandbox_config.fallback_local and not sandbox_required),
                    mode=execution_mode,
                    reason=fallback_reason,
                    blocked_message=fallback_blocked_message,
                    call_context=call_context,
                    script_path=script_path,
                    run_id=run_id,
                    error=fallback_error,
                    provider=str(getattr(fallback_error, "provider", "")),
                    workspace_id=workspace_id,
                    ontology_id=ontology_id,
                )
                if blocked is not None:
                    return blocked
                run_locally = True

        if completed is None and run_locally:
            bounded_output = None
            if stdout_limit_bytes is not None or stderr_limit_bytes is not None:
                bounded_output = {
                    "stdout_limit_bytes": max(1, int(stdout_limit_bytes or 1)),
                    "stderr_limit_bytes": max(1, int(stderr_limit_bytes or 1)),
                    "cancel_event": cancel_event,
                }
            if oversize_args:
                completed = _spawn_with_args_file(
                    resolved_path=resolved_path,
                    cli_args=cli_args,
                    env=child_env,
                    cwd=str(base_resolved),
                    bounded_output=bounded_output,
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=max(1, int(timeout_seconds)),
                    check=False,
                )
            elif bounded_output is not None:
                completed = _run_with_bounded_output(
                    [sys.executable, "-u", str(resolved_path), *cli_args],
                    cwd=str(base_resolved),
                    env=child_env,
                    timeout_seconds=max(1, int(timeout_seconds)),
                    stdout_limit_bytes=bounded_output["stdout_limit_bytes"],
                    stderr_limit_bytes=bounded_output["stderr_limit_bytes"],
                    cancel_event=cancel_event,
                )
            elif SCRIPT_LIVE_LOG_ENABLED:
                completed = _run_with_live_logging(
                    [sys.executable, "-u", str(resolved_path), *cli_args],
                    cwd=str(base_resolved),
                    env=child_env,
                    timeout_seconds=max(1, int(timeout_seconds)),
                    script_name=resolved_path.name,
                )
            else:
                completed = subprocess.run(
                    [sys.executable, str(resolved_path), *cli_args],
                    cwd=str(base_resolved),
                    env=child_env,
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=max(1, int(timeout_seconds)),
                    check=False,
                )

        if completed is None:
            logger.error(
                "Script execution reached result stage without a process result (%s)",
                call_context,
            )
            return _SCRIPT_EXECUTION_INTERNAL_ERROR

        stdout = completed.stdout or ""
        stderr = completed.stderr or ""
        if cancel_event is not None and cancel_event.is_set():
            return "Error: Script execution cancelled."
        if stdout_limit_bytes is not None and len(stdout.encode("utf-8")) > int(stdout_limit_bytes):
            return "Error: Script stdout output exceeds the configured limit."
        if stderr_limit_bytes is not None and len(stderr.encode("utf-8")) > int(stderr_limit_bytes):
            return "Error: Script stderr output exceeds the configured limit."
        elapsed_ms = int((time.monotonic() - started_at) * 1000)
        logger.info(
            "Python script completed (%s): resolved_path=%s return_code=%s "
            "elapsed_ms=%s stdout_chars=%s stderr_chars=%s",
            call_context,
            resolved_path,
            completed.returncode,
            elapsed_ms,
            len(stdout),
            len(stderr),
        )

        if completed.returncode != 0:
            logger.warning(
                "Python script exited with non-zero status (%s): "
                "resolved_path=%s return_code=%s elapsed_ms=%s "
                "stdout_chars=%s stderr_chars=%s",
                call_context,
                resolved_path,
                completed.returncode,
                elapsed_ms,
                len(stdout),
                len(stderr),
            )
            error = "Error: Script exited with code {}.".format(completed.returncode)
            public_error = extract_public_script_error(stderr)
            if public_error is None:
                public_error = extract_public_script_stdout_error(stdout)
            if public_error is None:
                public_error = extract_public_argparse_error(stderr)
            if public_error is None:
                public_error = extract_public_python_exception_type(stderr)
            return "{} {}".format(error, public_error) if public_error else error

        if stderr and not include_stderr_on_success:
            logger.info(
                "Successful script wrote diagnostic stderr (%s): stderr_chars=%s",
                call_context,
                len(stderr),
            )
        result = combine_process_output(stdout=stdout, stderr=stderr) if include_stderr_on_success else stdout
        if result:
            return _ScriptSuccess(result)
        return _ScriptSuccess("Script executed successfully with no output.")

    except _ScriptOutputLimitExceeded as exc:
        logger.warning(
            "Python script %s output exceeded limit (%s): script_path=%s",
            exc.stream_name,
            call_context,
            script_path,
        )
        return "Error: Script {} output exceeds the configured limit.".format(exc.stream_name)
    except _ScriptExecutionCancelled:
        logger.info("Python script cancelled (%s): script_path=%s", call_context, script_path)
        return "Error: Script execution cancelled."
    except subprocess.TimeoutExpired as exc:
        timeout_stdout = exc.stdout or ""
        timeout_stderr = exc.stderr or ""
        logger.warning(
            "Python script timed out (%s): script_path=%s resolved_path=%s "
            "timeout_seconds=%s stdout_chars=%s stderr_chars=%s",
            call_context,
            script_path,
            resolved_path or "n/a",
            timeout_seconds,
            len(timeout_stdout),
            len(timeout_stderr),
        )
        return "Error: Script execution timed out after {} seconds.".format(timeout_seconds)
    except Exception as exc:
        logger.error(
            "Error executing script (%s): error_type=%s",
            call_context,
            type(exc).__name__,
        )
        return _SCRIPT_EXECUTION_INTERNAL_ERROR
