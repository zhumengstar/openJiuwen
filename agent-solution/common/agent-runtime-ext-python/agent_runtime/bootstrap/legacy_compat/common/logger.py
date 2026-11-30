# coding: utf-8
"""存量 `common.logger` 的兼容外观。零逻辑。"""
from __future__ import annotations

from agent_runtime.application.legacy_routing.redaction import (
    SENSITIVE_KEYS as _SENSITIVE_KEYS,
)
from agent_runtime.application.legacy_routing.redaction import mask_sensitive_fields

#: 存量保留的私有别名，历史调用方按它取用。
_mask_sensitive_fields = mask_sensitive_fields

__all__ = ["_SENSITIVE_KEYS", "_mask_sensitive_fields", "mask_sensitive_fields"]
