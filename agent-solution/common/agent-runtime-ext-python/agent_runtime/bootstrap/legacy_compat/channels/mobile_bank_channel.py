# coding: utf-8
"""存量 `channels.mobile_bank_channel` 的兼容外观。

**只补一个方法**：存量的通道有 `build_message`（产协议消息），
我方通道产的是领域请求——协议类型不进领域层，那是既定边界。
故此处把投射件接上，其余方法逐字转发。
"""
from __future__ import annotations

from typing import Any

from agent_runtime.adapters.inbound.a2a.rest_message import build_send_message_request
from agent_runtime.adapters.inbound.rest.mobile_bank import (
    MobileBankChannel as _MobileBankChannel,
)


class MobileBankChannel(_MobileBankChannel):
    """我方通道 + 存量的消息构造出口。"""

    @staticmethod
    def build_message(parsed: Any) -> Any:
        """由解析结果构造发送消息请求。转调投射件，本方法不含构造逻辑。"""
        return build_send_message_request(parsed)


__all__ = ["MobileBankChannel"]
