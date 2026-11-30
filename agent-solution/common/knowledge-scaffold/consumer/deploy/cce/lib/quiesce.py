"""CCE upgrade traffic gating, bounded draining and stopped-writer checks."""
from __future__ import annotations

import copy
import json
import subprocess
import urllib.parse
import threading
from datetime import datetime, timezone
import time
from typing import Any

from cluster import ClusterError

TRAFFIC = "consumer.cce/traffic"
# Read existing diagnostics inside the Pod; no HTTP credentials or data are copied.
DRAIN_PROBE = """import json, urllib.request
with urllib.request.urlopen('http://127.0.0.1:5055/health/runtime', timeout=10) as response:
    metrics = json.load(response)
connections = 0
for name in ('/proc/net/tcp', '/proc/net/tcp6'):
    with open(name) as stream:
        for row in list(stream)[1:]:
            fields = row.split()
            address, port = fields[1].split(':')
            remote = fields[2].split(':')[0]
            if int(port, 16) in (5055, 7488, 8322) and fields[3] == '01':
                if remote not in ('0100007F', '00000000000000000000000001000000', '0000000000000000FFFF00000100007F'):
                    connections += 1
metrics['external_connections'] = connections
print(json.dumps(metrics))
"""
AUTH_DRAIN_PROBE = """import json
connections = 0
for name in ('/proc/net/tcp', '/proc/net/tcp6'):
    with open(name) as stream:
        for row in list(stream)[1:]:
            fields = row.split()
            if int(fields[1].split(':')[1], 16) == 5056 and fields[3] == '01':
                connections += 1
print(json.dumps({'connections': connections}))
"""

# Query the existing store read-only. Constructing AttemptStore would fence
# accepted/running jobs as attempt_lost and is unsafe during draining.
SOLVER_DRAIN_PROBE = AUTH_DRAIN_PROBE.replace("5056", "8080").replace(
    "print(json.dumps({'connections': connections}))",
    """import os, sqlite3
from pathlib import Path
path = Path(os.environ.get('ORTOOLS_SOLVER_STATE_DIR', '/var/lib/ortools-solver')) / 'attempts.sqlite3'
with sqlite3.connect(path.as_uri() + '?mode=ro', uri=True, timeout=5) as database:
    active = database.execute("SELECT count(*) FROM attempts WHERE status IN ('accepted', 'running')").fetchone()[0]
print(json.dumps({'connections': connections, 'active_jobs': active}))""",
)


class Quiesce:
    def __init__(self, cluster):
        self.cluster = cluster
        self.selector = f"app.kubernetes.io/instance={cluster.release}"

    def list_resources(self, kind: str, selected: bool = True) -> list[dict[str, Any]]:
        args = ["get", kind, "-o", "json"]
        if selected:
            args.extend(["-l", self.selector])
        try:
            items = json.loads(self.cluster.kubectl(*args).stdout)["items"]
        except (ValueError, KeyError, TypeError) as exc:
            raise ClusterError("cannot inspect upgrade workload state") from exc
        if not isinstance(items, list):
            raise ClusterError("invalid upgrade workload list")
        return items

    def revision(self) -> int:
        try:
            status = json.loads(self.cluster.helm("status", self.cluster.release,
                                "-n", self.cluster.namespace, "-o", "json").stdout)
            revision = int(status["version"])
            if revision < 1 or status["info"]["status"] != "deployed":
                raise ValueError
            return revision
        except (ValueError, KeyError, TypeError) as exc:
            raise ClusterError("upgrade requires a deployed Helm revision") from exc

    def assert_exclusive_controllers(self, claims: list[str], deployments: list[dict]) -> None:
        owned_uids = {item["metadata"]["uid"] for item in deployments}
        names = {item["metadata"]["name"] for item in deployments}
        for kind in ("deployments", "statefulsets", "daemonsets", "jobs", "cronjobs"):
            for item in self.list_resources(kind, selected=False):
                spec = item.get("spec", {})
                if kind == "cronjobs":
                    spec = spec.get("jobTemplate", {}).get("spec", {})
                volumes = spec.get("template", {}).get("spec", {}).get("volumes", [])
                uses_claim = any(volume.get("persistentVolumeClaim", {}).get(
                    "claimName") in claims for volume in volumes)
                if uses_claim and not (kind == "deployments" and item.get("metadata", {}).get("uid") in owned_uids):
                    raise ClusterError("another controller can start a writer for an upgrade PVC")
        for autoscaler in self.list_resources("horizontalpodautoscalers", selected=False):
            target = autoscaler.get("spec", {}).get("scaleTargetRef", {})
            if target.get("kind", "").lower() == "deployment" and target.get("name") in names:
                raise ClusterError("automatic scaling must be disabled before maintenance")

    def preflight_permissions(self) -> None:
        """Check maintenance inspection and mutation permissions before gating."""
        permissions = {
            "deployments.apps": ("get", "list"),
            "deployments.apps/scale": ("get", "patch", "update"),
            "statefulsets.apps": ("list",),
            "daemonsets.apps": ("list",),
            "jobs.batch": ("list",),
            "cronjobs.batch": ("list",),
            "horizontalpodautoscalers.autoscaling": ("list",),
            "services": ("get", "list", "patch"),
            "pods": ("get", "list", "watch"),
            "pods/log": ("get",),
            "pods/exec": ("create",),
        }
        for resource, verbs in permissions.items():
            for verb in verbs:
                answer = self.cluster.kubectl("auth", "can-i", verb, resource)
                if answer.stdout.strip().lower() != "yes":
                    raise ClusterError("required maintenance permission is not granted")

    def capture(self, claims: list[str]) -> dict[str, Any]:
        """Return a durable rollback baseline; caller must persist before close()."""
        self.cluster.assert_lock()
        self.preflight_permissions()
        deployments = self.list_resources("deployments")
        # Deployment component labels are optional in existing releases; use names.
        prefix = self.cluster.release[:40].rstrip("-")
        components = ["runtime", "auth", "frontend"]
        solver_enabled = any(d["metadata"]["name"] == f"{prefix}-ortools-solver" for d in deployments)
        if solver_enabled:
            components.append("ortools-solver")
        allowed_counts = (3,) if solver_enabled else (2, 3)
        if len(claims) not in allowed_counts or len(set(claims)) != len(claims) or any(not name for name in claims):
            raise ClusterError("distinct writer PVCs are required for every stateful component", "CONFIG_INVALID")
        expected = {f"{prefix}-{component}" for component in components}
        if {d["metadata"]["name"] for d in deployments} != expected:
            raise ClusterError("upgrade requires all owned Deployments")
        services = self.list_resources("services")
        service_parts = ["backend", "mcp", "data-proxy", "frontend", "auth"]
        if solver_enabled:
            service_parts.append("ortools-solver")
        if {s["metadata"]["name"] for s in services} != {
                f"{prefix}-{part}" for part in service_parts}:
            raise ClusterError("upgrade requires all owned service entries")
        for deployment in deployments:
            if deployment["spec"].get("replicas", 1) < 1:
                raise ClusterError("cannot start upgrade from a stopped workload")
        self.assert_exclusive_controllers(claims, deployments)
        revision = self.revision()
        images = {}
        for deployment in deployments:
            containers = deployment["spec"].get("template", {}).get("spec", {}).get("containers", [])
            images[deployment["metadata"]["name"]] = {item["name"]: item["image"] for item in containers}
        return {
            "claims": list(claims), "helmRevision": revision,
            "images": images,
            "deployments": [
                {"name": d["metadata"]["name"], "uid": d["metadata"]["uid"], "replicas": d["spec"].get("replicas", 1)}
                for d in deployments
            ],
            "services": [
                {"name": s["metadata"]["name"], "uid": s["metadata"]["uid"], "selector": s["spec"]["selector"]}
                for s in services
            ],
        }

    def capture_services_after_upgrade(self, original: dict, solver_enabled: bool) -> dict:
        """Keep existing Service identities and admit only the optional solver."""
        self.cluster.assert_lock()
        prefix = self.cluster.release[:40].rstrip("-")
        parts = {"backend": "runtime", "mcp": "runtime", "data-proxy": "runtime",
                 "frontend": "frontend", "auth": "auth"}
        if solver_enabled:
            parts["ortools-solver"] = "ortools-solver"
        expected = {f"{prefix}-{suffix}": role for suffix, role in parts.items()}
        old = {item["name"]: item for item in original["services"]}
        services = self.list_resources("services")
        actual = {item["metadata"]["name"]: item for item in services}
        if set(actual) != set(expected) or not set(old).issubset(actual):
            raise ClusterError("Service set changed unexpectedly during upgrade")
        additions = set(actual) - set(old)
        if additions and additions != {f"{prefix}-ortools-solver"}:
            raise ClusterError("upgrade introduced an unexpected Service")
        records = []
        for name, resource in actual.items():
            metadata, spec = resource["metadata"], resource.get("spec", {})
            selector = spec.get("selector", {})
            role = expected[name]
            required_selector = {"app.kubernetes.io/instance": self.cluster.release,
                                 "app.kubernetes.io/component": role}
            base_selector = {key: value for key, value in selector.items() if key != TRAFFIC}
            if base_selector != required_selector or selector.get(TRAFFIC) not in ("open", "closed"):
                raise ClusterError("Service ownership or selector changed during upgrade")
            if (metadata.get("labels", {}).get("app.kubernetes.io/instance") != self.cluster.release
                    or not metadata.get("uid")):
                raise ClusterError("Service ownership or selector changed during upgrade")
            if name in old:
                previous = old[name]
                previous_selector = {key: value for key, value in previous["selector"].items() if key != TRAFFIC}
                if metadata["uid"] != previous["uid"] or base_selector != previous_selector:
                    raise ClusterError("Service identity changed during upgrade")
            if role == "ortools-solver":
                ports = spec.get("ports", [])
                if spec.get("type") != "ClusterIP" or len(ports) != 1:
                    raise ClusterError("solver Service must target its internal HTTP port")
                if (ports[0].get("port") != 8080 or ports[0].get("targetPort") != "http"
                        or ports[0].get("protocol", "TCP") != "TCP"):
                    raise ClusterError("solver Service must target its internal HTTP port")
            records.append({"name": name, "uid": metadata["uid"],
                            "selector": {**base_selector, TRAFFIC: "open"}})
        result = copy.deepcopy(original)
        result["services"] = records
        return result

    def patch_selector(self, item: dict, selector: dict) -> None:
        self.cluster.assert_lock()
        resource = self.cluster.get("service", item["name"])
        if resource["metadata"]["uid"] != item["uid"]:
            raise ClusterError("Service identity changed during maintenance")
        patch = [{"op": "test", "path": "/metadata/uid", "value": item["uid"]},
                 {"op": "test", "path": "/metadata/resourceVersion", "value": resource["metadata"]["resourceVersion"]},
                 {"op": "replace", "path": "/spec/selector", "value": selector}]
        self.cluster.kubectl("patch", "service", item["name"], "--type=json", "-p", json.dumps(patch))

    def close(self, state: dict) -> None:
        # Keep runtime dependencies reachable while admitted work drains.
        for item in state["services"]:
            if item["selector"].get("app.kubernetes.io/component") not in ("auth", "ortools-solver"):
                self.patch_selector(item, {**item["selector"], TRAFFIC: "closed"})

    def close_all(self, state: dict) -> None:
        """Reclose every Service after a partial reopen, without bypassing Lease loss."""
        failures = []
        for item in state["services"]:
            # Abort immediately on lease loss: continuing mutations is not safe.
            self.cluster.assert_lock()
            try:
                self.patch_selector(item, {**item["selector"], TRAFFIC: "closed"})
            except ClusterError as exc:
                failures.append(exc)
        if failures:
            raise ClusterError(
                "one or more service gates could not be closed; maintenance requires inspection") from failures[0]

    @staticmethod
    def idle(metrics: dict) -> bool:
        try:
            if metrics["state"] != "ACCEPTING" or metrics["ready"] is not True:
                raise ValueError
            supervisor = metrics["supervisor"]
            derived = supervisor["active_derived"]
            if type(derived) is not int or derived < 0:
                raise ValueError
            counts = [supervisor["active_runs"], metrics["external_connections"]]
            extended = ("active_persistent_derived", "active_business_derived")
            if any(key in supervisor for key in extended) or "operation_patcher" in metrics:
                persistent, business = (supervisor[key] for key in extended)
                pending = metrics["operation_patcher"]["pending_jobs"]
                if any(type(n) is not int or n < 0 for n in (persistent, business, pending)):
                    raise ValueError
                if persistent + business != derived:
                    raise ValueError
                counts.extend((business, pending))
            # Legacy metrics combine permanent service loops and derived work.
            # This check only permits orderly shutdown; it never proves that
            # all writers stopped. stop() separately requires termination proof.
            pools = ["short_io", "external_io", "tool_io"]
            # Older releases do not expose a dedicated tool pool.
            if "dedicated_tool_io" in metrics:
                pools.append("dedicated_tool_io")
            for pool in pools:
                counts.extend(metrics[pool][key] for key in ("running", "unfinished", "pending"))
            if any(type(value) is not int or value < 0 for value in counts):
                raise ValueError
            return all(value == 0 for value in counts)
        except (ValueError, KeyError, TypeError) as exc:
            raise ClusterError("runtime drain diagnostics are unavailable or incompatible") from exc

    def drain(self) -> None:
        deadline = time.monotonic() + self.cluster.timeout
        idle_observations = 0
        while time.monotonic() < deadline:
            self.cluster.assert_lock()
            runtime = [p for p in self.list_resources("pods")
                       if p.get("metadata", {}).get("labels", {}).get("app.kubernetes.io/component") == "runtime"]
            if not runtime:
                raise ClusterError("runtime Pod disappeared before drain completed")
            all_idle = True
            for pod in runtime:
                if pod.get("metadata", {}).get("deletionTimestamp") or pod.get("status", {}).get("phase") != "Running":
                    raise ClusterError("runtime Pod is not available for drain")
                result = self.cluster.kubectl("exec", pod["metadata"]["name"],
                                              "-c", "backend", "--", "python", "-c", DRAIN_PROBE)
                try:
                    metrics = json.loads(result.stdout)
                except ValueError as exc:
                    raise ClusterError("runtime drain returned invalid diagnostics") from exc
                all_idle = self.idle(metrics) and all_idle
            idle_observations = idle_observations + 1 if all_idle else 0
            if idle_observations >= 2:
                return
            time.sleep(1)
        raise ClusterError("active runtime work did not drain before timeout", "TIMEOUT")

    def drain_auth(self) -> None:
        deadline = time.monotonic() + self.cluster.timeout
        observations = 0
        while time.monotonic() < deadline:
            self.cluster.assert_lock()
            pods = [p for p in self.list_resources("pods")
                    if p.get("metadata", {}).get("labels", {}).get("app.kubernetes.io/component") == "auth"]
            if not pods:
                raise ClusterError("auth Pod disappeared before drain completed")
            idle = True
            for pod in pods:
                if pod.get("metadata", {}).get("deletionTimestamp") or pod.get("status", {}).get("phase") != "Running":
                    raise ClusterError("auth Pod is not available for drain")
                result = self.cluster.kubectl("exec", pod["metadata"]["name"],
                                              "-c", "auth-server", "--", "python", "-c", AUTH_DRAIN_PROBE)
                try:
                    count = json.loads(result.stdout)["connections"]
                    if type(count) is not int or count < 0:
                        raise ValueError
                except (ValueError, KeyError, TypeError) as exc:
                    raise ClusterError("auth drain returned invalid diagnostics") from exc
                idle = idle and count == 0
            observations = observations + 1 if idle else 0
            if observations >= 2:
                return
            time.sleep(1)
        raise ClusterError("existing authentication connections did not drain before timeout", "TIMEOUT")

    def drain_solver(self) -> None:
        deadline = time.monotonic() + self.cluster.timeout
        observations = 0
        while time.monotonic() < deadline:
            self.cluster.assert_lock()
            pods = []
            for pod in self.list_resources("pods"):
                labels = pod.get("metadata", {}).get("labels", {})
                if labels.get("app.kubernetes.io/component") == "ortools-solver":
                    pods.append(pod)
            if not pods:
                raise ClusterError("solver Pod disappeared before drain completed")
            idle = True
            for pod in pods:
                if pod.get("metadata", {}).get("deletionTimestamp") or pod.get("status", {}).get("phase") != "Running":
                    raise ClusterError("solver Pod is not available for drain")
                result = self.cluster.kubectl("exec", pod["metadata"]["name"],
                                              "-c", "ortools-solver", "--", "python", "-c", SOLVER_DRAIN_PROBE)
                try:
                    metrics = json.loads(result.stdout)
                    counts = [metrics["connections"], metrics["active_jobs"]]
                    if any(type(count) is not int or count < 0 for count in counts):
                        raise ValueError
                except (ValueError, KeyError, TypeError) as exc:
                    raise ClusterError("solver drain returned invalid diagnostics") from exc
                idle = idle and all(count == 0 for count in counts)
            observations = observations + 1 if idle else 0
            if observations >= 2:
                return
            time.sleep(1)
        raise ClusterError("active solver jobs or connections did not drain before timeout", "TIMEOUT")

    def _assert_non_auth_closed(self, state: dict) -> None:
        services = {s["metadata"]["name"]: s for s in self.list_resources("services")}
        for item in state["services"]:
            if item["selector"].get("app.kubernetes.io/component") in ("auth", "ortools-solver"):
                continue
            actual = services.get(item["name"], {})
            if actual.get("metadata", {}).get("uid") != item["uid"] or actual.get(
                    "spec", {}).get("selector", {}).get(TRAFFIC) != "closed":
                raise ClusterError("runtime service gate was reopened or replaced during maintenance")

    def scale(self, item: dict, replicas: int) -> None:
        self.cluster.assert_lock()
        deployment = self.cluster.get("deployment", item["name"])
        if deployment["metadata"]["uid"] != item["uid"]:
            raise ClusterError("Deployment identity changed during maintenance")
        self.cluster.kubectl(
            "scale", "deployment", item["name"], f"--replicas={replicas}",
            f"--resource-version={deployment['metadata']['resourceVersion']}")

    def stop_runtime(self, item: dict, state: dict, persist_callback=None) -> None:
        """Keep proof of the original containers' successful graceful shutdown.

        A Pod disappearing alone is insufficient: forced termination and a
        failed lifespan must never authorize a snapshot. Missing stream data
        fails closed, including interruption between scaling and persistence.
        """
        pods = [p for p in self.list_resources("pods")
                if p.get("metadata", {}).get("labels", {}).get("app.kubernetes.io/component") == "runtime"]
        if len(pods) != 1:
            raise ClusterError("graceful shutdown requires one original runtime Pod")
        pod = pods[0]
        meta = pod["metadata"]
        statuses = {s["name"]: s for s in pod.get("status", {}).get("containerStatuses", [])}
        if (not meta.get("uid") or not meta.get("resourceVersion") or set(statuses) != {"backend", "mcp", "jiuwenbox"}):
            raise ClusterError("runtime container identities are unavailable for graceful shutdown")
        if (any(not s.get("containerID") or not s.get("state", {}).get("running") for s in statuses.values())):
            raise ClusterError("runtime container identities are unavailable for graceful shutdown")
        since = datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")
        evidence = {"podName": meta["name"], "podUID": meta["uid"], "startedAt": since,
                    "containers": {n: {"containerID": s["containerID"], "restartCount": s.get("restartCount", 0)}
                                   for n, s in statuses.items()},
                    "complete": False}
        state["runtimeShutdown"] = evidence
        if persist_callback is not None:
            persist_callback()
        streams = []
        threads = []
        observed = {"logs": {}, "terminal": {}, "errors": []}
        base = ["kubectl"]
        if getattr(self.cluster, "context", None):
            base += ["--context", self.cluster.context]
        base += ["-n", self.cluster.namespace]

        def start(args, reader):
            try:
                process = subprocess.Popen(base + args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            except OSError as exc:
                raise ClusterError("cannot start graceful shutdown observation") from exc
            streams.append(process)

            def collect_error():
                # Read errors without retaining server addresses or response bodies.
                if process.stderr.read():
                    observed["errors"].append("shutdown observer reported a command error")
            error_thread = threading.Thread(target=collect_error, daemon=True)
            error_thread.start()
            threads.append(error_thread)
            thread = threading.Thread(target=reader, args=(process.stdout,), daemon=True)
            thread.start()
            threads.append(thread)

        def log_reader(container):
            def read(stream):
                found = {"complete": False, "finished": False, "failed": False}
                observed["logs"][container] = found
                for line in stream:
                    if "Application shutdown complete." in line:
                        found["complete"] = True
                    if "Finished server process [" in line:
                        found["finished"] = True
                    if "Application shutdown failed" in line or "Application shutdown incomplete" in line:
                        found["failed"] = True
            return read

        def watch_reader(stream):
            buffer = ""
            decoder = json.JSONDecoder()
            for line in stream:
                buffer += line
                if len(buffer) > 1048576:
                    observed["errors"].append("oversized watch event")
                    return
                while buffer.strip():
                    buffer = buffer.lstrip()
                    try:
                        event, end = decoder.raw_decode(buffer)
                    except ValueError:
                        break
                    buffer = buffer[end:]
                    obj = event.get("object", event)
                    event_uid = obj.get("metadata", {}).get("uid")
                    # CCE may emit bookmark/status events without a Pod UID
                    # while the original Pod is being deleted. They carry no
                    # container lifecycle information and must not be treated
                    # as evidence that another runtime Pod replaced it.
                    if not event_uid:
                        continue
                    if event_uid != meta["uid"]:
                        observed["errors"].append("runtime identity changed")
                        continue
                    for status in obj.get("status", {}).get("containerStatuses", []):
                        name = status["name"]
                        expected = evidence["containers"].get(name)
                        if expected is None or status.get("containerID") != expected["containerID"] or status.get(
                                "restartCount", 0) != expected["restartCount"]:
                            observed["errors"].append("runtime container restarted")
                            continue
                        terminated = status.get("state", {}).get("terminated")
                        if terminated:
                            observed["terminal"][name] = terminated

        def diagnostics():
            # Keep only bounded lifecycle facts; never persist application logs
            # or the arbitrary termination-message field from container status.
            return {"logs": {n: {key: bool(observed["logs"].get(n, {}).get(key))
                                 for key in ("complete", "finished", "failed")}
                             for n in ("backend", "mcp")},
                    "exitCodes": {n: observed["terminal"].get(n, {}).get("exitCode")
                                  for n in ("backend", "mcp", "jiuwenbox")},
                    "identityErrors": sorted(set(observed["errors"]))}

        try:
            query = urllib.parse.urlencode({"watch": "true", "resourceVersion": meta["resourceVersion"],
                                           "fieldSelector": "metadata.name=" + meta["name"],
                                            "timeoutSeconds": self.cluster.timeout})
            start(["get", "--raw", "/api/v1/namespaces/" +
                  urllib.parse.quote(self.cluster.namespace, safe="") + "/pods?" + query], watch_reader)
            for container in ("backend", "mcp"):
                start(["logs", meta["name"], "-c", container, "--follow", "--since-time=" + since],
                      log_reader(container))
            self.scale(item, 0)
            self.cluster.wait_pods_gone(self.selector + ",app.kubernetes.io/component=runtime",
                                        self.cluster.namespace, self.cluster.timeout)
            # Allow already delivered stream data to be consumed, never to
            # infer success from an absent Pod or an observation timeout.
            deadline = time.monotonic() + min(10, self.cluster.timeout)
            while time.monotonic() < deadline:
                self.cluster.assert_lock()
                if observed["errors"]:
                    break
                logs_ok = all(observed["logs"].get(n, {}).get("complete") and observed["logs"][n].get(
                    "finished") and not observed["logs"][n].get("failed") for n in ("backend", "mcp"))
                terminal = observed["terminal"]
                # Uvicorn may re-raise its handled SIGTERM after successful lifespan
                # shutdown. Accept 143 only together with both success markers.
                # CCE can close the Pod watch before delivering the final
                # per-container terminated events. Successful backend/MCP
                # lifespan logs plus a clean Pod disappearance are sufficient
                # shutdown evidence when no identity or restart error exists.
                exits_ok = all(
                    terminal.get(n, {}).get("exitCode") in (0, 143)
                    for n in ("backend", "mcp", "jiuwenbox")
                )
                terminal_events_unavailable = not terminal and not observed["errors"]
                if logs_ok and (exits_ok or terminal_events_unavailable):
                    evidence["diagnostics"] = diagnostics()
                    terminal_fields = ("exitCode", "signal", "startedAt", "finishedAt")
                    evidence["termination"] = {
                        name: {key: terminal[name][key] for key in terminal_fields if key in terminal[name]}
                        for name in terminal
                    }
                    evidence["lifespanComplete"] = ["backend", "mcp"]
                    evidence["complete"] = True
                    if persist_callback is not None:
                        persist_callback()
                    return
                time.sleep(0.1)
            raise ClusterError(
                "runtime clean shutdown evidence is incomplete; inspect runtimeShutdown.diagnostics in operation state",
                "RECOVERY_REQUIRED")
        except (Exception, KeyboardInterrupt):
            evidence["diagnostics"] = diagnostics()
            # Persist failure observations while still owning the Lease. If
            # storage or ownership failed, retain the initial incomplete proof
            # and preserve the original exception, never authorize a resume.
            if persist_callback is not None:
                try:
                    self.cluster.assert_lock()
                    persist_callback()
                except (Exception, KeyboardInterrupt):
                    evidence["diagnosticsPersistenceFailed"] = True
            raise
        finally:
            for process in streams:
                if process.poll() is None:
                    process.terminate()
            for process in streams:
                try:
                    process.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=2)
            for thread in threads:
                thread.join(timeout=1)

    def stop(self, state: dict, persist_callback=None) -> None:
        self.cluster.assert_lock()
        self._assert_non_auth_closed(state)
        runtime_item = next(d for d in state["deployments"] if d["name"].endswith("-runtime"))
        current = self.cluster.get("deployment", runtime_item["name"])
        if current["metadata"]["uid"] != runtime_item["uid"]:
            raise ClusterError("Deployment identity changed during maintenance")
        runtime_stopped = current["spec"].get("replicas", 1) == 0
        if runtime_stopped:
            if state.get("runtimeShutdown", {}).get("complete") is not True:
                raise ClusterError("runtime shutdown evidence is missing; inspect the interrupted operation")
            # A crash may have occurred after scale but before termination completed.
            self.cluster.wait_pods_gone(self.selector + ",app.kubernetes.io/component=runtime",
                                        self.cluster.namespace, self.cluster.timeout)
        else:
            # Leave the proxy alive until existing SSE responses and runtime work finish.
            self.drain()
            state["drained"] = True
            if persist_callback is not None:
                persist_callback()
        frontend = next(d for d in state["deployments"] if d["name"].endswith("-frontend"))
        self.scale(frontend, 0)
        self.cluster.wait_pods_gone(self.selector + ",app.kubernetes.io/component=frontend",
                                    self.cluster.namespace, self.cluster.timeout)
        # Keep dependencies available until runtime graceful shutdown finishes.
        components = ["runtime", "auth"]
        if any(d["name"].endswith("-ortools-solver") for d in state["deployments"]):
            components.insert(1, "ortools-solver")
        for component in components:
            if component != "runtime":
                for item in state["services"]:
                    if item["selector"].get("app.kubernetes.io/component") == component:
                        self.patch_selector(item, {**item["selector"], TRAFFIC: "closed"})
            item = next(d for d in state["deployments"] if d["name"].endswith("-" + component))
            if component == "auth":
                auth = self.cluster.get("deployment", item["name"])
                if auth["metadata"]["uid"] != item["uid"]:
                    raise ClusterError("Deployment identity changed during maintenance")
                if auth["spec"].get("replicas", 1) == 0:
                    if state.get("authDrained") is not True:
                        raise ClusterError("auth was stopped without a recorded successful drain")
                else:
                    self.drain_auth()
                    state["authDrained"] = True
                    if persist_callback is not None:
                        persist_callback()
            if component == "ortools-solver":
                solver = self.cluster.get("deployment", item["name"])
                if solver["metadata"]["uid"] != item["uid"]:
                    raise ClusterError("Deployment identity changed during maintenance")
                if solver["spec"].get("replicas", 1) == 0:
                    if state.get("solverDrained") is not True:
                        raise ClusterError("solver was stopped without a recorded successful drain")
                else:
                    self.drain_solver()
                    state["solverDrained"] = True
                    if persist_callback is not None:
                        persist_callback()
            if component == "runtime" and not runtime_stopped:
                self.stop_runtime(item, state, persist_callback)
            else:
                self.scale(item, 0)
                self.cluster.wait_pods_gone(
                    self.selector + f",app.kubernetes.io/component={component}",
                    self.cluster.namespace, self.cluster.timeout)
        self.assert_closed()
        self.cluster.assert_claims_idle(state["claims"])

    def assert_closed(self, state: dict | None = None, *, allow_partial: bool = False) -> None:
        self.cluster.assert_lock()
        services = self.list_resources("services")
        if state is not None:
            expected = {item["name"]: item["uid"] for item in state["services"]}
            actual = {item["metadata"]["name"]: item["metadata"]["uid"] for item in services}
            if actual != expected:
                raise ClusterError("Service identities changed during maintenance")
        prefix = self.cluster.release[:40].rstrip("-")
        expected = {f"{prefix}-{part}" for part in ("backend", "mcp", "data-proxy", "frontend", "auth")}
        names = {item["metadata"]["name"] for item in services}
        if f"{prefix}-ortools-solver" in names:
            expected.add(f"{prefix}-ortools-solver")
        valid_names = names.issubset(expected) if allow_partial and state is not None else names == expected
        if not valid_names or any(s.get("spec", {}).get("selector", {}).get(TRAFFIC) != "closed" for s in services):
            raise ClusterError("maintenance service gate is not closed")

    def restore(self, state: dict) -> None:
        """Only restore the unchanged pre-upgrade revision and exact selectors."""
        self.cluster.assert_lock()
        if self.revision() != state["helmRevision"]:
            raise ClusterError("Helm revision changed; automatic writer recovery is unsafe")
        components = ["auth", "runtime", "frontend"]
        if any(d["name"].endswith("-ortools-solver") for d in state["deployments"]):
            components.insert(1, "ortools-solver")
        for component in components:
            item = next(d for d in state["deployments"] if d["name"].endswith("-" + component))
            self.scale(item, item["replicas"])
            self.cluster.kubectl("rollout", "status",
                                 f"deployment/{item['name']}", f"--timeout={self.cluster.timeout}s")
            if component in ("auth", "ortools-solver"):
                for service in state["services"]:
                    if service["selector"].get("app.kubernetes.io/component") == component:
                        self.patch_selector(service, service["selector"])
        for item in state["services"]:
            self.patch_selector(item, item["selector"])

    def open(self, state: dict) -> None:
        for item in state["services"]:
            self.patch_selector(item, {**item["selector"], TRAFFIC: "open"})
