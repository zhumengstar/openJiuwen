# -*- coding: utf-8 -*-
"""Skill 契约自描述与机器校验（L2 解耦）。

历史问题：SKILL.md 的"允许工具和权限"是自由文本，引用了大量从未注册的工具名
（如 ``read_client_profile``/``transition_alert``）与漂移的引擎版本
（``liquidity-1`` vs 引擎 ``liquidity-2``）——宿主无法判断一份外部 Skill
是否能在本进程执行。

本模块把契约变成机器可读段并校验：

```yaml
requires:
  tools:
    - client_profile
  engines:
    - name: liquidity
      version: liquidity-2
```

`tools` 是**逻辑工具名**，由宿主 provider 注册表解析（见 agent/tool_catalog.py）；
`engines` 的 name/version 必须与 ``engines/*.py`` 的 ``ENGINE_VERSION`` 常量一致。
Skill 因此不再绑定任何一个宿主项目的具体实现符号。
"""
from __future__ import annotations

from pathlib import Path

from . import skill_paths

REQUIRED_FIELDS = ("name", "description", "version", "owner")
FALLBACK_POLICY = (
    "SKILL.md 缺失/损坏时回退注册表描述并显式标记，不热替换已冻结 Run 的 Skill 版本（REQ-0083）"
)


def parse_frontmatter(text: str) -> dict:
    """解析 SKILL.md YAML frontmatter（--- ... ---）；无 frontmatter 返回空 dict。"""
    import yaml

    if not text.startswith("---"):
        return {}
    parts = text.split("---", 2)
    if len(parts) < 3:
        return {}
    try:
        data = yaml.safe_load(parts[1])
        return data if isinstance(data, dict) else {}
    except Exception:  # noqa: BLE001
        return {}


def load_frontmatter(name: str) -> dict:
    """读取当前挂载点下某 Skill 的 frontmatter（缺失/损坏返回空 dict）。"""
    path = skill_paths.skill_md(name)
    if not path.is_file():
        return {}
    try:
        return parse_frontmatter(path.read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return {}


def engine_versions() -> dict[str, str]:
    """引擎名 → 版本真值（唯一来源：各引擎模块的 ENGINE_VERSION 常量）。"""
    from .engines.liquidity import ENGINE_VERSION as LIQUIDITY_VERSION
    from .engines.lookthrough import ENGINE_VERSION as LOOKTHROUGH_VERSION
    from .engines.saa import ENGINE_VERSION as SAA_VERSION
    from .engines.saa import MULTIPERIOD_VERSION
    from .engines.valuation import ENGINE_VERSION as VALUATION_VERSION

    return {
        "saa": SAA_VERSION,
        "saa_multiperiod": MULTIPERIOD_VERSION,
        "valuation": VALUATION_VERSION,
        "liquidity": LIQUIDITY_VERSION,
        "lookthrough": LOOKTHROUGH_VERSION,
    }


def tool_names() -> set[str]:
    """宿主可解析的逻辑工具名集合（Skill 的 requires.tools 必须落在其中）。

    R43/E（REQ-0011/0012/0083）：只认**真实 provider 注册表**，不再与静态
    ``TOOL_REGISTRY`` 取并集——否则注销 provider 后依赖校验仍假绿，校验与
    实际可执行性不同源（FEAT55/L3-TOOL-PROVIDER）。
    """
    from .agent import tools as _tools  # noqa: F401  触发内置 provider 注册
    from .agent.tool_catalog import provider_names

    return set(provider_names())


def validate_skill(name: str, fm: dict, root: Path | str | None = None) -> list[str]:
    """校验单个 Skill frontmatter；返回问题列表（空列表即通过）。

    传 ``root`` 时额外校验 ``requires.scripts`` 与磁盘内容一致（声明须存在）；
    ``root=None`` 只做结构校验（无磁盘可查，例如校验 zip 内的打包件）。
    """
    issues: list[str] = []
    for field in REQUIRED_FIELDS:
        if not fm.get(field):
            issues.append(f"frontmatter 缺少字段 {field}")
    if fm.get("name") and fm["name"] != name:
        issues.append(f"frontmatter name={fm['name']} 与注册表 {name} 不一致")

    requires = fm.get("requires")
    if not isinstance(requires, dict):
        issues.append("frontmatter 缺少 requires 段（Skill 契约不可机器校验）")
        return issues

    tools = requires.get("tools")
    if not isinstance(tools, list) or not tools:
        issues.append("requires.tools 缺失或为空（Skill 未声明所需工具）")
    else:
        known = tool_names()
        for t in tools:
            if t not in known:
                issues.append(f"requires.tools 引用未注册工具 {t}（宿主 provider 未解析）")

    versions = engine_versions()
    for entry in requires.get("engines") or []:
        if not isinstance(entry, dict) or not entry.get("name"):
            issues.append("requires.engines 条目缺少 name")
            continue
        engine_name = entry["name"]
        if engine_name not in versions:
            issues.append(f"requires.engines 引用未知引擎 {engine_name}")
            continue
        declared = entry.get("version")
        if declared and declared != versions[engine_name]:
            issues.append(
                f"requires.engines {engine_name} 版本漂移：SKILL.md={declared} 引擎={versions[engine_name]}"
            )

    if "scripts" in requires:
        issues.extend(_validate_scripts(name, requires.get("scripts"), root))
    return issues


def _validate_scripts(name: str, scripts: object, root: Path | str | None) -> list[str]:
    """``requires.scripts`` 结构校验（+ root 给定时与磁盘一致性校验）。"""
    from . import skill_script

    if not isinstance(scripts, list):
        return ["requires.scripts 必须是列表（相对 Skill 目录的 scripts/*.py 路径）"]
    issues: list[str] = []
    for rel in scripts:
        if not isinstance(rel, str):
            issues.append("requires.scripts 条目必须是字符串路径")
            continue
        issues.extend(
            skill_script.validate_script_declaration(name, rel, root, check_exists=root is not None)
        )
    return issues


def verify_all(root: Path | str, skills: list[dict]) -> dict:
    """全量校验指定 Skill 根目录；返回体字段与 /api/skills/verify 既有契约一致。"""
    problems: list[dict] = []
    verified = 0
    for s in skills:
        path = skill_paths.skill_md_in(root, s["name"])
        entry: dict = {"skill": s["name"], "ok": True, "issues": []}
        if not path.is_file():
            entry["ok"] = False
            entry["issues"].append("SKILL.md 文件缺失（回退：使用注册表描述，不阻断运行）")
            problems.append(entry)
            continue
        try:
            fm = parse_frontmatter(path.read_text(encoding="utf-8"))
        except Exception as e:  # noqa: BLE001
            entry["ok"] = False
            entry["issues"].append(f"SKILL.md 读取失败：{e}")
            problems.append(entry)
            continue
        if not fm:
            entry["ok"] = False
            entry["issues"].append("frontmatter 缺失或不可解析")
            problems.append(entry)
            continue
        issues = validate_skill(s["name"], fm, root)
        entry["issues"].extend(issues)
        if issues:
            entry["ok"] = False
            problems.append(entry)
        else:
            verified += 1
    return {
        "total": len(skills),
        "verified": verified,
        "all_ok": verified == len(skills),
        "problems": problems,
        "fallback_policy": FALLBACK_POLICY,
    }
