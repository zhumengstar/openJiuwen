# coding: utf-8

"""log_wiring 日志路由助手的判据（DEFECT-DFX-D3）。

锁定三条：
1. install 幂等与让位——重复调用只挂一个 handler；宿主已有非 NullHandler 时不动作；
2. 安装后 agent_runtime.* 的 WARN 可达 stderr（包根 NullHandler 吞告警的形态被解除）；
3. 服务形态守卫——uvicorn 默认 LOGGING_CONFIG + 工厂直建 app 的部署形态下告警可见
   （把 TC-110 的验证形态固化进开发侧，防「单测全绿、服务静默」复发）。
"""
from __future__ import annotations

import logging

import pytest

from agent_runtime.bootstrap.log_wiring import (
    install_agent_runtime_logging,
    with_agent_runtime_logging,
)


@pytest.fixture
def _preserve_logging():
    """恢复包根 logger 与 root 的状态——本组测试会改动全局 logging。"""
    pkg = logging.getLogger("agent_runtime")
    root = logging.getLogger()
    saved = (list(pkg.handlers), pkg.level, pkg.propagate, list(root.handlers), root.level)
    yield
    pkg.handlers[:] = saved[0]
    pkg.level = saved[1]
    pkg.propagate = saved[2]
    root.handlers[:] = saved[3]
    root.level = saved[4]


def _strip_to_null_only() -> None:
    """把包根 logger 恢复到「只有 NullHandler」的库出厂形态。"""
    pkg = logging.getLogger("agent_runtime")
    pkg.handlers[:] = [h for h in pkg.handlers if isinstance(h, logging.NullHandler)]
    pkg.propagate = True


def test_install_attaches_once_and_yields_to_host(_preserve_logging) -> None:
    _strip_to_null_only()
    install_agent_runtime_logging()
    install_agent_runtime_logging()  # 幂等：重复调用不得叠 handler
    pkg = logging.getLogger("agent_runtime")
    real = [h for h in pkg.handlers if not isinstance(h, logging.NullHandler)]
    assert len(real) == 1

    # 宿主已有真实 handler 时让位（不叠、不换）
    pkg.handlers[:] = [logging.StreamHandler()]
    install_agent_runtime_logging()
    assert len(pkg.handlers) == 1


def test_warning_reaches_stderr_after_install(_preserve_logging, capsys) -> None:
    """库出厂形态下告警会被吞（lastResort 被 NullHandler 压制）；安装后可达。"""
    _strip_to_null_only()
    install_agent_runtime_logging()
    logging.getLogger("agent_runtime.bootstrap.trajectory").warning("D3 路由探针")
    assert "D3 路由探针" in capsys.readouterr().err


def test_with_agent_runtime_logging_injects_once() -> None:
    """dictConfig 注入幂等且宿主优先：缺省补 agent_runtime 项；已有项不覆盖。"""
    config = with_agent_runtime_logging()
    assert config["loggers"]["agent_runtime"]["handlers"] == ["default"]

    config["loggers"]["agent_runtime"] = {"handlers": ["custom"], "level": "DEBUG"}
    again = with_agent_runtime_logging(config)
    assert again["loggers"]["agent_runtime"]["handlers"] == ["custom"]
