"""Query-plan budget and execution-order helpers."""

from __future__ import annotations

from .models import QueryPlan, SubQuestion


def execution_order(plan: QueryPlan) -> tuple[SubQuestion, ...]:
    remaining = {item.subquestion_id: item for item in plan.subquestions}
    completed: set[str] = set()
    ordered: list[SubQuestion] = []
    while remaining:
        ready = [
            item
            for item in plan.subquestions
            if item.subquestion_id in remaining and set(item.depends_on) <= completed
        ]
        if not ready:
            raise ValueError("query plan has unresolved dependencies")
        for item in ready:
            ordered.append(item)
            completed.add(item.subquestion_id)
            remaining.pop(item.subquestion_id)
    return tuple(ordered)


def validate_execution_budget(plan: QueryPlan, planned_calls: int) -> None:
    if planned_calls > plan.provider_budget:
        raise ValueError("provider call budget exceeded")
