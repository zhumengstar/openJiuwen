"""Trusted Candidate Runtime contracts and artifact authorization."""

from __future__ import annotations

import json
import os
import re
import secrets
import signal
import socket
import subprocess
import sys
import time
import zipfile
from dataclasses import dataclass
from datetime import UTC, datetime
from enum import StrEnum
from hashlib import sha256
from pathlib import Path
from typing import Any, Literal, Protocol

from finance_builder_base.contracts import (
    ContractModel,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from finance_builder_base.runtime import (
    UnsafeWorkspacePath,
    io_path,
    resolve_workspace_path,
    spawn_process,
)
from pydantic import AnyHttpUrl, Field, model_validator

from .transport_policy import loopback_service_url

CANDIDATE_RUNTIME_CONTRACT_VERSION = "scheduling-candidate-runtime/v1"
_SAFE_ID = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9._-]{0,199}$")


class CandidateStatus(StrEnum):
    STARTING = "STARTING"
    READY = "READY"
    STOPPING = "STOPPING"
    STOPPED = "STOPPED"
    FAILED = "FAILED"
    NEEDS_HUMAN_CLEANUP = "NEEDS_HUMAN_CLEANUP"


class CandidateRuntimeOptions(ContractModel):
    port_min: int = Field(default=19000, ge=1024, le=65535)
    port_max: int = Field(default=19999, ge=1024, le=65535)
    startup_timeout_seconds: int = Field(default=60, ge=1, le=600)
    stop_timeout_seconds: int = Field(default=15, ge=1, le=120)
    non_sensitive_config_ref: ResourceRef | None = None

    @model_validator(mode="after")
    def valid_port_range(self) -> CandidateRuntimeOptions:
        if self.port_min > self.port_max:
            raise ValueError("port_min must not exceed port_max")
        return self


class StartCandidateRequest(ContractModel):
    contract_version: Literal["scheduling-candidate-runtime/v1"] = CANDIDATE_RUNTIME_CONTRACT_VERSION
    builder_task_id: str = Field(min_length=1, max_length=200)
    builder_session_id: str = Field(min_length=1, max_length=200)
    evaluation_run_id: str = Field(min_length=1, max_length=200)
    extension_bundle_ref: ResourceRef
    deployment_manifest_ref: ResourceRef
    expected_bundle_hash: str = Field(pattern=r"^[0-9a-f]{64}$")
    profiles: tuple[Literal["direct", "room_participant", "room_host"], ...] = Field(min_length=1)
    runtime_options: CandidateRuntimeOptions = Field(default_factory=CandidateRuntimeOptions)

    @model_validator(mode="after")
    def workspace_resources_only(self) -> StartCandidateRequest:
        refs = (self.extension_bundle_ref, self.deployment_manifest_ref)
        if any(ref.kind is not ResourceKind.WORKSPACE_PATH for ref in refs):
            raise ValueError("candidate artifacts must use workspace references")
        if not _SAFE_ID.fullmatch(self.evaluation_run_id):
            raise ValueError("evaluation_run_id contains unsupported characters")
        if len(set(self.profiles)) != len(self.profiles):
            raise ValueError("profiles must be unique")
        return self


class CandidateRunHandle(ContractModel):
    contract_version: Literal["scheduling-candidate-runtime/v1"] = CANDIDATE_RUNTIME_CONTRACT_VERSION
    handle_id: str = Field(min_length=1, max_length=200)
    builder_task_id: str
    builder_session_id: str
    evaluation_run_id: str
    bundle_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    manifest_sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    status: CandidateStatus
    candidate_entry: AnyHttpUrl | None = None
    profiles: tuple[Literal["direct", "room_participant", "room_host"], ...]
    started_at: datetime | None = None
    log_ref: ResourceRef
    record_ref: ResourceRef

    @model_validator(mode="after")
    def ready_has_entry(self) -> CandidateRunHandle:
        if self.status is CandidateStatus.READY and self.candidate_entry is None:
            raise ValueError("READY candidate requires candidate_entry")
        return self


class CandidateHealth(ContractModel):
    handle_id: str
    healthy: bool
    status: CandidateStatus
    code: str | None = None


class StopResult(ContractModel):
    handle_id: str
    stopped: bool
    status: CandidateStatus
    code: str | None = None


class ReconcileResult(ContractModel):
    builder_task_id: str
    handles: tuple[CandidateRunHandle, ...] = ()


class CandidateRuntimeError(RuntimeError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass(frozen=True, slots=True)
class AuthorizedCandidateRun:
    request: StartCandidateRequest
    bundle_path: Path
    manifest_path: Path
    run_dir: Path
    handle: CandidateRunHandle
    ownership_nonce: str


class CandidateRuntimeAuthorizer:
    """Authorize artifacts before allocating runtime resources."""

    def __init__(self, workspace_root: Path) -> None:
        self._root = workspace_root.resolve(strict=True)
        if not io_path(self._root).is_dir():
            raise ValueError("workspace root must be a directory")

    def authorize(self, request: StartCandidateRequest) -> AuthorizedCandidateRun:
        bundle = self._artifact(request.extension_bundle_ref, "extension_bundle_ref")
        manifest = self._artifact(request.deployment_manifest_ref, "deployment_manifest_ref")
        bundle_hash = _file_hash(bundle)
        if not secrets.compare_digest(bundle_hash, request.expected_bundle_hash):
            raise CandidateRuntimeError("scheduling.runtime.hash_mismatch", "extension bundle hash does not match")
        manifest_hash = _file_hash(manifest)

        runtime_root = self._root / "runtime"
        run_dir = runtime_root / request.evaluation_run_id
        if io_path(run_dir).exists():
            raise CandidateRuntimeError("scheduling.runtime.run_already_exists", "evaluation run already exists")

        handle_id = f"candidate-{request.evaluation_run_id}"
        relative_run = Path("runtime") / request.evaluation_run_id
        handle = CandidateRunHandle(
            handle_id=handle_id,
            builder_task_id=request.builder_task_id,
            builder_session_id=request.builder_session_id,
            evaluation_run_id=request.evaluation_run_id,
            bundle_sha256=bundle_hash,
            manifest_sha256=manifest_hash,
            status=CandidateStatus.STARTING,
            profiles=request.profiles,
            log_ref=_ref(relative_run / "logs" / "process.log"),
            record_ref=_ref(relative_run / "candidate-record.json"),
        )
        nonce = secrets.token_hex(16)
        try:
            io_path(run_dir).mkdir(parents=True, exist_ok=False)
            io_path(run_dir / "logs").mkdir()
            _atomic_json(
                run_dir / "ownership.json",
                {
                    "schema_version": "1.0",
                    "builder_task_id": request.builder_task_id,
                    "builder_session_id": request.builder_session_id,
                    "evaluation_run_id": request.evaluation_run_id,
                    "handle_id": handle_id,
                    "bundle_sha256": bundle_hash,
                    "ownership_nonce": nonce,
                },
            )
            _atomic_json(
                run_dir / "candidate-record.json",
                {
                    **handle.model_dump(mode="json"),
                    "ownership_nonce": nonce,
                    "private": {"process_id": None, "port": None},
                },
            )
        except OSError as exc:
            raise CandidateRuntimeError(
                "scheduling.runtime.install_failed", "candidate run record could not be created"
            ) from exc
        return AuthorizedCandidateRun(request, bundle, manifest, run_dir, handle, nonce)

    def _artifact(self, ref: ResourceRef, field: str) -> Path:
        logical = Path(ref.locator)
        unresolved = self._root / logical
        if io_path(unresolved).is_symlink():
            raise CandidateRuntimeError(
                "scheduling.runtime.artifact_unauthorized", f"{field} may not be a symbolic link"
            )
        try:
            return resolve_workspace_path(self._root, ref.locator, required_type="file")
        except UnsafeWorkspacePath as exc:
            raise CandidateRuntimeError(
                "scheduling.runtime.artifact_unauthorized", f"{field} is not an authorized workspace file"
            ) from exc


class ManagedProcess(Protocol):
    pid: int

    @staticmethod
    def poll() -> int | None:
        ...

    @staticmethod
    def terminate() -> None:
        ...

    @staticmethod
    def kill() -> None:
        ...

    @staticmethod
    def wait(timeout: float | None = None) -> int:
        ...


class CandidateLauncher(Protocol):
    @staticmethod
    def start(*, run_dir: Path, config_path: Path, log_path: Path, port: int) -> ManagedProcess:
        ...


class CandidateProbe(Protocol):
    @staticmethod
    def wait_ready(handle: CandidateRunHandle, timeout_seconds: int) -> bool:
        ...


class SubprocessCandidateLauncher:
    """Launch JiuwenSwarm with fixed argv and a minimal environment."""

    @staticmethod
    def start(*, run_dir: Path, config_path: Path, log_path: Path, port: int) -> ManagedProcess:
        allowed_names = (
            "PATH",
            "PYTHONPATH",
            "SYSTEMROOT",
            "WINDIR",
            "USERPROFILE",
            "HOMEDRIVE",
            "HOMEPATH",
            "APPDATA",
            "LOCALAPPDATA",
            "TEMP",
            "TMP",
            "MODEL_PROVIDER",
            "MODEL_NAME",
            "MODEL_BASE_URL",
            "MODEL_API_KEY",
            "MAAS_MODEL",
            "MAAS_BASE_URL",
            "MAAS_API_KEY",
            "API_KEY",
            "API_BASE",
        )
        environment = {name: os.environ[name] for name in allowed_names if name in os.environ}
        python_path = environment.get("PYTHONPATH")
        if python_path:
            # The candidate runs from its isolated directory. Resolve inherited
            # entries while they still refer to the Builder's working directory.
            resolved_entries: list[str] = []
            for entry in python_path.split(os.pathsep):
                if not entry:
                    continue
                path = Path(entry)
                resolved_path = path if path.is_absolute() else (Path.cwd() / path).resolve()
                resolved_entries.append(str(resolved_path))
            environment["PYTHONPATH"] = os.pathsep.join(resolved_entries)
        environment["PYTHONUNBUFFERED"] = "1"
        flags = subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0
        python = str(Path(sys.executable).resolve())
        log = io_path(log_path).open("ab")
        try:
            process = spawn_process(
                [
                    python,
                    "-m",
                    "scheduling_agent_builder.candidate_bootstrap",
                    "--config",
                    str(io_path(config_path)),
                    "--port",
                    str(port),
                ],
                env=environment,
                stdin=subprocess.DEVNULL,
                stdout=log,
                stderr=subprocess.STDOUT,
                creationflags=flags,
                start_new_session=os.name != "nt",
            )
            return _ProcessGroup(process)
        finally:
            log.close()


class _ProcessGroup:
    """Small Popen adapter that stops the bootstrap and its child services."""

    def __init__(self, process: subprocess.Popen[bytes]) -> None:
        self._process = process

    @property
    def pid(self) -> int:
        return self._process.pid

    def poll(self) -> int | None:
        return self._process.poll()

    def terminate(self) -> None:
        if os.name == "nt" and self._process.poll() is None:
            self._process.send_signal(signal.CTRL_BREAK_EVENT)
            return
        self._process.terminate()

    def kill(self) -> None:
        self._process.kill()

    def wait(self, timeout: float | None = None) -> int:
        return self._process.wait(timeout=timeout)


class HttpCandidateProbe:
    @staticmethod
    def wait_ready(handle: CandidateRunHandle, timeout_seconds: int) -> bool:
        import urllib.error
        import urllib.request

        if handle.candidate_entry is None:
            return False
        deadline = time.monotonic() + timeout_seconds
        url = f"{str(handle.candidate_entry).rstrip('/')}/.well-known/agent-card.json"
        while time.monotonic() < deadline:
            try:
                with urllib.request.urlopen(url, timeout=1) as response:
                    if 200 <= response.status < 300:
                        return True
            except OSError:
                time.sleep(0.1)
        return False


@dataclass(slots=True)
class _ManagedRun:
    authorized: AuthorizedCandidateRun
    handle: CandidateRunHandle
    process: ManagedProcess
    port: int


class CandidateRuntimeController:
    """Trusted lifecycle controller; never exposed as a normal Agent tool."""

    def __init__(
        self,
        workspace_root: Path,
        *,
        launcher: CandidateLauncher | None = None,
        probe: CandidateProbe | None = None,
    ) -> None:
        self._root = workspace_root.resolve(strict=True)
        self._authorizer = CandidateRuntimeAuthorizer(self._root)
        self._launcher = launcher or SubprocessCandidateLauncher()
        self._probe = probe or HttpCandidateProbe()
        self._managed: dict[str, _ManagedRun] = {}
        self._terminal: dict[str, CandidateRunHandle] = {}

    def start(self, request: StartCandidateRequest) -> CandidateRunHandle:
        authorized = self._authorizer.authorize(request)
        handle = authorized.handle
        process: ManagedProcess | None = None
        port: int | None = None
        try:
            install = authorized.run_dir / "install"
            self._extract_bundle(authorized.bundle_path, install)
            port = self._allocate_port(request.runtime_options.port_min, request.runtime_options.port_max)
            config_dir = authorized.run_dir / "config"
            io_path(config_dir).mkdir()
            config_path = config_dir / "runtime.derived.json"
            _atomic_json(
                config_path,
                {
                    "schema_version": "1.0",
                    "extension_root": "../install",
                    "profiles": list(request.profiles),
                    "port": port,
                },
            )
            handle = handle.model_copy(
                update={
                    "candidate_entry": AnyHttpUrl(loopback_service_url("localhost", port)),
                    "started_at": datetime.now(UTC),
                }
            )
            process = self._launcher.start(
                run_dir=authorized.run_dir,
                config_path=config_path,
                log_path=authorized.run_dir / "logs" / "process.log",
                port=port,
            )
            managed = _ManagedRun(authorized, handle, process, port)
            self._managed[handle.handle_id] = managed
            self._write_record(managed)
            if process.poll() is not None:
                raise CandidateRuntimeError(
                    "scheduling.runtime.startup_failed", "candidate process exited before readiness"
                )
            if not self._probe.wait_ready(handle, request.runtime_options.startup_timeout_seconds):
                raise CandidateRuntimeError("scheduling.runtime.health_timeout", "candidate did not become healthy")
            managed.handle = handle.model_copy(update={"status": CandidateStatus.READY})
            self._write_record(managed)
            return managed.handle
        except (OSError, zipfile.BadZipFile) as exc:
            error = CandidateRuntimeError(
                "scheduling.runtime.install_failed", "candidate bundle could not be installed"
            )
            self._cleanup_failed(authorized, handle, process, port)
            raise error from exc
        except CandidateRuntimeError:
            self._cleanup_failed(authorized, handle, process, port)
            raise
        except Exception as exc:
            self._cleanup_failed(authorized, handle, process, port)
            raise CandidateRuntimeError("scheduling.runtime.startup_failed", "candidate could not be started") from exc

    def probe(self, handle_id: str) -> CandidateHealth:
        managed = self._managed.get(handle_id)
        if managed is None:
            terminal = self._terminal.get(handle_id)
            if terminal is not None:
                return CandidateHealth(handle_id=handle_id, healthy=False, status=terminal.status)
            raise CandidateRuntimeError("scheduling.runtime.unknown_handle", "candidate handle is unknown")
        alive = managed.process.poll() is None
        return CandidateHealth(
            handle_id=handle_id,
            healthy=alive and managed.handle.status is CandidateStatus.READY,
            status=managed.handle.status if alive else CandidateStatus.FAILED,
            code=None if alive else "scheduling.runtime.startup_failed",
        )

    def stop(self, handle_id: str, reason: str) -> StopResult:
        managed = self._managed.get(handle_id)
        if managed is None:
            terminal = self._terminal.get(handle_id)
            if terminal is not None and terminal.status is CandidateStatus.STOPPED:
                return StopResult(handle_id=handle_id, stopped=True, status=CandidateStatus.STOPPED)
            raise CandidateRuntimeError("scheduling.runtime.unknown_handle", "candidate handle is unknown")
        managed.handle = managed.handle.model_copy(update={"status": CandidateStatus.STOPPING})
        safe_reason = sanitize_public_text(reason)[:200]
        self._write_record(managed, stop_reason=safe_reason)
        process = managed.process
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=managed.authorized.request.runtime_options.stop_timeout_seconds)
            except subprocess.TimeoutExpired:
                process.kill()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired as exc:
                    managed.handle = managed.handle.model_copy(update={"status": CandidateStatus.NEEDS_HUMAN_CLEANUP})
                    self._write_record(managed, stop_reason=safe_reason)
                    raise CandidateRuntimeError(
                        "scheduling.runtime.stop_timeout", "candidate process did not stop"
                    ) from exc
        deadline = time.monotonic() + managed.authorized.request.runtime_options.stop_timeout_seconds
        while not self._port_released(managed.port) and time.monotonic() < deadline:
            # JiuwenSwarm may exit just before its child server releases the
            # listening socket on Windows.  Treat that short hand-off as part
            # of normal shutdown instead of requiring a second stop call.
            time.sleep(0.05)
        if not self._port_released(managed.port):
            managed.handle = managed.handle.model_copy(update={"status": CandidateStatus.NEEDS_HUMAN_CLEANUP})
            self._write_record(managed, stop_reason=safe_reason)
            raise CandidateRuntimeError("scheduling.runtime.port_not_released", "candidate port was not released")
        managed.handle = managed.handle.model_copy(update={"status": CandidateStatus.STOPPED})
        self._write_record(managed, stop_reason=safe_reason)
        self._terminal[handle_id] = managed.handle
        del self._managed[handle_id]
        return StopResult(handle_id=handle_id, stopped=True, status=CandidateStatus.STOPPED)

    def reconcile(self, builder_task_id: str) -> ReconcileResult:
        results: list[CandidateRunHandle] = []
        runtime_root = self._root / "runtime"
        runtime_root_io = io_path(runtime_root)
        if not runtime_root_io.is_dir():
            return ReconcileResult(builder_task_id=builder_task_id)
        for record_path in runtime_root_io.glob("*/candidate-record.json"):
            ownership_path = record_path.parent / "ownership.json"
            try:
                record = json.loads(record_path.read_text(encoding="utf-8"))
                ownership = json.loads(ownership_path.read_text(encoding="utf-8"))
                handle = CandidateRunHandle.model_validate(
                    {
                        key: value
                        for key, value in record.items()
                        if key not in {"private", "ownership_nonce", "stop_reason"}
                    }
                )
            except (OSError, ValueError, KeyError):
                continue
            if handle.builder_task_id != builder_task_id:
                continue
            certain = (
                ownership.get("builder_task_id") == builder_task_id
                and ownership.get("evaluation_run_id") == handle.evaluation_run_id
                and ownership.get("handle_id") == handle.handle_id
                and ownership.get("bundle_sha256") == handle.bundle_sha256
                and ownership.get("ownership_nonce") == record.get("ownership_nonce")
            )
            is_active_handle = handle.status in {
                CandidateStatus.READY,
                CandidateStatus.STARTING,
            }
            is_unmanaged = handle.handle_id not in self._managed
            needs_human_cleanup = not certain or (is_active_handle and is_unmanaged)
            if needs_human_cleanup:
                handle = handle.model_copy(update={"status": CandidateStatus.NEEDS_HUMAN_CLEANUP})
            results.append(handle)
        return ReconcileResult(builder_task_id=builder_task_id, handles=tuple(results))

    @staticmethod
    def _extract_bundle(bundle: Path, install: Path) -> None:
        with zipfile.ZipFile(io_path(bundle)) as archive:
            for info in archive.infolist():
                path = Path(info.filename.replace("\\", "/"))
                is_absolute = path.is_absolute()
                has_parent_reference = ".." in path.parts
                is_symbolic_link = (info.external_attr >> 16) & 0o170000 == 0o120000
                if any((is_absolute, has_parent_reference, is_symbolic_link)):
                    raise CandidateRuntimeError(
                        "scheduling.runtime.install_failed", "candidate bundle contains an unsafe entry"
                    )
            io_path(install).mkdir()
            # ``zipfile`` otherwise converts the destination back to a normal
            # Windows path and fails once a generated skill path exceeds
            # MAX_PATH.  The trusted workspace layer already provides the
            # extended-length representation used by the other file adapters.
            archive.extractall(io_path(install.resolve(strict=False)))

    @staticmethod
    def _allocate_port(port_min: int, port_max: int) -> int:
        # A JiuwenSwarm candidate owns an A2A ingress plus three internal
        # ports (AgentServer, Web channel and Gateway control server).
        for port in range(port_min, port_max - 2):
            sockets: list[socket.socket] = []
            try:
                for candidate_port in range(port, port + 4):
                    sock = socket.socket()
                    sock.bind(("127.0.0.1", candidate_port))
                    sockets.append(sock)
                return port
            except OSError:
                continue
            finally:
                for sock in sockets:
                    sock.close()
        raise CandidateRuntimeError("scheduling.runtime.port_unavailable", "no candidate port is available")

    @staticmethod
    def _port_released(port: int) -> bool:
        with socket.socket() as sock:
            try:
                sock.bind(("127.0.0.1", port))
            except OSError:
                return False
        return True

    def _cleanup_failed(
        self,
        authorized: AuthorizedCandidateRun,
        handle: CandidateRunHandle,
        process: ManagedProcess | None,
        port: int | None,
    ) -> None:
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=authorized.request.runtime_options.stop_timeout_seconds)
            except subprocess.TimeoutExpired:
                process.kill()
        failed = handle.model_copy(update={"status": CandidateStatus.FAILED})
        record = _ManagedRun(authorized, failed, process, port) if process is not None and port is not None else None
        if record is not None:
            self._write_record(record)
        else:
            _atomic_json(
                authorized.run_dir / "candidate-record.json",
                {
                    **failed.model_dump(mode="json"),
                    "ownership_nonce": authorized.ownership_nonce,
                    "private": {"process_id": None, "port": port},
                },
            )
        self._managed.pop(handle.handle_id, None)
        self._terminal[handle.handle_id] = failed

    @staticmethod
    def _write_record(managed: _ManagedRun, *, stop_reason: str | None = None) -> None:
        value: dict[str, Any] = {
            **managed.handle.model_dump(mode="json"),
            "ownership_nonce": managed.authorized.ownership_nonce,
            "private": {"process_id": managed.process.pid, "port": managed.port},
        }
        if stop_reason:
            value["stop_reason"] = stop_reason
        _atomic_json(managed.authorized.run_dir / "candidate-record.json", value)


def _ref(path: Path) -> ResourceRef:
    return ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=path.as_posix())


def _file_hash(path: Path) -> str:
    digest = sha256()
    with io_path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _atomic_json(path: Path, value: object) -> None:
    temporary = path.with_suffix(path.suffix + ".tmp")
    io_path(temporary).write_text(
        json.dumps(value, ensure_ascii=False, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    os.replace(io_path(temporary), io_path(path))


__all__ = [
    "CANDIDATE_RUNTIME_CONTRACT_VERSION",
    "AuthorizedCandidateRun",
    "CandidateRunHandle",
    "CandidateHealth",
    "CandidateRuntimeController",
    "CandidateRuntimeAuthorizer",
    "CandidateRuntimeError",
    "CandidateRuntimeOptions",
    "CandidateStatus",
    "ReconcileResult",
    "StartCandidateRequest",
    "StopResult",
]
