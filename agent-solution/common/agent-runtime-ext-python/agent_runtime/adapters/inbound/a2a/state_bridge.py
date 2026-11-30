# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""协议 Task 状态 ↔ 领域 Task 状态的桥。

## 为什么必须有这个文件

Task 状态机与续接判定（`check_transition`、`can_continue`）在领域层；入站适配器不得各自对
协议库的 protobuf 枚举或进程内字典重写同一条规则——**同一条规则两个可独立漂移的实现，
内层那份怎么改都没有影响**。本模块提供「领域 `TaskState` ↔ 协议 `TaskState`」的映射，
是两条入站适配器调用领域判定的落点。

我方设计三处把领域状态机写成承重：

- `L2-overview.md` 的 §2.1：`TaskState`（+状态机）列为 **active**，
  职责「Task 生命周期枚举与转移守卫」
- 同文的 §8.2：横切不变量「Task 推进的并发正确性」的机制栏第一项即**状态机转移守卫**
- `Feat-Func-008b-user-interaction-interrupt-and-response.md` 的 §1.2 与 §4.2.1：
  「单等待点推进一次」的落地机制**是**状态机转移守卫，「不是去重键」

## 映射规则不是发明的

领域枚举自述「语义对齐 A2A TaskState，**命名去 `TASK_STATE_` 前缀**」
（`agent_runtime/domain/task/state_machine.py` 的 `TaskState`）。本模块就按这条规则做，
不引入第二套对应关系——**引入第二套就等于又造了一份可漂移的规则**。

## 方向

适配层 → 领域，与洋葱分层一致：协议形态在外、领域语义在内，桥属于适配层。
领域层不知道 protobuf 的存在。沿革见台账 NAR-0069。
"""
from __future__ import annotations

from typing import Any, Optional

from agent_runtime.domain.task.state_machine import TaskState

#: 协议枚举名的固定前缀。领域枚举去掉它即得。
_PREFIX = "TASK_STATE_"


def to_domain_state(protocol_state: Any) -> Optional[TaskState]:
    """协议 Task 状态 → 领域 Task 状态；对不上返回 `None`。

    **对不上返回 None 而不是抛**：协议库新增状态时，桥不该让整条链路崩掉；
    调用方按「未知状态」处理（通常等价于「不可续接」）。
    对不上这件事本身由调用方决定要不要报——桥只负责翻译。
    """
    if protocol_state is None:
        return None
    name = _protocol_state_name(protocol_state)
    if not name.startswith(_PREFIX):
        return None
    try:
        return TaskState(name[len(_PREFIX):])
    except ValueError:
        return None


def _protocol_state_name(protocol_state: Any) -> str:
    """取协议状态的枚举名。

    protobuf 的枚举值是整数，名字要经 `TaskState.Name(...)` 取；
    但调用方也可能已经传了字符串（测试替身常如此）。两种都认——
    **认不出形态就翻译不了，而翻译不了会静默退化成「不可续接」**。
    """
    if isinstance(protocol_state, str):
        return protocol_state
    try:
        from a2a.types.a2a_pb2 import TaskState as ProtocolTaskState  # noqa: PLC0415

        return str(ProtocolTaskState.Name(protocol_state))
    except Exception:  # noqa: BLE001  取不到名字就当认不出，交由调用方兜底
        return ""


def task_domain_state(task: Any) -> Optional[TaskState]:
    """现存 Task 的领域状态；取不到返回 `None`。"""
    if task is None:
        return None
    return to_domain_state(getattr(getattr(task, "status", None), "state", None))
