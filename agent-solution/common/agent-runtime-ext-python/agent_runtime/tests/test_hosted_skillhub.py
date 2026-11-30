"""托管运行器绑定点透传判据（§4.6.4；用例 T80）。

被技能中心代理包了一层的处理器不是 `AgentCoreHandler` 的子类，装配按能力探测
`bind_hosted_runner` 绑定点——`SkillHubProxyHandler` 的注入口透传名单必须含它，
否则开了技能中心的部署静默装不上托管运行器。
"""

from __future__ import annotations

from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.handler import SkillHubProxyHandler


class _CoreLike:
    """模拟 `AgentCoreHandler`：具备托管运行器绑定点。"""

    agent_id = "core-x"
    priority = 0

    def __init__(self) -> None:
        self.bound = None

    def bind_hosted_runner(self, runner) -> None:
        self.bound = runner

    @staticmethod
    def is_healthy() -> bool:
        return True


def _coordinator():
    return SkillHubCoordinator.__new__(SkillHubCoordinator)


def test_t80_bind_point_forwarded_to_inner():
    inner = _CoreLike()
    proxy = SkillHubProxyHandler(inner=inner, coordinator=_coordinator())
    assert callable(getattr(proxy, "bind_hosted_runner", None))
    runner = object()
    proxy.bind_hosted_runner(runner)
    # 绑定点被透传到被包装对象（内层真正绑定），而非代理层吞掉。
    assert inner.bound is runner


def test_t80_no_bind_point_stays_absent():
    """内层没有绑定时，代理层也不暴露（不因名单而凭空出现）。"""

    class _NoBind:
        agent_id = "core-y"

        @staticmethod
        def is_healthy() -> bool:
            return True

    inner = _NoBind()
    proxy = SkillHubProxyHandler(inner=inner, coordinator=_coordinator())
    assert getattr(proxy, "bind_hosted_runner", None) is None


def test_t80_non_listed_name_still_absent():
    """名单外的名字照常不存在（透传只按名单）；名单内的名字在。"""
    inner = _CoreLike()
    proxy = SkillHubProxyHandler(inner=inner, coordinator=_coordinator())
    assert not hasattr(proxy, "something_not_forwarded")
    assert hasattr(proxy, "bind_hosted_runner")
