# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Knowledge-package helpers available to plugins.

Functions resolve their Consumer implementation at call time so the facade
adds no import-order coupling and follows the host module if it is replaced.
"""

from __future__ import annotations

from typing import Any

from ontology.ontologies import SUPPORTED_ONTOLOGY_SCHEMA_VERSIONS


def get_ontology_manifest(*args: Any, **kwargs: Any) -> Any:
    from ontology import ontology_catalog

    return ontology_catalog.get_ontology_manifest(*args, **kwargs)


def validate_no_runtime_binding_data(*args: Any, **kwargs: Any) -> Any:
    from ontology import ontologies

    return ontologies.validate_no_runtime_binding_data(*args, **kwargs)


def ontology_mutation_lock(*args: Any, **kwargs: Any) -> Any:
    from ontology import mutation_lock

    return mutation_lock.ontology_mutation_lock(*args, **kwargs)


def build_package_content_revision(*args: Any, **kwargs: Any) -> Any:
    from ontology import view_cache

    return view_cache.build_package_content_revision(*args, **kwargs)


__all__ = [
    "SUPPORTED_ONTOLOGY_SCHEMA_VERSIONS",
    "build_package_content_revision",
    "get_ontology_manifest",
    "ontology_mutation_lock",
    "validate_no_runtime_binding_data",
]
