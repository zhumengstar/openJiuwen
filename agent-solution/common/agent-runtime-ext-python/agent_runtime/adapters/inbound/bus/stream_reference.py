# coding: utf-8

"""流引用的签发、解析与过期清理。

## 它是什么

`streamRef` 是**不可读、可过期、受租户约束**的流订阅接续引用。权威
`Technical-AF/docs/develop/02-features/`CL-2db13433d001``
是 MUST：`streamRef`「不得暴露物理 endpoint，不携带 token」；
同文的 `CL-9715232f71f9`（术语表）定义它「是内部可解析引用，不是公开物理 endpoint」，
「调用方必须与 `taskId` 一起使用」。

## 三条落地要求，逐条有判据

1. **取值不编码任何端点**——纯随机，不含主机、端口、主题、分区，也不由任务标识派生。
   能从引用反推任务标识时，它就成了一个可猜的凭据。
2. **解析同时匹配租户与任务标识**。只校验引用存在，等于把它当令牌用。
3. **三种失败的对外结果逐字相同**：引用不存在、租户不符、任务标识不符。
   实现时很自然会写三个不同的错误消息，那对调试友好，但它把
   「这个引用存在，只是不属于你」这个事实泄露了出去。

## 它不是认证凭据

引用回答的是「哪一个 Task 的流」，不是「你是谁」。服务间认证另有其人。

## 存活期只限制新建连接

固定 60 分钟，**只限制「用这个引用新建 SSE 连接」的时间，不中断已经建立的连接**。
引用失效时允许重新发订阅事件获取新引用，**不重建 Task**。
"""
from __future__ import annotations

import secrets
import time
from dataclasses import dataclass
from typing import Callable, Dict, Optional

#: 存活期默认值（秒）。详设 §4.5 定为固定 60 分钟。
DEFAULT_TTL_S = 3600.0
#: 引用的字节数。32 字节 → 43 个 URL 安全字符，不可预测。
_ENTROPY_BYTES = 32


@dataclass(frozen=True)
class _Entry:
    tenant_id: str
    task_id: str
    expires_at: float


class StreamReferenceService:
    """请求级的引用映射。**进程内**——详设 §13 已登记它重启即失效。

    重启后已签发的引用全部失效，调用方重发订阅事件即可拿到新引用、**不重建 Task**。
    这一项是刻意取舍而非缺口：引用本就是短期的接续凭据。
    """

    def __init__(
        self,
        *,
        ttl_s: float = DEFAULT_TTL_S,
        now: Optional[Callable[[], float]] = None,
    ) -> None:
        if ttl_s <= 0:
            raise ValueError(f"流引用存活期须为正数，实为 {ttl_s}")
        self._ttl_s = ttl_s
        self._now = now or time.time
        self._entries: Dict[str, _Entry] = {}

    @property
    def size(self) -> int:
        """当前映射条数。判据据它验过期清理真的发生了。"""
        return len(self._entries)

    def issue(self, *, tenant_id: str, task_id: str) -> str:
        """签发一个引用。

        **顺带清理过期项**：不清的话临时映射只增不减——一个长期运行的进程会把
        每一次订阅的引用永久留着。清理放在签发这一步，是因为它是唯一必然发生、
        且频率与增长同步的时机。
        """
        self._sweep()
        ref = secrets.token_urlsafe(_ENTROPY_BYTES)
        self._entries[ref] = _Entry(
            tenant_id=tenant_id,
            task_id=task_id,
            expires_at=self._now() + self._ttl_s,
        )
        return ref

    def resolve(self, ref: str, *, tenant_id: str, task_id: str) -> bool:
        """能不能用这个引用订阅这个 Task。

        **返回布尔而不是记录**：调用方只需要「能不能」这一个判断。返回记录会让它
        有机会读引用的内部字段并据以分支——而那些字段是本服务的实现细节。

        **三种失败同一个返回值**：引用不存在、租户不符、任务标识不符。
        区分它们等于告诉调用方某个引用真实存在。
        """
        entry = self._entries.get(ref)
        if entry is None:
            return False
        if entry.expires_at <= self._now():
            # 过期即删——不留着等下次 sweep，那会让同一个引用在两次调用间
            # 给出不同结果（第一次判过期、第二次仍在表里）。
            self._entries.pop(ref, None)
            return False
        return entry.tenant_id == tenant_id and entry.task_id == task_id

    def _sweep(self) -> None:
        now = self._now()
        expired = [ref for ref, e in self._entries.items() if e.expires_at <= now]
        for ref in expired:
            self._entries.pop(ref, None)
