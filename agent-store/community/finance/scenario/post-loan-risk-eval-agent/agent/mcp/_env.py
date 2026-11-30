"""
环境变量加载工具
================
按以下优先级加载 .env 文件中的环境变量：
1. 仓库根目录下的 .env
2. 当前工作目录下的 .env

说明：
- 不依赖 python-dotenv，使用标准库实现，保持项目轻量。
- 仅当对应变量未在系统环境中设置时才写入，避免覆盖用户显式配置。
- 注释行、空行会被忽略；值两端空白会被去除。
"""

from __future__ import annotations

import os
from pathlib import Path


def _find_env_file() -> Path | None:
    """查找 .env 文件：优先仓库根目录，其次当前工作目录。"""
    candidates = [
        Path(__file__).resolve().parent.parent / ".env",
        Path.cwd() / ".env",
    ]
    for p in candidates:
        if p.exists():
            return p
    return None


def load_dotenv(path: str | Path | None = None) -> None:
    """加载 .env 文件到当前进程环境变量。已存在的系统变量不会被覆盖。"""
    env_path = Path(path) if path else _find_env_file()
    if not env_path or not env_path.exists():
        return

    with open(env_path, encoding="utf-8") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line or line.startswith(("#", ";")):
                continue
            if "=" not in line:
                continue
            key, _, value = line.partition("=")
            key = key.strip()
            value = value.strip().strip("'\"\n\r\t")
            if key and key not in os.environ:
                os.environ[key] = value


# 导入时自动加载一次，方便 MCP 模块直接使用 os.environ 获取配置
load_dotenv()
