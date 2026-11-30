# -*- coding: utf-8 -*-
"""Skill 目录规范与捆绑脚本受控执行（L5）。

对齐 Anthropic Agent Skills 目录约定：一个 Skill 就是一个目录，

```
<skills-root>/<skill-name>/
    SKILL.md          # 必需：name/description/version/owner + requires 契约
    scripts/          # 可选：可执行脚本（本宿主只放行 .py）
    references/       # 可选：参考文档（按需读取，不执行）
    assets/           # 可选：模板/素材
```

``requires.scripts`` 显式声明"本 Skill 需要执行哪些脚本"，路径相对 Skill 目录且
必须以 ``scripts/`` 开头。声明是执行白名单：未声明的脚本一律拒绝执行。

安全边界（R38/W9 之后重新开放的受控执行面）：
- 路径：绝对路径、``..`` 段、解析后逃出 ``scripts/`` 的路径全部拒绝；
- 解释器：只允许 ``.py``，用 ``sys.executable -I -B`` 隔离启动（忽略环境变量与
  用户 site，不写字节码）；
- 环境：只透传最小环境变量白名单，不继承宿主凭据；
- 时限：默认 10s，上限 30s，超时即杀进程并显式返回 timeout；
- 输出：stdout/stderr 各自截断到 ``MAX_OUTPUT_CHARS``，并置 truncated；
- 审计：每次尝试（含被拒绝的）都留痕，便于事后追责。
"""
from __future__ import annotations

import logging
import os
import subprocess
import sys
import time
from pathlib import Path

from . import skill_paths

logger = logging.getLogger(__name__)

SKILL_SUBDIRS = ("scripts", "references", "assets")
SCRIPT_PREFIX = "scripts/"
DEFAULT_TIMEOUT_SECONDS = 10.0
MAX_TIMEOUT_SECONDS = 30.0
MAX_OUTPUT_CHARS = 8000

# 透传给子进程的环境变量（宿主凭据/业务配置一律不外泄）
_ENV_ALLOWLIST = (
    "PATH",
    "SYSTEMROOT",
    "SYSTEMDRIVE",
    "WINDIR",
    "COMSPEC",
    "TEMP",
    "TMP",
    "TMPDIR",
    "LANG",
    "LC_ALL",
)
_AUDIT_LIMIT = 200
_AUDIT: list[dict] = []


class SkillScriptError(Exception):
    """脚本声明/路径/白名单校验失败（拒绝执行）。"""


def _resolve_root() -> Path:
    """当前生效的 Skill 根目录（测试可 monkeypatch 以隔离挂载点）。"""
    return skill_paths.skills_root()


def _skill_dir(name: str, root: Path | str | None = None) -> Path:
    """Skill 目录（L6：走 :func:`skill_paths.skill_dir` 递归定位，兼容分组布局）。"""
    base = Path(root) if root is not None else _resolve_root()
    return skill_paths.skill_dir(name, base)


def list_assets(name: str, root: Path | str | None = None) -> dict[str, list[str]]:
    """枚举 Skill 目录下的捆绑资产（相对 Skill 目录的 posix 路径，已排序）。"""
    base = _skill_dir(name, root)
    out: dict[str, list[str]] = {}
    for sub in SKILL_SUBDIRS:
        d = base / sub
        found: list[str] = []
        if d.is_dir():
            for p in sorted(d.rglob("*")):
                if p.is_file() and "__pycache__" not in p.parts:
                    found.append(p.relative_to(base).as_posix())
        out[sub] = found
    return out


def declared_scripts(fm: dict) -> list[str]:
    """从 frontmatter 取 requires.scripts 声明（非字符串条目忽略）。"""
    requires = fm.get("requires")
    if not isinstance(requires, dict):
        return []
    raw = requires.get("scripts")
    if not isinstance(raw, list):
        return []
    return [item for item in raw if isinstance(item, str)]


def validate_script_declaration(
    name: str,
    rel: str,
    root: Path | str | None = None,
    *,
    check_exists: bool = True,
) -> list[str]:
    """校验一条 requires.scripts 声明；返回问题列表（空即通过）。

    ``check_exists=False`` 用于校验打包件（无法访问磁盘，由调用方检查包内条目）。
    """
    issues: list[str] = []
    if not rel.startswith(SCRIPT_PREFIX):
        issues.append(f"requires.scripts 路径必须以 {SCRIPT_PREFIX} 开头：{rel}")
        return issues
    if Path(rel).is_absolute() or ".." in Path(rel).parts:
        issues.append(f"requires.scripts 路径越界：{rel}")
        return issues
    if not rel.endswith(".py"):
        issues.append(f"requires.scripts 仅支持 .py 脚本：{rel}")
        return issues
    base = _skill_dir(name, root)
    scripts_dir = (base / "scripts").resolve()
    try:
        target = (base / rel).resolve()
    except OSError:
        issues.append(f"requires.scripts 路径不可解析：{rel}")
        return issues
    if not target.is_relative_to(scripts_dir):
        issues.append(f"requires.scripts 路径越界：{rel}")
        return issues
    if check_exists and not target.is_file():
        issues.append(f"requires.scripts 声明的脚本不存在：{rel}")
    return issues


def resolve_script(name: str, rel: str, root: Path | str | None = None) -> Path:
    """解析并放行一个已声明脚本；任何不合规都抛 SkillScriptError。"""
    issues = validate_script_declaration(name, rel, root)
    if issues:
        raise SkillScriptError("；".join(issues))
    base = _skill_dir(name, root)
    fm = {}
    md = base / "SKILL.md"
    if md.is_file():
        from . import skill_contract

        fm = skill_contract.parse_frontmatter(md.read_text(encoding="utf-8"))
    if rel not in declared_scripts(fm):
        raise SkillScriptError(f"{rel} 未在 SKILL.md 的 requires.scripts 中声明（未声明的脚本不可执行）")
    return (base / rel).resolve()


def _audit(entry: dict) -> None:
    _AUDIT.append(entry)
    if len(_AUDIT) > _AUDIT_LIMIT:
        del _AUDIT[: len(_AUDIT) - _AUDIT_LIMIT]
    logger.info(
        "skill-script skill=%s script=%s ok=%s exit=%s timeout=%s rejected=%s",
        entry.get("skill"),
        entry.get("script"),
        entry.get("ok"),
        entry.get("exit_code"),
        entry.get("timeout"),
        entry.get("rejected"),
    )


def audit_log(limit: int = 50) -> list[dict]:
    """最近的脚本执行/拒绝审计记录（时间正序）。"""
    return list(_AUDIT[-limit:])


def clear_audit_log() -> None:
    _AUDIT.clear()


def _truncate(text: str) -> tuple[str, bool]:
    if len(text) <= MAX_OUTPUT_CHARS:
        return text, False
    return text[:MAX_OUTPUT_CHARS], True


def run_script(
    name: str,
    script: str,
    *,
    args: list[str] | None = None,
    timeout_seconds: float | None = None,
    root: Path | str | None = None,
) -> dict:
    """在受限执行器内运行一个已声明脚本；返回执行结果 dict。"""
    started = time.monotonic()
    argv_args = [str(a) for a in (args or [])]
    try:
        path = resolve_script(name, script, root)
    except SkillScriptError as exc:
        _audit(
            {
                "skill": name,
                "script": script,
                "ok": False,
                "exit_code": None,
                "timeout": False,
                "rejected": str(exc),
                "duration_ms": round((time.monotonic() - started) * 1000, 1),
            }
        )
        raise

    if timeout_seconds is None:
        timeout = DEFAULT_TIMEOUT_SECONDS
    else:
        timeout = min(max(float(timeout_seconds), 0.1), MAX_TIMEOUT_SECONDS)

    env = {k: os.environ[k] for k in _ENV_ALLOWLIST if k in os.environ}
    env["PYTHONIOENCODING"] = "utf-8"
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    argv = [sys.executable, "-I", "-B", str(path), *argv_args]

    result = {
        "skill": name,
        "script": script,
        "ok": False,
        "exit_code": None,
        "timeout": False,
        "truncated": False,
        "stdout": "",
        "stderr": "",
        "duration_ms": 0.0,
    }
    try:
        proc = subprocess.run(
            argv,
            cwd=str(path.parent),
            capture_output=True,
            timeout=timeout,
            env=env,
            check=False,
        )
    except subprocess.TimeoutExpired:
        result["timeout"] = True
        result["stderr"] = f"脚本执行超时（>{timeout:g}s），已终止"
    else:
        out, out_cut = _truncate(proc.stdout.decode("utf-8", errors="replace"))
        err, err_cut = _truncate(proc.stderr.decode("utf-8", errors="replace"))
        result.update(
            {
                "ok": proc.returncode == 0,
                "exit_code": proc.returncode,
                "stdout": out,
                "stderr": err,
                "truncated": out_cut or err_cut,
            }
        )
    result["duration_ms"] = round((time.monotonic() - started) * 1000, 1)
    _audit(dict(result, rejected=None))
    return result
