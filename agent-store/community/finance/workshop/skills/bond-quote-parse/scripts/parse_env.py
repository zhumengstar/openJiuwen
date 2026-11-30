"""加载 LLM 配置。"""

import os


def load_env_file(path):
    if not os.path.isfile(path):
        return
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            os.environ.setdefault(k.strip(), v.strip())


def load_skill_parse_env():
    skill_root = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    ref = os.path.join(skill_root, "references")
    load_env_file(os.path.join(ref, "config.local.env"))
    load_env_file(os.path.join(ref, "config.example.env"))
    for candidate in (
        os.path.join(os.getcwd(), ".env"),
        os.path.join(skill_root, "..", "..", "..", "scenario", "bond-assistant", "agent", ".env"),
        os.path.join(skill_root, "..", "..", "..", "scenario", "bond-assistant", "dryrun", ".env"),
    ):
        load_env_file(os.path.abspath(candidate))
