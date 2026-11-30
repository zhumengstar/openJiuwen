# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Snapshot identity, restart and retention tests using synthetic CSI resources."""
import copy
import json
import os
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import Mock

from cluster import ClusterError
from snapshots import CLASSES, CONTENTS, SNAPSHOTS, SnapshotBackup


class CSICluster:
    namespace, release, context, timeout = "demo", "consumer-demo", "test", 0

    def __init__(self):
        self.assert_lock = Mock()
        self.assert_claims_idle = Mock()
        self.objects = {}
        self.actions = []
        self.ready = {"runtime": True, "auth": True, "solver": True}
        self.errors = set()
        for ns in ("kube-system", self.namespace):
            self.objects["namespaces", ns] = {"metadata": {"name": ns, "uid": "ns-" + ns}}
        self.objects[CLASSES, "disk-snapshots"] = {
            "metadata": {"name": "disk-snapshots", "uid": "class-uid"},
            "driver": "disk.csi.example.test", "deletionPolicy": "Delete"}
        for component in ("runtime", "auth", "solver"):
            claim = "data-" + component
            self.objects["persistentvolumeclaims", claim] = {
                "metadata": {"name": claim, "uid": "pvc-" + component},
                "spec": {"volumeName": "pv-" + component}, "status": {"phase": "Bound"}}
            self.objects["persistentvolumes", "pv-" + component] = {
                "metadata": {"name": "pv-" + component, "uid": "pv-uid-" + component},
                "spec": {"claimRef": {"name": claim, "uid": "pvc-" + component, "namespace": self.namespace},
                         "csi": {"driver": "disk.csi.example.test", "volumeHandle": "volume-" + component}}}

    def get(self, kind, name, namespace=None, optional=False):
        obj = self.objects.get((kind, name))
        if obj is None and not optional:
            raise ClusterError("resource not found")
        return copy.deepcopy(obj)

    def kubectl(self, *args, namespace=None, input_text=None):
        self.actions.append(args)
        if args[0] == "auth":
            return types.SimpleNamespace(stdout="yes")
        if args[0] == "get":
            items = [v for (k, n), v in self.objects.items() if k == args[1]]
            if "-l" in args:
                selector = dict(item.split("=", 1) for item in args[args.index("-l") + 1].split(","))
                selected = []
                for item in items:
                    labels = item.get("metadata", {}).get("labels", {})
                    if all(labels.get(key) == value for key, value in selector.items()):
                        selected.append(item)
                items = selected
            return types.SimpleNamespace(stdout=json.dumps({"items": items}))
        if args[0] in {"create", "replace"}:
            obj = json.loads(input_text)
            kind = {"ConfigMap": "configmaps", "VolumeSnapshot": SNAPSHOTS}[obj["kind"]]
            name = obj["metadata"]["name"]
            key = kind, name
            obj["metadata"].setdefault("uid", "uid-" + name)
            obj["metadata"]["resourceVersion"] = str(int(obj["metadata"].get("resourceVersion", "0")) + 1)
            if kind == SNAPSHOTS:
                component = name.rsplit("-", 1)[-1]
                content_name = "content-" + name
                obj["status"] = {"readyToUse": self.ready[component], "boundVolumeSnapshotContentName": content_name}
                if component in self.errors:
                    obj["status"]["error"] = {"message": "synthetic CSI failure"}
                self.objects[CONTENTS, content_name] = {
                    "metadata": {"name": content_name, "uid": "uid-" + content_name},
                    "spec": {"volumeSnapshotRef": {
                        "name": name, "namespace": self.namespace, "uid": obj["metadata"]["uid"]},
                        "driver": "disk.csi.example.test", "source": {"volumeHandle": "volume-" + component},
                        "deletionPolicy": "Delete", "volumeSnapshotClassName": "disk-snapshots"},
                    "status": {"readyToUse": self.ready[component], "snapshotHandle": "provider-" + name}}
            self.objects[key] = obj
            return types.SimpleNamespace(stdout=json.dumps(obj))
        if args[:2] == ("delete", "--raw"):
            name = args[2].split("/")[-1]
            obj = self.objects[SNAPSHOTS, name]
            assert json.loads(input_text)["preconditions"]["uid"] == obj["metadata"]["uid"]
            del self.objects[SNAPSHOTS, name]
            del self.objects[CONTENTS, obj["status"]["boundVolumeSnapshotContentName"]]
            return types.SimpleNamespace(stdout="{}")
        raise AssertionError(args)


class SnapshotTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.cluster = CSICluster()
        self.values = {"consumer": {"persistence": {"existingClaim": "data-runtime"}},
                       "sharedAuth": {"persistence": {"existingClaim": "data-auth"}},
                       "upgradeBackup": {"runtimeSnapshotClass": "disk-snapshots",
                                         "authSnapshotClass": "disk-snapshots", "retainGroups": 2}}

    def engine(self, operation="upgrade-01", resume=False, state=None):
        return SnapshotBackup(self.cluster, self.values, state if state is not None else {}, lambda *a, **kw: None,
                              Path(self.tmp.name) / operation, operation,
                              {"oldVersion": "0.1.0", "targetVersion": "0.2.0"}, resume=resume)

    def ready(self, operation="upgrade-01"):
        engine = self.engine(operation)
        engine.preflight()
        engine.create()
        engine.state["upgrade"] = {"step": "opened"}
        return engine

    def test_pair_record_and_resume_preserve_exact_recovery_point(self):
        first = self.ready()
        record = json.loads(first.path.read_text())
        self.assertEqual(record["status"], "ready")
        self.assertEqual(set(record["snapshots"]), {"runtime", "auth"})
        self.assertTrue(all(s["readyToUse"] for s in record["snapshots"].values()))
        self.assertEqual(os.stat(first.path).st_mode & 0o777, 0o600)
        before = sum(a[0] == "create" for a in self.cluster.actions)
        resumed = self.engine(resume=True, state=first.state)
        resumed.state_dir = first.state_dir / 'another-host'
        resumed.path = resumed.state_dir / 'consumer-backup.json'
        resumed.preflight()
        resumed.create()
        self.assertEqual(record["snapshots"], resumed.record["snapshots"])
        self.assertEqual(before, sum(a[0] == "create" for a in self.cluster.actions))

    def test_manual_completion_keeps_stop_marker_and_revalidates_resume(self):
        operation = "backup-demo"
        state = {"maintenance": {"operationId": operation, "phase": "stopped"}}
        engine = SnapshotBackup(self.cluster, self.values, state, lambda *a, **kw: None,
                                Path(self.tmp.name) / operation, operation, {"operationAction": "backup"})
        engine.preflight()
        engine.create()
        engine.mark_success(action="backup")
        self.assertTrue(engine.record["manualRetention"])
        self.assertEqual(state["maintenance"]["phase"], "stopped")
        resumed = SnapshotBackup(self.cluster, self.values, state, lambda *a, **kw: None,
                                 engine.state_dir, operation, engine.metadata, resume=True)
        resumed.preflight()
        resumed.mark_success(action="backup")
        state["maintenance"]["phase"] = "restoring"
        with self.assertRaises(ClusterError):
            resumed.mark_success(action="backup")

    def test_incomplete_or_failed_pair_cannot_complete(self):
        for component, failure in (("auth", "pending"), ("auth", "error"), ("solver", "error")):
            with self.subTest(component=component, failure=failure):
                self.cluster = CSICluster()
                if component == "solver":
                    self.values["solver"] = {"enabled": True, "persistence": {"existingClaim": "data-solver"}}
                    self.values["upgradeBackup"]["solverSnapshotClass"] = "disk-snapshots"
                self.cluster.ready[component] = failure != "pending"
                self.cluster.errors = {component} if failure == "error" else set()
                engine = self.engine(failure)
                engine.preflight()
                with self.assertRaises(ClusterError):
                    engine.create()
                engine.state["upgrade"] = {"step": "opened"}
                with self.assertRaises(ClusterError):
                    engine.complete()
                self.assertNotEqual(engine.record["status"], "ready")
                self.assertIn(component, engine.record["snapshots"])
                self.assertFalse(any(action[0] == "delete" for action in self.cluster.actions))

    def test_resume_rejects_replaced_snapshot_content_or_volume(self):
        for failure in ("snapshot", "content", "volume"):
            with self.subTest(failure=failure):
                self.cluster = CSICluster()
                first = self.ready(failure)
                saved = first.record["snapshots"]["auth"]
                if failure == "snapshot":
                    self.cluster.objects[SNAPSHOTS, saved["name"]]["metadata"]["uid"] = "replacement"
                elif failure == "content":
                    content = self.cluster.objects[CONTENTS, saved["contentName"]]
                    content["spec"]["volumeSnapshotRef"]["uid"] = "replacement"
                else:
                    self.cluster.objects["persistentvolumes", "pv-auth"]["spec"]["csi"]["volumeHandle"] = "other-volume"
                with self.assertRaises(ClusterError):
                    resumed = self.engine(failure, resume=True, state=first.state)
                    resumed.preflight()
                    resumed.create()

    def test_retention_protects_unfinished_failed_and_restoring_pairs(self):
        failed = self.ready("failed")
        failed.abandon()
        pending = self.ready("pending")
        manual = self.ready("manual")
        manual.record["manualRetention"] = True
        manual.complete()
        restoring = self.ready("restoring")
        restoring.complete()
        obj = self.cluster.objects["configmaps", restoring.group_name]
        record = json.loads(obj["data"]["backup.json"])
        record["restoring"] = True
        obj["data"]["backup.json"] = json.dumps(record)
        pair = self.ready("historical-pair")
        pair.complete()
        self.values["solver"] = {"enabled": True, "persistence": {"existingClaim": "data-solver"}}
        self.values["upgradeBackup"]["solverSnapshotClass"] = "disk-snapshots"
        old = self.ready("success-01")
        old.complete()
        second = self.ready("success-02")
        second.complete()
        self.assertEqual(set(old.record["snapshots"]), {"runtime", "auth", "solver"})
        self.values["solver"]["enabled"] = False
        newest = self.ready("success-03")
        self.assertEqual(newest.complete(), [])
        for expired in (pair, old):
            for saved in expired.record["snapshots"].values():
                self.assertNotIn((SNAPSHOTS, saved["name"]), self.cluster.objects)
                self.assertNotIn((CONTENTS, saved["contentName"]), self.cluster.objects)
        for protected in (failed, pending, manual, restoring, second, newest):
            for snapshot in protected.record["snapshots"].values():
                self.assertIn((SNAPSHOTS, snapshot["name"]), self.cluster.objects)

    def test_cleanup_rejects_foreign_snapshot_label_before_any_delete(self):
        oldest = self.ready("success-01")
        oldest.complete()
        self.ready("success-02").complete()
        current = self.ready("success-03")
        saved = oldest.record["snapshots"]["auth"]
        snapshot = self.cluster.objects[SNAPSHOTS, saved["name"]]
        snapshot["metadata"]["labels"]["app.kubernetes.io/instance"] = "other-release"
        self.assertTrue(current.complete())
        self.assertFalse(any(a[0] == "delete" for a in self.cluster.actions))
