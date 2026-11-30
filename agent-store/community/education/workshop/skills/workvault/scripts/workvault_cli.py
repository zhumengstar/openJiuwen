#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""workvault_cli.py — workvault 的统一入口脚本（给 Agent 用）

让任何 Agent（含 EduSwarm 自建 Agent）通过「运行一个脚本」就能调用 workvault 的
全部能力（run / compile / query / lint / session / memory），
等价于在仓库根目录执行 `node cli.js <同样参数>`，但不需要关心当前目录在哪。

用法（子命令参数与 node cli.js 完全一致）:
    python scripts/workvault_cli.py memory search --query 咖啡
    python scripts/workvault_cli.py memory write --vault D:\\obs\\v --type preference --title 咖啡偏好 --description 喜欢燕麦奶
    python scripts/workvault_cli.py run --profile person --data data.json
    python scripts/workvault_cli.py doctor        # 自检：vault/LLM/构建状态，定位问题用（纯离线）
    python scripts/workvault_cli.py build        # 构建产物（npm install + npm run build:cli）
    python scripts/workvault_cli.py help

cli.js 的定位规则（按优先级）:
    1) 环境变量 WORKVAULT_CLI 指向的路径（skills/ 被复制到仓库外时用这个）
    2) 自动定位：本脚本所在目录上溯四级 = 仓库根（默认位置）
    3) 找不到时自动构建；仍失败 → 报错并给出修复方法

注意：开源仓库中不随附打包产物 cli.js（避免提交构建产物），也不含其 TypeScript
源码与构建脚本；因此 3) 的自动构建仅在补齐上游源码后可用，否则请用 WORKVAULT_CLI
指向自备的 cli.js。

环境变量透传: WORK_VAULT_VAULT / WORK_VAULT_API_KEY 等会原样传给 cli.js。
"""
from __future__ import annotations

import json
import logging
import os
import shutil
import subprocess
import sys
from pathlib import Path

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
_log = logging.getLogger(__name__)
if not _log.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_handler)
_log.setLevel(logging.INFO)
_log.propagate = False

_BUILD_TAIL = 30  # npm 输出太长时只显示最后 N 行


def _repo_root() -> Path | None:
    """定位 workvault 仓库根（含 package.json 的那一级）。"""
    here = Path(__file__).resolve()
    # skills/workvault/scripts/workvault_cli.py -> 仓库根
    for cand in (here.parents[3], here.parents[2], here.parents[1]):
        if (cand / "package.json").is_file():
            return cand
    return None


class _ExternalToolMissing(RuntimeError):
    """外部命令缺失（未安装 Node.js 或未加入 PATH）。"""


def _tool_path(name: str) -> str:
    """解析外部命令的绝对路径：既不用裸命令名，也不借助 shell。"""
    found = shutil.which(name)
    if found is None:
        raise _ExternalToolMissing(
            "找不到 %s，请安装 Node.js 18+ 并加入 PATH（或用 WORKVAULT_CLI 指定自备的 cli.js）" % name
        )
    return found


def _run_npm(root: Path, args: list[str]) -> subprocess.CompletedProcess:
    """执行 npm 子命令（绝对路径 + shell=False，参数以列表传入）。"""
    return subprocess.run(
        [_tool_path("npm"), *args], cwd=str(root), capture_output=True, text=True,
        encoding="utf-8", errors="replace",
    )


def _show(r: subprocess.CompletedProcess) -> str:
    out = ((r.stdout or "") + (r.stderr or "")).strip()
    lines = out.splitlines()
    if len(lines) > _BUILD_TAIL:
        return "...(省略 %d 行)...\n%s" % (len(lines) - _BUILD_TAIL, "\n".join(lines[-_BUILD_TAIL:]))
    return out


def _ensure_built(root: Path) -> bool:
    """确保 cli.js 产物存在（缺失时才构建，幂等）。"""
    if (root / "cli.js").is_file():
        return True
    try:
        if not (root / "node_modules").is_dir():
            _log.warning("[workvault] 首次使用：安装依赖 → npm install")
            r = _run_npm(root, ["install"])
            if r.returncode != 0:
                _log.error("[workvault] npm install 失败：\n%s", _show(r))
                return False
        _log.warning("[workvault] 构建 CLI 产物 → npm run build:cli")
        r = _run_npm(root, ["run", "build:cli"])
        if r.returncode != 0:
            _log.error("[workvault] npm run build:cli 失败：\n%s", _show(r))
            return False
    except _ExternalToolMissing as exc:
        _log.error("[workvault] %s", exc)
        return False
    return True


def _find_cli() -> Path | None:
    env = os.environ.get("WORKVAULT_CLI")
    if env:
        p = Path(env)
        if p.is_file():
            return p
        _log.warning("[workvault] 警告: WORKVAULT_CLI 指向的文件不存在（%s），继续自动定位", env)

    root = _repo_root()
    if root is not None:
        guess = root / "cli.js"
        if guess.is_file():
            return guess
        _log.warning("[workvault] 未找到 cli.js，自动构建中…")
        if _ensure_built(root) and guess.is_file():
            return guess

    _log.error(
        "\n✗ 无法获得可用的 cli.js。可能原因与修复：\n"
        "  1) 本仓库不随附打包产物 cli.js，且不含上游 TypeScript 源码与构建脚本\n"
        "     → 从上游获取完整源码与产物，或用环境变量 WORKVAULT_CLI 指向自备的 cli.js\n"
        "  2) 构建失败 → 查看上面的 npm 日志；仓库根手动执行: python scripts/workvault_cli.py build\n"
        "  3) skills/ 被复制到了仓库外 → 设置环境变量 WORKVAULT_CLI=D:\\workvault\\cli.js\n"
        "  4) 缺少 Node.js → 安装 Node.js 18+ 并加入 PATH\n"
    )
    return None


def _load_config() -> dict:
    """模拟 cli.js 的配置文件查找链：cwd → 仓库根 → 主目录（含 legacy 文件）。

    返回解析后的配置对象；找不到返回 {}。
    """
    candidates: list[Path] = []
    candidates.append(Path.cwd() / "workvault.config.json")
    root = _repo_root()
    if root is not None:
        candidates.append(root / "workvault.config.json")
    home = Path.home()
    candidates.append(home / ".workvault.json")
    candidates.append(home / ".work-obsidian.json")  # legacy 兼容
    for p in candidates:
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            _log.debug("[workvault] 跳过不可用的配置文件 %s: %s", p, exc)
            continue
        if isinstance(data, dict):
            return data
    return {}


def _doctor(argv: list[str]) -> int:
    """doctor：纯离线自检，回答「workvault 现在的状态是什么、能不能用」。

    供 Agent 在自己不确定（如不知道知识库在哪、命令报错）时先跑一遍，
    把输出当作事实依据，而不是反问用户。可选参数：--vault <目录>（临时指定）。
    """
    vault_override: str | None = None
    args = list(argv)
    for pos, item in enumerate(args):
        if item == "--vault" and pos + 1 < len(args):
            vault_override = args[pos + 1]

    lines: list[str] = ["[workvault doctor]"]

    # 1) 运行环境
    node = shutil.which("node")
    lines.append(f"node: {'可用' if node else '未找到（需要 Node.js 18+ 并加入 PATH）'}")
    root = _repo_root()
    lines.append(f"仓库根: {root if root is not None else '未定位（skills/ 可能被复制到了仓库外）'}")
    if root is not None:
        lines.append(f"cli.js: {'可用' if (root / 'cli.js').is_file() else '缺失（运行 build 构建）'}")

    # 2) 配置与 vault
    cfg = _load_config()
    cfg_vault = cfg.get("vault")
    api_key = (cfg.get("provider") or {}).get("apiKey") or os.environ.get("WORK_VAULT_API_KEY") or ""
    env_api_base = os.environ.get("WORK_VAULT_API_BASE")
    env_model = os.environ.get("WORK_VAULT_MODEL")
    env_vault = os.environ.get("WORK_VAULT_VAULT")
    default_vault = str(Path.cwd() / ".workvault")  # 默认工作区：当前目录下的 .workvault
    vault = vault_override or cfg_vault or env_vault or default_vault
    if cfg:
        lines.append(f"配置文件: 已找到（含 vault={'是' if cfg_vault else '否'}，含 LLM key={'是' if api_key else '否'}）")
    else:
        lines.append("配置文件: 未找到（可用 --vault 临时指定，或复制 workvault.config.example.json 为 workvault.config.json）")
    if env_vault and not cfg_vault and not vault_override:
        lines.append("提示: vault 来自 WORK_VAULT_VAULT 环境变量（CLI 现在也认它，优先级低于 --vault 参数）")
    if vault:
        is_default = vault == default_vault and not (vault_override or cfg_vault or env_vault)
        source = "（默认工作区：当前目录下的 .workvault，首次写入时自动创建）" if is_default else ""
        lines.append(f"vault: {vault}{source}")
        v = Path(vault)
        exists = v.is_dir()
        if exists:
            lines.append("vault 存在: 是")
            wiki_dir = v / str(cfg.get("wikiDir") or "wiki")
            wiki_pages = len(list(wiki_dir.rglob("*.md"))) if wiki_dir.is_dir() else 0
            mem_pages = sum(
                len(list((v / d).rglob("*.md"))) if (v / d).is_dir() else 0
                for d in ("memory", "journals", ".pending")
            )
            lines.append(f"wiki 页面数: {wiki_pages}")
            lines.append(f"memory 笔记数: {mem_pages}")
        else:
            lines.append("vault 存在: 否（首次写入时自动创建）" if is_default else "vault 存在: 否（目录不存在，请先创建）")
    else:
        lines.append("vault: 无可用位置（默认工作区 .workvault 的父目录不可用——请设置 WORK_VAULT_VAULT 或 WORKVAULT_CLI）")

    # 3) LLM
    if api_key:
        base_txt = env_api_base or "<未设 WORK_VAULT_API_BASE，默认 https://api.deepseek.com>"
        model_txt = env_model or "<未设 WORK_VAULT_MODEL，默认 deepseek-chat>"
        src = "（来自 config.provider）" if (cfg.get("provider") or {}).get("apiKey") else "（来自环境变量 WORK_VAULT_API_KEY）"
        llm = f"openai（apiKey 已配置{src}，apiBase={base_txt}，model={model_txt}）"
    else:
        llm = "echo（未配置 key，compile/query 将返回示例占位，run/lint/memory 离线不受影响；可设 WORK_VAULT_API_KEY/API_BASE/MODEL）"
    lines.append(f"LLM: {llm}")

    _log.info("%s", "\n".join(lines))
    return 0


def main() -> int:
    # 统一用 UTF-8 输出，避免中文在 GBK 控制台下乱码
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception as exc:  # 非 TTY（重定向到文件/被管道接管）时可能不支持 reconfigure
        _log.debug("stdout/stderr 重编码失败，保持原编码: %s", exc)

    args = sys.argv[1:]
    if not args or args[0] in ("-h", "--help", "help"):
        _log.info("%s", __doc__.strip())
        return 0

    if args[0] == "doctor":
        return _doctor(args[1:])

    if args[0] == "build":
        root = _repo_root()
        if root is None:
            _log.error("✗ 无法定位 workvault 仓库（skills/ 可能被复制到了仓库外）")
            return 2
        if _ensure_built(root):
            _log.info("✅ workvault 构建完成：%s", root / "cli.js")
            return 0
        return 1

    cli = _find_cli()
    if cli is None:
        return 2
    try:
        node = _tool_path("node")
    except _ExternalToolMissing as exc:
        _log.error("✗ %s", exc)
        return 2
    r = subprocess.run(
        [node, str(cli), *args], capture_output=True, text=True,
        encoding="utf-8", errors="replace",
    )

    out = (r.stdout or "") + (r.stderr or "")
    if out:
        _log.info("%s", out.rstrip("\n"))
    return r.returncode


if __name__ == "__main__":
    sys.exit(main())