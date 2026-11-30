"""CSI snapshot groups used by every CCE upgrade.

SnapshotBackup receives the operation-specific state directory (not its parent).
Configure runtime/auth snapshot classes and solverSnapshotClass when enabled.
Call preflight before stopping writers, create after stopping them, assert_sources
before verification, and complete only after a successful upgrade. The caller owns
maintenance, workload quiescence, the operation Lease and the upgrade itself.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from cluster import ClusterError

SNAPSHOTS = "volumesnapshots.snapshot.storage.k8s.io"
CONTENTS = "volumesnapshotcontents.snapshot.storage.k8s.io"
CLASSES = "volumesnapshotclasses.snapshot.storage.k8s.io"
GROUP_LABEL = "consumer.cce/backup-group"


def _now():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds")


def _private_json(path: Path, payload: dict):
    """Durably replace a private record; never truncate the previous copy."""
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd, temporary = tempfile.mkstemp(prefix=".backup-", dir=path.parent)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump(payload, stream, ensure_ascii=False, sort_keys=True, indent=2)
            stream.write("\n")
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


class SnapshotBackup:
    def __init__(self, cluster, values, state, persist_callback, state_dir,
                 operation_id, metadata=None, resume=False):
        self.cluster, self.values, self.state = cluster, values, state
        self.persist_callback = persist_callback
        self.state_dir, self.operation_id = Path(state_dir), operation_id
        self.metadata = metadata or {}
        self.resume = bool(resume)
        self.options = values.get("upgradeBackup", {})
        self.components = ("runtime", "auth")
        if values.get("solver", {}).get("enabled"):
            self.components += ("solver",)
        self.keep = self.options.get("retainGroups", 2)
        if not isinstance(self.keep, int) or isinstance(self.keep, bool) or self.keep < 1:
            raise ClusterError("snapshot retainGroups must be a positive integer", "CONFIG_INVALID")
        suffix = hashlib.sha256(operation_id.encode()).hexdigest()[:20]
        self.group_name = f"{cluster.release[:27].rstrip('-')}-backup-{suffix}"
        self.path = self.state_dir / "consumer-backup.json"
        self.success_committed = False
        self.record: dict[str, Any] | None = None
        self.sources: dict[str, Any] = {}
        self.cluster_uid: str | None = None
        self.namespace_uid: str | None = None
        self.snapshot_errors: dict[str, str] = {}

    def _labels(self):
        return {"app.kubernetes.io/instance": self.cluster.release, GROUP_LABEL: "true"}

    def _list(self, resource, selector=None):
        args = ["get", resource, "-o", "json"]
        if selector:
            args.extend(["-l", selector])
        return json.loads(self.cluster.kubectl(*args).stdout).get("items", [])

    def _source(self, component):
        section = {"runtime": "consumer", "auth": "sharedAuth", "solver": "solver"}[component]
        claim_name = self.values[section]["persistence"]["existingClaim"]
        pvc = self.cluster.get("persistentvolumeclaims", claim_name)
        spec, meta = pvc.get("spec", {}), pvc.get("metadata", {})
        if pvc.get("status", {}).get("phase") != "Bound" or not spec.get("volumeName") or not meta.get("uid"):
            raise ClusterError("snapshot source PVC is not bound")
        if spec.get("volumeMode", "Filesystem") != "Filesystem":
            raise ClusterError("snapshot source must use Filesystem volume mode", "CONFIG_INVALID")
        pv = self.cluster.get("persistentvolumes", spec["volumeName"], namespace="")
        pvs, pvm = pv.get("spec", {}), pv.get("metadata", {})
        ref, csi = pvs.get("claimRef", {}), pvs.get("csi", {})
        if (ref.get("uid"), ref.get("namespace"), ref.get("name")) != (meta["uid"], self.cluster.namespace, claim_name):
            raise ClusterError("PV claim identity does not match the snapshot source")
        if not csi.get("driver") or not csi.get("volumeHandle") or not pvm.get("uid"):
            raise ClusterError("snapshot source requires a CSI volume with an immutable identity")
        class_name = self.options.get(component + "SnapshotClass")
        if not isinstance(class_name, str) or not class_name:
            raise ClusterError(f"upgradeBackup.{component}SnapshotClass is required", "CONFIG_INVALID")
        snapshot_class = self.cluster.get(CLASSES, class_name, namespace="")
        if snapshot_class.get("driver") != csi["driver"] or snapshot_class.get("deletionPolicy") != "Delete":
            raise ClusterError("snapshot class must match the source CSI driver and use Delete", "CONFIG_INVALID")
        class_uid = snapshot_class.get("metadata", {}).get("uid")
        if not class_uid:
            raise ClusterError("snapshot class identity is missing")
        return {"pvcName": claim_name, "pvcUID": meta["uid"], "pvName": spec["volumeName"],
                "pvUID": pvm["uid"], "driver": csi["driver"], "volumeHandle": csi["volumeHandle"],
                "snapshotClassName": class_name, "snapshotClassUID": class_uid}

    def preflight(self):
        """Read-only cluster checks and local record write probe, before downtime."""
        for resource, verbs, global_resource in (
            (SNAPSHOTS, ("get", "list", "create", "delete"), False),
            (CONTENTS, ("get",), True), (CLASSES, ("get",), True),
            ("persistentvolumes", ("get",), True), ("namespaces", ("get",), True),
            ("persistentvolumeclaims", ("get",), False),
            ("configmaps", ("get", "list", "create", "update"), False),
            ("resourcequotas", ("list",), False),
        ):
            for verb in verbs:
                args = ["auth", "can-i", verb, resource]
                result = self.cluster.kubectl(*args, namespace="" if global_resource else None)
                if result.stdout.strip() != "yes":
                    raise ClusterError("required snapshot permission is not granted", "CONFIG_INVALID")
        self.sources = {c: self._source(c) for c in self.components}
        if len({source["pvcUID"] for source in self.sources.values()}) != len(self.components):
            raise ClusterError("components must use distinct snapshot source PVCs", "CONFIG_INVALID")
        self.cluster_uid = self.cluster.get("namespaces", "kube-system", namespace="")["metadata"]["uid"]
        self.namespace_uid = self.cluster.get("namespaces", self.cluster.namespace, namespace="")["metadata"]["uid"]
        existing = self.cluster.get("configmaps", self.group_name, optional=True)
        if existing:
            if not self.resume:
                raise ClusterError(
                    "operation-id already has a backup index; use resume or a new operation-id", "CONFIG_INVALID")
            self.record = self._read_index(existing)
            self._validate_record(self.record)
            if self.record.get("status") == "succeeded":
                manual = (self.record.get("operationAction") == "backup"
                          and self.state.get("maintenance", {}).get("operationId") == self.operation_id
                          and self.state.get("maintenance", {}).get("phase") == "stopped")
                rollback = (self.record.get("operationAction") == "rollback"
                            and self.state.get("operationId") == self.operation_id
                            and self.state.get("recovery", {}).get("step") in {"verified", "opening", "opened"})
                upgrade_pending = (
                    self.state.get("operationId") == self.operation_id
                    and self.state.get("phase") != "ready"
                    and self.state.get("upgrade", {}).get("step") in {"verified", "opening", "opened"}
                )
                if not (manual or rollback or upgrade_pending):
                    raise ClusterError("completed upgrade operation-id cannot be reused", "CONFIG_INVALID")
            if self.record.get("status") in {"failed", "aborted", "restoring", "cleaned"}:
                raise ClusterError("this backup operation cannot be resumed; use a new operation-id", "CONFIG_INVALID")
            if self.record.get("restoring") or self.record.get("cleanup", {}).get("startedAt"):
                raise ClusterError("backup group is reserved for restoration or cleanup", "CONFIG_INVALID")
            if self.record.get("writesResumed"):
                raise ClusterError("writes resumed after this backup; use a new operation-id", "CONFIG_INVALID")
        elif self.state.get("snapshotBackup", {}).get("operationId") == self.operation_id:
            raise ClusterError("backup index is missing for the recorded operation", "CONFIG_INVALID")
        missing = 0
        for component in self.components:
            name = f"{self.group_name}-{component}"
            snap = self.cluster.get(SNAPSHOTS, name, optional=True)
            if snap:
                if not self.record:
                    raise ClusterError("snapshot exists without its durable backup index")
                self.validate_snapshot(component, snap)
            else:
                if (self.record and component in self.record.get("snapshots", {})
                        and component not in self.record.get("retryDeletes", {})):
                    raise ClusterError("a previously indexed snapshot disappeared")
                missing += 1
        # Kubernetes object quota can be checked here. Provider volume/snapshot
        # quota is enforced by the CSI operation and remains a hard create gate.
        quota_key = "count/volumesnapshots.snapshot.storage.k8s.io"
        for quota in self._list("resourcequotas"):
            status = quota.get("status", {})
            hard = status.get("hard", {}).get(quota_key)
            if hard is not None and int(status.get("used", {}).get(quota_key, 0)) + missing > int(hard):
                raise ClusterError("namespace snapshot quota is insufficient", "CONFIG_INVALID")
        self.state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        probe = self.state_dir / (".snapshot-write-probe-" + self.group_name)
        try:
            _private_json(probe, {"operationId": self.operation_id})
        finally:
            probe.unlink(missing_ok=True)
        return self.sources

    def _read_index(self, obj):
        if any(obj.get("metadata", {}).get("labels", {}).get(k) != v for k, v in self._labels().items()):
            raise ClusterError("backup index ownership does not match")
        try:
            record = json.loads(obj["data"]["backup.json"])
        except (KeyError, ValueError, TypeError) as exc:
            raise ClusterError("backup index is invalid") from exc
        if not isinstance(record, dict):
            raise ClusterError("backup index is invalid")
        return record

    def _validate_record(self, record):
        required = {"operationId": self.operation_id, "release": self.cluster.release,
                    "namespace": self.cluster.namespace, "namespaceUID": self.namespace_uid,
                    "clusterUID": self.cluster_uid, "sources": self.sources, "metadata": self.metadata}
        if any(record.get(key) != value for key, value in required.items()):
            raise ClusterError("backup index identity does not match this upgrade", "CONFIG_INVALID")
        if record.get("groupName") != self.group_name:
            raise ClusterError("backup group identity does not match")

    def save_record(self, phase, local_required=True):
        self.cluster.assert_lock()
        record = self.record
        record["updatedAt"] = _now()
        record["phase"] = phase
        obj = self.cluster.get("configmaps", self.group_name, optional=True)
        if obj:
            old = self._read_index(obj)
            if old.get("operationId") != record["operationId"] or old.get("clusterUID") != record["clusterUID"]:
                raise ClusterError("backup index was replaced")
            if old.get("status") == "restoring" or old.get("restoring"):
                raise ClusterError("backup group is being restored")
            if old.get("cleanup", {}).get("startedAt"):
                raise ClusterError("backup group is being cleaned")
            obj["data"] = {"backup.json": json.dumps(record, sort_keys=True)}
            self.cluster.kubectl("replace", "-f", "-", input_text=json.dumps(obj))
        else:
            obj = {"apiVersion": "v1", "kind": "ConfigMap", "metadata": {
                "name": self.group_name, "namespace": self.cluster.namespace, "labels": self._labels()},
                "data": {"backup.json": json.dumps(record, sort_keys=True)}}
            self.cluster.kubectl("create", "-f", "-", input_text=json.dumps(obj))
        local_available = True
        try:
            _private_json(self.path, record)
        except OSError:
            if local_required:
                raise
            local_available = False
        self.state["snapshotBackup"] = {"groupName": self.group_name, "operationId": self.operation_id,
                                        "status": record["status"], "recordPath": str(self.path),
                                        "localRecordAvailable": local_available}
        # Only failure recovery may use the durable cluster record without a
        # local copy. Cluster persistence and callback failures still propagate.
        kwargs = {"snapshotBackup": self.state["snapshotBackup"]}
        if not local_required:
            kwargs["local_required"] = False
        self.persist_callback(phase, **kwargs)
        return [] if local_available else ["local backup record unavailable; failed attempt recorded in the cluster"]

    def assert_sources(self):
        """Reject a PVC/PV replacement or a changed snapshot class after backup."""
        if not self.sources:
            raise ClusterError("snapshot preflight was not completed")
        for component, expected in self.sources.items():
            if self._source(component) != expected:
                raise ClusterError("snapshot source PVC/PV identity changed")

    def validate_snapshot(self, component, snap):
        source = self.sources[component]
        spec, meta = snap.get("spec", {}), snap.get("metadata", {})
        if (meta.get("name") != f"{self.group_name}-{component}" or meta.get("namespace")
                != self.cluster.namespace or not meta.get("uid")):
            raise ClusterError("snapshot identity/source does not match the indexed operation")
        if (
            any((meta.get('labels', {}).get(k) != v for (k, v) in self._labels().items()))
            or meta.get('annotations', {}).get('consumer.cce/operation-id') != self.operation_id
            or spec.get('source') != {'persistentVolumeClaimName': source['pvcName']}
        ):
            raise ClusterError("snapshot identity/source does not match the indexed operation")
        if (spec.get("volumeSnapshotClassName") != source["snapshotClassName"] or
                (meta.get("deletionTimestamp") and component not in self.record.get("retryDeletes", {}))):
            raise ClusterError("snapshot identity/source does not match the indexed operation")
        saved = self.record.get("snapshots", {}).get(component, {})
        if saved.get("uid") and saved["uid"] != meta["uid"]:
            raise ClusterError("snapshot UID changed since backup creation")

    def _snapshot_error(self, component, resource, error):
        message = str(error.get("message", "")) if isinstance(error, dict) else str(error)
        detail = f"{component} {resource}: {message or 'snapshot controller reported an error'}"
        if (re.search(r"\bEVS\.1070\b", message)
                and re.search(r"\bcurrent\s+status\s+is\s*:\s*detaching\b", message, re.IGNORECASE)):
            self.snapshot_errors[component] = detail
            return
        raise ClusterError(detail, "SNAPSHOT_FAILED")

    def _ready_snapshot(self, component, snap):
        self.validate_snapshot(component, snap)
        status = snap.get("status", {})
        if status.get("error"):
            self._snapshot_error(component, "snapshot creation failed", status.get("error"))
            return None
        if status.get("readyToUse") is not True:
            return None
        content_name = status.get("boundVolumeSnapshotContentName")
        if not content_name:
            raise ClusterError("ready snapshot has no content binding")
        content = self.cluster.get(CONTENTS, content_name, namespace="")
        spec, cstatus, meta = content.get("spec", {}), content.get("status", {}), content.get("metadata", {})
        ref, source = spec.get("volumeSnapshotRef", {}), self.sources[component]
        if (ref.get("uid"), ref.get("name"), ref.get("namespace")) != (
                snap["metadata"]["uid"], snap["metadata"]["name"], self.cluster.namespace):
            raise ClusterError("snapshot content binding identity does not match")
        if (spec.get("driver") != source["driver"] or spec.get("deletionPolicy") !=
                "Delete" or spec.get("source") != {"volumeHandle": source["volumeHandle"]}):
            raise ClusterError("snapshot content source/driver/policy does not match")
        if (spec.get("volumeSnapshotClassName") != source["snapshotClassName"]
                or not meta.get("uid") or meta.get("deletionTimestamp")):
            raise ClusterError("snapshot content source/driver/policy does not match")
        if cstatus.get("error"):
            self._snapshot_error(component, "snapshot content failed", cstatus.get("error"))
            return None
        if cstatus.get("readyToUse") is not True or not cstatus.get("snapshotHandle"):
            return None
        result = {"name": snap["metadata"]["name"], "uid": snap["metadata"]["uid"],
                  "contentName": content_name, "contentUID": meta["uid"],
                  "snapshotHandle": cstatus["snapshotHandle"], "readyToUse": True}
        saved = self.record.get("snapshots", {}).get(component, {})
        for field in ("contentName", "contentUID", "snapshotHandle"):
            previous = saved.get(field)
            if previous and previous != result.get(field):
                raise ClusterError("snapshot content identity changed after backup creation")
        return result

    def create(self):
        """Create all snapshots while the caller continuously holds writers down."""
        self.cluster.assert_lock()
        self.assert_sources()
        if self.record is None:
            self.record = {"schemaVersion": "consumer-cce-backup/v1", "groupName": self.group_name,
                           "operationId": self.operation_id, "release": self.cluster.release,
                           "namespace": self.cluster.namespace, "namespaceUID": self.namespace_uid,
                           "clusterUID": self.cluster_uid, "context": self.cluster.context,
                           "createdAt": _now(), "status": "pending", "sources": self.sources,
                           "metadata": self.metadata, "snapshots": {},
                           "operationAction": self.metadata.get("operationAction", "upgrade"),
                           "manualRetention": self.metadata.get("operationAction") == "backup"}
            # The durable index exists before the first CSI operation is created.
            self.save_record("snapshot-indexed")
        self._validate_record(self.record)
        if self.record.get("status") not in {"pending", "ready"} or self.record.get("writesResumed"):
            raise ClusterError("backup operation cannot create or resume snapshots")
        claims = [s["pvcName"] for s in self.sources.values()]
        self.cluster.assert_claims_idle(claims)
        for component in self.components:
            self.cluster.assert_lock()
            name = f"{self.group_name}-{component}"
            snap = self.cluster.get(SNAPSHOTS, name, optional=True)
            if snap is None:
                if component in self.record["snapshots"]:
                    raise ClusterError("a previously indexed snapshot disappeared")
                obj = {"apiVersion": "snapshot.storage.k8s.io/v1", "kind": "VolumeSnapshot", "metadata": {
                    "name": name, "namespace": self.cluster.namespace, "labels": self._labels(),
                    "annotations": {"consumer.cce/operation-id": self.operation_id}}, "spec": {
                    "volumeSnapshotClassName": self.sources[component]["snapshotClassName"],
                    "source": {"persistentVolumeClaimName": self.sources[component]["pvcName"]}}}
                self.cluster.kubectl("create", "-f", "-", input_text=json.dumps(obj))
                snap = self.cluster.get(SNAPSHOTS, name)
            self.validate_snapshot(component, snap)
            self.record["snapshots"].setdefault(
                component, {"name": name, "uid": snap["metadata"]["uid"], "readyToUse": False})
            self.save_record("snapshots-creating")
        deadline = time.monotonic() + self.cluster.timeout
        while True:
            self.cluster.assert_lock()
            self.cluster.assert_claims_idle(claims)
            self.assert_sources()
            ready = {}
            for component in self.components:
                snap = self.cluster.get(SNAPSHOTS, f"{self.group_name}-{component}")
                result = self._ready_snapshot(component, snap)
                if result:
                    ready[component] = result
                    self.snapshot_errors.pop(component, None)
            if len(ready) == len(self.components):
                self.record["snapshots"] = ready
                self.record["status"] = "ready"
                self.save_record("snapshots-ready")
                return str(self.path)
            if time.monotonic() >= deadline:
                detail = "; ".join(self.snapshot_errors.values())
                message = "all PVC snapshots did not become ready before timeout"
                if detail:
                    message += "; last controller error: " + detail
                raise ClusterError(message, "TIMEOUT")
            time.sleep(min(1, max(0, deadline - time.monotonic())))

    def note_operation(self, phase, result="running", local_required=True):
        """Record upgrade progress without changing recovery-point readiness."""
        if self.record is None:
            return []
        if result not in {"running", "succeeded", "failed"}:
            raise ClusterError("unsupported backup operation result", "CONFIG_INVALID")
        self.record.update(operationPhase=phase, operationResult=result)
        return self.save_record(phase, local_required=local_required)

    def abandon(self, writes_resumed=False, local_required=True):
        """Permanently end an attempt; its recovery points are never auto-cleaned."""
        if self.record is None:
            return []
        self.record.update(status="failed", writesResumed=bool(writes_resumed),
                           operationPhase="aborted" if writes_resumed else "failed", operationResult="failed")
        return self.save_record("snapshot-attempt-ended", local_required=local_required)

    def ensure_pair(self):
        return self.create()

    def write_record(self):
        if self.record is None or self.record.get("status") not in {"ready", "succeeded"}:
            raise ClusterError("all snapshots must be ready before saving a backup record")
        self.save_record("snapshots-ready")
        return str(self.path)

    def mark_failed(self, writes_resumed=False, local_required=True):
        return self.abandon(writes_resumed=writes_resumed, local_required=local_required)

    def mark_success(self, action="upgrade"):
        """Mark a verified upgrade successful; retention is a separate step."""
        if action == "backup":
            marker = self.state.get("maintenance", {})
            complete = marker.get("operationId") == self.operation_id and marker.get("phase") == "stopped"
        elif action in {"upgrade", "rollback"}:
            flow = self.state.get("upgrade" if action == "upgrade" else "recovery", {})
            complete = flow.get("step") in {"verified", "opening", "opened"}
        else:
            complete = False
        if not complete or (self.record or {}).get("operationAction", "upgrade") != action:
            raise ClusterError("operation verification must finish before marking backup successful")
        if self.record is None or self.record.get("status") not in {"ready", "succeeded"}:
            raise ClusterError("a complete snapshot group is required before upgrade completion")
        self.assert_sources()
        for component in self.components:
            snap = self.cluster.get(SNAPSHOTS, f"{self.group_name}-{component}")
            if not self._ready_snapshot(component, snap):
                raise ClusterError("snapshot group is no longer ready")
        self.record.update(status="succeeded", completedAt=self.record.get("completedAt", _now()),
                           operationPhase="ready", operationResult="succeeded")
        self.save_record("snapshot-" + action + "-succeeded")
        self.success_committed = True
        return str(self.path)

    def complete(self):
        self.mark_success()
        return self.cleanup()

    def cleanup(self):
        if self.record is None or self.record.get("status") != "succeeded" or not self.success_committed:
            return ["snapshot retention skipped because the current upgrade is not successful"]
        warnings = []
        try:
            groups = []
            for obj in self._list(
                    "configmaps", f"app.kubernetes.io/instance={self.cluster.release},{GROUP_LABEL}=true"):
                record = self._read_index(obj)
                if record.get("status") != "succeeded" or record.get("clusterUID") != self.cluster_uid:
                    continue
                if (record.get("namespaceUID") != self.namespace_uid or record.get("release") != self.cluster.release or
                        record.get("namespace") != self.cluster.namespace):
                    continue
                if record.get("manualRetention") or record.get("restoring"):
                    continue
                if record.get("cleanup", {}).get("complete") or not record.get("completedAt"):
                    continue
                groups.append((obj, record))
            groups.sort(key=lambda item: (item[1]["groupName"] == self.group_name,
                                          item[1]["completedAt"], item[1]["operationId"]), reverse=True)
            for obj, record in groups[self.keep:]:
                try:
                    self._cleanup_group(obj, record)
                except (ClusterError, OSError, ValueError, KeyError, TypeError):
                    warnings.append(
                        f"snapshot cleanup incomplete for {obj['metadata']['name']}; retained index for retry")
        except (ClusterError, OSError, ValueError, KeyError, TypeError):
            warnings.append("snapshot retention scan failed; retained backup records and snapshots")
        return warnings

    def _cleanup_members(self, record):
        """Validate historical group membership before deleting any recovery point."""
        components = set(record.get("sources", {}))
        if components not in ({"runtime", "auth"}, {"runtime", "auth", "solver"}):
            raise ClusterError("backup group source membership is invalid")
        if set(record.get("snapshots", {})) != components:
            raise ClusterError("backup group index is incomplete")
        expected_group = (f"{self.cluster.release[:27].rstrip('-')}-backup-" +
                          hashlib.sha256(record["operationId"].encode()).hexdigest()[:20])
        if record.get("groupName") != expected_group:
            raise ClusterError("backup group name does not match its operation")
        members = []
        for component in sorted(components):
            self.cluster.assert_lock()
            saved, source = record["snapshots"][component], record["sources"][component]
            if saved["name"] != expected_group + "-" + component or saved.get("readyToUse") is not True:
                raise ClusterError("backup group member identity is invalid")
            snap = self.cluster.get(SNAPSHOTS, saved["name"], optional=True)
            content = self.cluster.get(CONTENTS, saved["contentName"], namespace="", optional=True)
            if content:
                spec, status = content.get("spec", {}), content.get("status", {})
                ref = spec.get("volumeSnapshotRef", {})
                if (content["metadata"].get("uid") != saved["contentUID"] or ref.get(
                        "uid") != saved["uid"] or ref.get("name") != saved["name"]):
                    raise ClusterError("refusing to clean a snapshot with changed content identity")
                if (ref.get("namespace") != self.cluster.namespace or spec.get(
                        "deletionPolicy") != "Delete" or spec.get("driver") != source["driver"]):
                    raise ClusterError("refusing to clean a snapshot with changed content identity")
                if (
                    spec.get('source') != {'volumeHandle': source['volumeHandle']}
                    or spec.get('volumeSnapshotClassName') != source['snapshotClassName']
                    or status.get('snapshotHandle') != saved['snapshotHandle']
                ):
                    raise ClusterError("refusing to clean a snapshot with changed content identity")
            if snap:
                meta, spec, status = snap.get("metadata", {}), snap.get("spec", {}), snap.get("status", {})
                if (meta.get("uid") != saved["uid"] or meta.get("namespace") != self.cluster.namespace or any(
                        meta.get("labels", {}).get(k) != v for k, v in self._labels().items())):
                    raise ClusterError("refusing to delete a replaced or foreign snapshot")
                if (
                    meta.get('annotations', {}).get('consumer.cce/operation-id') != record['operationId']
                    or spec.get('source') != {'persistentVolumeClaimName': source['pvcName']}
                    or spec.get('volumeSnapshotClassName') != source['snapshotClassName']
                ):
                    raise ClusterError("refusing to delete a replaced or foreign snapshot")
                if (status.get("boundVolumeSnapshotContentName") != saved["contentName"]):
                    raise ClusterError("refusing to delete a replaced or foreign snapshot")
                if not content:
                    raise ClusterError("snapshot content missing; backend deletion cannot be confirmed")
            members.append((saved, snap))
        if len({record["snapshots"][c]["contentUID"] for c in components}) != len(components):
            raise ClusterError("backup group unexpectedly shares one snapshot content")
        return members

    def _cleanup_group(self, obj, record):
        self.cluster.assert_lock()
        if record.get("groupName") != obj["metadata"]["name"]:
            raise ClusterError("backup index name does not match the group")
        # Complete validation comes before the first deletion, so a mismatch in
        # a later member never destroys earlier members of a recovery group.
        members = self._cleanup_members(record)
        # Optimistic replacement claims cleanup before any external side effect.
        # Recovery tooling must respect this marker and the same release Lease.
        record["cleanup"] = {"startedAt": _now(), "complete": False}
        obj["data"]["backup.json"] = json.dumps(record, sort_keys=True)
        self.cluster.kubectl("replace", "-f", "-", input_text=json.dumps(obj))
        for saved, snap in members:
            self.cluster.assert_lock()
            if snap:
                path = (f"/apis/snapshot.storage.k8s.io/v1/namespaces/{self.cluster.namespace}/"
                        f"volumesnapshots/{saved['name']}")
                self.cluster.kubectl("delete", "--raw", path, "-f", "-", input_text=json.dumps({
                    "apiVersion": "v1", "kind": "DeleteOptions", "preconditions": {"uid": saved["uid"]}}))
            # The CSI controller's Delete policy must remove the content after
            # deleting the provider snapshot. Retain the record until confirmed.
            deadline = time.monotonic() + self.cluster.timeout
            while self.cluster.get(CONTENTS, saved["contentName"], namespace="", optional=True):
                self.cluster.assert_lock()
                if time.monotonic() >= deadline:
                    raise ClusterError("snapshot content deletion was not confirmed", "TIMEOUT")
                time.sleep(min(1, max(0, deadline - time.monotonic())))
        self.cluster.assert_lock()
        current = self.cluster.get("configmaps", obj["metadata"]["name"])
        if current["metadata"]["uid"] != obj["metadata"]["uid"]:
            raise ClusterError("backup index changed during cleanup")
        latest = self._read_index(current)
        if latest.get("status") != "succeeded" or latest.get("restoring"):
            raise ClusterError("backup group changed during cleanup")
        record["cleanup"].update(complete=True, completedAt=_now())
        current["data"]["backup.json"] = json.dumps(record, sort_keys=True)
        self.cluster.kubectl("replace", "-f", "-", input_text=json.dumps(current))
