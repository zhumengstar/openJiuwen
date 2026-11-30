#!/usr/bin/env python3
"""CCE lifecycle command. Deployment configuration and cluster secrets are never logged."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time

import yaml

# Do not modify a checksummed delivery directory by generating bytecode.
sys.dont_write_bytecode = True
from validation import (ACTIONS, SAFE_NAME, endpoints, load_yaml, render,
                        run_command, sha256, validate_checksums, validate_release)


MIGRATION_PLAN = "system-config/v1"


class OperationError(Exception):
    def __init__(self, code, message, retryable=False):
        super().__init__(message)
        self.code, self.retryable = code, retryable


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise OperationError("CONFIG_INVALID", "invalid command arguments; use --help")


def parse(argv):
    parser = Parser(description=__doc__)
    parser.add_argument("action", choices=sorted(ACTIONS))
    for name in ("context", "namespace", "release", "values", "resolved-images",
                 "operation-id", "state-dir", "resume", "lock-holder"):
        parser.add_argument("--" + name)
    parser.add_argument("subcommand", nargs="?", choices=["export"], help="logs requires export")
    parser.add_argument("--since", default="2h", help="container output time window for logs export")
    parser.add_argument("--interactive", action="store_true", help="prompt for synthetic-chat credentials")
    parser.add_argument("--chat-interactive", action="store_true", help="append interactive chat to verify")
    parser.add_argument("--confirm-writes-stopped", action="store_true",
                        help="confirm recorded manual stop before backup")
    parser.add_argument("--backup-group", help="cluster backup group selected for a new restore")
    parser.add_argument("--timeout-seconds", type=int, default=900)
    args = parser.parse_args(argv)
    if (args.action == "logs") != (args.subcommand == "export"):
        parser.error("logs requires export")
    for option, action in (("interactive", "synthetic-chat"), ("chat_interactive", "verify"),
                           ("confirm_writes_stopped", "backup"), ("backup_group", "restore")):
        if getattr(args, option) and args.action != action:
            parser.error("option does not apply to action")
    if args.action == "restore":
        if bool(args.backup_group) == bool(args.resume):
            parser.error("new restore requires backup-group; resume uses the recorded group")
        if args.backup_group and (len(args.backup_group) > 63 or not SAFE_NAME.fullmatch(args.backup_group)):
            parser.error("invalid backup group")
    return args


def write_private(path, content):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if path.is_symlink():
        raise ValueError("output file must not be a symlink")
    descriptor, temporary = tempfile.mkstemp(prefix=".cce-", dir=path.parent)
    try:
        os.fchmod(descriptor, 0o600)
        with os.fdopen(descriptor, "w", encoding="utf-8") as stream:
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def fingerprint(root, values, images):
    files = [root / "checksums.sha256", values, images]
    return hashlib.sha256("\n".join(sha256(path) for path in files).encode()).hexdigest()


def get_state(cluster, release, namespace=None):
    obj = cluster.get("configmap", release + "-cce-state", namespace=namespace, optional=True)
    if obj is None:
        return None
    if obj.get("metadata", {}).get("labels", {}).get("app.kubernetes.io/instance") != release:
        raise OperationError("CONFIG_INVALID", "installation state belongs to another release")
    try:
        state = json.loads(obj["data"]["state.json"])
    except (ValueError, KeyError, TypeError):
        raise OperationError("CONFIG_INVALID", "installation state is invalid") from None
    if not isinstance(state, dict):
        raise OperationError("CONFIG_INVALID", "installation state is invalid")
    return state


class Operation:
    def __init__(self, args, result):
        self.args, self.result = args, result
        self.root = Path(__file__).resolve().parents[2]
        self.state = None
        self.cluster = None
        self.values_path = None
        self.images_path = None
        self.state_dir = None
        self.release = None
        self.values = None
        self.images = None
        self.fingerprint = None
        self.rendered = None

    def prepare(self):
        a = self.args
        if not a.context or not a.namespace or not a.release:
            raise ValueError("context, namespace and release are required")
        for field in (a.namespace, a.release):
            if not SAFE_NAME.fullmatch(field) or len(field) > 40:
                raise ValueError("namespace and release must be DNS names of at most 40 characters")
        if a.timeout_seconds <= 0:
            raise ValueError("timeout-seconds must be positive")
        if a.action == "status" and not a.operation_id:
            a.operation_id = "status"
        if not a.operation_id or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}", a.operation_id):
            raise ValueError("a safe operation-id is required")
        if a.resume and a.resume != a.operation_id:
            raise ValueError("resume must equal operation-id")
        if a.action == "status":
            return
        if a.action in {"logs", "synthetic-chat", "uninstall"}:
            if not a.state_dir:
                raise ValueError("state-dir is required")
            self.state_dir = Path(a.state_dir).resolve() / a.operation_id
            if self.state_dir.is_relative_to(self.root):
                raise ValueError("state-dir must be outside the release package")
            return
        if not a.values or not a.resolved_images or not a.state_dir:
            raise ValueError("values, resolved-images and state-dir are required")
        self.values_path = Path(a.values).resolve()
        self.images_path = Path(a.resolved_images).resolve()
        self.state_dir = Path(a.state_dir).resolve() / a.operation_id
        if self.state_dir.is_relative_to(self.root):
            raise ValueError("state-dir must be outside the checksummed release package")
        validate_checksums(self.root)
        self.release = load_yaml(self.root / "release.yaml")
        self.values = load_yaml(self.values_path)
        self.images = load_yaml(self.images_path)
        validate_release(self.root, self.release, self.images, self.values)
        self.result.update(releaseVersion=self.release["releaseVersion"], chartVersion=self.release["chartVersion"])
        self.result["endpoints"] = endpoints(self.root, a.release, a.namespace)
        self.fingerprint = fingerprint(self.root, self.values_path, self.images_path)
        chart = load_yaml(self.root / "deploy" / "chart" / "Chart.yaml")
        if (str(chart["version"]) != str(self.release["chartVersion"])
                or str(chart["appVersion"]) != str(self.release["releaseVersion"])):
            raise ValueError("chart identity differs from release metadata")
        if chart.get("annotations", {}).get("consumer.cce/platform") != self.release["platform"]:
            raise ValueError("chart and release architecture differ")
        self.result["phase"] = "render"
        # Helm validates the merged JSON schema; no cluster contact is made here.
        rendered = render(self.root, a.release, a.namespace, self.values_path, self.images_path, a.timeout_seconds)
        self.rendered = rendered
        docs = [obj for obj in yaml.safe_load_all(rendered) if obj]
        external_kinds = {"Secret", "PersistentVolumeClaim", "PersistentVolume", "Namespace", "Job"}
        if any(obj.get("kind") in external_kinds for obj in docs):
            raise ValueError("chart attempts to manage pre-existing resources or unsolicited tasks")
        path = self.state_dir / "rendered.yaml"
        write_private(path, rendered)
        self.result["artifacts"].append(str(path))

    def persist(self, phase, *, local_required=True, **changes):
        self.cluster.assert_lock()
        self.state.update(changes)
        self.state.update(operationId=self.args.operation_id, fingerprint=self.fingerprint,
                          phase=phase, releaseName=self.args.release, namespace=self.args.namespace)
        self.cluster.apply({"apiVersion": "v1", "kind": "ConfigMap", "metadata": {
            "name": self.args.release + "-cce-state", "namespace": self.args.namespace,
            "labels": {"app.kubernetes.io/instance": self.args.release, "consumer.cce/state": "true"}},
            "data": {"state.json": json.dumps(self.state, sort_keys=True)}})
        local = self.state_dir / "state.json"
        try:
            write_private(local, json.dumps(self.state, sort_keys=True, indent=2) + "\n")
        except OSError:
            if local_required:
                raise
            self.result.setdefault("warnings", []).append(
                "local operation state unavailable; durable cluster state retained")
            self.result["phase"] = phase
            return
        if str(local) not in self.result["artifacts"]:
            self.result["artifacts"].append(str(local))
        self.result["phase"] = phase

    def task(self, section, config):
        self.cluster.assert_lock()
        a = self.args
        config["enabled"] = True
        # Distinct stages get distinct Jobs; worker operation identity remains unchanged.
        config["operationId"] = a.operation_id + "-" + \
            config.get("action", "check") + "-" + str(config.get("imageId", "")) + "-" + str(config.get("nodeName", ""))
        task_file = self.state_dir / "task-values.yaml"
        write_private(task_file, yaml.safe_dump({section: config}))
        command = ["helm", "template", a.release, str(self.root / "deploy" / "chart"),
                   "--namespace", a.namespace, "-f", str(self.values_path), "-f", str(self.images_path),
                   "-f", str(task_file), "--show-only", f"templates/{section}.yaml"]
        result = run_command(command, a.timeout_seconds)
        if result.returncode:
            raise ValueError("maintenance/check template failed to render")
        objects = [obj for obj in yaml.safe_load_all(result.stdout) if obj]
        if len(objects) != 1 or objects[0].get("kind") != "Job":
            raise ValueError("task template must produce one Job")
        obj = objects[0]
        obj["metadata"]["namespace"] = a.namespace
        obj["metadata"].setdefault("annotations", {})["consumer.cce/operation-id"] = a.operation_id
        obj["spec"]["activeDeadlineSeconds"] = a.timeout_seconds
        self.cluster.validate_manifests(yaml.safe_dump(obj))
        try:
            return self.cluster.run_job(obj)
        except Exception as exc:
            if (section == "maintenance" and config["action"] == "migrate"
                    and getattr(exc, "code", None) not in {"TIMEOUT", "LOCK_CONFLICT"}):
                raise OperationError(
                    "MIGRATION_FAILED",
                    "migration did not complete; inspect task and persistent state before recovery",
                ) from exc
            raise

    def maintenance(self, action, component):
        a = self.args
        command = ["python", "/opt/opsctl/cce_maintenance.py", "--action", action,
                   "--component", "runtime" if component == "solver" else component, "--operation-id", a.operation_id,
                   "--data-root", "/data" if component == "auth" else "/app/.onto-runtime"]
        if action == "migrate":
            command += ["--confirm-writes-stopped"]
        self.task("maintenance", {"component": component, "action": action,
                                  "imageId": "opsctl-runtime",
                                  "command": command})

    def check_images(self, nodes):
        # Every scheduled candidate must be able to pull each required image.
        for node in nodes:
            for image_id in self.images["global"]["resolvedImages"]:
                self.task("checks", {
                    "action": "pull", "imageId": image_id, "nodeName": node,
                    "command": self.image_check_command(image_id),
                })

    def image_check_command(self, image_id):
        if image_id not in {"backend", "opsctl-runtime"}:
            return ["/bin/sh", "-c", "exit 0"]
        expected = sha256(self.root / "deploy" / "maintenance.py")
        return ["python", "-c", "import hashlib,pathlib,sys; "
                "actual=hashlib.sha256(pathlib.Path('/opt/opsctl/cce_maintenance.py').read_bytes()).hexdigest(); "
                f"sys.exit(0 if actual == {expected!r} else 1)"]

    def execute(self):
        self.prepare()
        a = self.args
        if a.action == "plan":
            self.result["phase"] = "planned"
            return
        from cluster import Cluster
        self.cluster = Cluster(a.context, a.namespace, a.release, a.operation_id, a.timeout_seconds)
        if a.action == "status":
            status = self.cluster.status()
            self.result["phase"] = status.get("phase")
            self.result["releaseVersion"] = status.get("releaseVersion")
            self.result["chartVersion"] = status.get("chartVersion")
            self.result["endpoints"] = status.get("endpoints", [])
            return
        if a.action in {"logs", "synthetic-chat"}:
            from diagnostics import run_logs, run_chat
            (run_logs if a.action == "logs" else run_chat)(self.cluster, a, self.result)
            return
        if a.action == "uninstall":
            from uninstall import run_uninstall
            run_uninstall(self.cluster, a, self.result)
            return
        if a.action in {"backup", "rollback", "restore"}:
            from recovery import run_recovery
            run_recovery(self)
            return
        with self.cluster.lease(a.lock_holder):
            # Read installation state while holding this release's operation lock.
            self.state = get_state(self.cluster, a.release) or {}
            if (self.state.get("maintenance") or
                    self.state.get("recovery", {}).get("step") not in (None, "completed", "aborted")):
                raise OperationError("LOCK_CONFLICT", "finish the recorded maintenance operation first")
            self.result["phase"] = "preflight"
            nodes = self.cluster.preflight(self.values, self.release)
            self.cluster.validate_manifests(self.rendered, allow_ingress_backend_missing=True)
            self.cluster.check_permissions()
            if a.action == "verify":
                self.cluster.verify(self.values)
                if a.chat_interactive:
                    from diagnostics import run_chat
                    run_chat(self.cluster, a, self.result, locked=True)
                self.result["phase"] = "verified"
                return
            self.check_images(nodes["nodes"])
            if a.action == "preflight":
                self.result["phase"] = "preflight-complete"
                return
            actual = self.cluster.release_identity(a.namespace, a.release, optional=True)
            installed = actual is not None
            identity = {"runtimeClaim": self.values["consumer"]["persistence"]["existingClaim"],
                        "authClaim": self.values["sharedAuth"]["persistence"]["existingClaim"],
                        "auth": self.values["global"]["auth"],
                        "serviceTokenSecret": self.values["global"]["integration"]["serviceTokenSecret"],
                        "ingressElbClass": self.values["consumer"]["ingress"]["elbClass"],
                        "ingressElbId": self.values["global"]["access"]["elb"]["id"]}
            if self.values.get("solver", {}).get("enabled"):
                identity["solverClaim"] = self.values["solver"]["persistence"]["existingClaim"]
            previous_installation = copy.deepcopy({
                key: self.state[key] for key in ("identity", "claimUids") if key in self.state
            })
            previous_identity = self.state.get("identity")
            if previous_identity:
                expected_identity = dict(previous_identity)
                if "solverClaim" not in expected_identity and identity.get("solverClaim"):
                    expected_identity["solverClaim"] = identity["solverClaim"]
                if expected_identity != identity:
                    raise ValueError("upgrade/resume must preserve PVC and authentication identity")
            self.state["identity"] = identity
            claim_names = [identity["runtimeClaim"], identity["authClaim"]]
            if identity.get("solverClaim"):
                claim_names.append(identity["solverClaim"])
            claim_ids = {}
            for claim in claim_names:
                resource = self.cluster.get("pvc", claim)
                uid = resource.get("metadata", {}).get("uid") if resource else None
                if not uid:
                    raise ValueError("PVC identity is unavailable")
                claim_ids[claim] = uid
            previous_claims = self.state.get("claimUids", {})
            if any(claim_ids.get(name) != uid for name, uid in previous_claims.items()):
                raise ValueError("a PVC was replaced; explicit data recovery is required")
            self.state["claimUids"] = claim_ids
            if a.action == "install" and installed and not a.resume:
                raise ValueError("install refuses an existing release; use upgrade")
            if a.action == "upgrade" and not installed and not a.resume:
                raise ValueError("upgrade requires an existing release")
            if installed and self.state.get("releaseVersion"):
                allowed = {(self.state.get("releaseVersion"), self.state.get("chartVersion"))}
                if a.resume and (
                    self.state.get("phase") == "deploying"
                    or self.state.get("upgrade", {}).get("step") in {
                        "deploying", "deployed", "verified", "opening", "opened"
                    }
                ):
                    allowed.add((self.release["releaseVersion"], self.release["chartVersion"]))
                if (actual.get("releaseVersion"), actual.get("chartVersion")) not in allowed:
                    raise ValueError("recorded installation identity differs from the actual Helm release")
            if a.action == "upgrade" and not installed:
                raise ValueError("upgrade cannot recover a missing Helm release automatically")
            if a.resume:
                if a.action == "upgrade" and self.state.get("upgrade", {}).get("migrationPlan") != MIGRATION_PLAN:
                    raise OperationError(
                        "RECOVERY_REQUIRED",
                        "upgrade state uses an incompatible migration plan; "
                        "inspect the original operation with its release package before recovery",
                    )
                if self.state.get("operationId") != a.resume or self.state.get("fingerprint") != self.fingerprint:
                    raise ValueError("resume operation or configuration fingerprint differs from cluster state")
                if installed and not self.state.get("releaseVersion"):
                    if (self.state.get("phase") != "deploying"
                            or (actual.get("releaseVersion"), actual.get("chartVersion"))
                            != (self.release["releaseVersion"], self.release["chartVersion"])):
                        raise ValueError("actual Helm release does not match interrupted installation")
                if self.state.get("phase") == "migration-running":
                    raise OperationError("MIGRATION_FAILED",
                                         "interrupted migration requires operator review; it will not be replayed")
            elif self.state.get("phase") not in (None, "ready"):
                raise ValueError("an unfinished operation exists; inspect its state and use explicit resume")
            if a.action == "upgrade":
                if not self.state.get("releaseVersion") or not self.state.get("chartVersion"):
                    raise ValueError("upgrade requires recorded installation identity")
                self.upgrade(claim_names, previous_installation)
                return
            if not a.resume:
                self.state["completedTasks"] = []
            self.state.setdefault("completedTasks", [])
            self.persist(
                "validated", targetReleaseVersion=self.release["releaseVersion"],
                targetChartVersion=self.release["chartVersion"],
            )
            self.cluster.assert_claims_idle(claim_names)
            # initialize prepares/probes the mounted data root without replacing
            # existing data, so install also supports retained PVCs after uninstall.
            for component in ("runtime", "auth"):
                key = component + ":initialize"
                if key not in self.state["completedTasks"]:
                    self.maintenance("initialize", component)
                    self.state["completedTasks"].append(key)
                    self.persist("initialization-complete")
            self.persist("deploying")
            self.cluster.helm_apply(
                self.root / "deploy" / "chart", [str(self.values_path), str(self.images_path)],
                "upgrade" if installed else "install", {"namespace": a.namespace, "context": a.context},
            )
            self.cluster.verify(self.values)
            self.persist("ready", releaseVersion=self.release["releaseVersion"],
                         chartVersion=self.release["chartVersion"],
                         platform=self.release["platform"], endpoints=self.result["endpoints"],
                         completedTasks=[], packagePath=str(self.root))

    def upgrade(self, claims, previous_installation=None):
        """Fail closed around one durable, paired recovery point per upgrade."""
        from snapshots import SnapshotBackup
        from quiesce import Quiesce
        a = self.args
        quiesce = Quiesce(self.cluster)
        original = self.state.get("upgrade", {}).get("original") if a.resume else quiesce.capture(claims)
        metadata = (self.state.get("upgrade", {}).get("metadata") if a.resume else None) or {
            "releaseVersion": self.state["releaseVersion"],
            "chartVersion": self.state["chartVersion"],
            "targetReleaseVersion": self.release["releaseVersion"],
            "targetChartVersion": self.release["chartVersion"],
            "images": self.images, "previousImages": (original or {}).get("images", {}),
            "previousHelmRevision": (original or {}).get("helmRevision")}
        backup = SnapshotBackup(self.cluster, self.values, self.state, self.persist,
                                self.state_dir, a.operation_id, metadata, resume=bool(a.resume))
        # Capability, identity and record-write checks must precede any outage.
        backup.preflight()
        if not a.resume and backup.record is not None:
            raise OperationError(
                "CONFIG_INVALID", "operation-id already has a backup index; use resume or a new operation-id")
        if not a.resume:
            installed_values = json.loads(self.cluster.helm(
                "get", "values", a.release, "-n", a.namespace, "-o", "json").stdout)
            installed_images = {
                "global": {"resolvedImages": installed_values.get("global", {}).pop("resolvedImages", {})}}
            installed_values.pop("maintenanceGate", None)
            self.state["upgrade"] = {"step": "prepared", "original": original,
                                     "claims": claims, "metadata": metadata,
                                     "materials": {"values": installed_values, "images": installed_images,
                                                   "packagePath": self.state.get("packagePath")},
                                     "migrationPlan": MIGRATION_PLAN, "completedMigrations": [],
                                     "previousInstallation": previous_installation or {}}
            self.persist("upgrade-prepared", targetReleaseVersion=self.release["releaseVersion"],
                         targetChartVersion=self.release["chartVersion"])
        flow = self.state.get("upgrade")
        if not flow or flow.get("claims") != claims:
            raise ValueError("upgrade recovery state is incomplete")
        step = flow["step"]
        if step in {"migration-running", "deploying", "restoring"}:
            raise OperationError("RECOVERY_REQUIRED", "interrupted mutation requires inspection before recovery")
        if step == "aborted":
            raise OperationError("RECOVERY_REQUIRED",
                                 "old service was restored; use a new operation-id and new snapshots")
        # A resume never silently recreates a gate after unknown writes occurred.
        if a.resume and step not in {"prepared", "closed", "opening", "opened"}:
            quiesce.assert_closed(flow.get("deployedState", flow["original"]))
        try:
            if step == "prepared":
                from recovery import save_upgrade_materials
                save_upgrade_materials(self, backup)
                quiesce.close(flow["original"])
                flow["step"] = "closed"
                self.persist("traffic-closed")
                step = "closed"
            if step == "closed":
                quiesce.stop(flow["original"], persist_callback=lambda: self.persist("traffic-drained"))
                self.cluster.assert_claims_idle(claims)
                flow["step"] = "stopped"
                self.persist("writers-stopped")
                step = "stopped"
            if step == "stopped":
                from recovery import save_upgrade_materials
                save_upgrade_materials(self, backup)
                self.cluster.assert_claims_idle(claims)
                backup.ensure_pair()
                save_upgrade_materials(self, backup)
                path = backup.write_record()
                if str(path) not in self.result["artifacts"]:
                    self.result["artifacts"].append(str(path))
                flow["step"] = "backed-up"
                self.persist("backup-complete")
                step = "backed-up"
            if step == "backed-up":
                # Validate the same recovery pair again before the first data change.
                backup.ensure_pair()
                self.cluster.assert_claims_idle(claims)
                for component in ("runtime", "auth"):
                    key = component + ":tools"
                    if key in flow["completedMigrations"]:
                        continue
                    flow["step"] = "migration-running"
                    self.persist("migration-running")
                    backup.note_operation("migration-running")
                    self.maintenance("migrate", component)
                    flow["completedMigrations"].append(key)
                    flow["step"] = "backed-up"
                    self.persist("migration-complete")
                flow["step"] = "deploying"
                self.persist("deploying")
                backup.note_operation("deploying")
                gate = self.state_dir / "upgrade-gate.yaml"
                write_private(gate, "maintenanceGate: closed\n")
                self.cluster.helm_apply(self.root / "deploy" / "chart",
                                        [str(self.values_path), str(self.images_path), str(gate)], "upgrade",
                                        {"namespace": a.namespace, "context": a.context})
                self.cluster.assert_lock()
                if self.values.get("solver", {}).get("enabled"):
                    flow["deployedState"] = quiesce.capture_services_after_upgrade(flow["original"], True)
                flow["step"] = "deployed"
                self.persist("deployed")
                step = "deployed"
            if step == "deployed":
                backup.assert_sources()
                self.cluster.assert_data_mounts(claims)
                quiesce.assert_closed(flow.get("deployedState", flow["original"]))
                self.cluster.verify(self.values)
                flow["step"] = "verified"
                self.persist("verified")
                step = "verified"
            if step in {"verified", "opening", "opened"}:
                # Reverify after a partially completed opening; no snapshots are recreated.
                backup.assert_sources()
                self.cluster.assert_data_mounts(claims)
                self.cluster.verify(self.values)
                flow["step"] = "opening"
                self.persist("opening")
                quiesce.open(flow.get("deployedState", flow["original"]))
                flow["step"] = "opened"
                self.persist("opened")
            path = backup.mark_success()
            if path and str(path) not in self.result["artifacts"]:
                self.result["artifacts"].append(str(path))
            warnings = backup.cleanup()
            if warnings:
                self.result["warnings"] = warnings
            self.state["previousApplication"] = {
                "releaseVersion": flow["metadata"]["releaseVersion"],
                "chartVersion": flow["metadata"]["chartVersion"],
                "images": copy.deepcopy(flow["original"]["images"]),
                "servicesBefore": sorted(flow["original"]["images"]),
                "servicesAfter": sorted(obj["metadata"]["name"] for obj in yaml.safe_load_all(self.rendered)
                                        if obj and obj.get("kind") == "Deployment"),
                "backupRecord": str(backup.path), "backupGroup": backup.group_name}
            self.persist("ready", releaseVersion=self.release["releaseVersion"],
                         chartVersion=self.release["chartVersion"], platform=self.release["platform"],
                         endpoints=self.result["endpoints"], completedTasks=[], packagePath=str(self.root))
        except (Exception, KeyboardInterrupt) as exc:
            failed_phase = self.result.get("phase", "failed")
            if flow["step"] in {"opening", "opened"}:
                # Opening several Services is not atomic. Compensate on a partial
                # failure while we still own the Lease; never recreate snapshots.
                self.cluster.assert_lock()
                quiesce.close_all(flow.get("deployedState", flow["original"]))
                flow["step"] = "verified"
                self.persist("verified", local_required=False)
            # Only a definite backup-stage failure may return the unchanged old app.
            # Timeout, lock loss and any data/Helm mutation retain maintenance state.
            unchanged = flow["step"] == "stopped" and not flow["completedMigrations"]
            interrupted = isinstance(exc, (KeyboardInterrupt, subprocess.TimeoutExpired))
            if unchanged and not interrupted and getattr(exc, "code", None) not in {"TIMEOUT", "LOCK_CONFLICT"}:
                self.cluster.assert_lock()
                self.cluster.assert_claims_idle(claims)
                backup.assert_sources()
                flow["step"] = "restoring"
                self.persist("restoring-old-service", local_required=False)
                warnings = backup.mark_failed(writes_resumed=True, local_required=False)
                if warnings:
                    self.result.setdefault("warnings", []).extend(warnings)
                quiesce.restore(flow["original"])
                if "previousInstallation" in flow:
                    for key in ("identity", "claimUids"):
                        if key in flow["previousInstallation"]:
                            self.state[key] = copy.deepcopy(flow["previousInstallation"][key])
                        else:
                            self.state.pop(key, None)
                flow["step"] = "aborted"
                self.persist("ready", local_required=False)
            if flow["step"] != "aborted":
                try:
                    warnings = backup.note_operation(failed_phase, result="failed", local_required=False)
                    if warnings:
                        self.result.setdefault("warnings", []).extend(warnings)
                except Exception:
                    self.result.setdefault("warnings", []).append(
                        "backup outcome could not be updated; inspect durable operation state")
            raise


def main(argv=None):
    result = dict(schemaVersion="cce-operation/v1", operationId=None, side="consumer", action=None,
                  status="failed", releaseName=None, namespace=None, releaseVersion=None, chartVersion=None,
                  phase=None, errorCode=None, message=None, retryable=False, endpoints=[], artifacts=[])
    try:
        args = parse(sys.argv[1:] if argv is None else argv)
        result.update(operationId=args.operation_id, action=args.action,
                      releaseName=args.release, namespace=args.namespace)
        Operation(args, result).execute()
        result.update(status="succeeded", errorCode=None, message="operation completed")
        code = 0
    except (KeyboardInterrupt, subprocess.TimeoutExpired):
        result.update(errorCode="TIMEOUT",
                      message="operation interrupted or timed out; inspect cluster state before resuming")
        code = 1
    except Exception as exc:
        error_code = getattr(exc, "code", None)
        if error_code:
            result.update(errorCode=error_code, message=str(exc), retryable=getattr(exc, "retryable", False))
        elif isinstance(exc, (ValueError, FileNotFoundError, KeyError, TypeError)):
            result.update(errorCode="CONFIG_INVALID",
                          message="configuration or package validation failed; "
                          "inspect input files and required local tools")
        else:
            result.update(errorCode="INTERNAL_ERROR",
                          message="operation failed; inspect cluster resources before resuming")
        code = 1
    sys.stdout.write(json.dumps(result, ensure_ascii=False) + "\n")
    return code


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt()))
    raise SystemExit(main())
