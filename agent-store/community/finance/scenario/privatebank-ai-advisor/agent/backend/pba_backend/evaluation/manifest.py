# -*- coding: utf-8 -*-
"""Run 全链路版本 manifest（REQ-0040，规格 §12.1）。

每次运行固定 build/模型/主子Agent/Prompt/Skills/工具/引擎/Schema/规则/CMA/
数据截止/Memory/协议/数据集/评测器版本 + 摘要哈希；不是只显示前端构建号。

G19：Skills 记录内容版本/hash（不只名字）；build 绑定 commit 与源码内容摘要；
依赖锁文件摘要纳入 manifest——同一被评行为版本变化使新报告需重验。
"""
from __future__ import annotations

import hashlib
import json
import subprocess
from pathlib import Path
from typing import Any

from ..agent.runtime import RUNTIME_VERSION
from ..config import get_settings
from ..engines.liquidity import ENGINE_VERSION as LIQUIDITY_VERSION
from ..engines.lookthrough import ENGINE_VERSION as LOOKTHROUGH_VERSION
from ..engines.saa import ENGINE_VERSION as SAA_VERSION
from ..engines.saa import MULTIPERIOD_VERSION
from ..engines.valuation import ENGINE_VERSION as VALUATION_VERSION
from ..registry import MAIN_AGENT, SKILLS, SUBAGENTS
from ..seed import REF_AS_OF

MANIFEST_SCHEMA_VERSION = "pba-manifest-2"

# 后端源码根（manifest.py 位于 backend/pba_backend/evaluation/）
_BACKEND_ROOT = Path(__file__).resolve().parents[2]  # backend/
_REPO_ROOT = _BACKEND_ROOT.parent  # 仓库根


def _canonical(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def manifest_hash(manifest: dict[str, Any]) -> str:
    return "sha256:" + hashlib.sha256(_canonical(manifest).encode("utf-8")).hexdigest()


def _git_commit() -> str:
    """G19：当前源码 commit（无 Git 环境返回 unknown，不虚构）。"""
    try:
        out = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=_REPO_ROOT, capture_output=True, text=True, timeout=5, check=False,
        )
        if out.returncode == 0 and out.stdout.strip():
            return out.stdout.strip()
    except Exception:  # noqa: BLE001
        pass
    return "unknown_no_git"


def _source_content_digest(skills: list[dict[str, str]] | None = None) -> dict[str, str]:
    """G19：后端业务源码内容摘要——manifest_hash 一致不等于源码未变。

    覆盖 pba_backend 全部 .py 文件（按路径排序聚合），每次行为源码变化即变。
    R43/SKILL-ASSET-IDENTITY-GAP（REQ-0040/0083）：外置 Skill 的脚本/数据
    资产不属于后端 .py，单靠源码摘要无法反映真实资产变化——同时聚合各
    Skill 的 bundle_digest（`skills_bundle_sha256`）。
    """
    agg = hashlib.sha256()
    count = 0
    pkg = _BACKEND_ROOT / "pba_backend"
    if pkg.is_dir():
        for f in sorted(pkg.rglob("*.py")):
            agg.update(f.relative_to(_BACKEND_ROOT).as_posix().encode("utf-8"))
            agg.update(hashlib.sha256(f.read_bytes()).digest())
            count += 1
    items = skills if skills is not None else _skills_manifest()
    bundle_agg = hashlib.sha256(
        _canonical([{"name": it.get("name"), "bundle_digest": it.get("bundle_digest")} for it in items]).encode("utf-8")
    )
    return {
        "files": str(count),
        "content_sha256": agg.hexdigest()[:16] + ("…" if count else ""),
        "skills_bundle_sha256": "sha256:" + bundle_agg.hexdigest(),
    }


def _skill_bundle_files(skill_root: Path) -> list[dict[str, str]]:
    """R43/D：Skill 目录逐文件摘要——与消费侧（loader/执行门禁）同源。"""
    from .. import skill_paths

    return skill_paths.bundle_files(skill_root)


def _lockfile_digest() -> dict[str, Any]:
    """G19：依赖锁摘要（存在则记录，缺文件如实标注）。"""
    locks: dict[str, Any] = {}
    for name, path in (("requirements", _BACKEND_ROOT / "requirements.txt"),
                       ("frontend_package", _REPO_ROOT / "frontend" / "package.json")):
        if path.is_file():
            locks[name] = "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()[:16]
        else:
            locks[name] = "absent"
    return locks


def _skills_manifest() -> list[dict[str, str]]:
    """G19：Skills 内容版本/hash——每个 SKILL.md 实际内容摘要，不只名字。

    文件缺失时如实标注 absent（不冒充已加载），仍计入 manifest 以便对账。
    FEAT-20261029-55：目录经 skill_paths 解析（PBA_SKILLS_DIR 可外置），
    version 取 SKILL.md frontmatter（Skill 自描述，不再依赖注册表残留字段）。
    R43/D（REQ-0040/0083）：身份覆盖整个 Skill bundle——逐文件
    ``{path, sha256}`` + ``bundle_digest``，脚本/资产被篡改即变
    （不再只看入口 SKILL.md）。
    """
    from .. import skill_contract, skill_paths

    skills_dir = skill_paths.skills_root()
    items: list[dict[str, str]] = []
    for s in SKILLS:
        skill_md = skill_paths.skill_md_in(skills_dir, s["name"])
        if skill_md.is_file():
            try:
                fm = skill_contract.parse_frontmatter(skill_md.read_text(encoding="utf-8"))
            except Exception:  # noqa: BLE001
                fm = {}
            bundle_files = _skill_bundle_files(skill_md.parent)
            items.append(
                {
                    "name": s["name"],
                    "version": str(fm.get("version") or s.get("version") or "unknown"),
                    "content_sha256": "sha256:" + hashlib.sha256(skill_md.read_bytes()).hexdigest()[:16],
                    "files": bundle_files,
                    "bundle_digest": skill_paths.bundle_digest(bundle_files),
                }
            )
        else:
            items.append(
                {
                    "name": s["name"],
                    "version": str(s.get("version") or "unknown"),
                    "content_sha256": "absent",
                    "files": [],
                    "bundle_digest": "absent",
                }
            )
    return items


def _memory_manifest() -> dict[str, str]:
    """FEAT-42：memory 段真实探测（与 health 同源），不冒充。"""
    from ..memory import memory_health

    m = memory_health()
    return {
        "mode": m["mode"],
        "available": "true" if m["available"] else "false",
        "snapshot_policy": "per-conversation",
    }


def build_version_manifest(dataset_version: str = "not_built", protocol_ref: str | None = None) -> dict[str, Any]:
    """组装全链路版本 manifest；调用方可在创建 Run 时固化到 version_manifest 字段。"""
    settings = get_settings()
    agent_names = [MAIN_AGENT["name"]] + [sa["name"] for sa in SUBAGENTS]
    skills_items = _skills_manifest()
    manifest: dict[str, Any] = {
        "schema_version": MANIFEST_SCHEMA_VERSION,
        "build": {
            "env": settings.env,
            "app": "pba-backend",
            "schema": settings.schema_version,
            "commit": _git_commit(),  # G19：真实源码 commit
            # G19：源码内容摘要；R43/D：同时聚合 Skill bundle 身份
            "source_digest": _source_content_digest(skills_items),
            "locks": _lockfile_digest(),  # G19：依赖锁摘要
        },
        "model": {
            "mode": settings.model_mode,
            "provider": settings.real_llm_provider if settings.model_mode == "real_llm" else "none(mock)",
            "model": settings.real_llm_model if settings.model_mode == "real_llm" else "scripted-mock",
        },
        "agents": {"runtime": RUNTIME_VERSION, "main": MAIN_AGENT["name"], "subagents": agent_names[1:]},
        "skills": skills_items,  # G19：内容版本/hash；R43/D：完整 bundle 身份
        "engines": {
            "saa": SAA_VERSION,
            "saa_multiperiod": MULTIPERIOD_VERSION,
            "valuation": VALUATION_VERSION,
            "liquidity": LIQUIDITY_VERSION,
            "lookthrough": LOOKTHROUGH_VERSION,
        },
        "data": {"data_mode": settings.data_mode, "cutoff": REF_AS_OF, "cma": "ref-cma-1"},
        # FEAT-42：memory 段与 health 真实探测同源（不再硬编码 local）
        "memory": _memory_manifest(),
        "protocol": protocol_ref or "not_pinned",
        "dataset": dataset_version,
        "evaluator": {"episode_schema": "pba-episode-1", "dimensions": "req-0045-groups-v1"},
    }
    manifest["manifest_hash"] = manifest_hash(manifest)
    return manifest
