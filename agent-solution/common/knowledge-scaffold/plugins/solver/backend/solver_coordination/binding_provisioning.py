# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Deployment-default Solver Service binding revisions."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import replace
import hashlib
import logging
from typing import Any

from .bindings import (
    BINDING_INCOMPATIBLE,
    BINDING_UNAVAILABLE,
    DEPLOYMENT_DEFAULT_REVISION_PREFIX,
    BindingContractError,
    BindingRequirement,
    SolverBindingRevision,
    binding_matches,
)
from .canonical import canonical_json_bytes
from .connectors.endpoint_policy import EndpointPolicy
from .connectors.helpers import capability_fingerprint
from .connectors.ortools import API_VERSION, PROBLEM_TYPE, PROBLEM_VERSION

logger = logging.getLogger(__name__)

_LIMIT_NAMES = ("max_payload_bytes", "max_solve_time_ms", "max_workers")
_PROBE_FINGERPRINT = "sha256:" + "0" * 64


def _public_family(capabilities: Any) -> Mapping[str, Any] | None:
    families = capabilities.get("problem_families") if isinstance(capabilities, Mapping) else None
    for family in families or ():
        if not isinstance(family, Mapping) or family.get("name") != PROBLEM_TYPE:
            continue
        if family.get("versions") == [PROBLEM_VERSION]:
            return family
    return None


class DeploymentDefaultBindingProvisioner:
    """Register the deployment's own Solver Service for a workspace.

    The configuration is assembled from deployment settings plus the live
    capability descriptor, so its fingerprint and limits describe the service
    that answers now.  The revision id is derived from the configuration: the
    same service always maps to the same immutable row, and a service upgrade
    adds a new row instead of rewriting the one that earlier jobs reference.
    """

    def __init__(
        self,
        *,
        store: Any,
        connector: Any,
        endpoint: str,
        credential_ref: str,
        endpoint_policy: EndpointPolicy,
    ) -> None:
        self.store = store
        self.connector = connector
        self.endpoint_policy = endpoint_policy
        # Validate the deployment settings once, at assembly time.
        self._prospective = SolverBindingRevision.from_configuration(
            revision_id=DEPLOYMENT_DEFAULT_REVISION_PREFIX + "probe",
            workspace_id="deployment",
            configuration=self._configuration(
                endpoint=endpoint,
                credential_ref=credential_ref,
                fingerprint=_PROBE_FINGERPRINT,
                limits=dict.fromkeys(_LIMIT_NAMES, 1),
            ),
            endpoint_policy=endpoint_policy,
        )
        self.endpoint = self._prospective.endpoint
        self.credential_ref = self._prospective.service_credential_ref

    def serves(self, requirement: BindingRequirement) -> bool:
        """Whether a provisioned revision could serve ``requirement``, judged locally.

        Limits and the capability fingerprint are read from the live service
        when the revision is provisioned, so readiness can only check the
        family, version and declared capabilities here.
        """

        return binding_matches(
            self._prospective,
            replace(requirement, limits=None, capability_fingerprint=None),
        )

    @staticmethod
    def _configuration(
        *,
        endpoint: str,
        credential_ref: str,
        fingerprint: str,
        limits: Mapping[str, Any],
    ) -> dict[str, Any]:
        return {
            "endpoint": endpoint,
            "connector_type": "ortools",
            "service_api_version": API_VERSION,
            "service_credential_ref": credential_ref,
            "capability_fingerprint": fingerprint,
            "allowed_families": {PROBLEM_TYPE: [PROBLEM_VERSION]},
            "neutral_limits": dict(limits),
            "execution_profile_ref": None,
            "enabled": True,
        }

    def provision(self, *, workspace_id: str) -> dict[str, Any]:
        try:
            live = self.connector.capabilities(
                binding={
                    "endpoint": self.endpoint,
                    "service_credential_ref": self.credential_ref,
                }
            )
        except Exception as exc:
            raise BindingContractError(
                "deployment default solver service is unavailable", code=BINDING_UNAVAILABLE
            ) from exc
        family = _public_family(live)
        raw_limits = family.get("limits") if family is not None else None
        if not isinstance(raw_limits, Mapping):
            raise BindingContractError(
                "deployment default solver service has no supported problem family",
                code=BINDING_INCOMPATIBLE,
            )
        limits = {}
        for name in _LIMIT_NAMES:
            limits[name] = raw_limits.get(name)
        configuration = self._configuration(
            endpoint=self.endpoint,
            credential_ref=self.credential_ref,
            fingerprint=capability_fingerprint(live),
            limits=limits,
        )
        revision_id = (
            DEPLOYMENT_DEFAULT_REVISION_PREFIX
            + hashlib.sha256(canonical_json_bytes(configuration)).hexdigest()[:32]
        )
        existing = self.store.get_binding_revision(revision_id, workspace_id=workspace_id)
        record = self.store.register_connector_binding_revision(
            workspace_id=workspace_id,
            binding_revision_id=revision_id,
            configuration=configuration,
            endpoint_policy=self.endpoint_policy,
        )
        if existing is None:
            logger.info(
                "Registered deployment default solver binding %s for workspace %s",
                revision_id,
                workspace_id,
            )
        return record


__all__ = ["DeploymentDefaultBindingProvisioner"]
