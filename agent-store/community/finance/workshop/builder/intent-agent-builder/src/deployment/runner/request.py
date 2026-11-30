"""受信请求模型、路径授权校验、产物身份固定与漂移标记（T001，VER-001/002 前段）。

语义（Runtime L1 §3.4 + FEAT-003 规格）：

- 实例管理只接受结构化受信请求（``RunRequest``，来源必须是受信调用方），
  普通自然语言消息不能触发；产物路径一律是 ``agents/`` 授权范围内的
  工作区相对路径，受信请求不能指定任意服务端绝对路径；
- 路径授权是硬门禁：产物相对路径越出工作区或不在当前任务授权范围时，
  在创建候选进程前失败（``PHASE_AUTHORIZATION``），此阶段不分配活动端口、
  运行句柄或子进程；
- 产物身份 = 实际内容 hash + Manifest 核对；Manifest 缺失或 hash 与
  Developer 记录不一致（用户修改版）**不得拒绝运行**，身份记录实际 hash
  并标注来源（``developer`` / ``user-modified``，2026-08-17 决策）；
- 所有错误经 ``ErrorDetail`` 校验：不含凭据材料与宿主绝对路径。
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from typing import Any

import yaml
from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ResourceRef,
    sanitize_public_text,
)
from finance_builder_base.runtime import resolve_workspace_path
from finance_builder_base.runtime.workspace import UnsafeWorkspacePath
from pydantic import Field, field_validator

from deployment.context.adapter import TRUSTED_SOURCES
from transport_policy import require_loopback_host

#: 运行控制的失败阶段（公共响应据此定位可操作环节）。
PHASE_AUTHORIZATION = "authorization"
PHASE_IDENTITY = "identity"
PHASE_PORT = "port"
PHASE_STARTUP = "startup"
PHASE_HEALTH = "health"
PHASE_CLEANUP = "cleanup"

#: 产物身份来源标记（2026-08-17 决策：漂移不拒绝运行，只标注归因）。
SOURCE_DEVELOPER = "developer"
SOURCE_USER_MODIFIED = "user-modified"

#: Developer 服务化产物的 Manifest 文件名与内容 hash 记录字段（0.1.1 运行控制约定，
#: 与 Developer 模板的最终对齐见 Feature Record 的剩余风险）。
MANIFEST_FILENAME = "artifact-manifest.yaml"
CONTENT_HASH_FIELD = "content_sha256"


def _is_safe_identifier(value: str) -> bool:
    return re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", value) is not None


_ENV_NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_MODULE_NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$")
_WINDOWS_ABSOLUTE = re.compile(r"^[a-zA-Z]:[\\/]")


class RunnerError(ValueError):
    """运行控制失败：具体校验阶段 + 公共安全错误（``ErrorDetail`` 强制无凭据/绝对路径）。"""

    def __init__(self, phase: str, detail: ErrorDetail) -> None:
        super().__init__(f"{phase}: {detail.message}")
        self.phase = phase
        self.detail = detail

    def to_dict(self) -> dict[str, Any]:
        """公共安全的结构化呈现（阶段 + 错误，均不含凭据与宿主绝对路径）。"""
        return {
            "phase": self.phase,
            "code": self.detail.code,
            "message": self.detail.message,
            "field": self.detail.field,
        }


def _reject(phase: str, code: str, message: str, field_name: str | None = None) -> RunnerError:
    try:
        detail = ErrorDetail(code=code, message=message, field=field_name)
    except ValueError:
        # 兜底：任意上游文本都不得让公共安全边界失守。
        detail = ErrorDetail(code=code, message="request failed (details redacted)", field=field_name)
    return RunnerError(phase, detail)


def _normalize_relative(value: str, field_name: str) -> str:
    """归一化为 POSIX 相对路径；绝对路径与 ``..`` 越界在此拒绝（双保险于 base 解析）。"""
    normalized = value.replace("\\", "/")
    is_unsafe_path = any(
        (
            not normalized.strip("/"),
            normalized.startswith("/"),
            _WINDOWS_ABSOLUTE.match(value) is not None,
            ".." in PurePosixPath(normalized).parts,
        )
    )
    if is_unsafe_path:
        raise ValueError(f"{field_name} must be a safe relative path inside the workspace")
    return normalized.strip("/")


class RunConfig(ContractModel):
    """受信请求允许的运行配置（端口、健康检查、环境白名单、服务化模板入口）。

    ``pythonpath`` 是受信调用方声明的进程导入路径（服务化模板依赖），只进入
    子进程环境，绝不写入公共消息；``env_whitelist`` 是实例唯一能获得的环境
    变量增量（凭据只能经它注入，值绝不进入 Manifest/日志/报告）。
    """

    host: str = "127.0.0.1"
    port_range_start: int | None = Field(default=None, ge=1, le=65535)
    port_range_end: int | None = Field(default=None, ge=1, le=65535)
    static_ports: tuple[int, ...] = ()
    health_timeout_seconds: float = Field(default=30.0, gt=0)
    entry_module: str = "evaluation_agent"
    pythonpath: tuple[str, ...] = ()
    credential_specs: dict[str, str] = Field(default_factory=dict)
    env_whitelist: dict[str, str] = Field(default_factory=dict)

    @field_validator("host")
    @classmethod
    def reject_external_cleartext_listener(cls, value: str) -> str:
        return require_loopback_host(value)

    @field_validator("entry_module")
    @classmethod
    def entry_module_is_plain_module(cls, value: str) -> str:
        if not _MODULE_NAME.match(value):
            raise ValueError("entry_module must be a plain python module name")
        return value

    @field_validator("credential_specs")
    @classmethod
    def credential_env_names_are_valid(cls, value: dict[str, str]) -> dict[str, str]:
        for logical_name, env_name in value.items():
            if not _is_safe_identifier(logical_name):
                raise ValueError("credential logical names must be plain tokens")
            if not _ENV_NAME.match(env_name):
                raise ValueError("credential specs must reference environment variable names")
        return value

    @field_validator("env_whitelist")
    @classmethod
    def whitelist_entries_are_valid(cls, value: dict[str, str]) -> dict[str, str]:
        for name, item in value.items():
            if not _ENV_NAME.match(name):
                raise ValueError("env whitelist keys must be environment variable names")
            has_nul = "\x00" in item
            has_line_feed = "\n" in item
            has_carriage_return = "\r" in item
            if any((has_nul, has_line_feed, has_carriage_return)):
                raise ValueError("env whitelist values must not contain control characters")
        return value


class RunRequest(ContractModel):
    """Orchestrator 的受信运行请求：Builder Session + Run + 授权产物 + 运行配置。

    ``source`` 必须是受信调用方（Orchestrator / WebUI 后端）；普通自然语言
    消息根本无法构造成本模型（非受信来源在模型校验期即被拒绝）。
    """

    source: str = Field(min_length=1)
    session_id: str = Field(min_length=1)
    evaluation_run_id: str = Field(min_length=1)
    artifact_path: str = Field(min_length=1)
    authorized_scope: str = "agents"
    config: RunConfig = Field(default_factory=RunConfig)

    @field_validator("source")
    @classmethod
    def source_must_be_trusted(cls, value: str) -> str:
        if value not in TRUSTED_SOURCES:
            raise ValueError("run request source is not a trusted caller")
        return value

    @field_validator("session_id")
    @classmethod
    def session_id_is_token(cls, value: str) -> str:
        has_outer_whitespace = value.strip() != value
        contains_posix_separator = "/" in value
        contains_windows_separator = "\\" in value
        if any((has_outer_whitespace, contains_posix_separator, contains_windows_separator)):
            raise ValueError("session_id must be a non-empty token without path separators")
        return value

    @field_validator("evaluation_run_id")
    @classmethod
    def run_id_is_token(cls, value: str) -> str:
        if not _is_safe_identifier(value):
            raise ValueError("evaluation_run_id must be a plain token")
        return value

    @field_validator("artifact_path")
    @classmethod
    def artifact_path_is_relative(cls, value: str) -> str:
        return _normalize_relative(value, "artifact_path")

    @field_validator("authorized_scope")
    @classmethod
    def scope_is_relative(cls, value: str) -> str:
        return _normalize_relative(value, "authorized_scope")


@dataclass(frozen=True, slots=True)
class ResolvedArtifact:
    """授权校验通过的产物：公共相对引用 + 仅进程内使用的宿主路径。"""

    ref: ResourceRef
    relative: str
    host_path: Path


def authorize_artifact(request: RunRequest, workspace_root: str | Path) -> ResolvedArtifact:
    """路径授权硬门禁（``PHASE_AUTHORIZATION``，先于任何端口/句柄/进程分配）。

    - 产物相对路径必须位于当前任务授权范围（``authorized_scope``，默认 ``agents/``）
      之内且是一个具体产物目录（不能是范围本身）；
    - 解析复用 base ``resolve_workspace_path``：越界、绝对路径、缺失、非目录
      均以公共安全错误失败，错误不含宿主绝对路径。
    """
    root = Path(workspace_root)
    scope_parts = PurePosixPath(request.authorized_scope).parts
    artifact_parts = PurePosixPath(request.artifact_path).parts
    if len(artifact_parts) <= len(scope_parts) or artifact_parts[: len(scope_parts)] != scope_parts:
        raise _reject(
            PHASE_AUTHORIZATION,
            "runner.outside_authorized_scope",
            "artifact path is outside the authorized scope of the current task",
            "artifact_path",
        )
    try:
        host_path = resolve_workspace_path(root, request.artifact_path, required_type="directory")
    except UnsafeWorkspacePath as exc:
        raise _reject(PHASE_AUTHORIZATION, exc.code, exc.message, "artifact_path") from exc
    return ResolvedArtifact(
        ref=ResourceRef.model_validate({"kind": "workspace-path", "locator": request.artifact_path}),
        relative=request.artifact_path,
        host_path=host_path,
    )


def hash_artifact_directory(artifact_root: Path) -> str:
    """计算产物目录的实际内容 hash（确定性；不含 Manifest 文件本身）。

    符号链接不跟随（以链接目标文本入 hash），避免经产物内的链接读到
    工作区之外的内容；``__pycache__``/``*.pyc`` 等运行产物不参与身份。
    """
    digest = hashlib.sha256()
    for file in sorted(artifact_root.rglob("*")):
        if not file.is_file() and not file.is_symlink():
            continue
        if "__pycache__" in file.parts or file.suffix == ".pyc":
            continue
        if file == artifact_root / MANIFEST_FILENAME:
            continue
        relative = file.relative_to(artifact_root).as_posix()
        digest.update(relative.encode("utf-8"))
        digest.update(b"\0")
        if file.is_symlink():
            digest.update(str(file.readlink()).encode("utf-8", errors="replace"))
        else:
            digest.update(hashlib.sha256(file.read_bytes()).hexdigest().encode("ascii"))
        digest.update(b"\0")
    return digest.hexdigest()


class ArtifactIdentity(ContractModel):
    """本次运行的产物身份：实际 hash + Manifest 核对结果（永不作为准入门槛）。"""

    artifact: ResourceRef
    sha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    manifest_present: bool
    source: str = Field(pattern=r"^(developer|user-modified)$")
    note: str | None = None


def compute_artifact_identity(resolved: ResolvedArtifact) -> ArtifactIdentity:
    """固定产物身份（``PHASE_IDENTITY``）：计算实际 hash 并与 Developer 记录核对。

    Manifest 缺失、不可读、未携带可核对的内容 hash，或记录与实际 hash
    不一致时，一律照常运行并标注 ``user-modified``（归因到实际 hash）；
    只有记录存在且与实际 hash 一致时才标注 ``developer``。身份不是门禁，
    本函数不因漂移拒绝运行。
    """
    try:
        actual = hash_artifact_directory(resolved.host_path)
    except OSError as exc:
        raise _reject(
            PHASE_IDENTITY,
            "runner.identity_unreadable",
            sanitize_public_text(f"artifact content could not be read: {type(exc).__name__}"),
            "artifact_path",
        ) from exc

    manifest_present = False
    source = SOURCE_USER_MODIFIED
    note: str | None = "developer manifest is missing; identity recorded from actual content"
    manifest_path = resolved.host_path / MANIFEST_FILENAME
    if manifest_path.is_file() and not manifest_path.is_symlink():
        manifest_present = True
        recorded: Any = None
        try:
            manifest = yaml.safe_load(manifest_path.read_text(encoding="utf-8"))
            if isinstance(manifest, dict):
                recorded = manifest.get(CONTENT_HASH_FIELD)
        except (OSError, yaml.YAMLError):
            note = "developer manifest is not readable; identity recorded from actual content"
        else:
            if recorded is None:
                note = "developer manifest carries no verifiable content hash; identity recorded from actual content"
            elif recorded == actual:
                source = SOURCE_DEVELOPER
                note = None
            else:
                note = "content hash differs from the developer record (user-modified artifact)"
    return ArtifactIdentity(
        artifact=ResourceRef.model_validate(
            {
                "kind": "workspace-path",
                "locator": resolved.relative,
                "sha256": actual,
            }
        ),
        sha256=actual,
        manifest_present=manifest_present,
        source=source,
        note=note,
    )
