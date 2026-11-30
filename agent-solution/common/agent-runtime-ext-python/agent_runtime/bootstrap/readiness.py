# coding: utf-8

"""就绪状态（Feat-Func-000b §4.2.1 的状态转换表，对标同名的就绪判定件）。

## 它回答两个不同的问题

| 读方法 | 探针类型 | 答「否」时平台该做什么 |
|---|---|---|
| 进程是否可用 | 存活探测 | 重启本副本 |
| 智能体是否已装载 | 就绪探测 | 把本副本摘出负载均衡，但不重启 |

**混用会造成两种事故**：把就绪当存活，一次装载失败会引发无休止的重启；
把存活当就绪，未装载完成的副本会提前接到流量。

## 两个读方法都是组合判定

- 进程可用 = 进程未下线 **且** 未进入关停
- 已装载 = 已标记装载 **且** 未进入关停

**关停中必须让两者同时转假**。只转其一会让存活探测与就绪探测给出矛盾结论——
平台一边认为该副本活着该给流量、一边认为它没就绪，行为取决于哪个探针先跑。

## 为什么关停是不可逆的

一旦进入关停就不再回到可用：关停期间在途流正在排空，此时若有新流量进来，
它会落在一个马上要停的副本上。转换表里没有从关停回到可用的边，本实现也不提供。
"""
from __future__ import annotations

import threading


class RuntimeReadiness:
    """就绪状态的持有者。

    **线程安全**：存活与就绪探测由平台从外部并发调用，而标记动作发生在
    生命周期钩子里。二者不在同一个执行流上，故用锁而非仅靠事件循环的单线程性。
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._process_down = False
        self._shutting_down = False
        self._agent_loaded = False

    # ── 读 ────────────────────────────────────────────────────

    def is_process_up(self) -> bool:
        """进程是否可用。供存活探测使用。"""
        with self._lock:
            return not self._process_down and not self._shutting_down

    def is_agent_loaded(self) -> bool:
        """智能体是否已装载。供就绪探测使用。"""
        with self._lock:
            return self._agent_loaded and not self._shutting_down

    # ── 写 ────────────────────────────────────────────────────

    def mark_agent_loaded(self, loaded: bool = True) -> None:
        """标记装载状态。

        **关停期间不改变对外读数**：本方法只写内部标志，而读方法在关停中一律返回假。
        允许写入是为了让装载流程不必关心当前是否在关停——它的职责只是如实上报。
        """
        with self._lock:
            self._agent_loaded = loaded

    def mark_shutting_down(self) -> None:
        """进入关停。**两个读方法自此同时返回假。**

        幂等：重复调用不改变状态，也不抛出。关停信号可能由多条路径触发
        （信号处理、生命周期钩子、宿主主动调用），要求调用方去重是把复杂度推给了调用方。
        """
        with self._lock:
            self._shutting_down = True

    def mark_process_down(self) -> None:
        """标记进程已下线。关停完成后调用。

        幂等，理由同上。
        """
        with self._lock:
            self._process_down = True


class ReadinessView:
    """交给宿主的**只读**就绪视图。

    ## 为什么要这一层

    宿主义务 H-LIFE-1B 把责任分成两半：视图由 runtime 提供、探测端点由宿主自建。
    而把读写全集（`RuntimeReadiness`）直接交出去时，宿主同时拿到了
    `mark_agent_loaded` / `mark_shutting_down` / `mark_process_down`——

    **降级启动那条防线随之被绕开**：处理器装载失败、装载态被置假之后，
    宿主里任何一段代码都可以把它抹平成真，**而且不留任何痕迹**。
    那正是降级启动要防的事，却被防线自己交出去的对象破坏了。

    等于锁装好了、钥匙插在门上。

    ## 它转发什么、不转发什么

    只转发两个读方法。写方法一个都不暴露——**不是「不建议调用」，是调不到**：
    本类没有那些属性，宿主拿它去 `mark_*` 会直接 `AttributeError`，
    在开发期就撞出来，而不是在某次降级启动时静默生效。
    """

    __slots__ = ("_state",)

    def __init__(self, state: "RuntimeReadiness") -> None:
        self._state = state

    def is_process_up(self) -> bool:
        """进程还在不在（存活探测）。"""
        return self._state.is_process_up()

    def is_agent_loaded(self) -> bool:
        """Agent 装载完没有（就绪探测）。

        **降级启动时为假**：进程活着但接不了活，编排系统不该把流量打进来。
        """
        return self._state.is_agent_loaded()
