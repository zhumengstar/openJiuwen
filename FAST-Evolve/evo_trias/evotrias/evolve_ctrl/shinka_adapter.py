# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Bridge integrating SakanaAI ShinkaEvolve capabilities into EvoTrias.

This adapter connects three SOTA capabilities from ``shinka-evolve`` into the
stateless ``evotrias.evolve_ctrl`` lifecycle without changing the downward
dependency boundary (``mcp -> evolve_ctrl -> db``):

1. **Multi-model Bandit routing** (``AsymmetricUCB``, ``ThompsonSampler``,
   ``FixedSampler``) with atomic strict-JSON state persistence per run.
2. **Multi-island SQLite program database synchronization & sampling** via
   ``shinka.database.ProgramDatabase`` (island assignment, stagnation-driven
   dynamic islands, archive & top-k inspirations, migration).
3. **Embedding-based novelty gate** via ``shinka.core.novelty_judge.NoveltyJudge``
   paired with a deterministic AST/lexical embedder (or custom embedder) so
   near-duplicate proposals are detected before wasting budget.
"""

from __future__ import annotations

import ast
import hashlib
import importlib
import math
import re
import sys
import tempfile
from collections.abc import Callable
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from evotrias.db import paths
from evotrias.db.attempts import AttemptRecord, Attempts
from evotrias.db.config import Config, ShinkaConfig
from evotrias.evolve_ctrl._oss_common import resolve_repo_candidates
from evotrias.evolve_ctrl.success_pool import SuccessPool, SuccessRecord
from evotrias.logger import logger

SHINKA_REPO_ENV = "SHINKA_REPO_PATH"
_TOKEN_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*|\d+|[^\sA-Za-z0-9_]")


class ShinkaUnavailableError(RuntimeError):
    """Raised when ShinkaEvolve features are enabled but ``shinka`` cannot be imported."""


@dataclass(frozen=True)
class ShinkaRuntime:
    """Lazy-loaded handle to required ShinkaEvolve classes."""

    Program: Any
    ProgramDatabase: Any
    DatabaseConfig: Any
    AsymmetricUCB: Any
    ThompsonSampler: Any
    FixedSampler: Any
    read_bandit_state: Any
    NoveltyJudge: Any


def ensure_shinka_imported(repo_path: str | None = None) -> ShinkaRuntime:
    """Import ``shinka`` modules, adding a configured local checkout if needed."""
    candidate_paths = resolve_repo_candidates(
        repo_path=repo_path or "",
        env_var=SHINKA_REPO_ENV,
        sibling_dir="ShinkaEvolve",
    )

    try:
        return _import_shinka_runtime()
    except ImportError as first_error:
        for candidate in candidate_paths:
            if (candidate / "shinka" / "__init__.py").is_file():
                candidate_str = str(candidate)
                if candidate_str not in sys.path:
                    sys.path.insert(0, candidate_str)
                try:
                    return _import_shinka_runtime()
                except ImportError:
                    continue
        raise ShinkaUnavailableError(
            "ShinkaEvolve is enabled but 'shinka' is not importable. Install "
            "shinka-evolve (e.g. `uv pip install -e /path/to/ShinkaEvolve`) or set "
            f"{SHINKA_REPO_ENV}."
        ) from first_error


def _import_shinka_runtime() -> ShinkaRuntime:
    novelty_mod = importlib.import_module("shinka.core.novelty_judge")
    db_mod = importlib.import_module("shinka.database")
    bandit_state_mod = importlib.import_module("shinka.llm.bandit_state")
    prioritization_mod = importlib.import_module("shinka.llm.prioritization")

    return ShinkaRuntime(
        Program=db_mod.Program,
        ProgramDatabase=db_mod.ProgramDatabase,
        DatabaseConfig=db_mod.DatabaseConfig,
        AsymmetricUCB=prioritization_mod.AsymmetricUCB,
        ThompsonSampler=prioritization_mod.ThompsonSampler,
        FixedSampler=prioritization_mod.FixedSampler,
        read_bandit_state=bandit_state_mod.read_bandit_state,
        NoveltyJudge=novelty_mod.NoveltyJudge,
    )


def compute_code_embedding(code_text: str, *, dim: int = 64) -> list[float]:
    """Compute a deterministic L2-normalized structural/lexical embedding vector.

    Combines Python AST parent-child bigrams (falling back cleanly for non-Python
    artifacts) with lexical token unigrams/bigrams and character 3-grams using
    signed feature hashing so ``ProgramDatabase.compute_similarity`` works offline
    with zero external embedding credentials.
    """
    dim = max(int(dim), 8)
    vector = [0.0] * dim
    text = (code_text or "").strip()
    if not text:
        return vector

    features: list[tuple[str, float]] = []
    try:
        tree = ast.parse(text)
    except SyntaxError:
        tree = None

    if tree is not None:
        for parent in ast.walk(tree):
            p_name = type(parent).__name__
            features.append((f"ast:{p_name}", 1.5))
            for child in ast.iter_child_nodes(parent):
                features.append((f"ast_edge:{p_name}->{type(child).__name__}", 2.0))

    tokens = _TOKEN_RE.findall(text)
    for token in tokens:
        features.append((f"tok:{token}", 1.0))
    for i in range(len(tokens) - 1):
        features.append((f"tok2:{tokens[i]}|{tokens[i + 1]}", 0.75))

    compact = " ".join(text.split())
    if len(compact) >= 3:
        for i in range(len(compact) - 2):
            features.append((f"c3:{compact[i:i + 3]}", 0.25))

    for feature, weight in features:
        digest = hashlib.blake2b(feature.encode("utf-8"), digest_size=8).digest()
        raw = int.from_bytes(digest, "little")
        bucket = raw % dim
        sign = 1.0 if ((raw >> 63) & 1) == 0 else -1.0
        vector[bucket] += sign * weight

    norm = math.sqrt(sum(v * v for v in vector))
    if norm <= 1e-12:
        return vector
    return [v / norm for v in vector]


def read_artifact_source_text(artifact_ref: str) -> str | None:
    """Resolve candidate source text from a file or candidate directory reference."""
    raw_ref = (artifact_ref or "").strip()
    if not raw_ref:
        return None
    path = Path(raw_ref).expanduser()
    if not path.is_absolute():
        path = Path.cwd() / path
    if path.is_file():
        try:
            return path.read_text(encoding="utf-8")
        except OSError:
            return None
    if path.is_dir():
        for name in ("solution.py", "main.py", "program.py", "initial_program.py"):
            candidate = path / name
            if candidate.is_file():
                try:
                    return candidate.read_text(encoding="utf-8")
                except OSError:
                    return None
    return None


def _read_artifact_source(attempt: AttemptRecord) -> str:
    """Resolve candidate source text from ``artifact_ref``, falling back to attempt metadata."""
    source = read_artifact_source_text(attempt.artifact_ref)
    if source is not None:
        return source

    payload = {
        "task_id": attempt.task_id,
        "artifact_ref": attempt.artifact_ref,
        "sketch": attempt.sketch or "",
        "metrics": dict((attempt.verification_result or {}).get("metrics") or {}),
    }
    return f"# artifact_ref: {payload['artifact_ref']}\n# summary: {payload['sketch']}\n"


def _database_config(run_id: str, shinka_cfg: ShinkaConfig, runtime: ShinkaRuntime) -> Any:
    db_path = paths.run_dir(run_id) / paths.SHINKA_DB
    return runtime.DatabaseConfig(
        db_path=str(db_path),
        num_islands=max(int(shinka_cfg.num_islands), 1),
        archive_size=max(int(shinka_cfg.archive_size), 1),
        parent_selection_strategy=shinka_cfg.parent_selection_strategy,
        island_selection_strategy=shinka_cfg.island_selection_strategy,
        migration_interval=max(int(shinka_cfg.migration_interval), 0),
        migration_rate=max(float(shinka_cfg.migration_rate), 0.0),
        enable_dynamic_islands=bool(shinka_cfg.enable_dynamic_islands),
        stagnation_threshold=max(int(shinka_cfg.stagnation_threshold), 1),
    )


@contextmanager
def open_shinka_database(run_id: str, shinka_cfg: ShinkaConfig):
    """Context manager opening and cleanly closing the run's Shinka SQLite DB."""
    runtime = ensure_shinka_imported(shinka_cfg.shinka_repo_path or None)
    db_cfg = _database_config(run_id, shinka_cfg, runtime)
    db = runtime.ProgramDatabase(config=db_cfg, embedding_model="", read_only=False)
    try:
        yield db, runtime
    finally:
        db.close()


class ShinkaBanditRouter:
    """Persistent Bandit model router backed by ``shinka.llm.prioritization``."""

    def __init__(self, run_id: str, config: ShinkaConfig, *, seed: int | None = None):
        if not config.model_arms:
            raise ValueError("ShinkaConfig.model_arms must contain at least one model arm.")
        self.run_id = run_id
        self.config = config
        self.state_path = paths.run_dir(run_id) / paths.SHINKA_BANDIT_STATE
        self.runtime = ensure_shinka_imported(config.shinka_repo_path or None)
        self.bandit = self._build_bandit(seed=seed)
        if self.state_path.is_file():
            state = self.runtime.read_bandit_state(self.state_path)
            self.bandit.set_state(state)

    def _build_bandit(self, *, seed: int | None) -> Any:
        strategy = (self.config.bandit_strategy or "asymmetric_ucb").strip().lower()
        arms = list(self.config.model_arms)
        failure_memory = float(self.config.bandit_failure_memory)

        if strategy == "thompson":
            return self.runtime.ThompsonSampler(
                arm_names=arms,
                seed=seed,
                epsilon=float(self.config.bandit_epsilon),
                failure_memory=failure_memory,
            )
        if strategy == "fixed":
            return self.runtime.FixedSampler(
                arm_names=arms,
                seed=seed,
                failure_memory=failure_memory,
            )
        if strategy == "asymmetric_ucb":
            return self.runtime.AsymmetricUCB(
                arm_names=arms,
                seed=seed,
                exploration_coef=float(self.config.bandit_exploration_coef),
                epsilon=float(self.config.bandit_epsilon),
                cost_aware_coef=float(self.config.bandit_cost_aware_coef),
                failure_memory=failure_memory,
            )
        raise ValueError(f"Unsupported Shinka bandit_strategy: {self.config.bandit_strategy!r}")

    def select_arm(self, *, baseline_fitness: float | None = None) -> dict[str, Any]:
        """Sample a model arm, record submission, persist state, and return diagnostics."""
        if baseline_fitness is not None:
            self.bandit.set_baseline_score(float(baseline_fitness))
        one_hot, probs = self.bandit.select_llm()
        chosen_idx = int(one_hot.argmax())
        arm = self.config.model_arms[chosen_idx]
        self.bandit.update_submitted(arm)
        self.save()
        return {
            "arm": arm,
            "probability": float(probs[chosen_idx]),
            "probabilities": {name: float(p) for name, p in zip(self.config.model_arms, probs)},
            "strategy": self.config.bandit_strategy,
        }

    def record_outcome(
        self,
        arm: str,
        *,
        success: bool,
        fitness: float | None,
        parent_fitness: float | None = None,
        baseline_fitness: float | None = None,
        cost: float | None = None,
    ) -> dict[str, Any]:
        """Feed attempt outcome back to the Bandit arm and persist state atomically."""
        if arm not in self.config.model_arms:
            logger.warning(f"run {self.run_id}: unknown model_arm {arm!r} ignored by ShinkaBanditRouter")
            return {"updated": False, "reason": "unknown_arm", "arm": arm}

        if baseline_fitness is not None:
            self.bandit.set_baseline_score(float(baseline_fitness))

        if success and fitness is not None and math.isfinite(float(fitness)):
            self.bandit.update_delivered(arm)
            self.bandit.update(arm, float(fitness), baseline=parent_fitness)
            if cost is not None and math.isfinite(float(cost)):
                self.bandit.update_cost(arm, float(cost))
        else:
            self.bandit.update_failed(
                arm,
                cost=float(cost) if cost is not None and math.isfinite(float(cost)) else 0.0,
            )

        self.save()
        return {"updated": True, "arm": arm, "summary": self.summary()}

    def save(self) -> None:
        self.bandit.save_state(self.state_path)

    def summary(self) -> dict[str, Any]:
        """Return JSON-serializable arm statistics for observability and reports."""
        arms = list(self.config.model_arms)
        probs = [float(x) for x in self.bandit.posterior()]
        reliability = [float(x) for x in self.bandit.reliability()]
        n_submitted = [float(x) for x in getattr(self.bandit, "n_submitted", [0.0] * len(arms))]
        n_completed = [float(x) for x in getattr(self.bandit, "n_completed", [0.0] * len(arms))]
        n_failed = [float(x) for x in getattr(self.bandit, "n_failed", [0.0] * len(arms))]
        total_costs = [float(x) for x in getattr(self.bandit, "total_costs", [0.0] * len(arms))]

        return {
            "strategy": self.config.bandit_strategy,
            "baseline": float(getattr(self.bandit, "_baseline", 0.0)),
            "arms": [
                {
                    "arm": arm,
                    "posterior_prob": probs[idx],
                    "reliability": reliability[idx],
                    "n_submitted": n_submitted[idx],
                    "n_completed": n_completed[idx],
                    "n_failed": n_failed[idx],
                    "total_cost": total_costs[idx],
                }
                for idx, arm in enumerate(arms)
            ],
        }


class ShinkaEvolutionBridge:
    """Coordinates ShinkaEvolve ProgramDatabase, Island sampling, and NoveltyGate for a run."""

    def __init__(
        self,
        run_id: str,
        config: ShinkaConfig,
        *,
        embed_fn: Callable[[str], list[float]] | None = None,
    ):
        self.run_id = run_id
        self.config = config
        self.embed_fn = embed_fn or (lambda code: compute_code_embedding(code, dim=config.embedding_dim))

    def sync_all_attempts(
        self,
        attempts: Attempts | None = None,
        *,
        code_overrides: dict[str, str] | None = None,
    ) -> int:
        """Idempotently sync any unsynced EvoTrias attempts into Shinka ProgramDatabase."""
        attempt_log = attempts or Attempts(self.run_id)
        rows = list(attempt_log)
        overrides = code_overrides or {}
        # Prefer syncing successful entries and final attempts chronologically so
        # Shinka island assignment places roots cleanly before descendants.
        by_task: dict[str, AttemptRecord] = {}
        for attempt in rows:
            prev = by_task.get(attempt.task_id)
            if prev is None or (attempt.in_success_pool and not prev.in_success_pool):
                by_task[attempt.task_id] = attempt

        added = 0
        with open_shinka_database(self.run_id, self.config) as (db, runtime):
            for task_id, attempt in by_task.items():
                if db.get(task_id) is not None:
                    continue
                self._insert_attempt(db, runtime, attempt, code_text=overrides.get(task_id))
                added += 1
        return added

    def _insert_attempt(
        self,
        db: Any,
        runtime: Any,
        attempt: AttemptRecord,
        *,
        code_text: str | None = None,
        embedding: list[float] | None = None,
    ) -> Any:
        code = code_text if code_text is not None else _read_artifact_source(attempt)
        vec = embedding if embedding is not None else self.embed_fn(code)
        verification = attempt.verification_result or {}
        raw_fitness = verification.get("fitness")
        try:
            score = float(raw_fitness) if raw_fitness is not None else 0.0
        except (TypeError, ValueError):
            score = 0.0
        if not math.isfinite(score):
            score = 0.0

        correct = bool(attempt.in_success_pool)
        program = runtime.Program(
            id=attempt.task_id,
            code=code,
            language="python",
            parent_id=attempt.parent_id if attempt.parent_id and db.get(attempt.parent_id) is not None else None,
            generation=int(attempt.generation or 0),
            combined_score=score,
            public_metrics=dict(verification.get("metrics") or {}),
            text_feedback=str(verification.get("summary") or verification.get("feedback") or ""),
            correct=correct,
            embedding=vec,
            metadata={
                "artifact_ref": attempt.artifact_ref,
                "attempt_id": attempt.id,
                "meta_guidance_id": attempt.meta_guidance_id,
            },
        )
        db.add(program, verbose=False, defer_maintenance=False)
        return program

    def evaluate_novelty(
        self,
        code_text: str,
        *,
        parent_id: str | None = None,
        island_idx: int | None = None,
        novelty_llm_client: Any = None,
    ) -> dict[str, Any]:
        """Assess code novelty against existing programs in the target Shinka island."""
        embedding = self.embed_fn(code_text)
        with open_shinka_database(self.run_id, self.config) as (db, runtime):
            judge = runtime.NoveltyJudge(
                novelty_llm_client=novelty_llm_client,
                language="python",
                similarity_threshold=float(self.config.novelty_similarity_threshold),
                max_novelty_attempts=1,
            )

            parent_program = db.get(parent_id) if parent_id else None
            if parent_program is None:
                target_island = self._resolve_island_for_novelty(db, island_idx)
                if target_island is not None:
                    db.cursor.execute(
                        "SELECT * FROM programs WHERE island_idx = ? AND correct = 1 ORDER BY combined_score DESC LIMIT 1",
                        (target_island,),
                    )
                    row = db.cursor.fetchone()
                    if row is not None:
                        parent_program = db._program_from_row(row)

            if parent_program is None:
                return {
                    "checked": False,
                    "accepted": True,
                    "max_similarity": 0.0,
                    "threshold": float(self.config.novelty_similarity_threshold),
                    "island_idx": island_idx,
                    "similarity_scores": [],
                    "reason": "no_reference_program_in_shinka_db",
                }

            effective_island = island_idx if island_idx is not None else parent_program.island_idx
            if effective_island is None:
                return {
                    "checked": False,
                    "accepted": True,
                    "max_similarity": 0.0,
                    "threshold": float(self.config.novelty_similarity_threshold),
                    "island_idx": None,
                    "similarity_scores": [],
                    "reason": "parent_has_no_island",
                }

            if parent_program.island_idx is None:
                parent_program.island_idx = effective_island

            # Ensure check works even before all islands finish initializing so
            # single-island deduplication is still active when similarity exceeds threshold.
            scores = db.compute_similarity(embedding, effective_island)
            if not scores:
                return {
                    "checked": False,
                    "accepted": True,
                    "max_similarity": 0.0,
                    "threshold": float(self.config.novelty_similarity_threshold),
                    "island_idx": effective_island,
                    "similarity_scores": [],
                    "reason": "no_embeddings_in_island",
                }

            if novelty_llm_client is not None:
                with tempfile.NamedTemporaryFile("w", suffix=".py", encoding="utf-8") as tmp:
                    tmp.write(code_text)
                    tmp.flush()
                    accepted, metadata = judge.assess_novelty_with_rejection_sampling(
                        tmp.name,
                        embedding,
                        parent_program,
                        db,
                    )
            else:
                accepted, metadata = judge.assess_novelty_with_rejection_sampling(
                    "<in-memory>",
                    embedding,
                    parent_program,
                    db,
                )

            return {
                "checked": True,
                "accepted": bool(accepted),
                "max_similarity": float(metadata.get("max_similarity", 0.0)),
                "threshold": float(self.config.novelty_similarity_threshold),
                "island_idx": effective_island,
                "similarity_scores": [float(s) for s in metadata.get("similarity_scores", [])],
                "explanation": str(metadata.get("novelty_explanation", "")),
                "cost": float(metadata.get("novelty_total_cost", 0.0)),
                "reason": "accepted" if accepted else "similarity_exceeded_threshold",
            }

    @staticmethod
    def _resolve_island_for_novelty(db: Any, requested_island: int | None) -> int | None:
        if requested_island is not None:
            return requested_island
        if db.island_manager is None:
            return 0
        initialized = db.island_manager.get_initialized_islands()
        if initialized:
            return initialized[0]
        pops = db.island_manager.get_island_populations()
        return next(iter(pops)) if pops else None

    def select_parent_and_inspirations(
        self,
        pool: SuccessPool,
    ) -> tuple[SuccessRecord | None, list[dict[str, Any]], dict[str, Any]]:
        """Sample parent and archive/top-k inspirations using Shinka ProgramDatabase."""
        if pool.is_empty():
            return None, [], {"backend": "shinka", "reason": "empty_pool"}

        self.sync_all_attempts()
        with open_shinka_database(self.run_id, self.config) as (db, _runtime):
            if db._count_programs_in_db() == 0:
                return None, [], {"backend": "shinka", "reason": "empty_shinka_db"}

            parent_prog, archive_insp, top_k_insp = db.sample()
            parent_record = pool.get(parent_prog.id) or pool.get_best_record()
            if parent_record is None:
                return None, [], {"backend": "shinka", "reason": "parent_not_in_pool"}

            seen_ids = {parent_record.id}
            inspirations: list[dict[str, Any]] = []
            for source_tag, items in (("shinka_archive", archive_insp), ("shinka_top_k", top_k_insp)):
                for item in items:
                    if item.id in seen_ids:
                        continue
                    record = pool.get(item.id)
                    if record is None:
                        continue
                    seen_ids.add(item.id)
                    inspirations.append(
                        {
                            "inspiration_id": record.id,
                            "artifact_ref": record.artifact_ref,
                            "fitness": record.fitness,
                            "metrics": dict(record.metrics or {}),
                            "island_idx": item.island_idx,
                            "source": source_tag,
                        }
                    )

            island_pops = db.island_manager.get_island_populations() if db.island_manager else {}
            diagnostics = {
                "backend": "shinka",
                "island_idx": parent_prog.island_idx,
                "island_populations": {str(k): int(v) for k, v in sorted(island_pops.items())},
                "best_program_id": db.best_program_id,
                "inspiration_ids": [item["inspiration_id"] for item in inspirations],
            }
            return parent_record, inspirations, diagnostics

    def summary(self) -> dict[str, Any]:
        """Build JSON-serializable Shinka diagnostics from persisted DB and Bandit state."""
        result: dict[str, Any] = {
            "enabled": bool(self.config.enabled),
            "parent_selection_backend": self.config.parent_selection_backend,
            "novelty_enabled": bool(self.config.novelty_enabled),
            "bandit_enabled": bool(self.config.bandit_enabled),
        }
        db_path = paths.run_dir(self.run_id) / paths.SHINKA_DB
        if db_path.is_file():
            with open_shinka_database(self.run_id, self.config) as (db, _runtime):
                island_pops = db.island_manager.get_island_populations() if db.island_manager else {}
                result["database"] = {
                    "program_count": int(db._count_programs_in_db()),
                    "best_program_id": db.best_program_id,
                    "best_score_ever": db.best_score_ever,
                    "island_populations": {str(k): int(v) for k, v in sorted(island_pops.items())},
                    "parent_selection_strategy": self.config.parent_selection_strategy,
                    "island_selection_strategy": self.config.island_selection_strategy,
                }
        bandit_path = paths.run_dir(self.run_id) / paths.SHINKA_BANDIT_STATE
        if self.config.bandit_enabled and self.config.model_arms and bandit_path.is_file():
            result["bandit"] = ShinkaBanditRouter(self.run_id, self.config).summary()
        return result


def sync_attempt_on_record(
    run_id: str,
    config: Config,
    attempt: AttemptRecord,
    *,
    code_text: str | None = None,
) -> None:
    """Sync one newly recorded attempt into Shinka ProgramDatabase when enabled."""
    if not config.shinka.enabled:
        return
    overrides = {attempt.task_id: code_text} if code_text is not None else None
    ShinkaEvolutionBridge(run_id, config.shinka).sync_all_attempts(code_overrides=overrides)


def select_model_arm(run_id: str, *, baseline_fitness: float | None = None, seed: int | None = None) -> dict[str, Any]:
    """Convenience entry point to sample a Bandit model arm for a run."""
    config = Config(run_id)
    router = ShinkaBanditRouter(run_id, config.shinka, seed=seed)
    return router.select_arm(baseline_fitness=baseline_fitness)


def record_model_outcome(
    run_id: str,
    arm: str,
    *,
    success: bool,
    fitness: float | None,
    parent_fitness: float | None = None,
    baseline_fitness: float | None = None,
    cost: float | None = None,
) -> dict[str, Any]:
    """Convenience entry point to update Bandit arm statistics for a run."""
    config = Config(run_id)
    router = ShinkaBanditRouter(run_id, config.shinka)
    return router.record_outcome(
        arm,
        success=success,
        fitness=fitness,
        parent_fitness=parent_fitness,
        baseline_fitness=baseline_fitness,
        cost=cost,
    )


def check_candidate_novelty(
    run_id: str,
    code_text: str,
    *,
    parent_id: str | None = None,
    island_idx: int | None = None,
    novelty_llm_client: Any = None,
) -> dict[str, Any]:
    """Convenience entry point to evaluate candidate code novelty against the run's Shinka DB."""
    config = Config(run_id)
    bridge = ShinkaEvolutionBridge(run_id, config.shinka)
    return bridge.evaluate_novelty(
        code_text,
        parent_id=parent_id,
        island_idx=island_idx,
        novelty_llm_client=novelty_llm_client,
    )
