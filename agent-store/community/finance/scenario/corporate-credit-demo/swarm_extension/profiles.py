"""JiuwenSwarm 契约的 Profile 装配入口（声明式）。

真实的 JiuwenSwarm 运行时通过 pyproject 的
``[project.entry-points."jiuwenswarm.extension_search_paths"]`` 发现本扩展并热加载本文件。
本仓库不分发 JiuwenSwarm 源码，仅提供契约对齐的 ``resolve_profile(profile)``，
供运行时装配三类角色；本地可运行的同类协同逻辑见 ``agent/swarm.py``。

各 Profile 的完整 system prompt 存放于 ``prompt/<profile>.md``，本模块在装配时
按需读取并作为 ``base_prompt`` 注入；文件缺失时回退到内置短文案，保证装配不中断。
"""

import os

PROFILES = ("direct", "room_participant", "room_host")

_PROMPT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "prompt")

# 文件缺失时的兜底文案（与 prompt/<profile>.md 内容一致的精简版）
_ROLE_PROMPTS = {
    "direct": "对公信贷直聊：解析客户自然语言意图，执行进件、尽调、风控、财务、放款查询与操作。",
    "room_participant": "讨论室参与者：代表本职岗位（进件/尽调/风控/财务/放款/审计）汇报结论并回复主持人问询。",
    "room_host": "讨论室主持人（元调度智能体）：拆解授信任务、调度参与智能体、汇聚决策并输出审批结论。",
}


def _read_prompt(profile):
    """读取 ``prompt/<profile>.md`` 作为 base_prompt，缺失时回退内置文案。

    首个 ``# `` 一级标题行仅作文件名标注，装配时予以剔除，保留正文。
    """
    path = os.path.join(_PROMPT_DIR, f"{profile}.md")
    if not os.path.isfile(path):
        return _ROLE_PROMPTS[profile]
    with open(path, encoding="utf-8") as fh:
        lines = fh.read().splitlines()
    body = [line for line in lines if not line.startswith("# ")]
    return "\n".join(body).strip()


def resolve_profile(profile):
    """解析并返回指定角色的 Profile 配置。"""
    if profile not in PROFILES:
        raise ValueError(f"不支持的 profile：{profile}（仅支持 {'/'.join(PROFILES)}）")
    return {
        "provider_id": "corporate-credit",
        "profile": profile,
        "base_prompt": _read_prompt(profile),
    }