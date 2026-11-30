"""结构化产物转交校验（FEAT-003 / T001，VER-001/005 前段）。

语义（L1 §3.4 + 本 Feature 规格）：专业 Agent 的正式结果一律以结构化形态交接——
File Part（``raw``/``url`` + ``filename``）、Data Part（结构化 ``data``）、工作区
相对路径或 http(s) URL 的 ``url`` Part；**绝不解析自然语言回复来衔接正式输入**
（text Part 只作为用户可读的进度/摘要记录，不产生结果引用）。

校验规则：

- 相对路径只接受工作区相对安全路径（复用 base ``ResourceRef`` 模型期校验：
  拒绝绝对路径与 ``..`` 逃逸）；
- URL 只接受 http(s)（base ``ResourceRef`` 模型期校验）；
- Data Part 必须是结构化对象（protobuf Struct），原样转交 dict；
- 任何不合形态的结构化产物都是**明确错误**（``ArtifactHandoverError``），
  不得静默降级为自然语言解析或伪装成成功结果。

边界说明（评审登记，非阻塞）：base ``ResourceRef`` 对 ``A2A_FILE`` 的 locator
不做模型期校验，绝对路径在模型层会放行；本模块在转交前对非 URL 的 File
locator 做了相对安全预校验（拒绝绝对路径与 ``..``），而 URL 形态的 File
locator（含 ``file://`` 之外的 http(s)）按 URL 处理。绝对路径形态的 File
locator 仅在调用双方可访问同一文件系统（当前内网/单机/共享文件系统边界）
下有效，暂不承诺跨机器可移植性；远程/多机部署时应收紧为工作区相对路径或
正式 A2A File Part（字节流/受信 URL）。
"""

from __future__ import annotations

from typing import Any

from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from pydantic import Field

from transport_policy import has_web_scheme, require_permitted_service_url


class ArtifactHandoverError(RuntimeError):
    """结构化产物不合交接形态；明确错误，不视为成功结果。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


def _reject(code: str, message: str, field_name: str | None = None) -> ArtifactHandoverError:
    try:
        detail = ErrorDetail(code=code, message=message, field=field_name)
    except ValueError:
        detail = ErrorDetail(code=code, message="artifact handover failed (details redacted)", field=field_name)
    return ArtifactHandoverError(detail)


class HandoverBundle(ContractModel):
    """一次调用的结构化交接结果：结果引用 + Data Part 载荷 + 用户可读摘要。

    ``notes`` 是 text Part 的脱敏摘录，仅供展示，绝不参与结果引用。
    """

    refs: list[ResourceRef] = Field(default_factory=list)
    data_parts: list[dict[str, Any]] = Field(default_factory=list)
    notes: list[str] = Field(default_factory=list)

    @property
    def has_structured_result(self) -> bool:
        """是否携带结构化结果（引用或 Data Part）；只有 text 回复不算。"""
        return bool(self.refs or self.data_parts)


def _has_field(message: Any, field_name: str) -> bool:
    has_field = getattr(message, "HasField", None)
    if callable(has_field):
        try:
            return bool(has_field(field_name))
        except ValueError:
            pass
    return getattr(message, field_name, None) is not None


def _ref_or_reject(kind: ResourceKind, locator: str, name: str | None, media_type: str | None):
    try:
        if kind is ResourceKind.A2A_FILE:
            # File Part 引用同样只接受相对安全 locator 或 http(s) URL。
            if has_web_scheme(str(locator)):
                require_permitted_service_url(str(locator))
            else:
                ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=str(locator))
        return ResourceRef(kind=kind, locator=locator, name=name, media_type=media_type)
    except ValueError:
        raise _reject(
            "orchestrator.a2a_artifact_invalid",
            "downstream artifact locator is not a safe workspace-relative path "
            "or http(s) URL; refusing to hand it over",
            "locator",
        ) from None


def _part_to_handover(part: Any, *, artifact_name: str | None, bundle: HandoverBundle) -> None:
    """单个 Part 的结构化归类；text 只入 notes，不产生结果引用。"""
    if _has_field(part, "data"):
        data_value = part.data
        struct = getattr(data_value, "struct_value", None)
        if struct is None or not _has_field(data_value, "struct_value"):
            raise _reject(
                "orchestrator.a2a_artifact_invalid",
                "data part must carry a structured object; refusing to parse it as text",
                "data",
            )
        from google.protobuf import json_format

        bundle.data_parts.append(json_format.MessageToDict(struct))
        return
    url = getattr(part, "url", None)
    if url:
        if has_web_scheme(str(url)):
            require_permitted_service_url(str(url))
            bundle.refs.append(
                _ref_or_reject(
                    ResourceKind.HTTP,
                    str(url),
                    getattr(part, "filename", None) or artifact_name,
                    getattr(part, "media_type", None) or None,
                )
            )
        elif getattr(part, "filename", None):
            # File Part（url + filename）：按 A2A 文件引用交接。
            bundle.refs.append(
                _ref_or_reject(
                    ResourceKind.A2A_FILE,
                    str(url),
                    str(part.filename),
                    getattr(part, "media_type", None) or None,
                )
            )
        else:
            # 工作区相对路径引用。
            bundle.refs.append(
                _ref_or_reject(
                    ResourceKind.WORKSPACE_PATH,
                    str(url),
                    artifact_name,
                    getattr(part, "media_type", None) or None,
                )
            )
        return
    raw = getattr(part, "raw", None)
    if raw:
        filename = getattr(part, "filename", None) or artifact_name
        if not filename:
            raise _reject(
                "orchestrator.a2a_artifact_invalid",
                "file part carries bytes but no filename; refusing to hand it over",
                "filename",
            )
        bundle.refs.append(
            _ref_or_reject(
                ResourceKind.A2A_FILE,
                str(filename),
                str(filename),
                getattr(part, "media_type", None) or None,
            )
        )
        return
    text = getattr(part, "text", None)
    if text:
        # 自然语言只做用户可读摘要，绝不解析出结果引用。
        bundle.notes.append(sanitize_public_text(str(text))[:500])


def extract_handover(artifacts: Any) -> HandoverBundle:
    """从 A2A Task 的结构化 artifacts 提取交接结果（File/Data Part/相对路径/URL）。

    ``artifacts`` 为 a2a protobuf Artifact 序列（或已具同名属性的对象）；
    空序列返回空 Bundle（调用方据此判定"材料/结果不完整"）。任何不合形态的
    Part 抛 ``ArtifactHandoverError``——明确错误，不伪装成功。
    """
    bundle = HandoverBundle()
    for artifact in artifacts or ():
        name = getattr(artifact, "name", None) or getattr(artifact, "artifact_id", None) or None
        parts = getattr(artifact, "parts", None) or ()
        for part in parts:
            _part_to_handover(part, artifact_name=name, bundle=bundle)
    return bundle
