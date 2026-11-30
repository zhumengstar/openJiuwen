"""Constrained Scheduling Agent Developer implementation."""

from __future__ import annotations

import asyncio
import json
import re
import sys
import time
from pathlib import Path
from typing import Protocol

from finance_builder_base.contracts import sanitize_public_text

from .models import (
    ContractMode,
    DeveloperDelegation,
    DeveloperResult,
    InputIssue,
    NextAction,
    ResourceRef,
    ValidationCheck,
    ValidationResult,
)
from .security import (
    UnsafePathError,
    copy_solution_tree,
    io_path,
    require_within,
    resolved_directory,
)

ADAPTER_FACTORY_PATTERN = re.compile(r"^[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*:[A-Za-z_]\w*$")


class DeveloperClient(Protocol):
    async def develop(self, request: DeveloperDelegation) -> DeveloperResult:
        ...


def _upsert_env(path: Path, values: dict[str, str]) -> None:
    lines = path.read_text(encoding="utf-8").splitlines() if path.exists() else []
    remaining = dict(values)
    output: list[str] = []
    for line in lines:
        key = line.split("=", 1)[0] if "=" in line and not line.lstrip().startswith("#") else None
        if key in remaining:
            output.append(f"{key}={remaining.pop(key)}")
        else:
            output.append(line)
    output.extend(f"{key}={value}" for key, value in remaining.items())
    path.write_text("\n".join(output).rstrip() + "\n", encoding="utf-8")


class SchedulingAgentDeveloper:
    """Build a new Solution version using explicit, auditable transformations only."""

    async def develop(self, request: DeveloperDelegation) -> DeveloperResult:
        issues = self._input_issues(request)
        if issues:
            return DeveloperResult(
                delegation_id=request.delegation_id,
                input_issues=issues,
                recommended_next_action=NextAction.FIX_INPUT,
            )

        try:
            source_ref = request.current_solution_ref or request.built_in_solution_ref
            source = resolved_directory(source_ref.uri)
            built_in = resolved_directory(request.built_in_solution_ref.uri)
            output = Path(request.output_solution_ref.uri).resolve(strict=False)
            output_root = resolved_directory(request.authorized_output_root_ref.uri)
            require_within(output, output_root)
            matches_built_in = output == built_in
            is_below_built_in = output in built_in.parents
            contains_built_in = built_in in output.parents
            if any((matches_built_in, is_below_built_in, contains_built_in)):
                raise UnsafePathError("output must not overlap the built-in solution")
            copy_solution_tree(source, output)
        except (OSError, UnsafePathError, ValueError) as exc:
            return DeveloperResult(
                delegation_id=request.delegation_id,
                input_issues=[InputIssue(code="INVALID_SOLUTION_REF", message=sanitize_public_text(str(exc)))],
                recommended_next_action=NextAction.FIX_INPUT,
            )

        changes: list[str] = []
        output_io = io_path(output)
        env_values = {
            "SCHEDULE_SYSTEM_BASE_URL": str(request.schedule_system_descriptor.base_url).rstrip("/"),
            "SCHEDULING_KNOWLEDGE_BASE_URL": str(request.relationship_graph_descriptor.base_url).rstrip("/"),
        }
        if request.schedule_system_descriptor.adapter_factory:
            env_values["SCHEDULE_ADAPTER_FACTORY"] = request.schedule_system_descriptor.adapter_factory
        _upsert_env(output_io / ".env.example", env_values)
        changes.append("configured Knowledge and Schedule service endpoints")

        has_business_rules = request.business_rules is not None
        has_rule_entries = has_business_rules and bool(request.business_rules.rules)
        may_edit_skills = "skills" in request.editable_scope.areas
        if all((has_business_rules, has_rule_entries, may_edit_skills)):
            rule_dir = output_io / "src" / "scheduling_agent_solution" / "skills" / "customer_rules"
            # A correction round starts from the previously adapted Solution,
            # where this generated skill already exists. Replace its content
            # instead of treating the expected generated directory as a clash.
            rule_dir.mkdir(parents=True, exist_ok=True)
            body = (
                "---\n"
                "description: Apply customer-specific scheduling constraints supplied by the "
                "trusted Builder request.\n"
                "---\n\n"
                "# Customer scheduling rules\n\n" + "\n".join(f"- {rule}" for rule in request.business_rules.rules)
            )
            (rule_dir / "SKILL.md").write_text(body + "\n", encoding="utf-8")
            self._declare_skill(output_io, "customer_rules")
            changes.append("added customer_rules skill")

        plan = request.developer_plan
        if plan and plan.prompt_addendum:
            prompt_path = output_io / "src" / "scheduling_agent_solution" / "prompt" / "system_prompt.md"
            existing = prompt_path.read_text(encoding="utf-8")
            prompt_path.write_text(
                existing.rstrip()
                + "\n\n## Evaluation-driven customer adaptation\n\n"
                + plan.prompt_addendum.strip()
                + "\n",
                encoding="utf-8",
            )
            changes.append("applied bounded evaluation-driven Prompt guidance")
        if plan and plan.skill_instructions:
            guidance_dir = output_io / "src" / "scheduling_agent_solution" / "skills" / "evaluation_guidance"
            guidance_dir.mkdir(parents=True, exist_ok=True)
            guidance = (
                "---\n"
                "description: Apply bounded scheduling guidance derived from recorded "
                "evaluation findings.\n"
                "---\n\n"
                "# Evaluation-driven scheduling guidance\n\n"
                + "\n".join(f"- {instruction}" for instruction in plan.skill_instructions)
            )
            (guidance_dir / "SKILL.md").write_text(guidance + "\n", encoding="utf-8")
            self._declare_skill(output_io, "evaluation_guidance")
            changes.append("added bounded evaluation_guidance skill")

        adaptation_dir = output_io / "adaptation"
        adaptation_dir.mkdir(exist_ok=True)
        manifest = {
            "schema_version": "1.0",
            "builder_session_id": request.builder_session_id,
            "delegation_id": request.delegation_id,
            "source_solution_ref": source_ref.model_dump(mode="json"),
            "relationship_graph": request.relationship_graph_descriptor.model_dump(mode="json"),
            "schedule_system": request.schedule_system_descriptor.model_dump(mode="json"),
            "editable_areas": request.editable_scope.areas,
            "evaluation_finding_ids": [finding.finding_id for finding in request.evaluation_findings],
            "developer_plan": plan.model_dump(mode="json") if plan else None,
            "contains_secrets": False,
        }
        (adaptation_dir / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        changes.append("recorded adaptation manifest")

        validations = await self._validate(output_io, request)
        failed = [result for result in validations if not result.passed]
        unverified = ["overall business evaluation"]
        has_business_rules = request.business_rules is not None
        has_rule_entries = has_business_rules and bool(request.business_rules.rules)
        cannot_edit_skills = "skills" not in request.editable_scope.areas
        if all((has_business_rules, has_rule_entries, cannot_edit_skills)):
            unverified.append("business rules were not applied because skills are outside Editable Scope")
        return DeveloperResult(
            delegation_id=request.delegation_id,
            updated_solution_ref=ResourceRef(uri=str(output)),
            change_summary=changes,
            validation_summary=validations,
            unverified_items=unverified + (["one or more local checks failed"] if failed else []),
            recommended_next_action=(NextAction.RETRY_DEVELOPER if failed else NextAction.RUN_EVALUATION),
        )

    @staticmethod
    def _declare_skill(output: Path, skill_name: str) -> None:
        manifest_path = output / "src" / "scheduling_agent_solution" / "manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        skills = manifest.setdefault("skills", [])
        relative = f"skills/{skill_name}"
        if not any(item.get("dir") == relative for item in skills if isinstance(item, dict)):
            skills.append({"dir": relative, "mode": "auto_list"})
        manifest_path.write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )

    @staticmethod
    def _input_issues(request: DeveloperDelegation) -> list[InputIssue]:
        if "configuration" not in request.editable_scope.areas:
            return [
                InputIssue(
                    code="EDITABLE_SCOPE_TOO_NARROW",
                    field="editable_scope",
                    message="configuration permission is required for endpoint adaptation",
                )
            ]
        descriptor = request.schedule_system_descriptor
        plan = request.developer_plan
        if plan:
            outside_scope = set(plan.target_areas).difference(request.editable_scope.areas)
            if outside_scope:
                return [
                    InputIssue(
                        code="DEVELOPER_PLAN_OUTSIDE_SCOPE",
                        field="developer_plan.target_areas",
                        message=("Developer plan requests non-editable areas: " + ", ".join(sorted(outside_scope))),
                    )
                ]
            if plan.prompt_addendum and "prompt" not in plan.target_areas:
                return [
                    InputIssue(
                        code="INVALID_DEVELOPER_PLAN",
                        field="developer_plan.prompt_addendum",
                        message="prompt must be present in target_areas",
                    )
                ]
            if plan.skill_instructions and "skills" not in plan.target_areas:
                return [
                    InputIssue(
                        code="INVALID_DEVELOPER_PLAN",
                        field="developer_plan.skill_instructions",
                        message="skills must be present in target_areas",
                    )
                ]
        if descriptor.contract_mode == ContractMode.ADAPTER_REQUIRED:
            factory = descriptor.adapter_factory or ""
            if not ADAPTER_FACTORY_PATTERN.fullmatch(factory):
                return [
                    InputIssue(
                        code="INVALID_ADAPTER_FACTORY",
                        field="schedule_system_descriptor.adapter_factory",
                        message="adapter factory must use the form package.module:callable",
                    )
                ]
        return []

    async def _validate(self, output: Path, request: DeveloperDelegation) -> list[ValidationResult]:
        results: list[ValidationResult] = []
        validation_dir = output / "adaptation" / "validation"
        validation_dir.mkdir(exist_ok=True)
        for check in request.local_validation_capability.checks:
            if check == ValidationCheck.EXTENSION_PACKAGE:
                # Packaging belongs to the Orchestrator after the Developer
                # returns an immutable adapted source tree.
                continue
            if check == ValidationCheck.COMPILE:
                command = [
                    sys.executable,
                    "-c",
                    (
                        "import asyncio, compileall, site, sys\n"
                        "from pathlib import Path\n"
                        "root = sys.argv[1]\n"
                        "compiled = compileall.compile_dir(root, quiet=1)\n"
                        "site.addsitedir(root)\n"
                        "import scheduling_agent_solution\n"
                        "package = Path(root) / 'scheduling_agent_solution'\n"
                        "if (package / 'factory.py').exists():\n"
                        "    from scheduling_agent_solution.config import Settings\n"
                        "    from scheduling_agent_solution.factory import create_agent\n"
                        "    asyncio.run(create_agent(Settings()))\n"
                        "raise SystemExit(0 if compiled else 1)\n"
                    ),
                    str(output / "src"),
                ]
            else:
                command = [
                    sys.executable,
                    "-c",
                    (
                        "import sys, pytest\n"
                        "raise SystemExit(pytest.main([sys.argv[1], '-q', "
                        "'-p', 'no:cacheprovider']))\n"
                    ),
                    str(output),
                ]
            started = time.monotonic()
            try:
                process = await asyncio.create_subprocess_exec(
                    *command,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.STDOUT,
                )
                stdout, _ = await asyncio.wait_for(
                    process.communicate(), request.local_validation_capability.timeout_seconds
                )
                passed = process.returncode == 0
                text = stdout.decode(errors="replace")
            except TimeoutError:
                process.kill()
                await process.wait()
                passed = False
                text = "validation timed out"
            log_path = validation_dir / f"{check.value.lower()}.log"
            log_path.write_text(text, encoding="utf-8")
            results.append(
                ValidationResult(
                    check=check,
                    passed=passed,
                    duration_ms=int((time.monotonic() - started) * 1000),
                    summary="passed" if passed else "failed; see validation log",
                    log_ref=ResourceRef(uri=str(log_path).removeprefix("\\\\?\\")),
                )
            )
        return results
