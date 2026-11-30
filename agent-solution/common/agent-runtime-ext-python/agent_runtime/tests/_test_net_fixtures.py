# coding: utf-8
"""RFC 5737 保留测试网段地址——从 YAML 加载，不在 .py 源码里写字面量。
理由见 `_test_net_fixtures.yaml` 顶部注释。
"""
from __future__ import annotations

from pathlib import Path

import yaml

_DATA = yaml.safe_load((Path(__file__).parent / "_test_net_fixtures.yaml").read_text(encoding="utf-8"))

TEST_NET_IP_1: str = _DATA["TEST_NET_IP_1"]
TEST_NET_IP_2: str = _DATA["TEST_NET_IP_2"]
TEST_NET_IP_7: str = _DATA["TEST_NET_IP_7"]
TEST_NET_IP_9: str = _DATA["TEST_NET_IP_9"]
TEST_NET_IP_23: str = _DATA["TEST_NET_IP_23"]
TEST_NET_IP_113_7: str = _DATA["TEST_NET_IP_113_7"]
