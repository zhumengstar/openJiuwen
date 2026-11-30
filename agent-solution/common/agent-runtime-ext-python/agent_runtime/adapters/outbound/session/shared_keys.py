# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""共享会话寻址面 —— 与存量 `a2a_service` 逐字一致的 Redis 键（对外兼容面）。

## 为什么这两个键是对外契约

按用户裁定，迁移期**两种部署形态都真实存在**——有新部署 Redis 的，
也有直接复用存量 Redis 的。

复用存量 Redis 时，同一批会话可能一半由存量写、一半由新实现写。键面不一致即两边各写
一份、**续接直接断**。故键面按**共享那一侧**约束：逐字对齐存量，不因为「我们这边算内部」
就自由改。「key schema 为内部实现细节，不作外部稳定契约」只对新部署形态成立。

## 存量出处（逐字读出，非推断）

| 键 | 存量定义处 | 用途 |
|---|---|---|
| `session:{}:a2a_task_id` | `orchestrator/state/task_state_manager.py` | 首轮写 task_id，续轮据此找回 Task（`api/dispatch.py` 注明该流程） |
| `session:{}:request` | `common/constants.py` 的 `session_request_key` | 首轮请求头/体缓存，续轮读回（`api/dispatch.py` 的 `_dispatch_body`） |

黄金基线 `frozen_facts.py` 已把两者冻结为对外契约常量，测试直接读那份权威文件比对——
只比自己的常量会让「两边同时改错」悄悄通过。

## 刻意不实现的第三个键

存量的会话面还有第三个键（心跳序号，见 `orchestrator/heartbeat_runtime.py` 的 `_next_seq`）。
**本模块不实现它**：该概念在上游 **agent-runtime 一支全无出处**（出处在 agent-bus /
agent-client / agent-gateway），写它等于把 runtime 不拥有的概念带进领域模型。
该条尚未裁定，须先闭合它再谈实现。

`test_shared_session_keys.py` 有一条判据机械看住这个决定：**本文件源码内不得出现该概念的
字面名**。故上一段刻意用「心跳序号」描述而不写英文标识符。沿革见台账 NAR-0413。
"""
from __future__ import annotations

import json
import logging
from typing import Optional

from agent_runtime.ports.cache import RuntimeRedisClient

_logger = logging.getLogger(__name__)

#: 键模板，与存量逐字一致（含 `{}` 占位形态）。**改这两个常量即改对外契约。**
#: 存量的会话绑定键模板。**这是事实记录，不是本实现的使用面**——
#: 本实现不读不写该键（总体设计 §3 裁定「会话绑定键、请求缓存键不建」，
#: 例外只覆盖请求缓存键这一个模板）。
#:
#: 保留它的理由：它被黄金基线冻结为对外契约常量，兼容分析要按它核对存量键面。
#: **记录一个键的形态与使用它是两件事**，删掉记录会让兼容分析失去核对基准。
KEY_CONV_TASK_TEMPLATE = "session:{}:a2a_task_id"
KEY_REQUEST_TEMPLATE = "session:{}:request"


def conv_task_key(conversation_id: str) -> str:
    return KEY_CONV_TASK_TEMPLATE.format(conversation_id)


def session_request_key(conversation_id: str) -> str:
    return KEY_REQUEST_TEMPLATE.format(conversation_id)


class SharedSessionStore:
    """会话请求缓存键的读写——**只此一个键模板，只此三个动作**。

    动作面按总体设计 §3 的具名读写例外裁剪，四条边界逐条对应：

    | 边界 | 落地 |
    |---|---|
    | 不删除既有键 | **不提供删除方法**。曾有一个一次清两个键的方法，生产零调用——休眠的越界能力最危险，接线的人看到它存在会以为它被允许 |
    | 读到即不写 | 只提供「不存在才写」。曾有一个无条件覆写的方法，同样生产零调用 |
    | 限定键 | 只碰请求缓存键。会话绑定键的读写方法已删——那个键裁定为「不建」 |
    | 限定用途 | 只承载上游原始请求，不放本实现的任何内部状态 |

    **故意不做缓存**——共享面的另一侧随时可能改写。

    在内存里缓存 task_id 会在复用存量 Redis 的形态下直接出错：存量那侧推进了会话、
    我方却还拿着旧值。这类"顺手优化"正是把共享面悄悄退化成私有面的途径。
    """

    def __init__(self, redis: RuntimeRedisClient) -> None:
        # **不是裸 `Any`**：本件的全部操作都经该端口，声明它才让换实现时的
        # 方法名/签名错误在静态检查阶段暴露（与 `member_caller` 的 `coordinator`
        # 同族，外部审计报作 L-9）。
        self._redis = redis

    async def get_request(self, conversation_id: str) -> Optional[dict]:
        raw = await self._redis.get(session_request_key(conversation_id))
        if raw is None:
            return None
        try:
            return json.loads(raw)
        # **`JSONDecodeError` 是 `ValueError` 的子类**，并列写是重复捕获；
        # 保留 `ValueError` 这个更宽的，它把解析失败与取值非法都罩住。
        except (TypeError, ValueError):
            # 另一侧写入的形态无法解析时**不吞不猜**：返回 None 让上层走首轮路径，
            # 并留下可诊断日志。猜一个结构出来会把损坏的上下文喂给 agent。
            _logger.warning("会话请求快照无法解析，按首轮处理：%s",
                            session_request_key(conversation_id))
            return None

    async def put_request_if_absent(
        self, conversation_id: str, snapshot: dict, *, ttl_s: int
    ) -> bool:
        """键不存在时才写；返回是否真的写了（Feat-Func-004b §2.3.1.1）。

        **用 `SETNX` 而非「先读后写」**：存量是读、判空、再写三步，非原子，
        两个写者并发时后写的会盖掉先写的。混部期是两个进程并发，比存量自身
        多副本并发更容易撞上。这是本版比存量更严的一处，已在根设计登记
        （总体设计 §3.2 的具名读写例外）。

        **更严的方向在此处安全**：失败时的处置是「不写、用已有的」，
        与「读到即不写」完全同构，没有「无补救路径」的问题。
        """
        return await self._redis.setnx(
            session_request_key(conversation_id),
            json.dumps(snapshot, ensure_ascii=False).encode("utf-8"),
            ttl_s=ttl_s,
        )


__all__ = [
    "KEY_CONV_TASK_TEMPLATE", "KEY_REQUEST_TEMPLATE",
    "conv_task_key", "session_request_key", "SharedSessionStore",
]
