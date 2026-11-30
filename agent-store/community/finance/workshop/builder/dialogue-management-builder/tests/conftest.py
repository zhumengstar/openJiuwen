"""提供样例数据目录定位；测试使用安装的包或显式配置的源码路径。"""

from __future__ import annotations

from pathlib import Path

SAMPLE_DIR = Path(__file__).resolve().parents[1] / "data" / "sample"
