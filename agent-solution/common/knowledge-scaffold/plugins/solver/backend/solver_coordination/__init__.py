# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Solver coordination: contracts, compilation, job orchestration and verification.

Exports resolve lazily so importing one submodule (for example the capability
catalog) does not load the whole package.
"""

from importlib import import_module

_EXPORTS = {
    "AUTHORITATIVE_RESULT_SCHEMA_VERSION": "contracts",
    "FACT_SNAPSHOT_SCHEMA_VERSION": "contracts",
    "NORMALIZED_INPUT_SCHEMA_VERSION": "contracts",
    "PROBLEM_IR_SCHEMA_VERSION": "contracts",
    "SOLVER_RESULT_SCHEMA_VERSION": "contracts",
    "VERIFICATION_RESULT_SCHEMA_VERSION": "contracts",
    "AuthoritativeResult": "contracts",
    "Candidate": "contracts",
    "CandidateSet": "contracts",
    "FactSnapshot": "contracts",
    "NormalizedInput": "contracts",
    "Option": "contracts",
    "OrderedPlan": "contracts",
    "PlanItem": "contracts",
    "ProblemIR": "contracts",
    "SolverContractError": "contracts",
    "SolverResult": "contracts",
    "VerificationResult": "contracts",
    "CANDIDATE_RESULTS_SCHEMA_VERSION": "candidate_results",
    "CandidateResultsArtifact": "candidate_results",
    "build_candidate_results": "candidate_results",
    "CanonicalProblemCompiler": "compiler",
    "ProblemCompilationError": "compiler",
    "ProblemIRCompiler": "compiler",
    "FactSnapshotBuilder": "fact_snapshot",
    "FactSnapshotInvalid": "fact_snapshot",
    "FactSnapshotInvalidError": "fact_snapshot",
    "build_fact_snapshot": "fact_snapshot",
    "BindingResult": "input_binding",
    "InputBindingResult": "input_binding",
    "SolverInputBinder": "input_binding",
    "bind_operation_input": "input_binding",
    "DecisionModelLoader": "ports",
    "FactSnapshotProducer": "ports",
    "IndependentVerifier": "ports",
    "ProblemCompiler": "ports",
    "ProblemFamilyAdapter": "ports",
    "ProblemFamilyRegistryPort": "ports",
    "SolverConnector": "ports",
    "ProblemFamilyAlreadyRegistered": "problem_families.registry",
    "ProblemFamilyNotFound": "problem_families.registry",
    "ProblemFamilyRegistry": "problem_families.registry",
    "ProblemFamilyRegistryError": "problem_families.registry",
}

__all__ = list(_EXPORTS)


def __getattr__(name):
    module_name = _EXPORTS.get(name)
    if module_name is None:
        raise AttributeError("module {!r} has no attribute {!r}".format(__name__, name))
    value = getattr(import_module("." + module_name, __name__), name)
    globals()[name] = value
    return value
