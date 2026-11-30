# -*- coding: utf-8 -*-
"""评测域模块（M2-A，REQ-0040—0045）：Episode Schema、Run manifest、指标分组。"""
from .episode import EPISODE_SCHEMA_VERSION, EpisodeCase, SUITES, SUITE_PLANNING, dimension_groups
from .independent_n import INDEPENDENT_N_SCHEMA_VERSION, ClientMapping, UnitRecord, independent_n_stats
from .manifest import build_version_manifest, manifest_hash
from .pair import (
    ADJUDICATION_DECISIONS,
    PAIR_SCHEMA_VERSION,
    PairAdjudication,
    PairContent,
    TimingRecord,
    pair_eligibility,
)
from .protocol import (
    PROTOCOL_SCHEMA_VERSION,
    EvaluationProtocol,
    canonical_hash,
    scope_matches_protocol,
)

__all__ = [
    "EPISODE_SCHEMA_VERSION",
    "EpisodeCase",
    "SUITES",
    "SUITE_PLANNING",
    "dimension_groups",
    "build_version_manifest",
    "manifest_hash",
    "INDEPENDENT_N_SCHEMA_VERSION",
    "ClientMapping",
    "UnitRecord",
    "independent_n_stats",
    "ADJUDICATION_DECISIONS",
    "PAIR_SCHEMA_VERSION",
    "PairAdjudication",
    "PairContent",
    "TimingRecord",
    "pair_eligibility",
    "PROTOCOL_SCHEMA_VERSION",
    "EvaluationProtocol",
    "canonical_hash",
    "scope_matches_protocol",
]
