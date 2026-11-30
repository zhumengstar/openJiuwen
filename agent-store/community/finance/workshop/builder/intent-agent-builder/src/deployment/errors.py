"""部署装配的失败分类与公共安全错误类型。

失败分类遵守 Runtime L1 部署语义：任一失败必须指向具体 Agent 与具体原因，
不得汇总成虚假的整体成功。所有错误消息经 ``ErrorDetail`` 校验，保证不含
凭据材料与服务端绝对路径（base 公共契约强制）。
"""

from __future__ import annotations

from enum import Enum

from finance_builder_base.contracts import ErrorDetail


class FailureReason(str, Enum):
    """启动检查失败分类（VER-002 的四类 + 装配自身的明确失败）。"""

    MISSING_CONFIG = "missing_config"
    INVALID_CONFIG = "invalid_config"
    PORT_CONFLICT = "port_conflict"
    DEPENDENCY_UNAVAILABLE = "dependency_unavailable"
    DIRECTORY_UNAVAILABLE = "directory_unavailable"
    NOT_IMPLEMENTED = "not_implemented"
    STARTUP_FAILED = "startup_failed"
    HEALTH_FAILED = "health_failed"


class DeploymentConfigError(ValueError):
    """统一部署配置加载/校验/脱敏扫描失败；消息公共安全。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


class SlotError(Exception):
    """单个槽位的装配/启动失败：指向具体 Agent 与具体原因。"""

    def __init__(self, slot: str, reason: FailureReason, detail: ErrorDetail) -> None:
        self.slot = slot
        self.reason = reason
        self.detail = detail
        super().__init__(f"slot '{slot}': {reason.value}: {detail.message}")

    def to_dict(self) -> dict[str, object]:
        """公共安全的结构化呈现（不含凭据与服务端绝对路径）。"""
        return {
            "slot": self.slot,
            "reason": self.reason.value,
            "code": self.detail.code,
            "message": self.detail.message,
            "field": self.detail.field,
        }


class SlotNotImplemented(SlotError):
    """槽位已配置但实现不存在（当前：Orchestrator）。

    绝不创建占位实现、绝不报告虚假 Ready；该错误在 Orchestrator Feature
    落地前是预期状态，不是缺陷。
    """

    def __init__(self, slot: str, detail: ErrorDetail) -> None:
        super().__init__(slot, FailureReason.NOT_IMPLEMENTED, detail)
