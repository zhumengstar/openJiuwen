# -*- coding: utf-8 -*-
"""L6：从 Skill 的 ``scripts/`` 目录加载引擎实现。

引擎实现随 Skill 一起分发（Anthropic Skill 规范：可执行脚本放 ``scripts/``），
宿主 ``pba_backend/engines/*.py`` 只保留薄转发壳，按旧模块名再导出全部符号，
使 :mod:`pba_backend.agent.tools`、``api/*``、``evaluation/*``、``a2a_server``
与既有测试的 import 完全不变。

R45/D（REQ-0040/0083）：进程资产一经装载即固定。同一进程内若发现同一 Skill
的解析路径或脚本摘要变化，:func:`load_engine` 在更新账本/执行新模块**之前**
明确拒绝（换包或改脚本必须重启 worker），避免出现"账本 B、实际消费者 A"的
假一致。装载时同时登记实际模块与转发壳消费者，执行门禁据此核对"真正被调用
的引擎"是否等于 Run 冻结身份。
"""
from __future__ import annotations

import hashlib
import importlib.util
import sys
from datetime import datetime, timezone
from pathlib import Path
from types import ModuleType

from .. import skill_paths

# 实际装载身份：skill -> {path, script, script_sha256, bundle_digest, engine_version, loaded_at}
LOADED_ENGINES: dict[str, dict[str, str]] = {}
# 进程实际装载的模块与转发壳消费者（身份核对必须看真实工具，而非只比账本）
_LOADED_MODULES: dict[str, ModuleType] = {}
_CONSUMERS: dict[str, list[dict]] = {}


def _sha256_file(path: Path) -> str:
    return "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()


def load_engine(skill: str, filename: str) -> ModuleType:
    """加载 ``<skill>/scripts/<filename>``。

    进程内资产固定：首次装载后，仅当"解析路径 + 脚本内容 sha256"与已装载
    完全一致时复用缓存模块；一旦发现路径/摘要变化，**不执行新模块、不改
    ``LOADED_ENGINES``**，直接拒绝并要求重启 worker 装载新资产。
    """
    directory = skill_paths.skill_dir(skill)
    path = directory / "scripts" / filename
    if not path.is_file():
        raise ImportError(
            f"引擎实现缺失：{path}。Skill 应自包含 scripts/{filename}；"
            f"若使用外部 Skill 包（PBA_SKILLS_DIR），请确认包内包含该脚本。"
        )

    script_sha = _sha256_file(path)
    recorded = LOADED_ENGINES.get(skill)
    if recorded is not None:
        unchanged = (
            recorded.get("path") == str(path)
            and recorded.get("script_sha256") == script_sha
        )
        if unchanged and skill in _LOADED_MODULES:
            return _LOADED_MODULES[skill]
        # R45/D：已装载 A 后发现路径/摘要变化——在执行 B、刷新账本之前拒绝。
        # 账本保持忠实 A，已注册消费者继续执行 A；调用方（执行门禁）据身份
        # 不一致拒绝 B 任务，换包必须重启 worker。
        raise ImportError(
            f"引擎资产已在当前进程装载为固定版本（{recorded.get('path')}，"
            f"{recorded.get('script_sha256')}）；检测到路径或脚本摘要变化："
            f"{path}（{script_sha}）。禁止同进程热重载——换 Skill 包或修改引擎"
            f"脚本后须重启 worker 进程再装载，当前进程继续使用已装载版本。"
        )

    module_name = f"pba_skill_engine_{Path(filename).stem}"
    module = _exec_module(module_name, path)
    sys.modules[module_name] = module
    engine_version = str(getattr(module, "ENGINE_VERSION", "") or "")
    bundle = skill_paths.skill_bundle(skill)
    LOADED_ENGINES[skill] = {
        "path": str(path),
        "script": filename,
        "script_sha256": script_sha,
        "bundle_digest": str(bundle.get("bundle_digest") or ""),
        "engine_version": engine_version,
        "loaded_at": datetime.now(timezone.utc).isoformat(),
    }
    _LOADED_MODULES[skill] = module
    return module


def _exec_module(module_name: str, path: Path) -> ModuleType:
    """按文件路径执行模块（失败时清理 sys.modules，避免半装载残留）。"""
    spec = importlib.util.spec_from_file_location(module_name, path)
    if spec is None or spec.loader is None:  # pragma: no cover - 环境异常
        raise ImportError(f"无法为引擎实现创建模块规格：{path}")
    module = importlib.util.module_from_spec(spec)
    # 执行前先登记：dataclasses 等依赖 ``sys.modules[cls.__module__]`` 解析类型。
    sys.modules[module_name] = module
    try:
        spec.loader.exec_module(module)
    except Exception:
        sys.modules.pop(module_name, None)
        raise
    return module


def register_consumer(skill: str, namespace: dict) -> None:
    """登记转发壳命名空间，供执行门禁核对"真实被调用函数"的装载来源。"""
    consumers = _CONSUMERS.setdefault(skill, [])
    if not any(ns is namespace for ns in consumers):
        consumers.append(namespace)


def verify_frozen_identity(expected: dict[str, str] | None) -> list[str]:
    """核验 Run 冻结的逐 Skill bundle 身份与当前磁盘/内存实际装载是否一致。

    返回不一致明细（空列表=一致）。无冻结身份（旧绑定）时不阻断。三类缺口
    都拒绝：磁盘资产已变、进程内实际装载的 bundle 不等于冻结版本，或转发壳
    消费者持有的 ``_IMPL`` 不是本进程实际装载的模块（账本与真实工具脱节）。
    """
    if not expected:
        return []
    violations: list[str] = []
    current = skill_paths.current_skill_bundles(expected.keys())
    for name, want in expected.items():
        got = current.get(name)
        if got != want:
            violations.append(f"{name}: Run 冻结 {want} ≠ 当前磁盘 {got}")
            continue
        record = LOADED_ENGINES.get(name)
        if not record:
            continue
        loaded = str(record.get("bundle_digest") or "")
        if loaded != want:
            violations.append(
                f"{name}: 进程已装载资产 {loaded} ≠ Run 冻结 {want}（需重启 worker 装载冻结版本）"
            )
        script = Path(str(record.get("path") or ""))
        disk_sha = _sha256_file(script) if script.is_file() else ""
        if disk_sha != record.get("script_sha256"):
            violations.append(
                f"{name}: 内存已装载引擎脚本 {record.get('path')} 与磁盘当前内容不一致（需重启进程装载同一资产版本）"
            )
        module = _LOADED_MODULES.get(name)
        if module is None:
            violations.append(f"{name}: 缺少进程实际装载模块记录（无法证明真实工具使用冻结资产）")
            continue
        for namespace in _CONSUMERS.get(name, []):
            if namespace.get("_IMPL") is not module:
                violations.append(
                    f"{name}: 转发壳消费者仍绑定非当前装载模块（真实工具与资产身份脱节）"
                )
                break
    return violations


def reexport(module: ModuleType, namespace: dict) -> None:
    """把引擎实现的全部非 dunder 符号注入转发壳模块命名空间。"""
    namespace.update({k: v for k, v in vars(module).items() if not k.startswith("__")})
