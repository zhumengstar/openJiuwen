# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tests for consolidated universal prompt policy."""

import ast
import inspect
from pathlib import Path

import pytest
from agent.prompts.universal import build_lang_instruction, build_universal_system_prompt


def _subagent_system_prompt() -> str:
    source_path = Path(__file__).resolve().parents[1] / "agent" / "sub_agents" / "base.py"
    tree = ast.parse(source_path.read_text(encoding="utf-8"))
    assignment = None
    for node in tree.body:
        if not isinstance(node, ast.Assign):
            continue
        if any(isinstance(target, ast.Name) and target.id == "SUBAGENT_SYSTEM_PROMPT" for target in node.targets):
            assignment = node
            break
    if assignment is None:
        raise AssertionError("SUBAGENT_SYSTEM_PROMPT assignment must exist")
    value = ast.literal_eval(assignment.value)
    if not isinstance(value, str):
        raise TypeError("SUBAGENT_SYSTEM_PROMPT must be a string")
    return value


def test_universal_prompt_pins_the_output_language_before_any_domain_rule():
    prompt = build_universal_system_prompt(lang_instruction="- Answer in 中文.")

    # A language pin buried under "## Response Style" competes with several
    # hundred lines of routing rules read before it.
    assert "## Output Language" in prompt
    assert prompt.index("## Output Language") < prompt.index("## Domain Routing")
    assert prompt.index("- Answer in 中文.") < prompt.index("## Domain Routing")
    assert "## Response Style" in prompt
    assert "{LANG_INSTRUCTION_SECTION}" not in prompt


def test_universal_prompt_leaves_no_blank_section_without_a_language_pin():
    prompt = build_universal_system_prompt()

    assert "{LANG_INSTRUCTION_SECTION}" not in prompt
    assert "\n\n\n" not in prompt


def test_chinese_lang_instruction_is_as_strict_as_the_other_languages():
    chinese = build_lang_instruction("zh")
    english = build_lang_instruction("en")

    assert chinese is not None and english is not None
    # The Chinese branch used to be a single sentence while every other language
    # got an explicit prohibition, which is what let English prose leak into a
    # Chinese session.
    assert "MUST NOT contain English sentences or English prose" in chinese
    assert "including short progress updates" in chinese
    assert "including short progress updates" in english
    # Identifiers must survive the pin in both directions.
    assert "parameter keys, enum values" in chinese
    assert "Do NOT translate tool parameter keys or enum values" in english
    assert '"zh"' in chinese


def test_lang_instruction_is_absent_only_without_a_language():
    assert build_lang_instruction(None) is None
    assert build_lang_instruction("") is None


def test_universal_prompt_contains_top_level_sections_and_language_policy():
    prompt = build_universal_system_prompt()
    # Orthogonal top-level sections (no priority/conflict-resolution clause).
    assert "## Domain Routing" in prompt
    assert "## Ontology Execution Flow" in prompt
    assert "## Tool Usage Rules" in prompt
    assert "## Response Style" in prompt
    assert "Instruction Priority" not in prompt
    assert "## Prohibitions" not in prompt
    assert "Respond in the same language as the user's latest request." in prompt


def test_universal_prompt_requires_evidence_grounding_without_restricting_questions():
    prompt = build_universal_system_prompt()

    assert "use it as the default discovery step before calling `ontology_context`" in prompt
    assert "must not narrow which questions the user is allowed to ask" in prompt
    assert "preserve the returned `runtime_evidence.evidence_id`" in prompt


def test_universal_prompt_has_no_router_artifacts():
    prompt = build_universal_system_prompt()

    assert "<routing_reason>" not in prompt
    assert "direct or simple or complex" not in prompt.lower()
    assert 'route": "direct' not in prompt.lower()


def test_universal_prompt_omits_planning_tool_usage_guidance():
    prompt = build_universal_system_prompt()
    assert "### planning_tool" not in prompt
    assert 'planning_tool(action="create")' not in prompt
    assert "active plan task ID" not in prompt

    prompt_repeat = build_universal_system_prompt()
    assert prompt_repeat == prompt


def test_subagent_prompt_omits_planning_tool_guidance():
    subagent_source = (Path(__file__).resolve().parents[1] / "agent" / "sub_agents" / "base.py").read_text(
        encoding="utf-8"
    )

    assert "You CANNOT call" not in subagent_source


def test_subagent_prompt_inherits_main_parallel_batching_rules_without_tool_rule_duplication():
    subagent_source = (Path(__file__).resolve().parents[1] / "agent" / "sub_agents" / "base.py").read_text(
        encoding="utf-8"
    )

    assert "All tool calls in one response run in parallel" not in subagent_source
    assert "Batching rules:" in subagent_source
    assert "what is logically one fan-out" in subagent_source
    assert "If task B needs task A's output" in subagent_source
    assert "## Tool Usage Rules" not in subagent_source
    assert "### business_data_search" not in subagent_source
    assert "### execute_script" not in subagent_source


def test_universal_prompt_prefers_spawn_sub_agent_for_independent_subtasks():
    prompt = build_universal_system_prompt()
    assert "spawn_sub_agent" in prompt
    assert "(b) **Parallel fan-out**" in prompt
    assert "ALWAYS batch all parallel tasks into ONE `spawn_sub_agent` call" in prompt
    assert "If task B needs task A's output" in prompt
    assert "Context payload requirements" not in prompt
    assert "### spawn_sub_agent" not in prompt


def test_universal_prompt_keeps_tool_usage_rules_general():
    prompt = build_universal_system_prompt()
    assert "Follow each tool's schema description" in prompt
    assert "When multiple tool calls have known inputs" in prompt
    assert "batch them in the same response" in prompt
    assert "dependency phases" not in prompt
    assert "If a required input for the chosen tool or execution path is missing" in prompt
    assert "Call `memory` only when the current user explicitly asks" in prompt
    assert "Never include tables, computed conclusions, numbered answer sections" in prompt
    assert "include each requested heading or numbered section exactly once" in prompt
    assert "entity keys" not in prompt
    assert "### ontology_context" not in prompt
    assert "### business_data_search" not in prompt
    assert "### execute_script" not in prompt


def test_universal_prompt_scopes_tool_execution_claims_to_latest_user_turn():
    prompt = build_universal_system_prompt()

    assert "Treat tool calls and tool results before the latest user message as historical context." in prompt
    assert (
        "Never state that a tool ran for the current request unless it was called after the latest user message."
        in prompt
    )


def test_universal_prompt_without_plugins_carries_no_plugin_text():
    for include_orchestration in (True, False):
        for allow_user_interaction in (True, False):
            prompt = build_universal_system_prompt(
                include_orchestration=include_orchestration,
                allow_user_interaction=allow_user_interaction,
            )

            for token in ("solver", "Solver", "solve_", "{PLUGIN_"):
                assert token not in prompt


def test_universal_prompt_gives_interactive_runs_a_no_match_exit():
    prompt = build_universal_system_prompt()

    # Without this exit an interactive run that finds no matching operation has
    # no documented way to stop, so it keeps re-running discovery.
    assert "If no suitable operation applies, answer directly in text" in prompt
    assert (
        "A missing or inapplicable operation is not by itself a reason to call `request_user_interaction`"
        in prompt
    )


def test_universal_prompt_scopes_the_anti_repeat_rule_to_identical_arguments():
    prompt = build_universal_system_prompt()

    # Scoping this by outcome ("already returned no usable match") instead of by
    # call identity made a single ambiguous discovery hit end the investigation:
    # the run answered "no match" without loading a single candidate spec.
    assert "Loading a different operation, object, rule, or key is not a repeat" in prompt
    assert "Do not reissue a discovery or context lookup with arguments you already used" in prompt


def test_universal_prompt_requires_inspecting_candidates_before_a_no_match_answer():
    prompt = build_universal_system_prompt()

    # The candidate list now arrives with the tool result, so the rule points at
    # that payload instead of asking the model to decide what is "plausible" —
    # an unbounded quantifier that would not scale to a large package.
    assert "load its entries via `ontology_context` before concluding that nothing applies" in prompt
    assert "Never claim to have reviewed, enumerated, or compared operations whose specs you did not load" in prompt


def test_universal_prompt_offers_catalog_wording_instead_of_only_banning_the_claim():
    prompt = build_universal_system_prompt()

    # A bare prohibition left runs claiming a spec-level "compared them one by
    # one" after reading only the catalog, so the rule also names the honest
    # alternative: report the comparison as catalog-level.
    assert "when a comparison came from catalog summaries, say so" in prompt


def test_universal_prompt_asks_for_partial_coverage_instead_of_a_bare_no_match():
    prompt = build_universal_system_prompt()

    # Answering a recommendation request with a bare "nothing matches" is a
    # non-answer when an operation covers part of what was asked; the useful
    # shape is per-need closest candidate plus its stated limits.
    assert "Break the request into its distinct needs" in prompt
    assert "name the operation that comes closest to each one" in prompt
    assert "A partial match reported with its limits is a useful answer" in prompt
    assert "report no match for a need only when no operation addresses any part of it" in prompt


def test_universal_prompt_treats_an_ambiguous_hit_as_a_query_problem():
    prompt = build_universal_system_prompt()

    assert "An ambiguous or empty discovery result carries a `candidate_catalog`" in prompt
    # A truncated catalog must not read as an exhaustive one.
    assert "`partial_resources` is non-empty the list is not exhaustive" in prompt


def test_universal_prompt_forbids_repeating_an_identical_tool_call():
    prompt = build_universal_system_prompt()

    assert "Never issue a tool call you already issued with the same arguments in this turn" in prompt
    # The escape hatch must not read as "a miss is a licence to stop looking".
    assert "change the arguments, look up a different key, or use a different tool" in prompt
    assert "only once no untried lookup could add anything" in prompt


def test_universal_prompt_scopes_progress_updates_without_inviting_narration():
    prompt = build_universal_system_prompt()

    # The old heading read as "tool-call responses are exempt from these limits",
    # and "silent is not good" pushed a sentence out on every iteration.
    assert "## Progress updates (these rules govern your text, not your tool calls)" in prompt
    assert "## Text output (does not apply to tool calls)" not in prompt
    assert "Brief is good — silent is not." not in prompt
    assert "Restating an update you already gave is worse than saying nothing" in prompt
    # Suppressing narration must not suppress the work the narration describes.
    assert "nothing in this section justifies cutting an investigation short" in prompt


def test_universal_prompt_disables_user_interaction_rules_for_non_interactive_runs():
    prompt = build_universal_system_prompt(allow_user_interaction=False)

    assert "Never call `request_user_interaction`." in prompt
    assert "For consultation or recommendation requests, answer directly in text" in prompt
    assert "do not guess missing identifiers, parameters, or user decisions" in prompt
    assert 'call `request_user_interaction` with `type="input"`' not in prompt


def test_universal_prompt_does_not_include_web_search_tool_specific_rules():
    signature = inspect.signature(build_universal_system_prompt)
    prompt = build_universal_system_prompt()

    assert "include_web_search" not in signature.parameters
    assert "`web_search`" not in prompt
    assert "public internet information" not in prompt


def test_universal_prompt_includes_skill_rules():
    prompt = build_universal_system_prompt(
        skills_section=(
            "## Skills\n"
            'Available skills are listed in the "Available-Skills" section below.\n'
            "Skills are reusable external helpers, not enterprise domain ontologies.\n"
            "Use skill(skill_name='<name>', resource='root') when needed."
        ),
    )

    assert "## Skills" in prompt
    assert 'Available skills are listed in the "Available-Skills" section below' in prompt
    assert "reusable external helpers, not enterprise domain ontologies" in prompt
    assert "skill(skill_name='<name>', resource='root')" in prompt


def test_universal_prompt_prefers_script_backed_execution():
    prompt = build_universal_system_prompt()
    # Script-backed routing is stated exactly once, in Step 4(a).
    assert "Script-backed (工具流程)" in prompt
    assert "script_catalog" in prompt
    assert "invoke `execute_script`" in prompt
    # Old duplicated phrasings are gone.
    assert "If `scripts-list.md` exists" not in prompt
    assert "execute_python_script" not in prompt


def test_script_arguments_only_use_runtime_values_from_the_current_request():
    prompt = build_universal_system_prompt()
    subagent_prompt = _subagent_system_prompt()

    for content in (prompt, subagent_prompt):
        assert "intent examples describe matching semantics only" in content
        assert "runtime values only from the current user request" in content
        assert "preserve the collection's item count and order" in content
        assert "retry the complete call once" in content
        assert "Stop retrying as soon as either of these holds" in content
        assert "must not claim that the script ran" in content


def test_script_argument_retry_is_bounded_and_names_its_escape_hatch():
    # The rule is written out once per interaction variant, so the variant is
    # the axis that has to be covered here; looping any other flag leaves the
    # second copy unasserted.
    for allow_user_interaction in (True, False):
        prompt = build_universal_system_prompt(
            allow_user_interaction=allow_user_interaction,
        )

        # "Retry until it succeeds" is unsatisfiable when the value the error
        # names was never in the request, and the run then spends the whole turn
        # re-reading the same text. The retry has to be bounded and the exit has
        # to have a condition the model can actually evaluate.
        assert "until `execute_script` returns a successful result" not in prompt
        assert "retry the complete call once" in prompt
        assert "Stop retrying as soon as either of these holds" in prompt
        assert "not present anywhere in the current user request" in prompt


def test_universal_prompt_gives_semantic_ambiguity_a_termination_rule():
    prompt = build_universal_system_prompt()

    # The documented pauses covered missing inputs and listed choices, but not
    # "the user's wording does not match the data I found". With no exit for it
    # the model deliberated in the answer text instead of asking.
    assert "does not map onto the data you actually observed" in prompt
    assert 'call `request_user_interaction` with `type="single_choice"`' in prompt
    assert "Returning to a question you have already posed is never progress" in prompt


def test_non_interactive_runs_answer_an_ambiguous_request_under_a_stated_reading():
    prompt = build_universal_system_prompt(allow_user_interaction=False)

    # A run that cannot ask still needs a way out of the same deadlock, so it
    # states the readings once and commits to one instead of weighing them.
    assert "does not map onto the data you actually observed" in prompt
    assert "say which one you are answering under, and answer under it" in prompt
    assert 'call `request_user_interaction` with `type="single_choice"`' not in prompt


def test_script_runtime_failure_stops_without_manual_fallback():
    for include_orchestration in (True, False):
        prompt = build_universal_system_prompt(
            include_orchestration=include_orchestration,
        )

        assert "any other runtime error" in prompt
        assert "stop and report the blocker" in prompt
        assert "must not fall back to `ontology_context`, `business_data_search`" in prompt
        assert "must not calculate or replay the operation manually" in prompt


def test_capability_cards_are_the_only_source_of_their_results():
    prompt = build_universal_system_prompt()

    assert "served by a dedicated capability ToolCard (including an `unavailable_*` card)" in prompt
    assert "its result may only come from that card" in prompt
    assert "never compute, estimate, or reconstruct the result yourself" in prompt


def test_plugin_sections_fill_their_slots_and_unknown_slots_are_ignored():
    prompt = build_universal_system_prompt(
        plugin_sections={
            "ontology_layout": " PLUGIN-LAYOUT",
            "operation_match": "PLUGIN-MATCH ",
            "execution_modes": "PLUGIN-MODES\n",
            "argument_policy": "- PLUGIN-ARGUMENTS\n",
            "tool_rules": "- PLUGIN-RULES\n",
            "unknown_slot": "IGNORED",
        }
    )

    assert "`script_catalog` when present PLUGIN-LAYOUT. Otherwise" in prompt
    assert "2. Check PLUGIN-MATCH `script_catalog`" in prompt
    assert "Then decide HOW the operation will run:\nPLUGIN-MODES\n(a) **Script-backed" in prompt
    assert "- PLUGIN-ARGUMENTS\n" in prompt
    assert "reconstruct the result yourself.\n- PLUGIN-RULES\n- Do not expose internal file paths" in prompt
    assert "IGNORED" not in prompt
    assert "{PLUGIN_" not in prompt


def test_successful_deterministic_script_result_is_reused_without_reexecution():
    prompt = build_universal_system_prompt()

    assert "Once `execute_script` returns a successful result" in prompt
    assert "Do not rerun the same operation merely to change rounding" in prompt


def test_main_and_subagent_prompts_follow_v01_ontology_loading_flow():
    prompt = build_universal_system_prompt()
    assert "operations_catalog`, `objects_catalog`, `rules_catalog`, `metrics_catalog`, and `script_catalog`" in prompt
    assert 'ontology_context(resource="operation", key=<operation_key>)' in prompt
    assert "dependency/uses/entity association section" in prompt
    assert "load the referenced `rule` and `metric` specs" in prompt

    subagent_prompt = _subagent_system_prompt()
    assert 'Call `ontology_context(resource="root")`' in subagent_prompt
    assert 'ontology_context(resource="operation", key=context.operation_key)' in subagent_prompt
    assert 'ontology_context(resource="object")' in subagent_prompt
    assert 'ontology_context(resource="rule")' in subagent_prompt
    assert 'ontology_context(resource="metric")' in subagent_prompt
    assert "root `script_catalog`" in subagent_prompt


def test_subagent_prompt_keeps_only_a_plugin_slot_for_capability_rules():
    subagent_prompt = _subagent_system_prompt()

    assert "{PLUGIN_SUBAGENT_RULES}" in subagent_prompt
    for token in ("solver", "Solver", "solve_"):
        assert token not in subagent_prompt


def test_manual_operation_executes_all_referenced_script_backed_stages():
    for include_orchestration in (True, False):
        prompt = build_universal_system_prompt(
            include_orchestration=include_orchestration,
        )

        assert "every referenced operation or sub-process" in prompt
        assert "an operation key, or an operation title" in prompt
        assert "Complete all documented stages in order" in prompt
        assert "user explicitly requested only one stage" in prompt


def test_operation_selection_prefers_complete_output_contract_over_sibling_scripts():
    prompt = build_universal_system_prompt(include_orchestration=False)

    assert "requested final-output contract" in prompt
    assert "mandatory comparison against **every row**" in prompt
    assert "Do not stop at the first plausible match" in prompt
    assert "Lexical overlap with an input, scenario, or intermediate calculation is not enough" in prompt
    assert "Prefer one top-level/coordinating operation" in prompt
    assert "A row marked `execution_role=coordinator` must be loaded" in prompt
    assert "Never split the request across sibling scripts" in prompt
    assert "If the selected operation is absent from `script_catalog`" in prompt
    assert "Do not replace it with sibling scripts" in prompt
    assert "organize the answer around the selected operation's documented final-output contract" in prompt
    assert "call only the coordinator and never batch or separately execute its child/sibling operations" in prompt
    assert "derive the requested projection only from that coordinator result" in prompt
    assert "rows from the primary result collection" in prompt
    assert "do not expand nested product outputs" in prompt
    assert "preserve one output row per element, in the original order" in prompt
    assert "explicitly asks for every/all member" in prompt
    assert 'collective statement such as "all normal"' in prompt


def test_memory_requires_an_explicit_current_user_request():
    prompt = build_universal_system_prompt(include_orchestration=False)

    assert "Call `memory` only when the current user explicitly asks" in prompt
    assert "Never call it merely because a result, identifier, preference" in prompt


def test_universal_prompt_appends_memory_context_without_memory_tool_rules():
    prompt = build_universal_system_prompt(
        memory_context="## Relevant Long-Term Memory\n- [preference] 默认使用中文回答。",
    )

    assert "## Memory Tool Rules" not in prompt
    assert "you MUST call `store_memory`" not in prompt
    assert "Use `recall_memory`" not in prompt
    assert "## Relevant Long-Term Memory" in prompt


def test_universal_prompt_appends_ontologies_section():
    prompt = build_universal_system_prompt(
        ontologies_section="## Available Ontologies\n- test_ontology",
    )
    assert "## Available Ontologies\n- test_ontology" in prompt


def test_universal_prompt_uses_selected_ontology_override():
    prompt = build_universal_system_prompt()

    assert "<Selected-Ontology>" in prompt
    assert "If the user has explicitly selected an ontology, use that ontology." in prompt
    assert "matching the user's intent against each ontology id and description" in prompt
    assert "Use the injected `<Selected-Ontology>` block" in prompt
    assert 'call `ontology_context(resource="root")` once' in prompt
    assert "Preloaded Selected Ontology Context" not in prompt


def test_universal_prompt_keeps_ontology_ids_out_of_skill_tool():
    prompt = build_universal_system_prompt()

    assert "Use `skill` only for names listed in `<Available-Skills>`" in prompt
    assert "use ontology ids only with ontology tools" in prompt
    assert "Ontology ids from `<Available-Ontologies>` or `<Selected-Ontology>`" not in prompt


def test_universal_prompt_no_longer_mentions_removed_hitl_tool():
    prompt = build_universal_system_prompt()
    removed_tool = "ask" + "_user"

    assert removed_tool not in prompt


def test_ontology_optional_doc_no_longer_mentions_removed_hitl_tool():
    ontology_doc_path = (
        Path(__file__).resolve().parents[2]
        / ".onto-runtime"
        / "ontologies"
        / "example-domain-operations-manual"
        / "index.md"
    )

    if not ontology_doc_path.exists():
        pytest.skip("Optional ontology doc fixture is not present")

    content = ontology_doc_path.read_text(encoding="utf-8")
    removed_tool = "ask" + "_user"
    assert removed_tool not in content


def test_ontology_indexes_document_script_first_tool_flows():
    ontology_doc_path = (
        Path(__file__).resolve().parents[2]
        / ".onto-runtime"
        / "ontologies"
        / "example-domain-operations-manual"
        / "index.md"
    )
    scripts_index_path = (
        Path(__file__).resolve().parents[2]
        / ".onto-runtime"
        / "ontologies"
        / "example-domain-operations-manual"
        / "scripts"
        / "index.md"
    )

    if not ontology_doc_path.exists() or not scripts_index_path.exists():
        pytest.skip("Optional ontology doc fixture is not present")

    ontology_doc_content = ontology_doc_path.read_text(encoding="utf-8")
    scripts_index_content = scripts_index_path.read_text(encoding="utf-8")
    assert "脚本优先规则" in ontology_doc_content
    assert "scripts/index.md" in ontology_doc_content
    assert "优先调用 `execute_script`" in ontology_doc_content
    assert "ontologies/example-domain-operations-manual/scripts/get_in_progress_batches.py" not in ontology_doc_content
    assert "get_in_progress_batches" in scripts_index_content
