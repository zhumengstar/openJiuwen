"""JiuwenSwarm Expert Harness Package 装配入口。

真实的 JiuwenSwarm Agent Runtime 通过 ``load_harness_config()`` 热加载本扩展，
把 Tools / Skills / Rails 注入到 ``direct / room_participant / room_host``
三类 Profile，并执行最小权限隔离。本仓库不分发 JiuwenSwarm 源码，此入口仅
返回契约对齐的装配结果供运行时参考；本地演示的同等护栏见 ``agent/`` 包。

契约引自 JiuwenSwarm 架构文档：Expert Harness Package 由
``manifest.json + package.py + profiles.py + swarm_extension/ + harness/`` 组成，
经 ``[project.entry-points."jiuwenswarm.extension_search_paths"]`` 被发现。

本包另将 ``prompt/`` 下的 Profile system prompt 与 ``skills/`` 下的六个信贷
专业能力封装为可装配的 registry，供 Runtime 按 Profile 注入。
"""

import os

from .harness import PROFILE_TOOLS, RAILS, ROOM_COMMANDS
from .profiles import PROFILES, resolve_profile

_SKILLS_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "skills")


def _parse_frontmatter(text):
    """极简 frontmatter 解析：提取 name / description / tools 三键，返回 (meta, body)。"""
    if not text.startswith("---"):
        return {}, text.strip()
    parts = text.split("---", 2)
    if len(parts) < 3:
        return {}, text.strip()
    fm, body = parts[1], parts[2]
    meta = {}
    tools = []
    key = None
    for raw in fm.splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("- "):
            if key == "tools":
                tools.append(line[2:].strip())
            continue
        if ":" in line:
            key, _, value = line.partition(":")
            key = key.strip()
            value = value.strip()
            if value:
                meta[key] = value
    meta["tools"] = tools
    return meta, body.strip()


def load_skills():
    """读取 ``skills/`` 目录，返回按 skill 名称索引的注册表。

    Returns:
        dict: ``{skill_name: {name, description, tools, prompt}}``。
    """
    skills = {}
    if not os.path.isdir(_SKILLS_DIR):
        return skills
    for fname in sorted(os.listdir(_SKILLS_DIR)):
        if not fname.endswith(".md"):
            continue
        with open(os.path.join(_SKILLS_DIR, fname), encoding="utf-8") as fh:
            text = fh.read()
        meta, body = _parse_frontmatter(text)
        name = meta.get("name") or fname[:-3]
        skills[name] = {
            "name": name,
            "description": meta.get("description", ""),
            "tools": meta.get("tools", []),
            "prompt": body,
        }
    return skills


def load_harness_config():
    """返回 JiuwenSwarm 装配所需的完整 harness 配置。

    Returns:
        dict: 包含 artifact_type、provider_id、三类 Profile（base_prompt +
        工具白名单 + 写权限）、受控 Room Command、安全护栏 Rails、Skills 注册表
        与 Prompt 映射。
    """
    profiles = {
        profile: {
            **resolve_profile(profile),
            "tools": PROFILE_TOOLS[profile]["tools"],
            "write_allowed": PROFILE_TOOLS[profile]["write_allowed"],
        }
        for profile in PROFILES
    }
    return {
        "artifact_type": "jiuwenswarm.agent_profile_extension",
        "provider_id": "corporate-credit",
        "profiles": profiles,
        "prompts": {profile: profiles[profile]["base_prompt"] for profile in PROFILES},
        "skills": load_skills(),
        "room_commands": list(ROOM_COMMANDS),
        "rails": RAILS,
    }