#!/usr/bin/env python3
"""Exercise the shipped sandbox lifecycle without accessing business data."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import uuid


class ProbeError(RuntimeError):
    """A sanitized failure suitable for the deployment result."""


def probe(client, policy: dict, *, python_bin: str, timeout_seconds: int) -> dict:
    """Create, execute a synthetic print, and always attempt cleanup."""
    sandbox_id = "cce-" + uuid.uuid4().hex[:12]
    marker = "consumer-cce-sandbox-synthetic-ok"
    phase = "create"
    failed_phase = None
    cleanup_failed = False
    try:
        client.create_sandbox(sandbox_id, policy, policy_mode="override")
        phase = "execute"
        result = client.exec(
            sandbox_id,
            [python_bin, "-I", "-B", "-c", f"print({marker!r})"],
            workdir="/tmp",
            timeout_seconds=timeout_seconds,
        )
        if result.exit_code != 0 or result.stdout.strip() != marker or result.stderr.strip():
            raise ProbeError("sandbox execution result did not match the synthetic probe")
    except Exception:
        failed_phase = phase
    finally:
        # Also clean up an uncertain create outcome (for example, a lost response).
        try:
            client.delete_sandbox(sandbox_id)
        except Exception:
            cleanup_failed = True
    if cleanup_failed:
        raise ProbeError(f"sandbox cleanup failed for probe {sandbox_id}; operator cleanup required")
    if failed_phase:
        raise ProbeError(f"sandbox {failed_phase} verification failed")
    return {"status": "succeeded", "checks": ["create", "execute", "cleanup"]}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout-seconds", type=int, default=30)
    args = parser.parse_args(argv)
    if not 1 <= args.timeout_seconds <= 600:
        sys.stdout.write(json.dumps(
            {"status": "failed", "message": "timeout must be between 1 and 600 seconds"}) + "\n")
        return 2
    try:
        # The caller supplies the backend application directory via PYTHONPATH.
        from integration.sandbox.client import JiuwenboxClient
        from integration.sandbox.config import load_sandbox_config
        from integration.sandbox.policy_builder import OntoSandboxPolicyBuilder, PolicyContext

        config = load_sandbox_config()
        runtime = Path(config.sandbox_runtime_root) / "python"
        policy = OntoSandboxPolicyBuilder.build(PolicyContext(
            run_id="cce-synthetic-probe",
            workspace_id=None,
            ontology_id=None,
            workspace_root=runtime,
            sandbox_runtime_python_dir=runtime,
            data_proxy_url=None,
            memory_max=config.memory_max,
            cpu_max=config.cpu_max,
            pids_max=config.pids_max,
            read_only_paths=(runtime,),
        ))
        client = JiuwenboxClient(config.jiuwenbox_url, timeout=args.timeout_seconds)
        result = probe(client, policy, python_bin=config.python_bin, timeout_seconds=args.timeout_seconds)
    except ProbeError as exc:
        result = {"status": "failed", "message": str(exc)}
    except Exception:
        result = {"status": "failed", "message": "sandbox probe setup failed"}
    sys.stdout.write(json.dumps(result, sort_keys=True) + "\n")
    return 0 if result["status"] == "succeeded" else 1


if __name__ == "__main__":
    raise SystemExit(main())
