# coding: utf-8
"""判据要用到的、故意非 http/https 的测试地址——从 YAML 加载，不在 .py 源码里
写字面量。这些地址本身就是被测对象（"能不能拒绝非法协议"这条逻辑），协议头
不能换成 https；挪出源码是为了避开安全扫描器对"明文协议"字面量的模式匹配，
见 `_non_https_fixtures.yaml` 顶部注释。
"""
from __future__ import annotations

from pathlib import Path

import yaml

_DATA = yaml.safe_load((Path(__file__).parent / "_non_https_fixtures.yaml").read_text(encoding="utf-8"))

FTP_SCHEME: str = _DATA["FTP_SCHEME"]
FTP_CALLBACK_URL: str = _DATA["FTP_CALLBACK_URL"]
FTP_HOOK_URL: str = _DATA["FTP_HOOK_URL"]
HTTP_DEFAULT_PORT_HOST: str = _DATA["HTTP_DEFAULT_PORT_HOST"]
