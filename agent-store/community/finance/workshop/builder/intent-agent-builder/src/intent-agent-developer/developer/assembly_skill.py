"""Whitelist-only IntentAgent artifact assembly and validation."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import venv
from collections.abc import Callable, Iterator, Mapping
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import UTC, datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, ClassVar, cast

import yaml  # type: ignore[import-untyped]
from finance_builder_base.runtime import run_process
from intent_agent import IntentCatalog, RouterDescriptor

from .configuration_skill import (
    ConfigurationOutput,
    _resolve_intents_value,
    _resolve_workspace_reference,
)
from .skills import SkillName, SkillResult, SkillStatus


def _hash_file(path: Path) -> str:
    digest = hashlib.sha256()
    digest.update(path.read_bytes())
    return digest.hexdigest()


def _snapshot(paths: tuple[Path, ...]) -> dict[str, str]:
    snapshot: dict[str, str] = {}
    for path in paths:
        for file in sorted(path.rglob("*")):
            is_file = file.is_file()
            is_cache_file = "__pycache__" in file.parts
            is_bytecode = file.suffix == ".pyc"
            if all((is_file, not is_cache_file, not is_bytecode)):
                snapshot[str(file)] = _hash_file(file)
    return snapshot


def _artifact_id(root: Path, now: datetime) -> str:
    base = now.astimezone(UTC).strftime("%Y%m%dT%H%M%S%f")[:18] + "Z"
    candidate = base
    suffix = 0
    while (root / candidate).exists():
        suffix += 1
        candidate = f"{base}-{suffix:02d}"
    return candidate


def _artifact_pyproject(router_type: str) -> str:
    return f"""[build-system]
requires = ["setuptools>=69"]
build-backend = "setuptools.build_meta"

[project]
name = "openjiuwen-generated-intent-agent"
version = "0.1.0"
description = "Deployable IntentAgent artifact"
requires-python = ">=3.11.4,<3.14"
dependencies = [
    "openjiuwen==0.1.16",
    "PyYAML>=6,<7",
    "jsonschema>=4.23,<5",
]

[project.scripts]
intent-agent = "intent_agent.runtime:main"

[tool.setuptools.packages.find]
where = ["src"]
include = ["intent_agent*"]

[tool.setuptools.package-data]
intent_agent = ["resources/*.yaml", "resources/*.jsonl"]
"intent_agent.routers.{router_type}" = ["*.json", "*.yaml"]
"""


def _artifact_readme() -> str:
    return """# Generated IntentAgent

Install the wheel from `dist/` and configure the environment placeholders recorded in
`config/intent-agent.yaml`. Run a single-turn query directly:

```shell
intent-agent --query "your query"
```

For a contextual query, save a UTF-8 request file and pass its path:

```json
{
  "query": "that one",
  "context": [{"role": "user", "content": "fund purchase"}]
}
```

```shell
intent-agent --request-file request.json
```

A non-empty `context` invokes the configured Query Rewrite model before retrieval.
Run the packaged deterministic diagnostic without external network access:

```shell
intent-agent --self-check
```
"""


@contextmanager
def _query_rewrite_server() -> Iterator[tuple[str, list[str]]]:
    prompts: list[str] = []

    class Handler(BaseHTTPRequestHandler):
        def do_post(self) -> None:
            try:
                if self.path != "/v1/chat/completions":
                    self._json(HTTPStatus.NOT_FOUND, {"error": "not found"})
                    return
                length = int(self.headers.get("Content-Length", "0"))
                value = json.loads(self.rfile.read(length).decode("utf-8"))
                messages = value.get("messages", [])
                if not isinstance(messages, list) or not messages:
                    raise ValueError("messages must be a non-empty list")
                content = messages[-1].get("content")
                if not isinstance(content, str):
                    raise ValueError("message content must be text")
                prompts.append(content)
            except (TypeError, ValueError):
                self._json(HTTPStatus.BAD_REQUEST, {"error": "invalid request"})
                return
            self._json(
                HTTPStatus.OK,
                {
                    "id": "chatcmpl-artifact-self-check",
                    "object": "chat.completion",
                    "created": 0,
                    "model": "artifact-self-check",
                    "choices": [
                        {
                            "index": 0,
                            "message": {
                                "role": "assistant",
                                "content": "fund purchase",
                            },
                            "finish_reason": "stop",
                        }
                    ],
                    "usage": {
                        "prompt_tokens": 1,
                        "completion_tokens": 1,
                        "total_tokens": 2,
                    },
                },
            )

        def log_message(self, format_string: str, *args: object) -> None:
            del format_string, args

        def _json(self, status: HTTPStatus, value: object) -> None:
            body = json.dumps(value).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    setattr(Handler, "do_POST", Handler.do_post)
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = cast(tuple[str, int], server.server_address)
    try:
        from transport_policy import loopback_service_url

        yield loopback_service_url(host, port, "/v1"), prompts
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def _resolve_artifact_root(value: str) -> Path:
    """相对 artifact_root（如 ``agents/``）经受信工作区根解析；绝对路径原样。

    LLM 从 query 附录学到的是工作区相对路径；受信根经调用作用域提供
    （``trusted_context``）。根缺失时相对路径**显式拒绝**——静默按进程 cwd
    解析会把产物写到工作区之外（评审 Major 1 修复前的原缺陷形态）。
    """
    text = str(value or "")
    if text.startswith("@workspace:"):
        return _resolve_workspace_reference(text)
    path = Path(text)
    if path.is_absolute():
        return path
    from .trusted_context import TrustedWorkspaceRootMissing, trusted_workspace_root

    try:
        root = trusted_workspace_root()
    except TrustedWorkspaceRootMissing as exc:
        raise ValueError("relative artifact_root requires the per-call trusted workspace root") from exc
    return root / path


def _resolve_template_root(value: str) -> str:
    """``@template-root`` 引用 → 绑定层经 ``DEVELOPER_TEMPLATE_ROOT`` 注入的
    模板根（受信服务端路径不以字面量经 LLM 上下文传递——公共纪律）。其余值原样返回。"""

    text = str(value or "")
    if text.strip() != "@template-root":
        return text
    root = os.environ.get("DEVELOPER_TEMPLATE_ROOT", "")
    if not root:
        raise ValueError("@template-root reference requires DEVELOPER_TEMPLATE_ROOT")
    return root


@dataclass(frozen=True, slots=True)
class AssemblyRequest:
    template_root: Path
    artifact_root: Path
    configuration: ConfigurationOutput
    base_artifact_id: str | None = None


@dataclass(frozen=True, slots=True)
class ArtifactOutput:
    artifact_id: str
    artifact_path: Path
    manifest_path: Path
    validation_report_path: Path


class SubprocessArtifactValidator:
    @staticmethod
    def _run(
        command: list[str],
        *,
        cwd: Path,
        environment: Mapping[str, str] | None = None,
        timeout: int = 300,
    ) -> subprocess.CompletedProcess[str]:
        return run_process(
            command,
            cwd=cwd,
            env=dict(environment) if environment is not None else None,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=False,
        )

    @staticmethod
    def _venv_command(root: Path, name: str) -> Path:
        directory = "Scripts" if os.name == "nt" else "bin"
        suffix = ".exe" if os.name == "nt" else ""
        return root / directory / f"{name}{suffix}"

    @staticmethod
    def _validation_environment(artifact: Path) -> dict[str, str]:
        environment = dict(os.environ)
        environment.pop("PYTHONPATH", None)
        environment["PYTHONDONTWRITEBYTECODE"] = "1"
        config = (artifact / "config" / "intent-agent.yaml").read_text(encoding="utf-8")
        for variable in re.findall(r"\$\{([A-Z_][A-Z0-9_]*)\}", config):
            if variable.endswith("API_BASE"):
                environment[variable] = "https://self-check.invalid/v1"
            elif variable.endswith("MODEL"):
                environment[variable] = "artifact-self-check"
            else:
                environment[variable] = "artifact-self-check-secret"
        return environment

    def __call__(self, artifact: Path) -> Mapping[str, Any]:
        stage = "build"
        try:
            build = self._run(
                [
                    sys.executable,
                    "-m",
                    "build",
                    "--no-isolation",
                    "--outdir",
                    str(artifact / "dist"),
                ],
                cwd=artifact,
            )
            if build.returncode:
                return {"passed": False, "stage": "build", "detail": "package build failed"}
            wheels = tuple((artifact / "dist").glob("*.whl"))
            if len(wheels) != 1:
                return {"passed": False, "stage": "build", "detail": "wheel output missing"}
            with tempfile.TemporaryDirectory(prefix="intent-agent-validation-") as temporary:
                validation_root = Path(temporary)
                environment_root = validation_root / "venv"
                stage = "environment"
                venv.EnvBuilder(with_pip=True).create(environment_root)
                python = self._venv_command(environment_root, "python")
                uv = shutil.which("uv")
                install_command = (
                    [uv, "pip", "install", "--python", str(python), str(wheels[0])]
                    if uv is not None
                    else [
                        str(python),
                        "-m",
                        "pip",
                        "install",
                        "--disable-pip-version-check",
                        str(wheels[0]),
                    ]
                )
                install_environment = dict(os.environ)
                if uv is not None:
                    install_environment["UV_CACHE_DIR"] = str(validation_root / "uv-cache")
                stage = "install"
                install = self._run(
                    install_command,
                    cwd=validation_root,
                    environment=install_environment,
                    timeout=300,
                )
                if install.returncode:
                    return {
                        "passed": False,
                        "stage": "install",
                        "detail": "wheel installation failed",
                    }
                entry = self._venv_command(environment_root, "intent-agent")
                environment = self._validation_environment(artifact)
                stage = "runtime"
                runtime = self._run(
                    [str(entry), "--self-check"],
                    cwd=validation_root,
                    environment=environment,
                )
                try:
                    response = json.loads(runtime.stdout)
                except json.JSONDecodeError:
                    response = {}
                result = response.get("result") if isinstance(response, Mapping) else None
                route = result.get("route") if isinstance(result, Mapping) else None
                runtime_passed = (
                    runtime.returncode == 0
                    and isinstance(response, Mapping)
                    and response.get("status") == "SUCCESS"
                    and route in {"GATE", "LOOP"}
                )

                request_path = validation_root / "context-request.json"
                request_path.write_text(
                    json.dumps(
                        {
                            "query": "that one",
                            "context": [{"role": "user", "content": "fund purchase"}],
                        }
                    ),
                    encoding="utf-8",
                )
                config = yaml.safe_load((artifact / "config" / "intent-agent.yaml").read_text(encoding="utf-8"))
                api_base_placeholder = config["router"]["config"]["query_rewrite"]["model_client"]["api_base"]
                matched = re.fullmatch(
                    r"\$\{([A-Z_][A-Z0-9_]*)\}",
                    api_base_placeholder,
                )
                if matched is None:
                    return {
                        "passed": False,
                        "stage": "runtime",
                        "detail": "query rewrite api_base placeholder is invalid",
                    }
                with _query_rewrite_server() as (model_api_base, prompts):
                    context_environment = dict(environment)
                    for variable in (
                        "HTTP_PROXY",
                        "HTTPS_PROXY",
                        "ALL_PROXY",
                        "http_proxy",
                        "https_proxy",
                        "all_proxy",
                    ):
                        context_environment.pop(variable, None)
                    context_environment["NO_PROXY"] = "127.0.0.1,localhost"
                    context_environment["no_proxy"] = "127.0.0.1,localhost"
                    context_environment[matched.group(1)] = model_api_base
                    stage = "context_runtime"
                    context_runtime = self._run(
                        [
                            str(entry),
                            "--request-file",
                            str(request_path),
                            "--self-check",
                        ],
                        cwd=validation_root,
                        environment=context_environment,
                    )
                try:
                    context_response = json.loads(context_runtime.stdout)
                except json.JSONDecodeError:
                    context_response = {}
                context_result = context_response.get("result") if isinstance(context_response, Mapping) else None
                context_route = context_result.get("route") if isinstance(context_result, Mapping) else None
                query_rewrite_invoked = (
                    len(prompts) == 1 and "user: fund purchase" in prompts[0] and "Query: that one" in prompts[0]
                )
                context_passed = (
                    context_runtime.returncode == 0
                    and isinstance(context_response, Mapping)
                    and context_response.get("status") == "SUCCESS"
                    and context_route in {"GATE", "LOOP"}
                    and query_rewrite_invoked
                )
                passed = runtime_passed and context_passed
                return {
                    "passed": passed,
                    "stage": "runtime",
                    "detail": "ok" if passed else "installed artifact route failed",
                    "isolated_environment": True,
                    "wheel_installed": True,
                    "dependencies_installed": True,
                    "runtime_invoked": True,
                    "route": route,
                    "context_route": context_route,
                    "query_rewrite_invoked": query_rewrite_invoked,
                }
        except subprocess.TimeoutExpired as exc:
            return {
                "passed": False,
                "stage": stage,
                "detail": f"{stage} timed out after {exc.timeout} seconds",
            }
        except (
            KeyError,
            OSError,
            TypeError,
            ValueError,
            subprocess.SubprocessError,
        ) as exc:
            return {
                "passed": False,
                "stage": "validator",
                "detail": f"validator failed: {type(exc).__name__}",
            }


class ArtifactAssemblySkill:
    name = SkillName.ASSEMBLE
    description = "Assemble and validate a deployable artifact for the selected Router."
    input_schema: ClassVar[Mapping[str, Any]] = {
        "type": "object",
        "properties": {
            "template_root": {"type": "string"},
            "artifact_root": {"type": "string"},
            "configuration": {"type": "object"},
            "configuration_ref": {
                "type": ["string", "null"],
                "description": "The @workspace: configuration_ref returned by configure_router.",
            },
            "base_artifact_id": {"type": ["string", "null"]},
        },
        "required": [
            "template_root",
            "artifact_root",
        ],
        "additionalProperties": False,
    }

    def __init__(
        self,
        *,
        clock: Callable[[], datetime] | None = None,
        validator: Callable[[Path], Mapping[str, Any]] | None = None,
    ) -> None:
        self._clock = clock or (lambda: datetime.now(UTC))
        self._validator = validator or SubprocessArtifactValidator()

    @staticmethod
    def missing_inputs(state: Any) -> tuple[str, ...]:
        missing = []
        for field in ("artifact_root", "configuration"):
            if getattr(state, field, None) is None:
                missing.append(field)
        return tuple(missing)

    async def invoke(self, state: Any) -> SkillResult:
        request = getattr(state, "assembly_request", None)
        if not isinstance(request, AssemblyRequest):
            return SkillResult(SkillStatus.NEEDS_INPUT, missing_inputs=("assembly_request",))
        return self.assemble(request)

    async def invoke_tool(
        self,
        *,
        template_root: str,
        artifact_root: str,
        configuration: Mapping[str, Any] | None = None,
        base_artifact_id: str | None = None,
        configuration_ref: str | None = None,
    ) -> SkillResult:
        template_root = _resolve_template_root(template_root)
        try:
            if configuration_ref:
                source = _resolve_workspace_reference(configuration_ref)
                if not source.is_file():
                    raise ValueError("configuration_ref does not reference a file")
                configuration = json.loads(source.read_text(encoding="utf-8"))
            if not isinstance(configuration, Mapping):
                raise TypeError("configuration is required")
            output = ConfigurationOutput(
                public_config=configuration["public_config"],
                standard_intents_jsonl=_resolve_intents_value(str(configuration["standard_intents_jsonl"])),
                router_type=str(configuration["router_type"]),
                contract_version=str(configuration["contract_version"]),
                summary=configuration.get("summary", {}),
                base_artifact_id=configuration.get("base_artifact_id"),
            )
        except (KeyError, OSError, TypeError, ValueError):
            return SkillResult(
                SkillStatus.ERROR,
                error="configuration: invalid tool input",
            )
        return self.assemble(
            AssemblyRequest(
                template_root=Path(template_root),
                artifact_root=_resolve_artifact_root(artifact_root),
                configuration=output,
                base_artifact_id=base_artifact_id or output.base_artifact_id,
            )
        )

    def assemble(self, request: AssemblyRequest) -> SkillResult:
        template = request.template_root.resolve()
        root = request.artifact_root.resolve()
        package = template / "src" / "intent-agent-developer" / "intent_agent"
        router = package / "routers" / request.configuration.router_type
        required = (package, router)
        if not all(path.exists() for path in required):
            return SkillResult(SkillStatus.ERROR, error="template: required resource missing")
        try:
            RouterDescriptor.from_directory(router)
            IntentCatalog.from_lines(request.configuration.standard_intents_jsonl.splitlines())
        except (TypeError, ValueError) as exc:
            return SkillResult(SkillStatus.ERROR, error=f"preflight: {exc}")

        root.mkdir(parents=True, exist_ok=True)
        identity = _artifact_id(root, self._clock())
        output = (root / identity).resolve()
        if not output.is_relative_to(root):
            return SkillResult(SkillStatus.ERROR, error="artifact path escapes root")
        before = _snapshot((package, router))
        try:
            output.mkdir()
            shutil.copytree(
                package,
                output / "src" / "intent_agent",
                ignore=lambda path, names: (
                    ({"routers"} if Path(path) == package else set())
                    | {name for name in names if name == "__pycache__" or name.endswith(".pyc")}
                ),
            )
            routers_out = output / "src" / "intent_agent" / "routers"
            routers_out.mkdir()
            shutil.copy2(package / "routers" / "__init__.py", routers_out / "__init__.py")
            shutil.copytree(
                router,
                routers_out / request.configuration.router_type,
                ignore=shutil.ignore_patterns("__pycache__", "*.pyc"),
            )
            (output / "pyproject.toml").write_text(
                _artifact_pyproject(request.configuration.router_type),
                encoding="utf-8",
            )
            (output / "README.md").write_text(_artifact_readme(), encoding="utf-8")
            (output / "config").mkdir()
            (output / "data").mkdir()
            resources = output / "src" / "intent_agent" / "resources"
            resources.mkdir()
            config_text = yaml.safe_dump(
                dict(request.configuration.public_config),
                sort_keys=False,
            )
            intents_text = request.configuration.standard_intents_jsonl.rstrip() + "\n"
            for path in (
                output / "config" / "intent-agent.yaml",
                resources / "intent-agent.yaml",
            ):
                path.write_text(config_text, encoding="utf-8")
            for path in (
                output / "data" / "standard-intents.jsonl",
                resources / "standard-intents.jsonl",
            ):
                path.write_text(intents_text, encoding="utf-8")
            validation = dict(self._validator(output))
            validation["source_integrity"] = before == _snapshot((package, router))
            validation["selected_router_only"] = {path.name for path in routers_out.iterdir() if path.is_dir()} == {
                request.configuration.router_type
            }
            validation["passed"] = bool(validation.get("passed")) and all(
                (validation["source_integrity"], validation["selected_router_only"])
            )
            report = output / "validation-report.json"
            report.write_text(json.dumps(validation, indent=2), encoding="utf-8")
            if not validation["passed"]:
                return SkillResult(
                    SkillStatus.ERROR,
                    error=f"validation: {validation.get('stage', 'integrity')} failed",
                )
            files = sorted(
                str(path.relative_to(output)).replace("\\", "/") for path in output.rglob("*") if path.is_file()
            )
            files.append("artifact-manifest.yaml")
            manifest = {
                "artifact_id": identity,
                "created_at": self._clock().astimezone(UTC).isoformat(),
                "router_type": request.configuration.router_type,
                "contract_version": request.configuration.contract_version,
                "config_version": request.configuration.public_config["schema_version"],
                "input_summary_sha256": hashlib.sha256(
                    json.dumps(
                        request.configuration.public_config,
                        sort_keys=True,
                        default=list,
                    ).encode()
                ).hexdigest(),
                "base_artifact_id": request.base_artifact_id,
                "files": files,
            }
            manifest_path = output / "artifact-manifest.yaml"
            manifest_path.write_text(yaml.safe_dump(manifest, sort_keys=False), encoding="utf-8")
            return SkillResult(
                SkillStatus.SUCCESS,
                output=ArtifactOutput(identity, output, manifest_path, report),
            )
        except OSError as exc:
            return SkillResult(SkillStatus.ERROR, error=f"assembly: {type(exc).__name__}")
