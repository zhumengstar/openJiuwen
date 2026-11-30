# coding: utf-8
"""经SDK注册点保留JSON-RPC错误data，不复制请求、响应或SSE实现（FEAT-004）。

Python SDK 1.0的未知码和0.3兼容传输会在构造异常时丢掉data；Java
JSONRPCUtils.processError对已知与未知码都保留details。只补这个信息损失，
异常类别、原文和协议处理仍由SDK决定。普通请求是否拼data由RemoteAgentClient决定，
流内错误保持远端原文。SDK版本升级时，真实wire回灌测试验证此覆写接缝仍被调用。
"""
from __future__ import annotations

from typing import Any

import httpx
from a2a.client.client import ClientConfig
from a2a.client.client_factory import ClientFactory
from a2a.client.errors import A2AClientError
from a2a.client.transports.base import ClientTransport
from a2a.client.transports.jsonrpc import JsonRpcTransport
from a2a.compat.v0_3.jsonrpc_transport import CompatJsonRpcTransport
from a2a.compat.v0_3.versions import is_legacy_version
from a2a.types.a2a_pb2 import AgentCard
from a2a.utils.constants import PROTOCOL_VERSION_CURRENT, TransportProtocol
from a2a.utils.errors import A2AError
from typing_extensions import override


class ResultDataJsonRpcTransport(JsonRpcTransport):
    """1.0传输：具名异常与未知码客户端异常都保留wire data。"""

    @override
    def _create_jsonrpc_error(self, error_dict: dict[str, Any]) -> Exception:
        error = super()._create_jsonrpc_error(error_dict)
        if isinstance(error, A2AError):
            error.data = error_dict.get("data")
        return error


class ResultDataCompatJsonRpcTransport(CompatJsonRpcTransport):
    """0.3兼容传输：沿用SDK原异常类型与原文，只补回data。"""

    @override
    def _create_jsonrpc_error(self, error_dict: dict[str, Any]) -> A2AClientError:
        error = super()._create_jsonrpc_error(error_dict)
        error.data = error_dict.get("data")
        return error


def register_result_data_transport(factory: ClientFactory, httpx_client: httpx.AsyncClient) -> None:
    """注册JSON-RPC生产器；复用SDK接口选择，不改变其它协议、连接所有权或版本协商。"""

    def _produce(card: AgentCard, url: str, _config: ClientConfig) -> ClientTransport:
        # 与SDK默认生产器调用同一选择函数，避免自行重写最高版本/同URL的选择规则。
        # 已在004b登记私有接缝；这里明确依赖，不以动态属性访问隐藏它。
        interface = ClientFactory._find_best_interface(  # pylint: disable=protected-access
            list(card.supported_interfaces), protocol_bindings=[TransportProtocol.JSONRPC], url=url,
        )
        version = interface.protocol_version if interface else PROTOCOL_VERSION_CURRENT
        if is_legacy_version(version):
            return ResultDataCompatJsonRpcTransport(httpx_client, card, url)
        return ResultDataJsonRpcTransport(httpx_client, card, url)

    factory.register(TransportProtocol.JSONRPC, _produce)


__all__ = ["register_result_data_transport"]
