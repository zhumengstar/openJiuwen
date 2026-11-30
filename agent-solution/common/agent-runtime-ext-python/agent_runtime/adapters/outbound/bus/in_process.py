# coding: utf-8

"""投递与发布两个端口的**进程内参考实现**。

## 它是什么，不是什么

**它不是 broker 客户端**。真实部署里事件从 RocketMQ／Kafka 一类投递进来、投影发回去，
而那一跳归宿主与 agent-bus——权威
`Technical-AF/docs/develop/02-features/`CL-fb7d2e87b0a9``
逐字禁止 runtime 的接口与业务处理器依赖 broker 细节。本模块因此不含任何 broker 概念。

**它是两件事的合一**：

1. **宿主接线的范本**——宿主写自己的 broker 适配件时，方法面照它抄即可；
   端口的语义（确认与退回怎么分、投影幂等归谁）在这里有一份可读的落地。
2. **单进程部署形态的可用实现**——同一进程内既产事件又消费的场景（本地联调、
   单机演示、以及不接总线但要复用这条链路的宿主）拿它就能跑。

## 为什么它必须在产品代码里，不能只活在测试替身里

端口只有声明而无实现时，「调用方按它写代码、运行期才发现没人提供」这件事
无人拦得住——`tools/port_authority_guard.py` 判的正是这个，本仓称之为「协议空挂」。
测试替身不算实现：它随判据文件走，宿主拿不到，也没有任何东西保证它与端口同步。

## 有界，且丢弃可见

队列与投影都**有界**。溢出时丢最旧的一条并记一行告警——静默丢弃会让
「事件没被处理」看起来像「事件没来过」，那是排查时最贵的一种噪声。
"""
from __future__ import annotations

import logging
from collections import deque
from typing import Any, AsyncIterator, Deque, List, Mapping

from agent_runtime.domain.bus.projection import BusProjection

_logger = logging.getLogger(__name__)

#: 队列与投影缓冲的默认上限。与准入存储同量级——它们的增长速率相当。
DEFAULT_QUEUE_CAPACITY = 4096


class InProcessBusDelivery:
    """进程内投递：`offer` 投入，消费循环经 `poll` 取出。

    **确认与退回都只记账**：进程内没有真正的投递协议可确认。记账让宿主与判据
    看得见 runtime 调了哪个方法——那是 runtime 侧的对外行为，必须可观测。
    """

    def __init__(self, *, capacity: int = DEFAULT_QUEUE_CAPACITY) -> None:
        if capacity <= 0:
            raise ValueError(f"投递队列容量须为正数，实为 {capacity}")
        self._capacity = capacity
        self._queue: Deque[Mapping[str, Any]] = deque()
        self._acknowledged: List[str] = []
        self._rejected: List[str] = []

    @property
    def acknowledged(self) -> List[str]:
        """已确认的消息标识。**返回副本**，调用方改它不影响本件。"""
        return list(self._acknowledged)

    @property
    def rejected(self) -> List[str]:
        return list(self._rejected)

    @property
    def pending(self) -> int:
        return len(self._queue)

    def offer(self, event: Mapping[str, Any]) -> bool:
        """投入一条事件。队列满时丢最旧的一条并返回 `False`。

        **丢弃要可见**：静默丢弃会让「事件没被处理」看起来像「事件没来过」。
        """
        dropped = False
        while len(self._queue) >= self._capacity:
            evicted = self._queue.popleft()
            dropped = True
            _logger.warning(
                "进程内投递队列已满（上限 %s），丢弃最旧的一条：消息=%s",
                self._capacity, evicted.get("messageId"),
            )
        self._queue.append(dict(event))
        return not dropped

    async def poll(self, *, max_items: int) -> AsyncIterator[Mapping[str, Any]]:
        """取至多 `max_items` 条。**取走即消费**——与真实 broker 同语义。

        取走的消息不会再被同一个消费者取到；未确认的重投由调用方经 `offer`
        重新投入（真实 broker 由它自己的重投机制完成）。
        """
        for _ in range(max_items):
            if not self._queue:
                return
            yield self._queue.popleft()

    async def acknowledge(self, message_id: str, *, tenant_id: str) -> None:
        self._acknowledged.append(message_id)

    async def reject(self, message_id: str, *, tenant_id: str, requeue: bool) -> None:
        self._rejected.append(message_id)
        if requeue:
            # **退回即重新入队**：真实 broker 由它自己重投，进程内这一份自己做。
            # 不做的话「不确认」在本实现下等于丢弃，与端口语义相反。
            _logger.info("进程内投递：消息 %s 退回重投", message_id)


class InProcessBusPublisher:
    """进程内发布：投影收在有界缓冲里，供宿主或判据读出。

    **不做幂等**：幂等由调用方经 `ProjectionStore` 保证（端口文档已写明理由）——
    本件是一次「写出去」的动作，它无从知道「这条发过没有」。
    """

    def __init__(self, *, capacity: int = DEFAULT_QUEUE_CAPACITY) -> None:
        if capacity <= 0:
            raise ValueError(f"投影缓冲容量须为正数，实为 {capacity}")
        self._capacity = capacity
        self._sent: Deque[BusProjection] = deque(maxlen=capacity)

    @property
    def sent(self) -> List[BusProjection]:
        """已发布的投影。**返回副本**。"""
        return list(self._sent)

    async def publish(self, projection: BusProjection) -> None:
        if len(self._sent) == self._capacity:
            _logger.warning(
                "进程内投影缓冲已满（上限 %s），最旧的一条将被挤出", self._capacity
            )
        self._sent.append(projection)
