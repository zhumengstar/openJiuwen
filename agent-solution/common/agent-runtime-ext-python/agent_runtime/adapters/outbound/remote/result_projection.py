# coding: utf-8

"""成员结果到存量两族结构的投射（Feat-Func-004b §8.2）。

## 为什么要有这一层

领域侧的成员结果用我方命名（`tool_call_id`／`outcome`／`content`），
而回填给父智能体的级联结构是**对外面**，字段名与分族方式由存量决定：

| 族 | 字段集 |
|---|---|
| 工作流 | `workflow_id`、`status`、`result`、`error`、`elapsed_ms` |
| 子智能体 | `entity_id`、`status`、`content`、`error`、`child_task_id` |

两族**字段集互不通用**——工作流用 `result` 与 `elapsed_ms`，子智能体用 `content`
与 `child_task_id`。按错族投射，父智能体按位取值就读空。

**领域对象不改名**：命名可本地化是既有裁定，对外形态由本件投射产生。
这与北向的做法一致——领域结果块保持我方命名，对外信封在投影件里成形。

## 成功与失败共用同一结构

失败时结果字段**存在且为空**，不是缺失（§8.2）。比对时须区分「空值」与「字段不存在」——
按字段集相等比对的调用方，缺一个键即判不通过。
"""
from __future__ import annotations

from typing import Any, Optional

from agent_runtime.domain.remote.delegation import (
    OUTCOME_COMPLETED,
    OUTCOME_SKIPPED,
    MemberOutcome,
)

#: 存量的状态取值。**不复用领域侧的类别名**——那是内部语义，这里是对外字面量。
STATUS_DONE = "done"
STATUS_FAILED = "failed"

#: 两族的族名。
FAMILY_WORKFLOW = "workflow"
FAMILY_SUB_AGENT = "sub_agent"


def _status_of(outcome: MemberOutcome) -> str:
    """领域类别 → 存量状态字面量。

    **只有完成映射为 `done`**，其余（失败、等待输入、跳过）一律 `failed`——
    存量的结果结构只有这两个状态值，没有第三种。等待输入在存量里也落在失败侧，
    因为对父智能体而言「这一项没有拿到结果」。
    """
    return STATUS_DONE if outcome.outcome == OUTCOME_COMPLETED else STATUS_FAILED


def to_sub_agent_result(
    outcome: MemberOutcome,
    *,
    entity_id: str,
    child_task_id: str = "",
) -> dict[str, Any]:
    """投射为子智能体族的结果结构（五字段）。

    参数 entity_id：委托对应的实体标识——存量按它归位，不是我方的委托关联键。
    参数 child_task_id：远端任务标识；未捕获到时为空串，**不省略该键**。
    """
    done = _status_of(outcome) == STATUS_DONE
    return {
        "entity_id": entity_id,
        "status": _status_of(outcome),
        # 成功时承载内容，失败时**为空串而非缺失**
        "content": outcome.content if done else "",
        # 失败时承载错误文本，成功时为空串
        "error": "" if done else outcome.content,
        "child_task_id": child_task_id,
    }


def to_workflow_result(
    outcome: MemberOutcome,
    *,
    workflow_id: str,
    elapsed_ms: Optional[int] = None,
) -> dict[str, Any]:
    """投射为工作流族的结果结构（五字段）。

    参数 workflow_id：工作流标识——存量按它归位。
    参数 elapsed_ms：耗时毫秒；未计量时为 0，**不省略该键**。
    """
    done = _status_of(outcome) == STATUS_DONE
    return {
        "workflow_id": workflow_id,
        "status": _status_of(outcome),
        # 工作流族用 `result` 承载产出，与子智能体族的 `content` 不通用
        "result": outcome.content if done else "",
        "error": "" if done else outcome.content,
        # 显式传入优先，否则取成员自带的计量值（§8.2.1）。
        # **本件不读时钟**——一旦读，同一输入就不再必得同一输出，差分验证随之失效。
        "elapsed_ms": elapsed_ms if elapsed_ms is not None else outcome.elapsed_ms,
    }


def to_skipped_entry(outcome: MemberOutcome, *, entity_id: str, entity_name: str = "") -> dict[str, Any]:
    """投射为跳过清单的一项。

    跳过项**不进结果集**——它是级联结构里独立的一键（§4.5）。
    每项带实体标识、实体名与跳过原因。
    """
    return {
        "entity_id": entity_id,
        "entity_name": entity_name or entity_id,
        "reason": outcome.skip_reason,
    }


def split_cascade(
    archived: dict[str, MemberOutcome],
    *,
    entity_of: Any = None,
    family: str = FAMILY_SUB_AGENT,
    concurrency_limit: int = 0,
) -> dict[str, Any]:
    """把归档结果分流为存量的级联三键结构。

    **三键缺一即破坏兼容**：`sub_agent_results`（或 `workflow_results`）、
    `skipped_entities`、`concurrency_limit`。第三键回显当时生效的并发上限，
    最易漏——存量的比对按字段集相等，少一个键即判不通过（§6.3.1）。

    参数 entity_of：委托关联键 → 实体标识的映射函数；不传则用关联键本身。
    """
    resolve = entity_of or (lambda k: k)
    results: list[dict[str, Any]] = []
    skipped: list[dict[str, Any]] = []
    for key, outcome in archived.items():
        entity_id = str(resolve(key))
        if outcome.outcome == OUTCOME_SKIPPED:
            skipped.append(to_skipped_entry(outcome, entity_id=entity_id))
            continue
        if family == FAMILY_WORKFLOW:
            results.append(to_workflow_result(outcome, workflow_id=entity_id))
        else:
            results.append(to_sub_agent_result(outcome, entity_id=entity_id))
    results_key = (
        "workflow_results" if family == FAMILY_WORKFLOW else "sub_agent_results"
    )
    return {
        results_key: results,
        "skipped_entities": skipped,
        "concurrency_limit": concurrency_limit,
    }
