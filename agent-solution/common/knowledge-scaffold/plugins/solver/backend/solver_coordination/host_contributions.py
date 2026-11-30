# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Event types and prompt text the solver plugin contributes to the host.

The host validates and publishes only the event types declared here, and
splices the prompt text into its own prompts by slot.  Without the plugin
none of this exists in the host.
"""

from __future__ import annotations

from plugin_api.contracts import EventTypeSpec, PromptContext, PromptFragment

SOLVER_EVENT_COMPONENT = "solver"

# Public names and statuses are a frontend contract; keep them stable.
SOLVER_EVENT_TYPES = (
    EventTypeSpec("solver.input.awaiting_confirmation", "awaiting_input", SOLVER_EVENT_COMPONENT),
    EventTypeSpec("solver.progress", "running", SOLVER_EVENT_COMPONENT),
    EventTypeSpec("solver.verification.completed", "completed", SOLVER_EVENT_COMPONENT),
    EventTypeSpec("solver.verification.rejected", "failed", SOLVER_EVENT_COMPONENT),
    EventTypeSpec("solver.result.authoritative", "completed", SOLVER_EVENT_COMPONENT),
)
SOLVER_EVENT_NAMES = frozenset(spec.name for spec in SOLVER_EVENT_TYPES)

_ONTOLOGY_LAYOUT = (
    ", plus lightweight `solver_summary` when available. The legacy `solver_catalog` name is "
    "compatibility-only and must not be treated as a model-facing schema transport. Full solver "
    "schemas are loaded only by the platform-bound ToolCard path"
)
_OPERATION_MATCH = "`solver_summary` first for a `solver_workflow`, then "
_EXECUTION_MODES = (
    "**Solver-backed (`solver_workflow`)** — before the modes below, when the selected operation "
    "appears in root `solver_summary`, follow its `next_action` to load the operation details, then "
    "invoke its exact `solve_<operation>_<digest>` ToolCard with concrete business arguments. Do not "
    "pass an operation key, package revision, solver identity, endpoint, or credential.\n"
)
_ARGUMENT_POLICY = (
    "- For a Solver ToolCard, the schema's `required` array is the sole missing-input authority. "
    "Never call `request_user_interaction` for an optional Solver ToolCard property. When an "
    "optional property is absent, omit it and invoke the Solver ToolCard; the bound runtime owns "
    "any documented default. Do not synthesize the omitted value yourself.\n"
    "- When the user asks to check or evaluate a plan whose decisions are already fixed (stated "
    "for every item in the message, or returned by a Solver ToolCard earlier), run the package's "
    "check operations on that plan instead of solving again, even if the message calls the plan "
    "optimal. The plan's decisions (for example the option chosen for each item) are passed as "
    "decision inputs. Item identities, quantities and durations come from the user's own words: "
    "the current request when it states them; otherwise, only while a `<session-input-source>` "
    "note is present, the request that produced the plan, unchanged and in the same order; "
    "otherwise ask the user to restate the list.\n"
)
_TOOL_RULES = (
    "- For a `solver_workflow`, use only the exact Solver ToolCard exposed for that operation. Only "
    "a result with `authoritative=true` may be used as a business answer. If no Solver ToolCard is "
    "exposed for a `solver_workflow` operation, report that the solver capability is unavailable "
    "for it; never compute the result manually.\n"
    "- The platform shows an authoritative Solver result to the user verbatim, directly above your "
    "reply. Never repeat, restate, tabulate, reformat, summarize or recompute the solved plan. If the "
    "user's message also asks for something beyond the solve (for example checking the solved plan), "
    "carry it out in the same turn once the result arrives and answer only that part; if nothing else "
    "was asked, end without further text.\n"
    "- Keep verifier semantics exact: verified feasible is not the same as proven optimal, and no "
    "solution found is not the same as proven infeasible.\n"
    "- If a Solver ToolCard returns an error, timeout, cancellation, contract drift, or rejected "
    "verification, stop and report that status. You must not calculate, estimate, or reconstruct a "
    "numeric solution with the language model or another tool.\n"
    "- Provider-managed facts are never user inputs. If a Solver ToolCard reports "
    "`fact_snapshot_invalid`, describe it as a platform Provider or administrator configuration "
    "blocker; do not ask the user to provide a fact snapshot, `route_metrics`, or other internal "
    "fact payload.\n"
    "- If a Solver ToolCard reports `knowledge_package_solver_contract_incompatible`, tell the user "
    "to ask an administrator to upgrade or reimport the selected knowledge package; do not ask the "
    "user for internal facts or retry the unchanged request.\n"
)
_SUBAGENT_RULES = (
    "   If `context.operation_key` appears in root `solver_summary`, stop and report that the parent "
    "agent must run it: Solver ToolCards are main-agent only, and a sub-agent must never compute or "
    "approximate a solver result manually.\n"
)


def solver_prompt_fragments(context: PromptContext) -> tuple[PromptFragment, ...]:
    if context.caller == "subagent":
        return (PromptFragment("subagent_rules", _SUBAGENT_RULES),)
    return (
        PromptFragment("ontology_layout", _ONTOLOGY_LAYOUT),
        PromptFragment("operation_match", _OPERATION_MATCH),
        PromptFragment("execution_modes", _EXECUTION_MODES),
        PromptFragment("argument_policy", _ARGUMENT_POLICY),
        PromptFragment("tool_rules", _TOOL_RULES),
    )


__all__ = [
    "SOLVER_EVENT_COMPONENT",
    "SOLVER_EVENT_NAMES",
    "SOLVER_EVENT_TYPES",
    "solver_prompt_fragments",
]
