# coding: utf-8

"""执行环境送达开关的装配入口（Feat-DFX-002b 任务对象工厂篇 §3.1、§6.2）。

## 它补的是哪一段

配置段 `openjiuwen.service.agentcore.request-context.enabled`（`RuntimeConfig.agentcore`）
只是数据类；处理器的注入口 `set_request_context` 只是一次赋值。本模块是中间「读配置 → 注入
处理器」这一节：配置段与装配点必须成对存在，否则照文档写的配置不生效（同
`bootstrap/concurrency_wiring.py`；上游 Java 侧的对应物是 Spring 的属性注入）。

## 两个边界

- **按名字探测、不导入处理器具体类**：依赖只由外向内，本模块只依赖配置数据类。
  处理器没有该入口而开关已开时**记 WARNING 并继续**——不静默、也不把服务打死
  （沿 `create_a2a_app` 里 `set_trajectory` 注入点的既有做法）。
- **开关为假时不调用注入口**：处理器保持自己的缺省（假）。这样「整段没写」与「写了
  `enabled: false`」对处理器是同一件事，与上游的「缺省关」一致。

技能中心代理包装的处理器经注入口透传名单把调用转给内层处理器（`adapters/outbound/
skillhub/handler.py` 的 `_FORWARDED_INJECTION_POINTS`）；本模块不依赖它。
沿革见台账 NAR-0549。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

_logger = logging.getLogger(__name__)

#: 本模块消费的配置路径（去掉根、用点在属性路径）。装配期报错与告警文案里引用它，
#: 使「照文档写却读不到」这类问题能一眼对回配置表。
CONFIG_PATH = "agentcore.request_context.enabled"


def request_context_enabled(config: Optional[Any]) -> bool:
    """从整份运行时配置读出开关；`config` 为空或缺段时为假（缺省关闭）。"""
    agentcore = getattr(config, "agentcore", None)
    request_context = getattr(agentcore, "request_context", None)
    return bool(getattr(request_context, "enabled", False))


def inject_request_context(handler: Any, config: Optional[Any] = None) -> bool:
    """按配置把执行环境送达开关注入处理器；返回「是否真的注入了」。

    返回假有两种情形：开关为假（什么都没做），或开关为真而处理器没有 `set_request_context`
    入口（记 WARNING，身份不送达）。两者对调用方都是「配置要求关闭」或「这一处送不到」，
    都不抛异常——装配失败会让一个只是想打开会话内容的部署整个起不来。
    """
    if not request_context_enabled(config):
        return False
    setter = getattr(handler, "set_request_context", None)
    if callable(setter):
        setter(True)
        return True
    _logger.warning(
        "身份送达开关已打开（%s），但处理器 %s 无 set_request_context 入口——"
        "会话里不会有请求身份与请求快照",
        CONFIG_PATH,
        type(handler).__name__,
    )
    return False
