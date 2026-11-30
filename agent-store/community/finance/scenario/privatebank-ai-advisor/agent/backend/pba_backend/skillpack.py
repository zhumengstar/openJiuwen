# -*- coding: utf-8 -*-
"""可移植 Skill 包（L4/L5 解耦）：打包、校验与宿主挂载校验。

Skill 资产不再只能随宿主仓库发布：``pack`` 把 Skill 根目录打成带
``skillpack.json``（名字/版本/逐文件摘要/requires 契约）的 zip；``verify_pack``
校验逐文件摘要、包内无未声明文件、契约可解析；``validate_host_mount`` 校验某个
挂载点（含 ``PBA_SKILLS_DIR``）是否满足本宿主的 14 项注册表要求。

打包遵循 Anthropic Agent Skills 目录约定：除必需的 ``SKILL.md`` 外，
``scripts/``、``references/``、``assets/`` 一并入包并逐文件记录摘要——
此前只打包 SKILL.md，捆绑脚本会被静默丢弃且 verify 仍报 ok（fail-open）。

CLI：
    python -m pba_backend.skillpack build --root backend/pba_backend/skills --out skillpack.zip
    python -m pba_backend.skillpack verify --pack skillpack.zip
    python -m pba_backend.skillpack mount
"""
from __future__ import annotations

import argparse
import hashlib
import json
import logging
import sys
import zipfile
from pathlib import Path

from . import skill_contract, skill_paths, skill_script
from .registry import SKILLS

SKILLPACK_FORMAT = "pba-skillpack-2"
SKILLPACK_MANIFEST = "skillpack.json"

_LOGGER = logging.getLogger(__name__)


def _digest(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()[:16]


def _skill_files(skill_path: Path) -> list[tuple[str, Path]]:
    """Skill 目录内应入包的文件（SKILL.md + scripts/references/assets 递归）。"""
    files: list[tuple[str, Path]] = [("SKILL.md", skill_path / "SKILL.md")]
    for sub in skill_script.SKILL_SUBDIRS:
        d = skill_path / sub
        if not d.is_dir():
            continue
        for p in sorted(d.rglob("*")):
            if p.is_file() and "__pycache__" not in p.parts:
                files.append((p.relative_to(skill_path).as_posix(), p))
    return files


def build_manifest(root: Path | str) -> dict:
    """按 Skill 目录实际内容生成 skillpack 清单（逐文件摘要）。

    L6：用 :func:`skill_paths.iter_skill_dirs` 递归发现，兼容
    ``<root>/SAxx/<skill>/`` 分组布局与扁平布局；打包内路径统一为
    ``<skill-name>/...``（与源布局无关，解包后即扁平结构）。
    """
    base = Path(root)
    skills: list[dict] = []
    for child in skill_paths.iter_skill_dirs(base):
        data = (child / "SKILL.md").read_bytes()
        fm = skill_contract.parse_frontmatter(data.decode("utf-8"))
        skills.append(
            {
                "name": child.name,
                "version": str(fm.get("version") or "unknown"),
                "content_sha256": _digest(data),
                "requires": fm.get("requires") or {},
                "files": [
                    {"path": rel, "sha256": _digest(path.read_bytes())}
                    for rel, path in _skill_files(child)
                ],
            }
        )
    return {"format": SKILLPACK_FORMAT, "skills": skills}


def pack(root: Path | str, dest: Path | str) -> dict:
    """打包 Skill 根目录为 zip（skillpack.json + 每个 Skill 的整目录文件）。"""
    base = Path(root)
    manifest = build_manifest(base)
    sources = {p.name: p for p in skill_paths.iter_skill_dirs(base)}
    payload = json.dumps(manifest, ensure_ascii=False, sort_keys=True, indent=2).encode("utf-8")
    out = Path(dest)
    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED) as z:
        z.writestr(SKILLPACK_MANIFEST, payload)
        for item in manifest["skills"]:
            source = sources[item["name"]]
            for entry in item["files"]:
                z.writestr(f"{item['name']}/{entry['path']}", (source / entry["path"]).read_bytes())
    return {
        "format": SKILLPACK_FORMAT,
        "path": str(out),
        "skills": len(manifest["skills"]),
        "files": sum(len(item["files"]) for item in manifest["skills"]),
        "manifest_sha256": _digest(payload),
    }


def verify_pack(pack_path: Path | str) -> dict:
    """校验 skillpack：清单存在、逐文件摘要、无未声明文件、契约可解析。"""
    issues: list[str] = []
    result: dict = {"path": str(pack_path), "format": None, "skills": 0, "ok": False, "issues": issues}
    try:
        with zipfile.ZipFile(pack_path) as z:
            names = set(z.namelist())
            if SKILLPACK_MANIFEST not in names:
                issues.append(f"缺少 {SKILLPACK_MANIFEST}")
                return result
            manifest = json.loads(z.read(SKILLPACK_MANIFEST).decode("utf-8"))
            result["format"] = manifest.get("format")
            if manifest.get("format") != SKILLPACK_FORMAT:
                issues.append(f"格式不匹配：{manifest.get('format')} != {SKILLPACK_FORMAT}")
            entries = manifest.get("skills") or []
            result["skills"] = len(entries)
            if not entries:
                issues.append("skillpack 不含任何 Skill")
            declared: set[str] = {SKILLPACK_MANIFEST}
            for entry in entries:
                name = entry.get("name") or ""
                md_name = f"{name}/SKILL.md"
                files = entry.get("files") or [{"path": "SKILL.md", "sha256": entry.get("content_sha256")}]
                for f in files:
                    arcname = f"{name}/{f.get('path')}"
                    declared.add(arcname)
                    if arcname not in names:
                        issues.append(f"{name}: 包内缺少 {f.get('path')}")
                        continue
                    digest = _digest(z.read(arcname))
                    if digest != f.get("sha256"):
                        issues.append(f"{name}: {f.get('path')} 内容摘要与 skillpack.json 不一致（{digest}）")
                if md_name not in names:
                    issues.append(f"{name}: 包内缺少 SKILL.md")
                    continue
                fm = skill_contract.parse_frontmatter(z.read(md_name).decode("utf-8"))
                if not fm:
                    issues.append(f"{name}: frontmatter 缺失或不可解析")
                    continue
                for problem in skill_contract.validate_skill(name, fm):
                    issues.append(f"{name}: {problem}")
                for rel in skill_script.declared_scripts(fm):
                    if f"{name}/{rel}" not in names:
                        issues.append(f"{name}: requires.scripts 声明的脚本不在包内：{rel}")
            for arcname in sorted(names - declared):
                issues.append(f"包内含未声明文件：{arcname}")
    except Exception as e:  # noqa: BLE001
        issues.append(f"skillpack 读取失败：{e}")
        return result
    result["ok"] = not issues
    return result


def validate_host_mount(root: Path | str | None = None) -> dict:
    """校验挂载点是否满足本宿主注册表（14 项 Skill 全部在场且契约可解析）。"""
    base = Path(root) if root is not None else skill_paths.skills_root()
    missing: list[str] = []
    problems: list[dict] = []
    for s in SKILLS:
        md = skill_paths.skill_md_in(base, s["name"])
        if not md.is_file():
            missing.append(s["name"])
            continue
        fm = skill_contract.parse_frontmatter(md.read_text(encoding="utf-8"))
        if not fm:
            problems.append({"skill": s["name"], "issues": ["frontmatter 缺失或不可解析"]})
            continue
        issues = skill_contract.validate_skill(s["name"], fm, base)
        if issues:
            problems.append({"skill": s["name"], "issues": issues})
    return {
        "root": str(base),
        "total": len(SKILLS),
        "missing": missing,
        "problems": problems,
        "ok": not missing and not problems,
    }


def _emit_json(payload: dict) -> None:
    """CLI 输出契约：JSON 结果经 stdout 日志处理器输出。"""
    if not _LOGGER.handlers:
        handler = logging.StreamHandler(sys.stdout)
        handler.setFormatter(logging.Formatter("%(message)s"))
        _LOGGER.addHandler(handler)
        _LOGGER.setLevel(logging.INFO)
        _LOGGER.propagate = False
    _LOGGER.info("%s", json.dumps(payload, ensure_ascii=False, indent=2))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="pba_backend.skillpack", description="Skill 包打包/校验")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_build = sub.add_parser("build", help="打包 Skill 根目录")
    p_build.add_argument("--root", default=str(skill_paths.skills_root()))
    p_build.add_argument("--out", required=True)

    p_verify = sub.add_parser("verify", help="校验 skillpack")
    p_verify.add_argument("--pack", required=True)

    p_mount = sub.add_parser("mount", help="校验宿主挂载点")
    p_mount.add_argument("--root", default=None)

    args = parser.parse_args(argv)
    if args.cmd == "build":
        out = pack(args.root, args.out)
    elif args.cmd == "verify":
        out = verify_pack(args.pack)
    else:
        out = validate_host_mount(args.root)
    _emit_json(out)
    return 0 if out.get("ok", True) else 1


if __name__ == "__main__":
    sys.exit(main())
