# -*- coding: utf-8 -*-
"""Skill 目录解析（L1 解耦 + L6 分组布局）。

默认加载包内 ``skills/``（保持历史行为）；设置环境变量 ``PBA_SKILLS_DIR``
指向外部 Skill 包根目录时，宿主项目无需把 SKILL.md 打进代码仓库即可复用同一
套 Skill 定义（REQ-0083：本地 Skill 清单/版本/校验/加载回退）。

布局（FEAT-20261029-55 L6）——按子代理分组，让每个子代理只看到自己的目录：

```
<skills-root>/
    SA01/<skill-name>/SKILL.md
    ...
    SA09/<skill-name>/SKILL.md
    shared/<skill-name>/SKILL.md      # 被多个子代理共用的 Skill
```

同时兼容扁平外置（``PBA_SKILLS_DIR`` 直接放 ``<skill-name>/SKILL.md``）：
解析一律走 :func:`iter_skill_dirs` 递归发现（遇 ``SKILL.md`` 即停），
因此两种布局对消费者透明。解析在调用时求值，便于宿主进程启动前切换挂载点；
模块级消费者（api/runtime/manifest）在导入时固化一次。
"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path

SKILLS_DIR_ENV = "PBA_SKILLS_DIR"
PACKAGE_ROOT = Path(__file__).resolve().parent

# 分组布局的保留目录名（不参与 Skill 发现）
SHARED_GROUP = "shared"
# 递归发现的最大深度（分组布局 root/SAxx/skill = 2 层，留冗余）
_MAX_DEPTH = 4


def packaged_skills_root() -> Path:
    """包内 Skill 根目录（默认回退，随代码版本一起分发）。"""
    return PACKAGE_ROOT / "skills"


def skills_root() -> Path:
    """当前生效的 Skill 根目录：``PBA_SKILLS_DIR`` 优先，否则包内目录。"""
    raw = os.environ.get(SKILLS_DIR_ENV, "").strip()
    if raw:
        return Path(raw).expanduser().resolve()
    return packaged_skills_root()


def iter_skill_dirs(root: Path | str | None = None) -> list[Path]:
    """递归发现 Skill 目录（含 ``SKILL.md`` 即视为 Skill，不再下钻）。

    兼容分组与扁平两种布局；跳过点目录与 ``assets`` 等 Skill 内部子目录。
    返回顺序稳定（同级按目录名排序）。
    """
    base = Path(root) if root is not None else skills_root()
    found: list[Path] = []
    if not base.is_dir():
        return found

    def walk(directory: Path, depth: int) -> None:
        try:
            children = sorted(directory.iterdir())
        except OSError:
            return
        for child in children:
            if not child.is_dir() or child.name.startswith("."):
                continue
            if (child / "SKILL.md").is_file():
                found.append(child)
            elif depth < _MAX_DEPTH:
                walk(child, depth + 1)

    walk(base, 0)
    return found


def find_skill_dir(name: str, root: Path | str | None = None) -> Path | None:
    """在给定根目录下按名字定位 Skill 目录；找不到返回 ``None``。"""
    for candidate in iter_skill_dirs(root):
        if candidate.name == name:
            return candidate
    return None


def skill_dir(name: str, root: Path | str | None = None) -> Path:
    """单个 Skill 目录（递归定位；未找到时回退 ``<root>/<name>`` 以保持旧语义）。"""
    found = find_skill_dir(name, root)
    if found is not None:
        return found
    base = Path(root) if root is not None else skills_root()
    return base / name


def skill_md(name: str) -> Path:
    """单个 Skill 的 SKILL.md 路径。"""
    return skill_dir(name) / "SKILL.md"


def skill_md_in(root: Path | str, name: str) -> Path:
    """指定根目录下的 SKILL.md 路径（校验/打包时避免受全局挂载点影响）。"""
    return skill_dir(name, root) / "SKILL.md"


def group_root(group: str) -> Path:
    """分组目录（``SAxx`` 或 ``shared``）的绝对路径。"""
    return skills_root() / group


# ---------- Skill bundle 身份（R44/D：写入侧与消费侧同源） ----------


def bundle_files(directory: Path | str) -> list[dict[str, str]]:
    """Skill 目录逐文件摘要（排除 ``__pycache__``/``*.pyc``），按路径排序。"""
    files: list[dict[str, str]] = []
    base = Path(directory)
    if not base.is_dir():
        return files
    for f in sorted(base.rglob("*")):
        if not f.is_file():
            continue
        rel = f.relative_to(base).as_posix()
        parts = rel.split("/")
        if "__pycache__" in parts or rel.endswith(".pyc"):
            continue
        files.append({"path": rel, "sha256": "sha256:" + hashlib.sha256(f.read_bytes()).hexdigest()})
    return files


def bundle_digest(files: list[dict[str, str]]) -> str:
    """逐文件摘要的规范化聚合摘要（与 manifest 写入口径完全一致）。"""
    canonical = json.dumps(files, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return "sha256:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def skill_bundle(name: str, root: Path | str | None = None) -> dict[str, object]:
    """单个 Skill 的 bundle 身份；目录/SKILL.md 缺失时如实标注 ``absent``。"""
    directory = skill_dir(name, root)
    if not (directory / "SKILL.md").is_file():
        return {"name": name, "bundle_digest": "absent", "files": []}
    files = bundle_files(directory)
    return {"name": name, "bundle_digest": bundle_digest(files), "files": files}


def current_skill_bundles(names: object, root: Path | str | None = None) -> dict[str, str]:
    """给定 Skill 名的当前磁盘 bundle 摘要（不扫描无关目录）。"""
    return {str(n): str(skill_bundle(str(n), root)["bundle_digest"]) for n in names}


def subagent_skill_roots(sa_id: str, groups: list[str] | None = None) -> list[Path]:
    """子代理应加载的目录列表（自己的分组 + 需要时的 shared）。

    ``groups`` 由 registry 给出（``subagent_skill_homes``）；目录不存在时跳过，
    最终为空则回退到 Skill 根目录（兼容扁平外置挂载）。
    """
    base = skills_root()
    out: list[Path] = []
    for group in groups or [sa_id]:
        candidate = base / group
        if candidate.is_dir():
            out.append(candidate)
    return out or [base]
