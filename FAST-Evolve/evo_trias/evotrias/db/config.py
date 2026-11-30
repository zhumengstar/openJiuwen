# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Per-run configuration, persisted as ``config.json``.

Written once by ``configure_run`` (caller arguments plus environment
overrides, frozen for the run) and read by every controller construction.
Everything is a default today; per-run customisation lands through the
``configure_run`` interface later.
"""

from __future__ import annotations

from dataclasses import dataclass, field

from evotrias.db import paths
from evotrias.db.base import DBObject


@dataclass
class ParentSelectionConfig:
    """Configuration for the lineage-aware parent selector.

    The selector first chooses a lineage using a soft-island policy, then picks
    a concrete record inside that lineage using local UCB.  The ``*_start`` and
    ``*_end`` values are annealed by search progress in ``[0, 1]``.
    """

    tau_start: float = 1.5
    tau_end: float = 0.5
    c_local_start: float = 1.5
    c_local_end: float = 0.5
    p_exploit: float = 0.7
    quality_bonus_strength: float = 0.3
    elite_rank_fraction: float = 0.15
    elite_selection_shield: float = 0.6


@dataclass
class InspirationSelectionConfig:
    """Configuration for Boltzmann inspiration sampling with migration."""

    inspiration_sample_num: int = 3
    p_migrate: float = 0.2
    foreign_elite_num: int = 2
    T_start: float = 1.5
    T_end: float = 0.5


@dataclass
class RunBudgetConfig:
    """Hard run limits that stop task replenishment."""

    max_total_tasks: int = 100
    max_time_seconds: float | None = None


@dataclass
class SchedulerConfig:
    """Task-pool shape confirmed at configure_run time.

    ``lineage_root_number`` is the number of initial exploration directions
    and therefore the number of lineage roots the run establishes.  It bounds
    the root phase: at most this many tasks are minted before all of them must
    finish (the root barrier).  ``max_concurrent_tasks`` is the in-flight task
    target that holds in every phase, root phase included.  The two are
    deliberately independent knobs.
    """

    lineage_root_number: int = 4
    max_concurrent_tasks: int = 4


@dataclass
class PlateauConfig:
    """Configuration for fitness-plateau detection."""

    window: int = 5
    improvement_threshold: float = 0.0
    patience: int = 4


@dataclass
class MetaEvolveConfig:
    """Configuration for lightweight meta-guidance control."""

    enabled: bool = True
    guidance_num_to_generate: int = 3
    guidance_max_uses: int = 2


@dataclass
class NotesConfig:
    """Configuration for run-local Notes: when to request them and how to select them.

    Rounds between ``active_start_round`` and ``active_end_round`` anneal the
    quantile and best-ratio thresholds linearly from ``*_start`` to ``*_end``.
    """

    enabled: bool = True
    warmup_tasks: int = 10
    active_start_round: int = 11
    active_end_round: int = 50
    delta_quantile_start: float = 0.80
    delta_quantile_end: float = 0.60
    delta_threshold_min: float = 0.02
    delta_threshold_max: float = 0.05
    positive_best_ratio_start: float = 0.80
    positive_best_ratio_end: float = 1.00
    pos_neg_target: int = 5
    error_prompt_limit: int = 10


@dataclass
class ShinkaConfig:
    """Configuration for optional ShinkaEvolve engine integration.

    Enables ShinkaEvolve multi-island SQLite database synchronization, island-based
    parent/inspiration sampling, Bandit LLM model routing (``AsymmetricUCB`` /
    ``ThompsonSampler`` / ``FixedSampler``), and embedding-based novelty rejection
    sampling.
    """

    enabled: bool = False
    parent_selection_backend: str = "evotrias"
    num_islands: int = 2
    archive_size: int = 40
    parent_selection_strategy: str = "weighted"
    island_selection_strategy: str = "uniform"
    migration_interval: int = 10
    migration_rate: float = 0.0
    enable_dynamic_islands: bool = True
    stagnation_threshold: int = 20
    novelty_enabled: bool = False
    novelty_similarity_threshold: float = 0.95
    novelty_max_attempts: int = 3
    novelty_reject_from_pool: bool = False
    embedding_dim: int = 64
    bandit_enabled: bool = False
    bandit_strategy: str = "asymmetric_ucb"
    model_arms: list[str] = field(default_factory=list)
    bandit_exploration_coef: float = 1.0
    bandit_epsilon: float = 0.2
    bandit_cost_aware_coef: float = 0.0
    bandit_failure_memory: float = 10.0
    shinka_repo_path: str = ""


@dataclass
class GepaConfig:
    """Configuration for optional GEPA Pareto selection & reflective traces."""

    enabled: bool = False
    pareto_parent_enabled: bool = False
    reflective_dataset_enabled: bool = True
    seed: int = 42
    metric_keys: list[str] = field(default_factory=list)
    max_trace_chars: int = 2000
    gepa_repo_path: str = ""


@dataclass
class CascadeConfig:
    """Configuration for optional OpenEvolve fail-fast cascade evaluation & artifacts."""

    enabled: bool = False
    fail_fast: bool = True
    stage_names: list[str] = field(default_factory=lambda: ["stage1", "stage2", "stage3"])
    stage_weights: list[float] = field(default_factory=lambda: [0.2, 0.3, 0.5])
    stage_thresholds: list[float] = field(default_factory=lambda: [0.0, 0.0, 0.0])
    capture_artifacts: bool = True
    max_artifact_bytes: int = 16384
    openevolve_repo_path: str = ""


@dataclass
class DgmConfig:
    """Configuration for optional Darwin Godel Machine stepping-stone & diagnosis."""

    enabled: bool = False
    stepping_stone_enabled: bool = False
    seed: int = 42
    sigmoid_scale: float = 10.0
    sigmoid_midpoint: float = 0.5
    child_decay_power: float = 1.0
    diagnosis_enabled: bool = True
    min_score_for_pool: float | None = None
    dgm_repo_path: str = ""


class Config(DBObject):
    """Top-level run configuration grouped by solver.

    Only ``configure_run`` writes this file, so a non-empty ``created_at`` is
    how a second ``configure_run`` for the same run is recognised.
    """

    parent_selection: ParentSelectionConfig = field(default_factory=ParentSelectionConfig)
    inspiration: InspirationSelectionConfig = field(default_factory=InspirationSelectionConfig)
    budget: RunBudgetConfig = field(default_factory=RunBudgetConfig)
    plateau: PlateauConfig = field(default_factory=PlateauConfig)
    meta_evolve: MetaEvolveConfig = field(default_factory=MetaEvolveConfig)
    scheduler: SchedulerConfig = field(default_factory=SchedulerConfig)
    notes: NotesConfig = field(default_factory=NotesConfig)
    shinka: ShinkaConfig = field(default_factory=ShinkaConfig)
    gepa: GepaConfig = field(default_factory=GepaConfig)
    cascade: CascadeConfig = field(default_factory=CascadeConfig)
    dgm: DgmConfig = field(default_factory=DgmConfig)

    def __init__(self, run_id: str):
        super().__init__(paths.run_dir(run_id) / paths.CONFIG)
