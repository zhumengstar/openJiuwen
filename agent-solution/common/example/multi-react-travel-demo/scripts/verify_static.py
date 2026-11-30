"""Exercise the real A2A/LLM path of an already running travel demo (Python 3.10+)."""
import argparse
import datetime as dt
import json
import logging
import os
from pathlib import Path
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


ROOT = Path(__file__).resolve().parents[1]
LOGGER = logging.getLogger(__name__)
TERMINAL = {"COMPLETED", "FAILED", "CANCELED", "REJECTED", "INPUT_REQUIRED"}


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def walk(value):
    if isinstance(value, dict):
        yield value
        for child in value.values():
            yield from walk(child)
    elif isinstance(value, list):
        for child in value:
            yield from walk(child)


def state(task):
    status = task.get("status")
    return status.get("state", "").upper().removeprefix("TASK_STATE_") if isinstance(status, dict) else ""


def task_of(result):
    return result.get("task", result)


class Verification:
    def __init__(self, args):
        self.args = args
        self.output = args.output
        self.output.mkdir(parents=True, exist_ok=True)
        self.main = urllib.parse.urljoin(f"{args.mainplan.rstrip('/')}/", "a2a")
        self.hotel = f"{args.hotel.rstrip('/')}/"
        summary = self.output / "summary.json"
        self.checks = json.loads(summary.read_text(encoding="utf-8")) if summary.exists() else []

    def save(self, name, value):
        (self.output / f"{name}.json").write_text(
            json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")

    def request(self, url, payload=None):
        data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(url, data=data, headers={
            "Content-Type": "application/json; charset=utf-8", "Accept": "application/json"})
        with urllib.request.urlopen(request, timeout=self.args.timeout) as response:
            return json.load(response)

    def rpc(self, url, method, params):
        return self.request(url, {"jsonrpc": "2.0", "id": str(uuid.uuid4()),
                                  "method": method, "params": params})

    @staticmethod
    def message(text, context=None, task_id=None):
        message = {"role": "ROLE_USER", "messageId": str(uuid.uuid4()),
                   "contextId": context or str(uuid.uuid4()), "parts": [{"text": text}]}
        if task_id:
            message["taskId"] = task_id
        return {"message": message}

    def send(self, name, url, text, context=None, task_id=None):
        params = self.message(text, context, task_id)
        self.save(name + "-request", params)
        response = self.rpc(url, "SendMessage", params)
        self.save(name + "-response", response)
        require("error" not in response, f"{name}: RPC error: {response.get('error')}")
        task = task_of(response["result"])
        deadline = time.monotonic() + self.args.timeout
        while state(task) not in TERMINAL and time.monotonic() < deadline:
            require(task.get("id"), f"{name}: response has no task ID")
            time.sleep(1)
            response = self.rpc(url, "GetTask", {"id": task["id"]})
            require("error" not in response, f"{name}: GetTask error")
            task = task_of(response["result"])
        self.save(name + "-task", task)
        require(state(task) in TERMINAL, f"{name}: timed out, state={state(task)}")
        return task

    def check(self, name, details):
        self.checks = [entry for entry in self.checks if entry["name"] != name]
        self.checks.append({"name": name, "result": "PASS", **details})
        self.save("summary", self.checks)
        LOGGER.info("PASS %s: %s", name, json.dumps(details, ensure_ascii=True))

    def assert_plan(self, task, evidence=None):
        require(state(task) == "COMPLETED", f"Mainplan state={state(task)}")
        # Dynamic catalog entries currently set downstream streaming=false. The parent
        # still streams, but these downstream calls do not emit delegation projections.
        log_evidence = evidence is None or self.args.mode != "static"
        if log_evidence:
            # Non-streaming SendMessage returns only the terminal artifact, not projected events.
            # Correlate actual completed invocations by the parent task ID instead.
            main_log = (self.args.logs / "mainplan" / "application.log").read_text(encoding="utf-8")
            completed = []
            for line in main_log.splitlines():
                if ("Remote invocation state " in line and f"parentTaskId={task['id']} " in line
                        and " state=COMPLETED " in line):
                    completed.append(line)
            targets = {re.search(r"remoteAgentId=(\S+)", line).group(1) for line in completed}
            edges = {("travel-mainplan", target) for target in targets}
            self.save("delegations-" + task["id"], {"parentTaskId": task["id"], "completedInvocations": completed})
            for role in ("trip", "hotel"):
                leaf_log = (self.args.logs / role / "application.log").read_text(encoding="utf-8")
                require(not any("Remote invocation state " in line and f"conversationId={task['contextId']} " in line
                                for line in leaf_log.splitlines()), "Leaf agent unexpectedly delegated")
        if evidence is not None:
            delegations = [item for item in walk(evidence) if item.get("type") == "delegation"]
            event_edges = {(item["source"]["agentId"], item["target"]["agentId"]) for item in delegations}
            for item in delegations:
                require(item["source"]["taskId"] == task["id"], "Delegation belongs to a different parent task")
            projected_targets = {
                "static": {"travel-trip", "travel-hotel"}, "dynamic": set(),
                "mixed-trip-static": {"travel-trip"}, "mixed-hotel-static": {"travel-hotel"},
            }[self.args.mode]
            expected_events = {("travel-mainplan", target) for target in projected_targets}
            allowed_events = {("travel-mainplan", "travel-trip"), ("travel-mainplan", "travel-hotel")}
            require(expected_events <= event_edges <= allowed_events,
                    f"Unexpected SSE delegations: expected at least {expected_events}, got {event_edges}")
            if not log_evidence:
                edges = event_edges
        require(edges == {("travel-mainplan", "travel-trip"), ("travel-mainplan", "travel-hotel")},
                f"Expected two direct delegations; got {edges}")
        final_artifacts = [a for a in task.get("artifacts", [])
                           if not (a.get("metadata") or {}).get("agentEvent")]
        final_text = "\n".join(item["text"] for item in walk(final_artifacts) if isinstance(item.get("text"), str))
        require(final_text.strip(), "Missing final mainplan answer")
        inventory_path = ROOT / "agent-hotel" / "src" / "main" / "resources" / "mock" / "hotels.json"
        inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
        hotels = {item["chineseName"] for item in walk(inventory) if "chineseName" in item}
        require(any(name in final_text for name in hotels), "Final answer contains no hotel from the inventory")
        details = {"taskId": task["id"], "state": state(task), "edges": sorted(edges), "answerChars": len(final_text),
                   "delegationEvidence": "completed-invocation-logs" if log_evidence else "sse-events"}
        if evidence is not None:
            details["projectedEdges"] = sorted(event_edges)
        return details

    @staticmethod
    def full_request(city="北京"):
        arrival = dt.date.today() + dt.timedelta(days=7)
        departure = arrival + dt.timedelta(days=2)
        return (f"请完整安排从深圳到{city}出差，{arrival}入住，{departure}离店，共住两晚。"
                "每晚预算900元，最低4星，品牌优先亚朵，安排白天工作和交通建议，并查询真实酒店库存后汇总。")

    def cards(self):
        listing = self.request(urllib.parse.urljoin(self.hotel, "a2a/agents"))
        self.save("hosted-directory", listing)
        require(set(listing["agents"]) == {"travel-hotel", "travel-hotel-alt"}, "Hosted directory mismatch")
        endpoints = [
            ("travel-mainplan", self.args.mainplan, self.main),
            ("travel-trip", self.args.trip, urllib.parse.urljoin(f"{self.args.trip.rstrip('/')}/", "a2a")),
        ]
        for name in ("travel-hotel", "travel-hotel-alt"):
            endpoint = urllib.parse.urljoin(self.hotel, f"a2a/agents/{name}")
            endpoints.append((name, endpoint, endpoint))
        for name, base, rpc in endpoints:
            card_url = urllib.parse.urljoin(f"{base.rstrip('/')}/", ".well-known/agent-card.json")
            card = self.request(card_url)
            self.save("card-" + name, card)
            require(card["name"] == name, f"Wrong card identity: {name}")
            interfaces = [i["url"] for i in card["supportedInterfaces"] if i["protocolBinding"] == "JSONRPC"]
            require(rpc in interfaces, f"Wrong RPC URL for {name}: {interfaces}")
        self.check("cards", {"agents": listing["agents"], "defaultAgent": listing["defaultAgent"]})

    def sync(self):
        task = self.send("sync", self.main, self.full_request())
        queried = self.rpc(self.main, "GetTask", {"id": task["id"]})
        self.save("sync-get-task", queried)
        require("error" not in queried, "GetTask failed")
        require(state(task_of(queried["result"])) == "COMPLETED", "GetTask lost completed state")
        self.check("sync-and-get-task", self.assert_plan(task))

    def stream(self):
        params = self.message(self.full_request("上海"))
        self.save("stream-request", params)
        payload = {"jsonrpc": "2.0", "id": str(uuid.uuid4()), "method": "SendStreamingMessage", "params": params}
        request = urllib.request.Request(self.main, data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                                         headers={"Content-Type": "application/json", "Accept": "text/event-stream"})
        events = []
        with urllib.request.urlopen(request, timeout=self.args.timeout) as response:
            require("text/event-stream" in response.headers.get("Content-Type", ""), "Expected SSE response")
            with (self.output / "stream.sse").open("w", encoding="utf-8") as wire:
                for raw_line in response:
                    line = raw_line.decode("utf-8")
                    wire.write(line)
                    wire.flush()
                    if line.startswith("data:") and line[5:].strip():
                        event = json.loads(line[5:])
                        require("error" not in event, f"SSE RPC error: {event.get('error')}")
                        events.append(event)
        self.save("stream-events", events)
        task_ids = [item.get("taskId", item.get("id")) for item in walk(events) if "status" in item]
        require(task_ids and task_ids[0], "SSE did not emit a parent task")
        response = self.rpc(self.main, "GetTask", {"id": task_ids[0]})
        self.save("stream-get-task", response)
        require("error" not in response, "SSE GetTask failed")
        task = task_of(response["result"])
        require(any(state(item) == "COMPLETED" and item.get("taskId", item.get("id")) == task["id"]
                    for item in walk(events)), "SSE did not emit the parent COMPLETED state")
        self.check("stream", {**self.assert_plan(task, events), "events": len(events)})

    def hosted(self):
        shared_context = str(uuid.uuid4())
        for name in ("travel-hotel", "travel-hotel-alt"):
            endpoint = urllib.parse.urljoin(self.hotel, f"a2a/agents/{name}")
            task = self.send(name, endpoint, self.full_request(), shared_context)
            require(state(task) == "COMPLETED", f"{name}: state={state(task)}")
            artifacts = task.get("artifacts", [])
            text = "\n".join(item["text"] for item in walk(artifacts) if isinstance(item.get("text"), str))
            require(f"[{name}]" in text, f"Missing instance identity: {name}")
            other = "travel-hotel-alt" if name == "travel-hotel" else "travel-hotel"
            other_endpoint = urllib.parse.urljoin(self.hotel, f"a2a/agents/{other}")
            response = self.rpc(other_endpoint, "GetTask", {"id": task["id"]})
            self.save(name + "-cross-instance-get", response)
            require(response.get("error", {}).get("code") == -32001,
                    "Task must be absent from the other hosted instance")
            self.check(name + "-isolation", {"taskId": task["id"], "state": state(task), "crossInstanceError": -32001})

    def hitl(self):
        paused = self.send("hitl-paused", self.main, "我要去北京出差。")
        require(state(paused) == "INPUT_REQUIRED", f"Expected INPUT_REQUIRED, got {state(paused)}")
        resumed = self.send("hitl-resumed", self.main, self.full_request(), paused["contextId"], paused["id"])
        require(resumed["id"] == paused["id"] and resumed["contextId"] == paused["contextId"],
                "HITL changed task/context identity")
        self.check("hitl-resume", self.assert_plan(resumed))


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)  # NOSONAR(S4792)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", default="static",
                        choices=["static", "dynamic", "mixed-trip-static", "mixed-hotel-static"])
    parser.add_argument("--case", choices=["all", "cards", "sync", "stream", "hosted", "hitl"], default="all")
    for role, port in (("mainplan", 18091), ("trip", 18092), ("hotel", 18093)):
        configured_port = os.environ.get(f"TRAVEL_{role.upper()}_PORT", str(port))
        parser.add_argument("--" + role, default=f"http://127.0.0.1:{configured_port}")
    parser.add_argument("--timeout", type=int, default=300)
    parser.add_argument("--logs", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    args.logs = args.logs or ROOT / "target" / "runs" / args.mode
    timestamp = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    args.output = args.output or ROOT / "target" / (args.mode + "-verification") / timestamp
    verification = Verification(args)
    LOGGER.info("Evidence: %s", args.output)
    for case in (["cards", "sync", "stream", "hosted", "hitl"] if args.case == "all" else [args.case]):
        LOGGER.info("RUN %s", case)
        try:
            getattr(verification, case)()
            verification.checks = [entry for entry in verification.checks
                                   if not (entry["name"] == case and entry["result"] == "FAIL")]
            verification.save("summary", verification.checks)
        except Exception as error:
            verification.checks = [entry for entry in verification.checks if entry["name"] != case]
            verification.checks.append({"name": case, "result": "FAIL", "error": str(error)})
            verification.save("summary", verification.checks)
            raise


if __name__ == "__main__":
    main()
