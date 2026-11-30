"""Package and validate a Swarm-loadable Scheduling extension bundle."""

from __future__ import annotations

import json
import runpy
import time
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile
import tomllib

from .models import ExtensionBundle, ResourceRef, ValidationCheck, ValidationResult
from .security import io_path


class ExtensionPackagingError(ValueError):
    """The adapted output does not satisfy the Swarm extension contract."""


class SwarmExtensionPackager:
    extension_id = "scheduling-agent-profile-provider"
    provider_id = "scheduling"
    required_profiles = ("direct", "room_participant", "room_host")

    def package(
        self,
        solution_root: Path,
        output_root: Path,
    ) -> tuple[ExtensionBundle | None, ValidationResult]:
        started = time.monotonic()
        try:
            solution_io = io_path(solution_root)
            output_io = io_path(output_root)
            metadata = self._validate(solution_io)
            output_io.mkdir(parents=True, exist_ok=False)
            deployment_manifest = output_io / "swarm-deployment.json"
            archive = output_io / "scheduling-extension.zip"
            deployment_manifest.write_text(
                json.dumps(
                    {
                        "schema_version": "1.0",
                        "artifact_type": "jiuwenswarm.agent_profile_extension",
                        "archive": archive.name,
                        "archive_format": "zip",
                        "python_path": "src",
                        "extension_search_path": "src/scheduling_agent_solution",
                        "extension_id": metadata["extension_id"],
                        "provider_id": metadata["provider_id"],
                        "profiles": metadata["profiles"],
                        "default_profile": "direct",
                        "activation": {
                            "owner": "jiuwenswarm-agentserver",
                            "requires_process_launch": False,
                            "requires_agentserver_reload": True,
                        },
                        "contains_secrets": False,
                    },
                    ensure_ascii=False,
                    indent=2,
                )
                + "\n",
                encoding="utf-8",
            )
            self._write_archive(solution_io, archive)
            bundle = ExtensionBundle(
                package_ref=ResourceRef(uri=str(io_path(output_root / archive.name))),
                deployment_manifest_ref=ResourceRef(uri=str(io_path(output_root / deployment_manifest.name))),
                extension_id=metadata["extension_id"],
                provider_id=metadata["provider_id"],
                profiles=metadata["profiles"],
            )
            return bundle, ValidationResult(
                check=ValidationCheck.EXTENSION_PACKAGE,
                passed=True,
                duration_ms=int((time.monotonic() - started) * 1000),
                summary="Swarm extension bundle contract passed",
            )
        except (OSError, ValueError, KeyError, TypeError) as exc:
            return None, ValidationResult(
                check=ValidationCheck.EXTENSION_PACKAGE,
                passed=False,
                duration_ms=int((time.monotonic() - started) * 1000),
                summary=f"Swarm extension bundle contract failed: {exc}",
            )

    def _validate(self, solution_root: Path) -> dict[str, object]:
        package_root = solution_root / "src" / "scheduling_agent_solution"
        extension_root = package_root / "swarm_extension"
        required = [
            solution_root / "pyproject.toml",
            package_root / "manifest.json",
            package_root / "package.py",
            package_root / "profiles.py",
            extension_root / "extension.yaml",
            extension_root / "extension.py",
        ]
        missing = [str(path.relative_to(solution_root)) for path in required if not path.is_file()]
        if missing:
            raise ExtensionPackagingError("missing required extension files: " + ", ".join(missing))

        pyproject = tomllib.loads(required[0].read_text(encoding="utf-8"))
        entry_points = (
            pyproject.get("project", {}).get("entry-points", {}).get("jiuwenswarm.extension_search_paths", {})
        )
        if "scheduling-agent" not in entry_points:
            raise ExtensionPackagingError("missing jiuwenswarm.extension_search_paths entry point")

        manifest = json.loads(required[1].read_text(encoding="utf-8"))
        if manifest.get("packageType") != "agent_template":
            raise ExtensionPackagingError("manifest packageType must be agent_template")
        profiles = manifest.get("metadata", {}).get("profiles")
        if profiles != list(self.required_profiles):
            raise ExtensionPackagingError("manifest must declare direct, room_participant and room_host")

        extension_yaml = required[4].read_text(encoding="utf-8")
        if f"id: {self.extension_id}" not in extension_yaml:
            raise ExtensionPackagingError("unexpected extension id")

        profile_namespace = runpy.run_path(str(required[3]))
        resolve_profile = profile_namespace.get("resolve_profile")
        if not callable(resolve_profile):
            raise ExtensionPackagingError("profiles.py does not expose resolve_profile")
        for profile in self.required_profiles:
            resolve_profile(profile)

        manifest_skills = {
            Path(item["dir"]).name
            for item in manifest.get("skills", [])
            if isinstance(item, dict) and isinstance(item.get("dir"), str)
        }
        actual_skills = {path.parent.name for path in (package_root / "skills").glob("*/SKILL.md")}
        missing_skill_files = manifest_skills - actual_skills
        if missing_skill_files:
            raise ExtensionPackagingError("manifest declares missing skills: " + ", ".join(sorted(missing_skill_files)))
        direct_skills = set(resolve_profile("direct").skills)
        adaptation_skills = actual_skills & {"customer_rules", "evaluation_guidance"}
        undeclared_adaptations = adaptation_skills - manifest_skills
        if undeclared_adaptations:
            raise ExtensionPackagingError(
                "adaptation skills are not declared in manifest: " + ", ".join(sorted(undeclared_adaptations))
            )
        disabled_adaptations = adaptation_skills - direct_skills
        if disabled_adaptations:
            raise ExtensionPackagingError(
                "adaptation skills are not enabled for direct profile: " + ", ".join(sorted(disabled_adaptations))
            )
        return {
            "extension_id": self.extension_id,
            "provider_id": self.provider_id,
            "profiles": list(self.required_profiles),
        }

    @staticmethod
    def _write_archive(solution_root: Path, archive: Path) -> None:
        excluded_parts = {".git", ".pytest_cache", "__pycache__", ".venv", "dist"}
        with ZipFile(archive, "w", ZIP_DEFLATED) as bundle:
            for path in sorted(solution_root.rglob("*")):
                relative = path.relative_to(solution_root)
                if not path.is_file() or any(part in excluded_parts for part in relative.parts):
                    continue
                if path.suffix in {".pyc", ".pyo"}:
                    continue
                bundle.write(path, relative.as_posix())
