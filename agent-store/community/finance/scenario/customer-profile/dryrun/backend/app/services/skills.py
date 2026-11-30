"""标准 Agent Skills 与运行治理。

`.agents/skills/<name>/SKILL.md` 使用 Agent Skills 开放格式；发现/激活/权限过滤、
版本/hash、启停/缓存失效及审计可验证。规范文件存在不等于运行生效；allowed-tools 不自动授运行权限。

规范依据（Agent Skills 开放规范，agentskills.io）：
- frontmatter 标准字段白名单：`name`/`description`/`license`/`compatibility`/
  `metadata`/`allowed-tools`；仓库 Skill 只使用标准字段，未知字段记 issue
  （运行时可忽略未知字段，但本仓库目录按标准字段治理）。
- `name`：小写字母/数字/连字符，1-64 字符，且与目录名一致。
- `description`：非空，不超过 1024 字符。
- `metadata`：自由 YAML map；Skill 版本放 `metadata.version`。
- `allowed-tools`：空格或逗号分隔字符串，或 YAML list。

打包与可移植（r-skills 批）：
- Skill 是自包含目录：`SKILL.md` + 可选 `scripts/`（可执行脚本）+
  `references/`（按需读取的长文档）+ `assets/`（模板/样例）。
- 脚本必须放在**本 Skill 目录内**，SKILL.md 用相对路径引用（`scripts/x.py`）；
  引用项目其它位置（如仓库根 `scripts/`）、`../` 逃逸或文件缺失都记 issue
  并阻止运行激活——保证整个 Skill 目录可独立复制到别处运行。
- 发现根：项目 `.agents/skills` 为主根；可用环境变量 `CDP_SKILLS_DIRS`
  （`os.pathsep` 分隔）追加外部/个人技能目录，实现"Skill 独立于本项目存在"。
  同名 Skill 以先出现的根为准（项目根优先）。

渐进加载（progressive disclosure）：
- 运行时用 OpenJiuwen 原生 `SkillUseRail`（skill_mode="all"）：系统提示只放
  技能目录（name+description），完整 `SKILL.md` 由模型按需调用 `skill_tool`
  读取，`references/*` 再按需二次读取——正文不预注入上下文。
- 本模块只负责发现/校验/激活摘要（`active_skills_for_run` 返回元数据，
  `active_skill_prompts` 仅供没有 skill_tool 的单 ReActAgent 回退路径）。
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass, field
from pathlib import Path

import yaml

from app.config import PROJECT_ROOT
from app.core.ids import short_hash

SKILLS_DIR = PROJECT_ROOT / ".agents" / "skills"
# r-skills：追加外部技能目录（os.pathsep 分隔），用于"Skill 独立于本项目存在"。
EXTRA_SKILLS_ENV = "CDP_SKILLS_DIRS"
DISABLED_MARKER = ".disabled"
SPEC_FIELDS = frozenset({"name", "description", "license", "compatibility", "metadata", "allowed-tools"})
# 小写字母/数字/连字符，
# 1-64 字符，禁止首尾连字符与连续连字符（"foo-"、"foo--bar" 不合规）。
NAME_PATTERN = re.compile(r"^(?!.*--)[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?$")
MAX_DESCRIPTION_LENGTH = 1024
# 自包含资源引用（SKILL.md 正文中的相对路径）：scripts/ references/ assets/
ASSET_REF_PATTERN = re.compile(r"((?:scripts|references|assets)/[A-Za-z0-9_.\-/]*[A-Za-z0-9_])")
ASSET_ISSUE_PREFIXES = ("asset_outside_skill:", "missing_asset:", "path_escape:")


@dataclass
class SkillInfo:
    name: str
    description: str
    version: str
    path: str
    content_hash: str
    allowed_tools: tuple[str, ...]
    enabled: bool
    directory_matches: bool
    issues: tuple[str, ...]
    metadata: dict = field(default_factory=dict)
    scripts: tuple[str, ...] = ()
    portable: bool = True


def _parse_frontmatter(text: str) -> dict:
    """解析 YAML frontmatter；非法 YAML 返回空 dict（由 issues 呈现，不抛异常）。"""
    if not text.startswith("---"):
        return {}
    end = text.find("\n---", 3)
    if end == -1:
        return {}
    try:
        data = yaml.safe_load(text[3:end])
    except yaml.YAMLError:
        return {}
    return data if isinstance(data, dict) else {}


def _parse_allowed_tools(raw: object) -> tuple[str, ...]:
    """allowed-tools 规范形态：YAML list / 空格分隔 / 逗号分隔。"""
    if isinstance(raw, (list, tuple)):
        return tuple(str(t).strip() for t in raw if str(t).strip())
    if isinstance(raw, str):
        return tuple(t for t in (seg.strip() for seg in re.split(r"[,\s]+", raw)) if t)
    return ()


def _body_after_frontmatter(text: str) -> str:
    """返回 SKILL.md frontmatter 之后的正文（无 frontmatter 时返回全文）。"""
    if text.startswith("---"):
        end = text.find("\n---", 3)
        if end != -1:
            return text[end + 4:].strip()
    return text.strip()


def skill_roots() -> list[Path]:
    """技能发现根：项目 `.agents/skills` 优先，其后追加 `CDP_SKILLS_DIRS` 外部目录。"""
    roots = [Path(SKILLS_DIR)]
    raw = os.environ.get(EXTRA_SKILLS_ENV, "")
    for part in raw.split(os.pathsep):
        part = part.strip()
        if not part:
            continue
        candidate = Path(part).expanduser()
        if candidate not in roots:
            roots.append(candidate)
    return roots


def _bundled_scripts(skill_dir: Path) -> tuple[str, ...]:
    """Skill 目录内自带的脚本清单（相对路径，正斜杠）。"""
    scripts_dir = skill_dir / "scripts"
    if not scripts_dir.is_dir():
        return ()
    return tuple(
        sorted(
            str(p.relative_to(skill_dir)).replace("\\", "/")
            for p in scripts_dir.rglob("*")
            if p.is_file() and "__pycache__" not in p.parts
        )
    )


def _asset_issues(skill_dir: Path, body: str) -> list[str]:
    """自包含校验：正文引用的 scripts/references/assets 必须在 Skill 目录内存在。

    引用项目其它位置（如仓库根 `scripts/`）或 `../` 逃逸会导致 Skill 无法独立
    复制使用，记 issue 并阻止运行激活。
    """
    issues: list[str] = []
    for ref in sorted(set(ASSET_REF_PATTERN.findall(body))):
        if ".." in Path(ref).parts:
            issues.append(f"path_escape:{ref}")
            continue
        if (skill_dir / ref).exists():
            continue
        if (Path(PROJECT_ROOT) / ref).exists():
            issues.append(f"asset_outside_skill:{ref}")
        else:
            issues.append(f"missing_asset:{ref}")
    return issues


def discover_skills() -> list[SkillInfo]:
    skills: list[SkillInfo] = []
    seen: set[str] = set()
    for root in skill_roots():
        if not root.exists():
            continue
        for child in sorted(root.iterdir()):
            if not child.is_dir() or child.name in seen:
                continue
            skill_file = child / "SKILL.md"
            if not skill_file.exists():
                continue
            seen.add(child.name)
            text = skill_file.read_text(encoding="utf-8")
            meta = _parse_frontmatter(text)
            issues: list[str] = []
            name = str(meta.get("name") or "")
            if name != child.name:
                issues.append("name_directory_mismatch")
            if not NAME_PATTERN.match(name):
                issues.append("name_invalid_format")
            description = str(meta.get("description") or "")
            if not description:
                issues.append("missing_description")
            if len(description) > MAX_DESCRIPTION_LENGTH:
                issues.append("description_too_long")
            unknown = sorted(set(meta) - SPEC_FIELDS)
            if unknown:
                issues.append("unknown_field:" + ",".join(unknown))
            raw_metadata = meta.get("metadata")
            metadata = raw_metadata if isinstance(raw_metadata, dict) else {}
            allowed = _parse_allowed_tools(meta.get("allowed-tools"))
            body = _body_after_frontmatter(text)
            issues.extend(_asset_issues(child, body))
            skills.append(
                SkillInfo(
                    name=name or child.name,
                    description=description,
                    version=str(metadata.get("version") or "0.0.0"),
                    path=str(skill_file),
                    content_hash=short_hash(text),
                    allowed_tools=allowed,
                    enabled=not (child / DISABLED_MARKER).exists(),
                    directory_matches=name == child.name,
                    metadata=dict(metadata),
                    scripts=_bundled_scripts(child),
                    portable=not any(issue.startswith(ASSET_ISSUE_PREFIXES) for issue in issues),
                    issues=tuple(issues),
                )
            )
    return skills


def filter_skills_for_principal(skills: list[SkillInfo], *, allowed_names: set[str] | None = None) -> list[SkillInfo]:
    """权限过滤：只返回启用、合规且在允许集合内的 Skill（allowlist 不可被 Skill 自扩权）。

    带 issues（命名非法、描述
    缺失、目录不一致等）的 Skill 不得进入运行激活——规范文件存在不等于
    运行生效，不合规同样不生效。
    """
    out = []
    for skill in skills:
        if not skill.enabled:
            continue
        if skill.issues:
            continue
        if allowed_names is not None and skill.name not in allowed_names:
            continue
        out.append(skill)
    return out


def skills_summary() -> dict:
    skills = discover_skills()
    return {
        "root": str(SKILLS_DIR),
        "roots": [str(r) for r in skill_roots()],
        "loading_mode": "progressive",
        "count": len(skills),
        "items": [
            {
                "name": s.name,
                "description": s.description,
                "version": s.version,
                "hash": s.content_hash,
                "allowed_tools": list(s.allowed_tools),
                "scripts": list(s.scripts),
                "portable": s.portable,
                "loaded_by": "skill_tool",
                "enabled": s.enabled,
                "spec_compliant": not s.issues,
                "issues": list(s.issues),
            }
            for s in skills
        ],
        "note": (
            "规范文件存在不等于运行生效；allowed-tools 不自动授运行权限；"
            "scripts/references/assets 必须位于 Skill 目录内（相对路径），"
            "可用 CDP_SKILLS_DIRS 追加外部技能目录；"
            "DeepAgent 主链按需通过 skill_tool 读取 SKILL.md（渐进加载）"
        ),
    }


def active_skills_for_run(tool_names: list[str]) -> list[dict]:
    """运行激活摘要（**渐进加载**）：只返回元数据，不预注入 SKILL.md 正文。

    DeepAgent 主链由 OpenJiuwen `SkillUseRail`（skill_mode="all"）把技能目录
    （名称+描述）注入系统提示，模型需要时调用 `skill_tool` 读取完整
    `SKILL.md`（或 `references/*`）——正文不进初始上下文。
    本函数返回的摘要用于接口回显与审计对证，`loaded_by` 标明正文加载方式。
    """
    return [
        {
            "name": skill.name,
            "description": skill.description,
            "version": skill.version,
            "hash": skill.content_hash,
            "allowed_tools": list(skill.allowed_tools),
            "loaded_by": "skill_tool",
            "injected": True,
        }
        for skill in _active_skills(tool_names)
    ]


def active_skill_prompts(tool_names: list[str]) -> list[dict]:
    """回退路径（单 ReActAgent，无 SkillUseRail）用的正文注入摘要。

    该路径没有 `skill_tool`，只能把约束正文随本轮输入注入；与 DeepAgent 的
    渐进加载区分开，不假装回退路径也具备按需加载能力。
    """
    out: list[dict] = []
    for skill in _active_skills(tool_names):
        out.append(
            {
                "name": skill.name,
                "description": skill.description,
                "version": skill.version,
                "hash": skill.content_hash,
                "allowed_tools": list(skill.allowed_tools),
                # 回退路径同样不得字符级截断正文——完整正文交给
                # 运行时按整包预算取舍（超出预算整包省略并显式声明）。
                "prompt": _skill_body(skill),
                "loaded_by": "inline_prompt",
                "injected": True,
            }
        )
    return out


def _active_skills(tool_names: list[str]) -> list[SkillInfo]:
    """激活门禁：启用 + 规范合规 + allowed-tools 与本次工具目录有交集。"""
    catalog = set(tool_names)
    active: list[SkillInfo] = []
    for skill in filter_skills_for_principal(discover_skills()):
        if not skill.allowed_tools:
            continue  # 未声明 allowed-tools 的 Skill 不自动激活
        if not (set(skill.allowed_tools) & catalog):
            continue  # 与本次运行工具无交集：不注入
        active.append(skill)
    return active


def active_skill_names_for(tool_names: list[str]) -> list[str]:
    """某个 agent 自己的技能名集合（按它自己的工具目录过滤，不是全库）。

    agent 挂技能必须"按需"：主 agent 不持业务工具 → 空集（不挂技能库）；
    领域专家只挂与自身工具 `allowed-tools` 有交集的技能。调用方用返回的名单
    作为 `SkillUseRail(enabled_skills=...)`，技能根仍是技能库目录——即"按目录
    挂载 + 按需启用"，不会把整套技能塞给每个 agent。
    """
    return sorted(skill.name for skill in _active_skills(list(tool_names)))


def active_skill_roots() -> list[Path]:
    """挂在运行时的技能库根目录（仅含至少一个合规 Skill 的根；去重保序）。"""
    roots: list[Path] = []
    for skill in filter_skills_for_principal(discover_skills()):
        root = Path(skill.path).parent.parent
        if root not in roots:
            roots.append(root)
    return roots


def active_skill_names() -> set[str]:
    """当前可激活（启用+合规+权限过滤后）的 Skill 名称集合。"""
    return {skill.name for skill in filter_skills_for_principal(discover_skills())}


def _skill_body(skill: SkillInfo) -> str:
    """读取 SKILL.md frontmatter 之后的正文；读失败返回空串（不阻断运行）。"""
    try:
        text = Path(skill.path).read_text(encoding="utf-8")
    except Exception:
        return ""
    return _body_after_frontmatter(text)
