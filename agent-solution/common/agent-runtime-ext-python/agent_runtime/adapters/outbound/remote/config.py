# coding: utf-8

"""远端 Agent 配置模型（FEAT-004 §2：远端端点由静态配置声明、类型化绑定）。

runtime 不自动扫描网络发现；远端端点必须显式配置。metadata 转发受控（白名单，不默认全透传，
FEAT-004 §5 Metadata 转发 MUST）。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional

from agent_runtime.ports.outbound_security import TlsSettings

#: 远端调用的默认超时，秒。对齐存量（§6.3）：存量的长执行下游调用可达数百秒，取上游的 300 或更小
#: 的值会把它们提前判超时，那是交付结果的改变。端点声明的字段默认值与协调器「目录里有该智能体但
#: 配置里没有对应端点」时的兜底共用这一个常量。沿革见台账 NAR-0354。
DEFAULT_REMOTE_TIMEOUT_S = 1800.0


@dataclass(frozen=True)
class RemoteEndpoint:
    """单个远端 A2A Agent 端点声明。agent_id 为本地目录键 + sticky 标识。"""

    agent_id: str
    url: str
    # 取值理由见模块常量 `DEFAULT_REMOTE_TIMEOUT_S`。
    timeout_s: float = DEFAULT_REMOTE_TIMEOUT_S
    # 受控 metadata 转发白名单（入站→出站远程调用只转发这些键；空=不转发，不默认全透传）。
    forward_metadata_keys: tuple[str, ...] = ()
    #: **端点级目标 TLS/mTLS**（Feat-Func-043b §6.3）：装配时从配置层端点复制。
    #: 端口层数据类，空即不启用、行为与引入前一致；取值检查在同步装配阶段。
    tls: Optional[TlsSettings] = None


@dataclass(frozen=True)
class RemoteAgentConfig:
    """远端 Agent 编排配置（FEAT-004）。endpoints 空=不启用远程编排。"""

    endpoints: tuple[RemoteEndpoint, ...] = field(default_factory=tuple)

    #: 多跳事件投射的总开关（FEAT-027，详设 §6.2）。**默认开启**——特性做出来就是要
    #: 生效的，关是例外不是常态。它存在的理由是绞杀者迁移：`agentEvent` 是新增对外面，
    #: 某个客户端若对未知 metadata 键处理不当，须能在不回滚整个版本的前提下关掉它。
    #:
    #: **关掉它不影响业务调用**——投射是可观测面，不是执行路径。这与「agentName 配置
    #: 缺失」不同：后者权威要求在成员解析阶段拒绝（`CL-73a637c85d35`），前者只是不投事件。
    agent_event_enabled: bool = True

    #: 失败终态是否向远端传播取消（详设 §8.5）。默认开启：取消信号与超时两条路径都向远端传播取消，
    #: 非超时的异常不传播会让远端 Task 留成孤儿、持续占用下游预算。开关的存在是绞杀者迁移的要求：
    #: 这是一条新增的出站动作（多发一次 CancelTask），远端处理不当时须能不回滚版本就关掉；关掉后
    #: 失败终态不向远端发取消，取消信号与超时两条路径不受影响。对标未实现这条（其
    #: `RemoteInvocationCoordinatorState.failBatch` 只做本地清理），本条补的是我方自身的不对称。
    #:
    #: None 表示宿主未显式指定，生效值为开（`cancel_propagation_enabled`）：装配根据此分辨「没写」
    #: 与「显式写了开」，前者取配置段 `a2a.remote_invocation.cancel_on_failure`，后者以宿主为准，
    #: 显式写开不会被配置段的「关」静默盖掉。沿革见台账 NAR-0355。
    cancel_on_failure: bool | None = None

    @property
    def cancel_propagation_enabled(self) -> bool:
        """取消传播开关的生效值：只有显式配成 False 才关，未指定（None）按默认开。"""
        return self.cancel_on_failure is not False

    def endpoint(self, agent_id: str) -> RemoteEndpoint | None:
        for ep in self.endpoints:
            if ep.agent_id == agent_id:
                return ep
        return None
