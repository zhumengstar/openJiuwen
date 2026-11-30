# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Fail-closed Kubernetes/Helm adapter for the consumer CCE lifecycle."""
from __future__ import annotations

import json
import subprocess
import threading
import time

from contextlib import contextmanager
from datetime import datetime, timezone
from typing import Any, Iterator

import yaml


class ClusterError(RuntimeError):
    """A sanitized cluster operation failure."""

    def __init__(self, message: str, code: str = "RESOURCE_NOT_READY"):
        super().__init__(message)
        self.code = code


class Cluster:
    def __init__(self, context: str | None, namespace: str, release: str,
                 operation_id: str, timeout: int):
        self.context = context
        self.namespace = namespace
        self.release = release
        self.operation_id = operation_id
        self.timeout = max(1, int(timeout))
        self._held_lease: tuple[str, str, str] | None = None
        self._lease_lost = threading.Event()

    def kubectl(self, *args: str, namespace: str | None = None, timeout: int | None = None,
                input_text: str | None = None) -> subprocess.CompletedProcess[str]:
        cmd = ["kubectl"]
        if self.context:
            cmd += ["--context", self.context]
        ns = self.namespace if namespace is None else namespace
        if ns:
            cmd += ["-n", ns]
        cmd += list(args)
        try:
            result = subprocess.run(cmd, input=input_text, text=True, capture_output=True,
                                    timeout=timeout or self.timeout, check=False)
        except subprocess.TimeoutExpired as exc:
            raise ClusterError("cluster command timed out", "TIMEOUT") from exc
        except OSError as exc:
            raise ClusterError("cluster client could not be executed", "INTERNAL_ERROR") from exc
        if result.returncode:
            raise ClusterError("cluster request failed")
        return result

    def helm(self, *args: str, timeout: int | None = None) -> subprocess.CompletedProcess[str]:
        cmd = ["helm"]
        if self.context:
            cmd += ["--kube-context", self.context]
        cmd += list(args)
        try:
            result = subprocess.run(cmd, text=True, capture_output=True,
                                    timeout=timeout or self.timeout, check=False)
        except subprocess.TimeoutExpired as exc:
            raise ClusterError("Helm request timed out", "TIMEOUT") from exc
        except OSError as exc:
            raise ClusterError("Helm client could not be executed", "INTERNAL_ERROR") from exc
        if result.returncode:
            raise ClusterError("Helm request failed")
        return result

    def get(self, kind: str, name: str, namespace: str | None = None,
            optional: bool = False) -> dict[str, Any] | None:
        args = ["get", kind, name, "-o", "json"]
        if optional:
            args.append("--ignore-not-found=true")
        result = self.kubectl(*args, namespace=namespace)
        if optional and not result.stdout.strip():
            return None
        try:
            data = json.loads(result.stdout)
        except json.JSONDecodeError as exc:
            raise ClusterError("cluster returned invalid JSON") from exc
        if not isinstance(data, dict):
            raise ClusterError("cluster returned invalid resource")
        return data

    def release_identity(self, namespace: str, release: str, optional: bool = True) -> dict[str, Any] | None:
        """Read actual Helm metadata; only an explicit Helm not-found is optional."""
        cmd = ["helm", *(["--kube-context", self.context] if self.context else []),
               "get", "metadata", release, "-n", namespace, "-o", "json"]
        try:
            result = subprocess.run(cmd, text=True, capture_output=True, timeout=self.timeout, check=False)
        except subprocess.TimeoutExpired as exc:
            raise ClusterError("Helm identity query timed out", "TIMEOUT") from exc
        except OSError as exc:
            raise ClusterError("Helm client could not be executed", "INTERNAL_ERROR") from exc
        if result.returncode:
            if optional and (result.stderr or "").strip().lower() == "error: release: not found":
                return None
            raise ClusterError("unable to query actual Helm release identity")
        try:
            payload = json.loads(result.stdout)
            metadata = payload
            version, chart_version = metadata["appVersion"], metadata["version"]
            if (not isinstance(version, str) or not version or not isinstance(chart_version, str)):
                raise ValueError
            if (not chart_version):
                raise ValueError
            if payload.get("name", release) != release or payload.get("namespace", namespace) != namespace:
                raise ValueError
        except (KeyError, TypeError, ValueError) as exc:
            raise ClusterError("Helm release identity is invalid") from exc
        return {"namespace": namespace, "releaseName": release, "releaseVersion": version,
                "chartVersion": chart_version, "phase": payload.get("status")}

    def status(self) -> dict[str, Any]:
        helm = self.helm("status", self.release, "-n", self.namespace, "-o", "json")
        try:
            release_status = json.loads(helm.stdout)
        except json.JSONDecodeError as exc:
            raise ClusterError("Helm returned invalid status") from exc
        deployments = self.kubectl("get", "deployments", "-l",
                                   f"app.kubernetes.io/instance={self.release}", "-o", "json")
        endpoints = self.kubectl("get", "endpoints", "-l",
                                 f"app.kubernetes.io/instance={self.release}", "-o", "json")
        try:
            deployment_data, endpoint_data = json.loads(deployments.stdout), json.loads(endpoints.stdout)
        except json.JSONDecodeError as exc:
            raise ClusterError("cluster returned invalid status JSON") from exc
        state = self.get("configmap", f"{self.release}-cce-state", optional=True)
        try:
            installed = json.loads((state or {}).get("data", {}).get("state.json", "{}"))
        except json.JSONDecodeError as exc:
            raise ClusterError("installed operation state is invalid") from exc
        identity = self.release_identity(self.namespace, self.release, optional=False)
        raw_eps = installed.get("endpoints", [])
        safe_eps = []
        for endpoint in raw_eps:
            if not isinstance(endpoint, dict) or endpoint.get("namespace") != self.namespace:
                raise ClusterError("installed endpoint declaration is invalid")
            service = self.get("service", endpoint.get("serviceName", ""))
            service_meta = service.get("metadata", {})
            if service_meta.get("labels", {}).get("app.kubernetes.io/instance") != self.release:
                raise ClusterError("installed endpoint Service belongs to another release")
            ports = service.get("spec", {}).get("ports", [])
            if not any(port.get("port") == endpoint.get("port") and port.get(
                    "protocol", "TCP") == "TCP" for port in ports):
                raise ClusterError("installed endpoint port does not match the actual Service")
            safe_eps.append({key: endpoint.get(key)
                            for key in ("id", "serviceName", "namespace", "port", "protocol", "apiVersion")})
        return {"releaseVersion": identity["releaseVersion"],
                "chartVersion": identity["chartVersion"],
                "phase": installed.get("phase") or release_status.get("info", {}).get("status"),
                "endpoints": safe_eps, "helm": release_status,
                "deployments": deployment_data.get("items", []),
                "kubernetesEndpoints": endpoint_data.get("items", [])}

    @staticmethod
    def _valid_lease(lease: dict[str, Any], holder: str) -> bool:
        spec = lease.get("spec", {})
        if spec.get("holderIdentity") != holder:
            return False
        try:
            renewed = datetime.fromisoformat(str(spec.get("renewTime", "")).replace("Z", "+00:00"))
            duration = int(spec.get("leaseDurationSeconds", 0))
            return duration > 0 and (datetime.now(timezone.utc) - renewed).total_seconds() < duration
        except (ValueError, TypeError):
            return False

    def assert_lock(self) -> None:
        if self._lease_lost.is_set():
            raise ClusterError("operation lease was lost", "LOCK_CONFLICT")
        if self._held_lease:
            ns, name, holder = self._held_lease
            lease = self.get("lease", name, namespace=ns, optional=True)
            if not lease or not self._valid_lease(lease, holder):
                self._lease_lost.set()
                raise ClusterError("operation lease is no longer held", "LOCK_CONFLICT")
            return
        raise ClusterError("no operation lease has been acquired", "LOCK_CONFLICT")

    def _renew_loop(self, namespace: str, name: str, holder: str, stop: threading.Event) -> None:
        while not stop.wait(10):
            try:
                current = self.get("lease", name, namespace=namespace)
                metadata = current.get("metadata", {})
                spec = current.get("spec", {})
                if spec.get("holderIdentity") != holder:
                    self._lease_lost.set()
                    return
                resource_version = metadata.get("resourceVersion")
                if not resource_version:
                    self._lease_lost.set()
                    return
                now = datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")
                spec.update({"renewTime": now, "leaseDurationSeconds": 30})
                current["metadata"] = {"name": name, "namespace": namespace,
                                       "resourceVersion": resource_version,
                                       "labels": metadata.get("labels", {}),
                                       "annotations": metadata.get("annotations", {})}
                self.kubectl("replace", "-f", "-", namespace=namespace,
                             input_text=json.dumps(current), timeout=10)
            except Exception:
                self._lease_lost.set()
                return

    @contextmanager
    def lease(self, lock_holder: str | None = None) -> Iterator[None]:
        ns = self.namespace
        name = f"{self.release}-cce-operation"
        self._lease_lost.clear()
        if lock_holder:
            lease = self.get("lease", name, namespace=ns, optional=True)
            if not lease or not self._valid_lease(lease, lock_holder):
                raise ClusterError("delegated operation lease holder does not match", "LOCK_CONFLICT")
            self._held_lease = (ns, name, lock_holder)
            try:
                self.assert_lock()
                yield
                self.assert_lock()
            finally:
                # The caller owns renewal and release of a delegated lease.
                self._held_lease = None
            return
        holder = f"{self.namespace}/{self.release}/{self.operation_id}"
        self._claim_lease(ns, name, holder)
        self._held_lease = (ns, name, holder)
        self._lease_lost.clear()
        stop = threading.Event()
        renewer = threading.Thread(target=self._renew_loop, args=(ns, name, holder, stop), daemon=True)
        renewer.start()
        try:
            self.assert_lock()
            yield
            self.assert_lock()
        finally:
            stop.set()
            renewer.join(timeout=2)
            # release by resourceVersion CAS; don't release if ownership changed.
            try:
                current = self.get("lease", name, namespace=ns, optional=True)
                if current and current.get("spec", {}).get("holderIdentity") == holder:
                    current["metadata"] = {"name": name, "namespace": ns,
                                           "resourceVersion": current.get("metadata", {}).get("resourceVersion"),
                                           "labels": current.get("metadata", {}).get("labels", {}),
                                           "annotations": current.get("metadata", {}).get("annotations", {})}
                    current["spec"] = {"holderIdentity": "", "leaseDurationSeconds": 30,
                                       "acquireTime": datetime.now(timezone.utc).isoformat(
                                           timespec="microseconds").replace("+00:00", "Z"),
                                       "renewTime": datetime.now(timezone.utc).isoformat(
                                           timespec="microseconds").replace("+00:00", "Z"),
                                       "leaseTransitions": current.get("spec", {}).get("leaseTransitions", 0)}
                    self.kubectl("replace", "-f", "-", namespace=ns, input_text=json.dumps(current))
            except ClusterError:
                pass
            self._held_lease = None

    def _claim_lease(self, namespace: str, name: str, holder: str) -> None:
        current = self.get("lease", name, namespace=namespace, optional=True)
        now = datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")
        if current is None:
            doc = {"apiVersion": "coordination.k8s.io/v1", "kind": "Lease",
                   "metadata": {"name": name, "namespace": namespace,
                                "labels": {"app.kubernetes.io/managed-by": "consumer-cce",
                                           "app.kubernetes.io/instance": self.release}},
                   "spec": {"holderIdentity": holder, "leaseDurationSeconds": 30,
                            "acquireTime": now, "renewTime": now, "leaseTransitions": 0}}
            try:
                self.kubectl("create", "-f", "-", namespace=namespace, input_text=json.dumps(doc))
                return
            except ClusterError as exc:
                raise ClusterError("operation lease is already claimed", "LOCK_CONFLICT") from exc
        spec, metadata = current.get("spec", {}), current.get("metadata", {})
        old_holder = spec.get("holderIdentity", "")
        if old_holder:
            try:
                renewed = datetime.fromisoformat(str(spec.get("renewTime", "")).replace("Z", "+00:00"))
                duration = int(spec.get("leaseDurationSeconds", 0))
                expired = duration > 0 and (datetime.now(timezone.utc) - renewed).total_seconds() >= duration
            except (ValueError, TypeError):
                expired = False
            if not expired:
                raise ClusterError("operation lease is already claimed", "LOCK_CONFLICT")
        rv = metadata.get("resourceVersion")
        if not rv:
            raise ClusterError("operation lease cannot be safely updated", "LOCK_CONFLICT")
        current["metadata"] = {"name": name, "namespace": namespace, "resourceVersion": rv,
                               "labels": metadata.get("labels", {}),
                               "annotations": metadata.get("annotations", {})}
        spec.update({"holderIdentity": holder, "leaseDurationSeconds": 30,
                     "acquireTime": now, "renewTime": now,
                     "leaseTransitions": int(spec.get("leaseTransitions", 0)) + (1 if old_holder else 0)})
        current["spec"] = spec
        self.kubectl("replace", "-f", "-", namespace=namespace, input_text=json.dumps(current))

    def apply(self, obj: dict[str, Any]) -> dict[str, Any]:
        if not isinstance(obj, dict) or not obj.get("apiVersion") or not obj.get("kind"):
            raise ClusterError("manifest object is invalid")
        metadata = obj.setdefault("metadata", {})
        labels = metadata.setdefault("labels", {})
        if labels.get("app.kubernetes.io/instance") != self.release:
            raise ClusterError("resource does not belong to this release")
        if metadata.get("namespace", self.namespace) != self.namespace:
            raise ClusterError("resource namespace does not match the operation")
        self.assert_lock()
        metadata.setdefault("namespace", self.namespace)
        result = self.kubectl("apply", "-f", "-", input_text=json.dumps(obj))
        try:
            return json.loads(result.stdout) if result.stdout.strip().startswith("{") else {"applied": True}
        except json.JSONDecodeError as exc:
            raise ClusterError("cluster returned invalid apply result") from exc

    def run_job(self, manifest: dict[str, Any]) -> dict[str, Any]:
        if manifest.get("kind") != "Job":
            raise ClusterError("maintenance resource must be a Job")
        metadata = manifest.get("metadata", {})
        labels = metadata.get("labels", {})
        if labels.get("app.kubernetes.io/instance") != self.release or not metadata.get("name"):
            raise ClusterError("Job ownership is invalid")
        if manifest.get("spec", {}).get("backoffLimit", 0) != 0:
            raise ClusterError("maintenance Job retries must be disabled")
        spec = manifest.get("spec", {})
        if spec.get("parallelism", 1) != 1 or spec.get("completions", 1) != 1:
            raise ClusterError("maintenance Job must have one completion and one worker")
        if spec.get("template", {}).get("spec", {}).get("restartPolicy") != "Never":
            raise ClusterError("maintenance Job restartPolicy must be Never")
        if metadata.get("namespace", self.namespace) != self.namespace:
            raise ClusterError("Job namespace does not match the operation")
        name = metadata["name"]
        operation_annotation = "consumer.cce/operation-id"
        annotations = metadata.setdefault("annotations", {})
        if annotations.get(operation_annotation, self.operation_id) != self.operation_id:
            raise ClusterError("Job belongs to another operation")
        annotations[operation_annotation] = self.operation_id
        declared_deadline = spec.get("activeDeadlineSeconds", self.timeout)
        if not isinstance(declared_deadline, int) or isinstance(declared_deadline, bool) or declared_deadline <= 0:
            raise ClusterError("Job deadline must be a positive number of seconds")
        spec["activeDeadlineSeconds"] = min(declared_deadline, self.timeout)
        self.assert_lock()
        existing = self.get("job", name, optional=True)
        if existing:
            old_meta = existing.get("metadata", {})
            if (
                old_meta.get('labels', {}).get('app.kubernetes.io/instance') != self.release
                or old_meta.get('annotations', {}).get(operation_annotation) != self.operation_id
            ):
                raise ClusterError("existing Job does not belong to this operation")
        else:
            self.kubectl("create", "-f", "-", input_text=json.dumps(manifest))
        deadline = time.monotonic() + self.timeout
        completed = False
        try:
            while time.monotonic() < deadline:
                self.assert_lock()
                job = self.get("job", name)
                conditions = job.get("status", {}).get("conditions", [])
                if any(c.get("type") == "Failed" and c.get("status") == "True" for c in conditions):
                    completed = True
                    raise ClusterError("maintenance Job failed", "MIGRATION_FAILED")
                if any(c.get("type") == "Complete" and c.get("status") == "True" for c in conditions):
                    completed = True
                    return {"name": name, "status": "Complete"}
                time.sleep(min(2, max(0, deadline - time.monotonic())))
            raise ClusterError("maintenance Job timed out", "TIMEOUT")
        finally:
            # Never kill a running migration after timeout or lease loss. The
            # coordinator must retain stop state and inspect its durable marker.
            if completed:
                self.kubectl("delete", "job", name, "--wait=true", "--timeout=60s", namespace=self.namespace)
                self.wait_pods_gone(f"job-name={name}", self.namespace, 60)

    def wait_pods_gone(self, selector: str, namespace: str, seconds: int) -> None:
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            pods = self.kubectl("get", "pods", "-l", selector, "-o", "json", namespace=namespace)
            if not json.loads(pods.stdout).get("items", []):
                return
            time.sleep(1)
        raise ClusterError("Pod termination timed out", "TIMEOUT")

    def validate_manifests(self, rendered: str, allow_ingress_backend_missing: bool = False) -> None:
        """Validate manifests without persisting them.

        CCE server-side validation rejects a first-install Ingress when its
        backend Service is included in the same Helm release but does not yet
        exist. Validate those Ingress objects client-side while retaining
        server-side admission validation for the other resources.
        """
        if not isinstance(rendered, str) or not rendered.strip():
            raise ClusterError("rendered manifests are empty", "CONFIG_INVALID")
        if not allow_ingress_backend_missing:
            self.kubectl("apply", "--dry-run=server", "--validate=strict", "-f", "-",
                         input_text=rendered)
            return
        documents = [obj for obj in yaml.safe_load_all(rendered) if obj]
        services = {(obj.get("metadata", {}).get("namespace", self.namespace),
                     obj.get("metadata", {}).get("name")): obj
                    for obj in documents if obj.get("kind") == "Service"}
        server, client = [], []
        for obj in documents:
            missing_backend = False
            if obj.get("kind") == "Ingress":
                ns = obj.get("metadata", {}).get("namespace", self.namespace)
                spec = obj.get("spec", {})
                backends = [path.get("backend", {}) for rule in spec.get("rules", [])
                            for path in rule.get("http", {}).get("paths", [])]
                if spec.get("defaultBackend"):
                    backends.append(spec["defaultBackend"])
                for backend in backends:
                    service = backend.get("service", {})
                    name = service.get("name")
                    if not name:
                        continue
                    if self.get("service", name, namespace=ns, optional=True) is None:
                        rendered_service = services.get((ns, name))
                        port = service.get("port", {})
                        if rendered_service is None or not any(
                            ("number" in port and p.get("port") == port["number"]) or
                            ("name" in port and p.get("name") == port["name"])
                            for p in rendered_service.get("spec", {}).get("ports", [])
                        ):
                            raise ClusterError(
                                "Ingress backend is missing from the cluster and rendered Services", "CONFIG_INVALID")
                        missing_backend = True
            (client if missing_backend else server).append(obj)
        if server:
            self.kubectl("apply", "--dry-run=server", "--validate=strict", "-f", "-",
                         input_text=yaml.safe_dump_all(server, sort_keys=False))
        if client:
            self.kubectl("apply", "--dry-run=client", "--validate=strict", "-f", "-",
                         input_text=yaml.safe_dump_all(client, sort_keys=False))

    def check_permissions(self) -> None:
        """Check permissions used later, before stopping any writer."""
        required = {
            "deployments.apps": ("get", "list", "create", "patch", "update"),
            "deployments.apps/scale": ("get", "patch", "update"),
            "jobs.batch": ("get", "list", "create", "delete"),
            "pods": ("get", "list"), "pods/exec": ("create",),
            "services": ("get", "list", "create", "patch", "update"),
            "configmaps": ("get", "create", "patch", "update"),
            "secrets": ("get", "list", "create", "update", "delete"),
            "persistentvolumeclaims": ("get",),
            "ingresses.networking.k8s.io": ("get", "list", "create", "patch", "update"),
            "leases.coordination.k8s.io": ("get", "create", "update"),
        }
        for resource, verbs in required.items():
            for verb in verbs:
                result = self.kubectl("auth", "can-i", verb, resource)
                if result.stdout.strip().lower() != "yes":
                    raise ClusterError("required lifecycle permission is not granted")
        for verb, resource in (("list", "nodes"), ("list", "ingresses.networking.k8s.io"), ("get", "persistentvolumes"),
                               ("get", "storageclasses.storage.k8s.io"), ("get", "csidrivers.storage.k8s.io")):
            result = self.kubectl("auth", "can-i", verb, resource, "--all-namespaces", namespace="")
            if result.stdout.strip().lower() != "yes":
                raise ClusterError("required cluster visibility permission is not granted")

    def assert_claims_idle(self, claims: list[str]) -> None:
        """Refuse a competing mount, including Pods owned by other releases."""
        if not claims or any(not isinstance(name, str) or not name for name in claims):
            raise ClusterError("PVC names must be supplied", "CONFIG_INVALID")
        pods = json.loads(self.kubectl("get", "pods", "-o", "json").stdout).get("items", [])
        for pod in pods:
            if pod.get("status", {}).get("phase") in {"Succeeded", "Failed"}:
                continue
            for volume in pod.get("spec", {}).get("volumes", []):
                if volume.get("persistentVolumeClaim", {}).get("claimName") in claims:
                    raise ClusterError("a nonterminal Pod still references a maintenance PVC")

    @staticmethod
    def _node_requirement(requirement: dict[str, Any], fields: dict[str, Any]) -> bool:
        key, operator, values = requirement.get("key"), requirement.get("operator"), requirement.get("values", [])
        if not isinstance(key, str) or not isinstance(values, list):
            raise ClusterError("PV node affinity requirement is malformed")
        present, actual = key in fields, fields.get(key)
        if operator in {"In", "NotIn"}:
            if not values:
                raise ClusterError("PV node affinity set must not be empty")
            return (present and actual in values) if operator == "In" else (not present or actual not in values)
        if operator in {"Exists", "DoesNotExist"}:
            if values:
                raise ClusterError("PV existence affinity cannot contain values")
            return present if operator == "Exists" else not present
        if operator in {"Gt", "Lt"}:
            if len(values) != 1:
                raise ClusterError("PV numeric affinity requires one value")
            try:
                expected = int(values[0])
            except (TypeError, ValueError) as exc:
                raise ClusterError("PV numeric affinity value is invalid") from exc
            try:
                observed = int(actual) if present else None
            except (TypeError, ValueError):
                return False
            return observed is not None and (observed > expected if operator == "Gt" else observed < expected)
        raise ClusterError("PV node affinity operator is unsupported")

    @classmethod
    def _matches_pv(cls, pv: dict[str, Any], node: dict[str, Any]) -> bool:
        required = pv.get("spec", {}).get("nodeAffinity", {}).get("required")
        if required is None:
            return True
        terms = required.get("nodeSelectorTerms", [])
        labels = node.get("metadata", {}).get("labels", {})
        fields = {"metadata.name": node.get("metadata", {}).get("name")}
        for term in terms:
            expressions, match_fields = term.get("matchExpressions", []), term.get("matchFields", [])
            if not expressions and not match_fields:
                continue
            if all(cls._node_requirement(req, labels) for req in expressions) and all(
                    cls._node_requirement(req, fields) for req in match_fields):
                return True
        return False

    def _volume_topology(self, name: str, pvc: dict[str, Any], nodes: list[dict[str, Any]],
                         selector: dict[str, str], arch: str) -> dict[str, Any]:
        spec = pvc.get("spec", {})
        volume_name = spec.get("volumeName")
        if not isinstance(volume_name, str) or not volume_name:
            raise ClusterError("Bound PVC has no bound volume identity")
        pv = self.get("persistentvolume", volume_name, namespace="")
        pv_spec = pv.get("spec", {})
        claim = pv_spec.get("claimRef", {})
        if (claim.get("namespace") != self.namespace or claim.get("name") !=
                name or claim.get("uid") != pvc.get("metadata", {}).get("uid")):
            raise ClusterError("PV binding does not match the current PVC identity")
        if (not claim.get("uid")):
            raise ClusterError("PV binding does not match the current PVC identity")
        storage_class = spec.get("storageClassName", "")
        if storage_class != pv_spec.get("storageClassName", ""):
            raise ClusterError("PV and PVC storage classes disagree")
        provisioner = None
        if storage_class:
            provisioner = self.get("storageclass", storage_class, namespace="").get("provisioner")
            if not isinstance(provisioner, str) or not provisioner:
                raise ClusterError("storage class provisioner is invalid")
        csi = pv_spec.get("csi", {})
        driver = csi.get("driver")
        if driver:
            self.get("csidriver", driver, namespace="")
            if not csi.get("volumeHandle"):
                raise ClusterError("CSI PV volume identity is missing")
        candidates = []
        for node in nodes:
            labels = node.get("metadata", {}).get("labels", {})
            if labels.get("kubernetes.io/arch") != arch or node.get("spec", {}).get("unschedulable", False):
                continue
            conditions = node.get("status", {}).get("conditions", [])
            if not any(c.get("type") == "Ready" and c.get("status") == "True" for c in conditions):
                continue
            if not all(labels.get(key) == value for key, value in selector.items()):
                continue
            if self._matches_pv(pv, node):
                candidates.append(node)
        if not candidates:
            raise ClusterError("no eligible Ready node satisfies PV topology and workload selection")
        # Discovery does not prove locking/fsync semantics or SQLite/WAL support.
        return {"volumeName": volume_name, "storageClass": storage_class, "provisioner": provisioner,
                "csiDriver": driver, "sqliteCompatibility": "requires-filesystem-verification",
                "candidateNodes": [node["metadata"]["name"] for node in candidates]}

    def preflight(self, values: dict[str, Any], release_metadata: dict[str, Any]) -> dict[str, Any]:
        solver = values.get("solver", {})
        sections = ["consumer", "sharedAuth"] + (["solver"] if solver.get("enabled") else [])
        claims = []
        for section in sections:
            path = values.get(section, {}).get("persistence", {}).get("existingClaim")
            if not isinstance(path, str) or not path:
                raise ClusterError("required PVC name is missing")
            claims.append(path)
        if len(set(claims)) != len(claims):
            raise ClusterError("persistent data PVCs must be distinct")
        pvc_data = []
        pvc_objects = {}
        for name in claims:
            pvc = self.get("pvc", name)
            spec, status = pvc.get("spec", {}), pvc.get("status", {})
            if status.get("phase") != "Bound" or spec.get("volumeMode", "Filesystem") != "Filesystem":
                raise ClusterError("required PVC is not Bound Filesystem storage")
            if "ReadWriteOnce" not in spec.get("accessModes", []):
                raise ClusterError("required PVC must use ReadWriteOnce")
            pvc_objects[name] = pvc
            pvc_data.append({"name": name, "phase": status["phase"], "accessModes": spec.get("accessModes", [])})
        required_secrets = self._secret_refs(values)
        access = values.get("global", {}).get("access", {})
        if access.get("protocol") == "HTTPS":
            tls_name = access.get("tlsSecretName")
            if not isinstance(tls_name, str) or not tls_name:
                raise ClusterError("HTTPS requires an existing TLS Secret")
            required_secrets.add(tls_name)
        mcp_access = access.get("mcp", {})
        if isinstance(mcp_access, dict) and mcp_access.get("enabled"):
            mcp_tls_name = mcp_access.get("tlsSecretName")
            if not isinstance(mcp_tls_name, str) or not mcp_tls_name:
                raise ClusterError("MCP HTTPS requires an existing TLS Secret")
            required_secrets.add(mcp_tls_name)
        key_refs = [values.get("sharedAuth", {}).get("adminTokenSecret", {}),
                    values.get("sharedAuth", {}).get("bootstrapPasswordSecret", {}),
                    values.get("consumer", {}).get("mcp", {}).get("tokenSecret", {}),
                    values.get("global", {}).get("integration", {}).get("serviceTokenSecret", {})]
        if solver.get("enabled"):
            token_ref = solver.get("tokenSecret", {})
            if not token_ref.get("name") or not token_ref.get("key"):
                raise ClusterError("solver token Secret name and key are required")
            key_refs.append(token_ref)
        for secret_name in sorted(required_secrets):
            secret = self.get("secret", secret_name)
            if not isinstance(secret.get("data"), dict) and not isinstance(secret.get("stringData"), dict):
                raise ClusterError("required Secret has no data keys")
            keys = set(secret.get("data", {})) | set(secret.get("stringData", {}))
            if any(ref.get("name") == secret_name and ref.get("key") not in keys for ref in key_refs):
                raise ClusterError("required Secret key is missing")
            if secret_name in values.get("global", {}).get("imageDelivery", {}).get("pullSecretNames", []):
                if secret.get("type") != "kubernetes.io/dockerconfigjson" or ".dockerconfigjson" not in keys:
                    raise ClusterError("image pull Secret has an invalid type or missing key")
            web_certificate = access.get("protocol") == "HTTPS" and secret_name == access.get("tlsSecretName")
            mcp_certificate = (isinstance(mcp_access, dict) and mcp_access.get("enabled")
                               and secret_name == mcp_access.get("tlsSecretName"))
            if web_certificate or mcp_certificate:
                if secret.get("type") != "kubernetes.io/tls" or not {"tls.crt", "tls.key"}.issubset(keys):
                    raise ClusterError("TLS Secret has an invalid type or missing key")
        nodes = self.kubectl("get", "nodes", "-o", "json")
        node_items = json.loads(nodes.stdout).get("items", [])
        selector = values.get("consumer", {}).get("nodeSelector", {}) or {}
        ready = []
        for node in node_items:
            labels = node.get("metadata", {}).get("labels", {})
            conditions = node.get("status", {}).get("conditions", [])
            is_ready = any(c.get("type") == "Ready" and c.get("status") == "True" for c in conditions)
            if is_ready and not node.get("spec", {}).get("unschedulable", False) and all(
                    labels.get(k) == v for k, v in selector.items()):
                ready.append(node)
        if not ready:
            raise ClusterError("no Ready node matches the consumer selector")
        platform = release_metadata.get("platform")
        arch = "amd64" if platform == "linux-amd64" else "arm64" if platform == "linux-arm64" else None
        if not arch:
            raise ClusterError("release platform is invalid")
        if not any(node.get("metadata", {}).get("labels", {}).get("kubernetes.io/arch") == arch for node in ready):
            raise ClusterError("no matching Ready node supports the release architecture")
        auth_selector = values.get("sharedAuth", {}).get("nodeSelector", {}) or {}
        if not any(all(node.get("metadata", {}).get("labels", {}).get(k) == v for k, v in auth_selector.items())
                   and node.get("metadata", {}).get("labels", {}).get("kubernetes.io/arch") == arch
                   and not node.get("spec", {}).get("unschedulable", False)
                   and any(c.get("type") == "Ready" and c.get("status") == "True"
                           for c in node.get("status", {}).get("conditions", []))
                   for node in node_items):
            raise ClusterError("no Ready architecture-compatible node matches the auth selector")
        frontend_selector = values.get("frontend", {}).get("nodeSelector", {}) or {}
        if not any(all(node.get("metadata", {}).get("labels", {}).get(k) == v for k, v in frontend_selector.items())
                   and node.get("metadata", {}).get("labels", {}).get("kubernetes.io/arch") == arch
                   and not node.get("spec", {}).get("unschedulable", False)
                   and any(c.get("type") == "Ready" and c.get("status") == "True"
                           for c in node.get("status", {}).get("conditions", []))
                   for node in node_items):
            raise ClusterError("no Ready architecture-compatible node matches the frontend selector")
        for index, name in enumerate(claims):
            workload_selector = values.get(sections[index], {}).get("nodeSelector", {}) or {}
            pvc_data[index].update(self._volume_topology(name, pvc_objects[name], node_items, workload_selector, arch))

        self._check_ingress_conflicts(values)
        supported_nodes = []
        for node in node_items:
            labels = node.get("metadata", {}).get("labels", {})
            if labels.get("kubernetes.io/arch") != arch or node.get("spec", {}).get("unschedulable", False):
                continue
            conditions = node.get("status", {}).get("conditions", [])
            if any(c.get("type") == "Ready" and c.get("status") == "True" for c in conditions):
                supported_nodes.append(node["metadata"]["name"])
        return {"pvcs": pvc_data, "readyMatchingNodes": len(ready), "nodes": supported_nodes,
                "secretNames": sorted(required_secrets)}

    @staticmethod
    def _secret_refs(values: dict[str, Any]) -> set[str]:
        refs = set(values.get("global", {}).get("imageDelivery", {}).get("pullSecretNames", []))
        for parent, field in (("sharedAuth", "adminTokenSecret"), ("sharedAuth", "bootstrapPasswordSecret"),
                              ("consumer", "mcp")):
            value = values.get(parent, {}).get(field, {})
            if parent == "consumer":
                value = value.get("tokenSecret", {})
            if isinstance(value, dict) and value.get("name"):
                refs.add(value["name"])
        solver = values.get("solver", {})
        if solver.get("enabled") and solver.get("tokenSecret", {}).get("name"):
            refs.add(solver["tokenSecret"]["name"])
        integration = values.get("global", {}).get("integration", {}).get("serviceTokenSecret", {})
        if isinstance(integration, dict) and integration.get("name"):
            refs.add(integration["name"])
        if values.get("consumer", {}).get("environmentSecretName"):
            refs.add(values["consumer"]["environmentSecretName"])
        return refs

    def _check_ingress_conflicts(self, values: dict[str, Any]) -> None:
        access = values.get("global", {}).get("access", {})
        elb_id = access.get("elb", {}).get("id")
        routes = access.get("routes", [])
        if not elb_id:
            raise ClusterError("ELB identifier is required")
        if not isinstance(routes, list) or not routes:
            raise ClusterError("at least one Ingress route is required")
        current = self.kubectl("get", "ingress", "-A", "-o", "json", namespace="")
        existing = json.loads(current.stdout).get("items", [])
        listeners = {str(access.get("listenerPort", ""))}
        mcp_access = access.get("mcp", {})
        if isinstance(mcp_access, dict) and mcp_access.get("enabled"):
            listeners.add(str(mcp_access.get("listenerPort", "")))
        for ingress in existing:
            metadata = ingress.get("metadata", {})
            annotations = metadata.get("annotations", {})
            if annotations.get("kubernetes.io/elb.id") != elb_id:
                continue
            if str(annotations.get("kubernetes.io/elb.port", "")) not in listeners:
                continue
            owned = metadata.get("namespace") == self.namespace and metadata.get(
                "labels", {}).get("app.kubernetes.io/instance") == self.release
            if not owned:
                raise ClusterError("requested ELB listener is already used by another release")

    def helm_apply(self, chart: str, values_paths: list[str], action: str,
                   parameters: dict[str, Any] | None = None) -> dict[str, Any]:
        if action not in {"install", "upgrade"}:
            raise ClusterError("Helm action must be install or upgrade")
        if parameters is not None and (parameters.get("namespace") !=
                                       self.namespace or parameters.get("context") != self.context):
            raise ClusterError("Helm namespace and context must match the validated operation")
        namespace_obj = self.get("namespace", self.namespace, namespace="")
        if not namespace_obj:
            raise ClusterError("target namespace does not exist")
        self.assert_lock()
        current = self.helm("status", self.release, "-n", self.namespace, "-o", "json") if self._helm_exists() else None
        if action == "install" and current is not None:
            raise ClusterError("install refuses an existing release")
        if action == "upgrade" and current is None:
            raise ClusterError("upgrade requires an existing release")
        args = [action, self.release, chart, "-n", self.namespace, "--wait", "--timeout", f"{self.timeout}s"]
        if parameters and parameters.get("postRenderer"):
            args += ["--post-renderer", parameters["postRenderer"]]
        for path in values_paths:
            args += ["-f", path]
        if action == "install":
            args.append("--skip-crds")
        result = self.helm(*args)
        try:
            return json.loads(result.stdout) if result.stdout.strip().startswith("{") else {"status": "succeeded"}
        except json.JSONDecodeError as exc:
            raise ClusterError("Helm returned invalid result") from exc

    def _helm_exists(self) -> bool:
        cmd = ["helm"]
        if self.context:
            cmd += ["--kube-context", self.context]
        cmd += ["status", self.release, "-n", self.namespace, "-o", "json"]
        try:
            result = subprocess.run(cmd, text=True, capture_output=True, timeout=self.timeout, check=False)
        except subprocess.TimeoutExpired as exc:
            raise ClusterError("Helm status timed out", "TIMEOUT") from exc
        except OSError as exc:
            raise ClusterError("Helm client could not be executed", "INTERNAL_ERROR") from exc
        if result.returncode == 0:
            return True
        # Helm CLI distinguishes absent release text from all other failures only in stderr.
        if "release: not found" in (result.stderr or "").lower():
            return False
        raise ClusterError("unable to determine current Helm release state")

    def assert_data_mounts(self, claims: list[str], *, components=None) -> None:
        """Verify both the desired and running mounts before reopening services."""
        if len(claims) not in (2, 3) or len(set(claims)) != len(claims) or not all(claims):
            raise ClusterError("two or three distinct persistent data claims are required")
        workloads = [
            ("runtime", claims[0], {"backend": "/app/.onto-runtime", "mcp": "/app/.onto-runtime"}),
            ("auth", claims[1], {"auth-server": "/data"}),
        ]
        if len(claims) == 3:
            workloads.append(("ortools-solver", claims[2], {"ortools-solver": "/var/lib/ortools-solver"}))
        for component, claim, required in workloads:
            if components is not None and component not in components:
                continue
            deployment = self.get("deployment", f"{self.release}-" + component)
            pod_result = self.kubectl(
                "get", "pods", "-l",
                f"app.kubernetes.io/instance={self.release},app.kubernetes.io/component={component}", "-o", "json")
            pods = json.loads(pod_result.stdout).get("items", [])
            if not pods or any(p.get("metadata", {}).get("deletionTimestamp") for p in pods):
                raise ClusterError("data workload is not stable for mount verification")
            specs = [deployment.get("spec", {}).get("template", {}).get("spec", {})]
            specs.extend(p.get("spec", {}) for p in pods)
            for spec in specs:
                volumes = {v["name"]: v.get("persistentVolumeClaim", {}) for v in spec.get("volumes", [])}
                containers = {c["name"]: c for c in spec.get("containers", [])}
                for container_name, mount_path in required.items():
                    mounts = [m for m in containers.get(container_name, {}).get("volumeMounts", [])
                              if m.get("mountPath") == mount_path]
                    if (len(mounts) != 1 or mounts[0].get("readOnly") or mounts[0].get("subPath")):
                        raise ClusterError("data workload is not mounted to the original PVC")
                    if (mounts[0].get("subPathExpr") or volumes.get(mounts[0].get("name"), {}).get(
                            "claimName") != claim or volumes.get(mounts[0].get("name"), {}).get("readOnly")):
                        raise ClusterError("data workload is not mounted to the original PVC")

    def verify(self, values: dict[str, Any] | None = None, *, components=None) -> dict[str, Any]:
        if components is None:
            data = self.status()
        else:
            data = {"deployments": json.loads(self.kubectl("get", "deployments", "-l",
                    f"app.kubernetes.io/instance={self.release}", "-o", "json").stdout)["items"]}
        solver_enabled = (values or {}).get("solver", {}).get("enabled", False)
        required = {f"{self.release[:40].rstrip('-')}-runtime", f"{self.release[:40].rstrip('-')}-auth",
                    f"{self.release[:40].rstrip('-')}-frontend"}
        if solver_enabled:
            required.add(f"{self.release[:40].rstrip('-')}-ortools-solver")
        if components is not None:
            selected = {f"{self.release}-{role}" for role in components}
            if not selected <= required:
                raise ClusterError("unknown component selected for health verification")
            required = selected
        found = set()
        for deployment in data["deployments"]:
            name = deployment.get("metadata", {}).get("name")
            status = deployment.get("status", {})
            spec = deployment.get("spec", {})
            if name in required:
                if (
                    spec.get('replicas', 0) < 1
                    or status.get('observedGeneration', 0) < deployment.get('metadata', {}).get('generation', 0)
                    or status.get('availableReplicas', 0) < spec.get('replicas', 1)
                ):
                    raise ClusterError("owned Deployment is not Available")
                found.add(name)
        if found != required:
            raise ClusterError("owned Deployments are incomplete")
        if components is None or "runtime" in components:
            runtime_pods = self.kubectl("get", "pods", "-l",
                                        f"app.kubernetes.io/instance={self.release},"
                                        "app.kubernetes.io/component=runtime",
                                        "-o", "json")
            pods = json.loads(runtime_pods.stdout).get("items", [])
            if len(pods) != 1:
                raise ClusterError("runtime Pod is not uniquely available for verification")
            pod_name = pods[0].get("metadata", {}).get("name")
            self.kubectl("exec", pod_name, "-c", "backend", "--", "python", "-c",
                         "import urllib.request; urllib.request.urlopen('http://127.0.0.1:5055/health', timeout=5)")
            self.kubectl("exec", pod_name, "-c", "jiuwenbox", "--", "python3", "-c",
                         "import socket,http.client;s=socket.socket(socket.AF_UNIX);s.settimeout(5);"
                         "s.connect('/run/jiuwenbox/jiuwenbox.sock');c=http.client.HTTPConnection('localhost');"
                         "c.sock=s;c.request('GET','/health');exit(0 if c.getresponse().status==200 else 1)")
            self.kubectl("exec", pod_name, "-c", "mcp", "--", "python", "-c",
                         "import urllib.request; urllib.request.urlopen('http://127.0.0.1:7488/health',timeout=5)")
        checks = [("auth", "auth-server", 5056), ("frontend", "frontend", 80)]
        if solver_enabled:
            checks.append(("ortools-solver", "ortools-solver", 8080))
        for component, container, port in checks:
            if components is not None and component not in components:
                continue
            pod_list = self.kubectl(
                "get", "pods", "-l",
                f"app.kubernetes.io/instance={self.release},app.kubernetes.io/component={component}", "-o", "json")
            candidates = json.loads(pod_list.stdout).get("items", [])
            if len(candidates) != 1:
                raise ClusterError(f"{component} Pod is not uniquely available")
            candidate = candidates[0].get("metadata", {}).get("name")
            if component == "ortools-solver":
                if not candidate or candidates[0].get("metadata", {}).get("deletionTimestamp"):
                    raise ClusterError("solver Pod is not Ready for verification")
                conditions = candidates[0].get("status", {}).get("conditions", [])
                if not any(condition.get("type") == "Ready" and condition.get("status") == "True"
                           for condition in conditions):
                    raise ClusterError("solver Pod is not Ready for verification")
            if component == "frontend":
                self.kubectl("exec", candidate, "-c", container, "--", "wget", "-q",
                             "-O", "/dev/null", "-T", "5", "http://127.0.0.1/")
            else:
                self.kubectl("exec", candidate, "-c", container, "--", "python", "-c",
                             "import urllib.request; "
                             f"urllib.request.urlopen('http://127.0.0.1:{port}/health',timeout=5)")
        if components is None or "runtime" in components:
            self.assert_lock()
            self.kubectl("exec", pod_name, "-c", "backend", "--", "env", "PYTHONPATH=/app", "python",
                         "/opt/opsctl/cce_sandbox_probe.py", "--timeout-seconds", "30")
        return {"status": "verified", "deployments": sorted(required)}
