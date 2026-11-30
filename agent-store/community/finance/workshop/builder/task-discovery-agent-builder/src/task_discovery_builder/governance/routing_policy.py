"""Governed immutable routing-policy lifecycle and persistent bindings."""

from __future__ import annotations

from datetime import UTC, datetime

from pydantic import Field, field_validator, model_validator

from task_discovery_builder.routing_policy import (
    CompiledPolicy,
    PolicyEvaluation,
    PolicyVersion,
    RoundRoutingContext,
    compile_policy,
)
from task_discovery_builder.source import AccessContext

from .admission import ReleaseGovernance
from .canonical import stable_id
from .models import AdmissionState, EnvironmentTier, GovernanceModel
from .store import GovernanceStore


class RoutingPolicyDenied(RuntimeError):
    pass


class RoutingPolicyBinding(GovernanceModel):
    binding_id: str
    tenant_id: str
    purpose: str
    environment: EnvironmentTier
    policy_id: str
    policy_version: str
    policy_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    revision: int = Field(ge=1)
    fencing_token: int = Field(ge=1)
    previous_binding_id: str | None = None
    actor_id: str
    operation_key: str
    admission_id: str | None = None
    bound_at: datetime = Field(default_factory=lambda: datetime.now(UTC))

    @field_validator(
        "binding_id",
        "tenant_id",
        "purpose",
        "policy_id",
        "policy_version",
        "actor_id",
        "operation_key",
    )
    @classmethod
    def require_safe_id(cls, value: str) -> str:
        value = value.strip()
        if not value or len(value) > 160 or any(char.isspace() for char in value):
            raise ValueError("safe binding identifier required")
        return value

    @model_validator(mode="after")
    def admission_boundary(self) -> "RoutingPolicyBinding":
        if self.environment in {EnvironmentTier.PILOT, EnvironmentTier.PRODUCTION}:
            if self.admission_id is None:
                raise ValueError("pilot/production binding requires admission")
        return self


class RoutingPolicyRegistry:
    VERSION_FACT = "routing-policy-version"

    def __init__(self, store: GovernanceStore, release: ReleaseGovernance) -> None:
        self.store = store
        self.release = release

    @staticmethod
    def require(context: AccessContext, scope: str) -> None:
        if scope not in context.scopes:
            raise RoutingPolicyDenied(f"scope required: {scope}")

    @staticmethod
    def _version_id(policy_id: str, version: str) -> str:
        return f"{policy_id}:{version}"

    def publish_version(
        self,
        *,
        context: AccessContext,
        policy: PolicyVersion,
        source_catalog: tuple[str, ...],
    ) -> CompiledPolicy:
        self.require(context, "governance:routing:edit")
        if policy.tenant_id != context.tenant_id or policy.purpose != context.purpose:
            raise RoutingPolicyDenied("policy scope does not match access context")
        compiled = compile_policy(policy, source_catalog=source_catalog)
        self.store.put(
            tenant_id=context.tenant_id,
            fact_type=self.VERSION_FACT,
            fact_id=self._version_id(policy.policy_id, policy.version),
            value=policy,
        )
        return compiled

    def get_version(
        self,
        *,
        tenant_id: str,
        policy_id: str,
        version: str,
    ) -> PolicyVersion:
        return self.store.get(
            tenant_id=tenant_id,
            fact_type=self.VERSION_FACT,
            fact_id=self._version_id(policy_id, version),
            model=PolicyVersion,
        )

    def list_versions(self, context: AccessContext) -> tuple[PolicyVersion, ...]:
        self.require(context, "governance:routing:read")
        return self.store.list(
            tenant_id=context.tenant_id,
            fact_type=self.VERSION_FACT,
            model=PolicyVersion,
        )

    def preview(
        self,
        *,
        context: AccessContext,
        policy: PolicyVersion,
        source_catalog: tuple[str, ...],
        routing_context: RoundRoutingContext,
        visible_source_ids: tuple[str, ...],
    ) -> PolicyEvaluation:
        self.require(context, "governance:routing:read")
        if policy.tenant_id != context.tenant_id or policy.purpose != context.purpose:
            raise RoutingPolicyDenied("policy scope does not match access context")
        return compile_policy(policy, source_catalog=source_catalog).evaluate(
            routing_context, visible_source_ids
        )

    def current_binding(
        self,
        *,
        tenant_id: str,
        purpose: str,
        environment: EnvironmentTier,
    ) -> RoutingPolicyBinding:
        return self.store.get_policy_binding(
            tenant_id=tenant_id,
            purpose=purpose,
            environment=environment.value,
            model=RoutingPolicyBinding,
        )

    def activate(
        self,
        *,
        context: AccessContext,
        policy_id: str,
        version: str,
        source_catalog: tuple[str, ...],
        environment: EnvironmentTier,
        expected_revision: int,
        operation_key: str,
        admission_id: str | None = None,
    ) -> RoutingPolicyBinding:
        self.require(context, "governance:routing:publish")
        policy = self.get_version(
            tenant_id=context.tenant_id, policy_id=policy_id, version=version
        )
        if policy.purpose != context.purpose:
            raise RoutingPolicyDenied("policy purpose does not match access context")
        now = datetime.now(UTC)
        if policy.effective_from > now or (
            policy.effective_until is not None and policy.effective_until <= now
        ):
            raise RoutingPolicyDenied("routing policy is outside its effective window")
        compiled = compile_policy(policy, source_catalog=source_catalog)

        if environment in {EnvironmentTier.PILOT, EnvironmentTier.PRODUCTION}:
            if not admission_id:
                raise RoutingPolicyDenied("pilot/production activation requires admission")
            admission = self.release.current_admission(
                tenant_id=context.tenant_id, admission_id=admission_id
            )
            expected_policy = f"routing:{policy.policy_id}:{policy.version}"
            if (
                admission.status is not AdmissionState.APPROVED
                or admission.target_tier is not environment
                or admission.policy_version != expected_policy
            ):
                raise RoutingPolicyDenied("admission does not authorize this binding")

        try:
            previous = self.current_binding(
                tenant_id=context.tenant_id,
                purpose=context.purpose,
                environment=environment,
            )
        except KeyError:
            previous = None
        binding_id = stable_id(
            "routing-binding",
            {
                "tenant": context.tenant_id,
                "purpose": context.purpose,
                "environment": environment.value,
                "operation": operation_key,
                "policy": compiled.digest,
                "revision": expected_revision + 1,
            },
        )
        binding = RoutingPolicyBinding(
            binding_id=binding_id,
            tenant_id=context.tenant_id,
            purpose=context.purpose,
            environment=environment,
            policy_id=policy.policy_id,
            policy_version=policy.version,
            policy_digest=compiled.digest,
            revision=expected_revision + 1,
            fencing_token=expected_revision + 1,
            previous_binding_id=None if previous is None else previous.binding_id,
            actor_id=context.principal_id,
            operation_key=operation_key,
            admission_id=admission_id,
        )
        request = {
            "policy_id": policy_id,
            "version": version,
            "environment": environment.value,
            "expected_revision": expected_revision,
            "actor_id": context.principal_id,
            "admission_id": admission_id,
        }
        return self.store.cas_policy_binding(
            tenant_id=context.tenant_id,
            purpose=context.purpose,
            environment=environment.value,
            expected_revision=expected_revision,
            operation_key=operation_key,
            request=request,
            value=binding,
            model=RoutingPolicyBinding,
        )

    def binding_history(self, context: AccessContext) -> tuple[RoutingPolicyBinding, ...]:
        self.require(context, "governance:routing:read")
        events = self.store.list_policy_binding_events(
            tenant_id=context.tenant_id, model=RoutingPolicyBinding
        )
        return tuple(item for item in events if item.purpose == context.purpose)


class ActiveRoutingPolicyResolver:
    """Query-facing adapter that resolves current or pinned immutable policy."""

    def __init__(
        self,
        registry: RoutingPolicyRegistry,
        *,
        environment: EnvironmentTier,
        source_catalog: tuple[str, ...],
    ) -> None:
        if not source_catalog or len(source_catalog) != len(set(source_catalog)):
            raise ValueError("routing resolver requires a unique source catalog")
        self.registry = registry
        self.environment = environment
        self.source_catalog = source_catalog

    def resolve(
        self,
        context: AccessContext,
        *,
        policy_digest: str | None = None,
    ) -> CompiledPolicy | None:
        if policy_digest is None:
            try:
                binding = self.registry.current_binding(
                    tenant_id=context.tenant_id,
                    purpose=context.purpose,
                    environment=self.environment,
                )
            except KeyError:
                return None
        else:
            bindings = self.registry.store.list_policy_binding_events(
                tenant_id=context.tenant_id,
                model=RoutingPolicyBinding,
            )
            binding = None
            for item in reversed(bindings):
                if item.purpose != context.purpose or item.environment is not self.environment:
                    continue
                if item.policy_digest == policy_digest:
                    binding = item
                    break
            if binding is None:
                return None
        policy = self.registry.get_version(
            tenant_id=context.tenant_id,
            policy_id=binding.policy_id,
            version=binding.policy_version,
        )
        if policy_digest is None:
            now = datetime.now(UTC)
            if policy.effective_from > now or (
                policy.effective_until is not None and policy.effective_until <= now
            ):
                return None
        compiled = compile_policy(policy, source_catalog=self.source_catalog)
        if compiled.digest != binding.policy_digest:
            raise RoutingPolicyDenied("routing binding digest does not match version")
        return compiled
