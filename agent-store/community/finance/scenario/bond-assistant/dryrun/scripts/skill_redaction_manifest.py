"""生成对外 Skill 的 shared_files 列表与 REDACTION.md。"""

from __future__ import annotations

import json
from pathlib import Path

TEMPLATE_ASSET_NAMES = (
    "empty-bccp.json",
    "empty-bccp.yaml",
    "empty-chat-grid.csv",
    "empty-chat-grid.xlsx",
    "empty-chat-template.md",
    "sample-bccp.json",
    "sample-bccp.yaml",
    "sample-chat-grid.csv",
    "sample-chat-grid.xlsx",
    "sample-chat-template.md",
)

SHARED_SCRIPTS = (
    "bootstrap_paths.py",
    "cli_log.py",
    "validate_bccp.py",
    "bccp_from_csv.py",
    "submit_parse.py",
    "parse_env.py",
)

SHARED_REFERENCES = (
    "system_prompt_v5.txt",
    "advertisement_prompt_v1.txt",
    "bond_examples.data",
    "input-schema-v1.json",
    "output-schema-v1.json",
    "chat-export-template.csv",
    "sample-bccp-minimal.json",
    "config.example.env",
    "shared-files.json",
)


def collect_shared_file_paths() -> list[str]:
    files = ["REDACTION.md", "SKILL.md", "README.md"]
    for name in TEMPLATE_ASSET_NAMES:
        files.append("assets/%s" % name)
    for name in SHARED_SCRIPTS:
        files.append("scripts/%s" % name)
    for name in SHARED_REFERENCES:
        files.append("references/%s" % name)
    return sorted(files)


def write_redaction_md(skill_root: Path, paths: list[str]) -> None:
    lines = [
        "# 脱敏说明（Redaction）",
        "",
        "本包为债券报价解析 Skill：含 BCCP 输入模板、契约 Schema、共用脚本与解析能力。",
        "样例语料均为虚构；勿写入真实客户数据或私有密钥。",
        "",
        "## shared_files",
        "",
    ]
    lines.extend("- `%s`" % p for p in paths)
    lines.extend(
        [
            "",
            "## 入口",
            "",
            "对外 Skill 说明见本目录 `SKILL.md`。",
            "",
        ]
    )
    (skill_root / "REDACTION.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def write_shared_files_json(refs_dir: Path, paths: list[str]) -> None:
    refs_dir.mkdir(parents=True, exist_ok=True)
    manifest = {
        "schema_version": "1.0",
        "description": "bond-quote-parse 公开文件清单：模板、契约、脚本与解析提示词文本。",
        "shared_files": paths,
    }
    (refs_dir / "shared-files.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
