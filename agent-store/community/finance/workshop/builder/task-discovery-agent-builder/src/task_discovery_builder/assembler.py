"""C3 装配器：标准需求规格 + SPI 定义 → 可运行配置与 manifest。

关键行为（对应 US-002 / VER-001-04）：

- 同一输入重复装配产生**逐字节一致**的 manifest 摘要（确定性序列化）；
- 关键依赖缺失时报缺并保留已核查部分记录，绝不产出"看似可用"的产物。
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from typing import Any

from . import MANIFEST_VERSION, SPEC_VERSION
from .spec_builder import BLOCK_DATA_SCOPE

REQUIRED_DEPENDENCIES = ("llm_endpoint", "spi_adapter")

COMPONENT_IDS = {
    "C1": "task_discovery_builder.spec_builder",
    "C2": "task_discovery_builder.spi.personal_schedule",
    "C3": "task_discovery_builder.assembler",
    "C4": "task_discovery_builder.product",
    "C5": "task_discovery_builder.baseline",
}


@dataclass
class AssemblyResult:
    ok: bool
    missing: list[str] = field(default_factory=list)
    config: dict[str, Any] = field(default_factory=dict)
    manifest: dict[str, Any] = field(default_factory=dict)

    @property
    def content_hash(self) -> str:
        """manifest 内容摘要；报缺状态下为空串。"""

        return str(self.manifest.get("content_hash", ""))


def _canonical_json(payload: Any) -> str:
    return json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def assemble(
    spec: dict[str, Any],
    spi_definitions: dict[str, Any],
    available_dependencies: set[str] | None = None,
) -> AssemblyResult:
    """执行 SPI 绑定与运行配置组装。

    ``available_dependencies`` 缺项时返回 ``ok=False`` 与缺项清单，
    不产出 manifest —— 对应"依赖不可用时报缺而非伪装可用"。
    """

    deps = set(available_dependencies or ())
    missing = [name for name in REQUIRED_DEPENDENCIES if name not in deps]

    data_scope_block = spec.get(BLOCK_DATA_SCOPE, {})
    domains_raw = data_scope_block.get("data_domains", {}).get(
        "value", ["personal_schedule"]
    )
    scope_raw = data_scope_block.get("scope", {}).get("value", "personal")

    bindings = {
        "personal_schedule": {
            "adapter": spi_definitions.get("adapter_id", "sample"),
            "domains": list(domains_raw),
            "scope": scope_raw,
        }
    }

    config: dict[str, Any] = {
        "spec_version": SPEC_VERSION,
        "components": dict(COMPONENT_IDS),
        "bindings": bindings,
        "llm": {
            # 声明式外部依赖：端点由部署环境注入，本层不实现推理细节。
            "endpoint_env_key": "TASK_DISCOVERY_LLM_ENDPOINT",
            "mode": "declared",
        },
        "answer_elements": spec["answer_elements"]["elements"],
        "untimed_rendering": spec["answer_elements"]["untimed_rendering"],
        "time_glossary": spec["time_glossary"],
        "question_forms": spec["question_forms"],
        "acceptance_ref": spec["acceptance"]["acceptance_ref"]["value"],
    }

    if missing:
        return AssemblyResult(ok=False, missing=missing, config=config)

    manifest: dict[str, Any] = {
        "manifest_version": MANIFEST_VERSION,
        "components": dict(COMPONENT_IDS),
        "bindings": bindings,
        "llm_declared": config["llm"],
        "acceptance_ref": config["acceptance_ref"],
    }
    digest = hashlib.sha256(_canonical_json(manifest).encode("utf-8")).hexdigest()
    manifest["content_hash"] = f"sha256:{digest}"

    return AssemblyResult(ok=True, config=config, manifest=manifest)


def verified_parts(spec: dict[str, Any]) -> dict[str, Any]:
    """报缺路径下仍可核查的部分（仅供人工审计，不构成产物）。"""

    return {"question_forms": spec.get("question_forms"), "acceptance": spec.get("acceptance")}
