# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic lifecycle tests: real CLI/rendering, mocked cluster side effects."""
import contextlib
from functools import partial
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import yaml

import cce_cli
from image_fixtures import digest, docker_save, source_manifest

ROOT = Path(__file__).resolve().parents[1]
HELM = os.environ.get("HELM_BIN") or shutil.which("helm") or "/tmp/cce-helm/linux-amd64/helm"


@unittest.skipUnless(Path(HELM).is_file(), "real Helm binary required")
class CliIntegrationTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        items = []
        for name in ("backend", "frontend", "auth-server", "jiuwenbox", "opsctl-runtime"):
            ref = f"example.com/synthetic/{name}:0.1.0"
            config, layer = docker_save(self.root / f"{name}.tar", ref)
            manifest = source_manifest(config, layer)
            (self.root / f"{name}.manifest.json").write_bytes(manifest)
            items.append({
                "id": name, "archive": f"{name}.tar", "archiveRef": ref,
                "sourceManifestFile": f"{name}.manifest.json",
                "sourceManifestDigest": digest(manifest), "configDigest": digest(config),
                "platform": "linux/amd64",
                "purpose": "maintenance" if name == "opsctl-runtime" else "business",
            })
        components = {"runtime": ["backend", "jiuwenbox"], "frontend": ["frontend"],
                      "sharedAuth": ["auth-server"], "maintenance": ["opsctl-runtime"]}
        metadata = self.root / "images.json"
        metadata.write_text(json.dumps({"components": components, "images": items}))
        subprocess.run([
            sys.executable, str(ROOT / "package_release.py"), "--version", "0.1.0",
            "--arch", "amd64",
            "--images-manifest", str(metadata), "--input-root", str(self.root),
            "--cce-root", str(ROOT), "--output-dir", str(self.root / "output"),
        ], check=True, capture_output=True)
        self.package = self.root / "output/consumer-cce-0.1.0-amd64"
        self.values = self.root / "values.yaml"
        self.images = self.root / "images.yaml"
        shutil.copyfile(self.package / "deploy/values.example.yaml", self.values)
        shutil.copyfile(self.package / "deploy/resolved-images.example.yaml", self.images)
        self.actions = []
        self.failure = None
        self.error = "RESOURCE_NOT_READY"
        self.state = {"phase": "ready", "releaseVersion": "0.0.1", "chartVersion": "0.0.1"}
        self.cluster = Mock(unsafe=True)
        self.cluster.get.side_effect = self.get_resource
        self.cluster.apply.side_effect = self.persist
        self.cluster.lease.return_value = contextlib.nullcontext()
        self.cluster.release_identity.return_value = dict(self.state)
        self.cluster.preflight.return_value = {"nodes": []}
        self.cluster.run_job.side_effect = self.run_job
        self.cluster.helm.return_value.stdout = "{}"
        self.cluster.helm_apply.side_effect = partial(self.record, "helm")
        self.cluster.verify.side_effect = partial(self.record, "verify")
        self.backup = Mock(record=None, unsafe=True, group_name="consumer-backup-demo",
                           path=self.root / "consumer-backup.json")
        self.backup.preflight.side_effect = partial(self.record, "snapshot-preflight")
        self.backup.ensure_pair.side_effect = partial(self.record, "snapshot-pair")
        self.backup.write_record.side_effect = self.write_backup
        self.backup.mark_success.return_value = None
        self.backup.note_operation.return_value = []
        self.backup.mark_failed.return_value = []
        self.backup.cleanup.side_effect = partial(self.record, "cleanup")
        self.quiesce = Mock(unsafe=True)
        self.quiesce.capture.return_value = {"replicas": {"runtime": 1, "auth": 1}, "images": {}}
        for name in ("close", "stop", "open", "restore", "close_all"):
            getattr(self.quiesce, name).side_effect = partial(self.record, name)

    def record(self, action, *args, **kwargs):
        self.actions.append(action)
        if action == self.failure:
            error = RuntimeError("synthetic failure")
            error.code = self.error
            raise error

    def get_resource(self, kind, name, **kwargs):
        if kind == "pvc":
            return {"metadata": {"uid": "synthetic-" + name}}
        if kind == "configmap":
            return {"metadata": {"labels": {"app.kubernetes.io/instance": "consumer-demo"}},
                    "data": {"state.json": json.dumps(self.state)}}
        return None

    def persist(self, obj):
        self.state = json.loads(obj["data"]["state.json"])

    def run_job(self, manifest):
        command = manifest["spec"]["template"]["spec"]["containers"][0]["command"]
        self.record(command[command.index("--action") + 1])
        return {"status": "Complete"}

    def write_backup(self):
        self.record("snapshot-record")
        return self.root / "consumer-backup.json"

    def invoke(self, action, resume=False, real_materials=False, state_directory="state"):
        base_init = cce_cli.Operation.__init__

        def init(op, *args):
            base_init(op, *args)
            op.root = self.package

        args = [action, "--context", "synthetic", "--namespace", "consumer-demo",
                "--release", "consumer-demo", "--values", str(self.values),
                "--resolved-images", str(self.images), "--operation-id", "op-1",
                "--state-dir", str(self.root / state_directory)]
        if resume:
            args.extend(["--resume", "op-1"])
        output = io.StringIO()
        with contextlib.ExitStack() as stack:
            stack.enter_context(patch.dict(os.environ, {
                "PATH": str(Path(HELM).parent) + ":" + os.environ["PATH"],
            }))
            stack.enter_context(patch.object(cce_cli.Operation, "__init__", init))
            stack.enter_context(patch("cluster.Cluster", return_value=self.cluster))
            stack.enter_context(patch("snapshots.SnapshotBackup", return_value=self.backup))
            if not real_materials:
                stack.enter_context(patch("recovery.save_upgrade_materials"))
            stack.enter_context(patch("quiesce.Quiesce", return_value=self.quiesce))
            stack.enter_context(contextlib.redirect_stdout(output))
            code = cce_cli.main(args)
        return code, json.loads(output.getvalue())

    def enable_solver(self, *, with_image=True):
        values = yaml.safe_load(self.values.read_text())
        values["solver"].update(enabled=True, persistence={"existingClaim": "solver-data"},
                                tokenSecret={"name": "solver-secret", "key": "token"})
        values["upgradeBackup"]["solverSnapshotClass"] = "snapshot-example"
        self.values.write_text(yaml.safe_dump(values))
        if with_image:
            images = yaml.safe_load(self.images.read_text())
            images["global"]["resolvedImages"]["ortools-solver"] = "registry.example.com/solver@sha256:" + "1" * 64
            self.images.write_text(yaml.safe_dump(images))
        return values

    def install_existing_release(self):
        self.cluster.release_identity.return_value = None
        code, result = self.invoke("install")
        self.assertEqual(code, 0, result)
        self.cluster.release_identity.return_value = {
            key: self.state[key] for key in ("releaseVersion", "chartVersion")
        }

    def test_optional_solver_requires_digest_and_independent_claim(self):
        self.enable_solver(with_image=False)
        code, result = self.invoke("plan")
        self.assertEqual(result["errorCode"], "CONFIG_INVALID")
        values = self.enable_solver()
        code, result = self.invoke("plan")
        self.assertEqual(code, 0, result)
        values["solver"]["persistence"]["existingClaim"] = values["consumer"]["persistence"]["existingClaim"]
        self.values.write_text(yaml.safe_dump(values))
        code, result = self.invoke("plan")
        self.assertEqual(result["errorCode"], "CONFIG_INVALID")

    def test_solver_upgrade_failure_resume_and_retry(self):
        self.install_existing_release()
        old_identity, old_uids = self.state["identity"], self.state["claimUids"]
        self.enable_solver()
        self.failure, self.error = "snapshot-pair", "TIMEOUT"
        code, result = self.invoke("upgrade")
        self.assertNotEqual(code, 0, result)
        self.assertIn("solverClaim", self.state["identity"])
        self.error = "RESOURCE_NOT_READY"
        code, result = self.invoke("upgrade", resume=True, state_directory="another-host")
        self.assertNotEqual(code, 0, result)
        self.assertEqual(self.state["phase"], "ready")
        self.assertEqual(self.state["identity"], old_identity)
        self.assertEqual(self.state["claimUids"], old_uids)
        self.quiesce.restore.assert_called_once()
        self.failure = None
        values = self.enable_solver()
        deployed = {"services": [{"name": "consumer-demo-ortools-solver", "uid": "synthetic-solver"}]}
        self.quiesce.capture_services_after_upgrade.return_value = deployed
        code, result = self.invoke("upgrade")
        self.assertEqual(code, 0, result)
        self.assertEqual(self.state["identity"]["solverClaim"], "solver-data")
        self.quiesce.open.assert_called_with(deployed)
        self.cluster.assert_data_mounts.assert_called_with([
            values["consumer"]["persistence"]["existingClaim"],
            values["sharedAuth"]["persistence"]["existingClaim"], "solver-data"])

    def test_plan_and_package_integrity(self):
        code, result = self.invoke("plan")
        self.assertEqual(code, 0, result)
        self.assertTrue((self.root / "state/op-1/rendered.yaml").is_file())
        checksum = self.package / "checksums.sha256"
        checksum.write_text("\n".join(checksum.read_text().splitlines()[:-1]) + "\n")
        code, result = self.invoke("plan")
        self.assertNotEqual(code, 0)
        self.assertEqual(result["errorCode"], "CONFIG_INVALID")

    def test_install_and_reinstall_initialize_before_helm_without_snapshots(self):
        self.cluster.release_identity.return_value = None
        for attempt in range(2):
            with self.subTest(attempt=attempt):
                self.actions.clear()
                code, result = self.invoke("install")
                self.assertEqual(code, 0, result)
                self.assertLess(self.actions.index("initialize"), self.actions.index("helm"))
                self.assertEqual(self.actions.count("initialize"), 2)
                self.assertNotIn("snapshot-pair", self.actions)
                self.assertEqual(self.state["phase"], "ready")

    def test_upgrade_orders_backup_before_mutation_and_verification_before_open(self):
        code, result = self.invoke("upgrade")
        self.assertEqual(code, 0, result)
        stages = ["snapshot-preflight", "close", "stop", "snapshot-pair",
                  "snapshot-record", "migrate", "helm", "verify", "open", "cleanup"]
        positions = [self.actions.index(stage) for stage in stages]
        self.assertEqual(positions, sorted(positions))
        self.assertEqual(self.actions.count("migrate"), 2)
        self.assertIn(str(self.root / "consumer-backup.json"), result["artifacts"])
        self.assertEqual(self.state["phase"], "ready")

    def test_upgrade_without_original_management_host_package(self):
        self.state['packagePath'] = str(self.root / 'missing-old-package')
        old_images = {'backend': 'example.com/backend@sha256:' + '1' * 64}
        old_values = {'global': {'resolvedImages': old_images}, 'syntheticSetting': 'old'}
        self.cluster.helm.return_value.stdout = json.dumps(old_values)
        self.quiesce.capture.return_value = {
            'claims': ['runtime-demo', 'auth-demo'], 'helmRevision': 1,
            'deployments': [{'name': 'demo-runtime', 'replicas': 1}],
            'services': [{'name': 'demo-backend'}], 'images': {'demo-runtime': old_images},
        }
        code, result = self.invoke('upgrade', real_materials=True)
        self.assertEqual(code, 0, result)
        directory = self.root / 'state/op-1/deployment'
        inventory = json.loads((directory / 'materials.json').read_text())
        self.assertEqual(inventory['applicationVersion']['releaseVersion'], '0.0.1')
        self.assertNotIn('packagePath', inventory)
        self.assertNotIn('confirmed', inventory['imageRetention'])
        self.assertEqual(yaml.safe_load((directory / 'images.yaml').read_text()),
                         {'global': {'resolvedImages': old_images}})
        self.assertIn('snapshot-record', self.actions)
        self.assertEqual(self.state['phase'], 'ready')

    def test_failure_boundaries(self):
        cases = (
            ("snapshot-preflight", "RESOURCE_NOT_READY", {"close", "stop", "helm"}, None),
            ("snapshot-pair", "RESOURCE_NOT_READY", {"migrate", "helm"}, "restore"),
            ("snapshot-record", "RESOURCE_NOT_READY", {"migrate", "helm"}, "restore"),
            ("snapshot-pair", "TIMEOUT", {"restore", "open", "migrate", "helm"}, None),
            ("snapshot-pair", "LOCK_CONFLICT", {"restore", "open", "migrate", "helm"}, None),
            ("migrate", "RESOURCE_NOT_READY", {"restore", "open", "helm"}, None),
            ("open", "RESOURCE_NOT_READY", {"restore", "cleanup"}, "close_all"),
        )
        for failure, error, forbidden, required in cases:
            with self.subTest(stage=failure, error=error):
                self.state = {"phase": "ready", "releaseVersion": "0.0.1", "chartVersion": "0.0.1"}
                self.actions.clear()
                self.failure, self.error = failure, error
                code, result = self.invoke("upgrade")
                self.assertNotEqual(code, 0, result)
                self.assertFalse(set(self.actions) & forbidden)
                if required:
                    self.assertIn(required, self.actions)

    def test_resume_only_reverifies_after_failed_verification(self):
        self.failure = "verify"
        code, result = self.invoke("upgrade")
        self.assertNotEqual(code, 0, result)
        self.assertEqual(self.state["upgrade"]["step"], "deployed")
        self.failure = None
        self.actions.clear()
        code, result = self.invoke("upgrade", resume=True, state_directory="another-host")
        self.assertEqual(code, 0, result)
        self.assertFalse(set(self.actions) & {"snapshot-pair", "migrate", "helm", "stop"})
        self.assertLess(self.actions.index("verify"), self.actions.index("open"))

    def test_legacy_migration_resume_is_rejected_before_mutation(self):
        for step in ("backed-up", "migration-running", "deployed"):
            with self.subTest(step=step):
                self.state.update(operationId="op-1", phase="migration-complete",
                                  upgrade={"step": step, "completedMigrations": ["runtime:tools"]})
                code, result = self.invoke("upgrade", resume=True)
                self.assertNotEqual(code, 0)
                self.assertEqual(result["errorCode"], "RECOVERY_REQUIRED")
                self.assertEqual(self.actions, [])


def test_logs_and_uninstall_prepare_without_image_archives(tmp_path):
    for action in (["logs", "export"], ["uninstall"], ["synthetic-chat"]):
        args = cce_cli.parse(action + ["--context", "example", "--namespace", "demo", "--release", "demo",
                                     "--operation-id", "operation-demo", "--state-dir", str(tmp_path)])
        operation = cce_cli.Operation(args, {"artifacts": []})
        operation.prepare()
        assert operation.state_dir == tmp_path / "operation-demo"
        assert operation.values is None
