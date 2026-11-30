"""Verify registry discovery and direct addresses before running the A2A/LLM checks."""
import argparse
import datetime as dt
import json
import logging
import os
from pathlib import Path
import re
import sys
import time
import urllib.parse
import urllib.request


ROOT = Path(__file__).resolve().parents[1]
LOGGER = logging.getLogger(__name__)
SOURCES = {
    "dynamic": ({"travel-trip", "travel-hotel", "travel-hotel-alt"}, set()),
    "mixed-trip-static": ({"travel-hotel", "travel-hotel-alt"}, {"travel-trip"}),
    "mixed-hotel-static": ({"travel-trip"}, {"travel-hotel"}),
}


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)  # NOSONAR(S4792)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=SOURCES, required=True)
    parser.add_argument("--rdc", default=os.environ.get("RDC_BASE_URL", "http://127.0.0.1:8092"))
    parser.add_argument("--tenant", default=os.environ.get("RDC_TENANT_ID"))
    parser.add_argument("--logs", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--timeout", type=int, default=60)
    trip_port = os.environ.get("TRAVEL_TRIP_PORT", "18092")
    parser.add_argument("--trip-endpoint", default=f"http://127.0.0.1:{trip_port}/a2a")
    parser.add_argument("--hotel-base", default="http://127.0.0.1:" + os.environ.get("TRAVEL_HOTEL_PORT", "18093"))
    args = parser.parse_args()
    token = os.environ.get("RDC_TOKEN")
    require(token, "Set RDC_TOKEN in the current shell")
    tenant = args.tenant or "travel-demo-" + args.mode
    logs = args.logs or ROOT / "target" / "runs" / args.mode
    timestamp = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    output = args.output or ROOT / "target" / (args.mode + "-verification") / timestamp
    output.mkdir(parents=True, exist_ok=True)
    dynamic, static = SOURCES[args.mode]

    def request(path, payload=None):
        data = None if payload is None else json.dumps(payload).encode("utf-8")
        url = urllib.parse.urljoin(f"{args.rdc.rstrip('/')}/", f"v2/{path.lstrip('/')}")
        req = urllib.request.Request(url, data=data, headers={
            "Authorization": "Bearer " + token, "X-Tenant-ID": tenant, "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=10) as response:
            return json.load(response)

    def save(name, value):
        (output / (name + ".json")).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")

    def runtime_log(role):
        lines = (logs / role / "application.log").read_text(encoding="utf-8").splitlines()
        starts = [i for i, line in enumerate(lines) if re.search(r"Starting Travel\w+Application", line)]
        return "\n".join(lines[starts[-1]:] if starts else lines)

    deadline = time.monotonic() + args.timeout
    while True:
        directory = request("/agents")
        agents = {item["agentId"] for item in directory["agents"]}
        candidates = {agent: request(f"/agents/{agent}/instances") for agent in sorted(dynamic & agents)}
        if agents == dynamic and all(len(candidates[a]["instances"]) == 1 for a in dynamic):
            break
        require(time.monotonic() < deadline, f"Registry not ready: expected {sorted(dynamic)}, got {sorted(agents)}")
        time.sleep(2)
    require(not directory.get("continuationToken"), "Unexpected additional directory page")
    save("registry-directory", directory)
    resolved = {}
    for agent in sorted(dynamic):
        candidate = candidates[agent]["instances"][0]
        require(candidate["health"] == "ONLINE", f"{agent}: instance is not ONLINE")
        card = request(f"/agents/{agent}/card")
        require(card["name"] == agent, f"{agent}: wrong card identity")
        facts = request("/route-handle:resolve", {"routeHandle": candidate["routeHandle"]})
        expected = args.trip_endpoint if agent == "travel-trip" else urllib.parse.urljoin(
            f"{args.hotel_base.rstrip('/')}/", f"a2a/agents/{agent}")
        require(facts["endpointUrl"] == expected, f"{agent}: unexpected direct address {facts['endpointUrl']}")
        require(facts["instanceId"] == candidate["instanceId"], f"{agent}: instance identity changed")
        resolved[agent] = facts
        candidate["routeHandle"] = "<redacted>"
        save("registry-candidates-" + agent, candidates[agent])
        save("registry-card-" + agent, card)
    save("registry-resolved", resolved)

    main_log = runtime_log("mainplan")
    require("call-address-policy 'resolve'" in main_log, "Mainplan did not enable resolve policy")
    found_static = set(re.findall(r"Discovered static remote agent '([^']+)'", main_log))
    require(found_static == static, f"Wrong static sources: {found_static}")
    sizes = re.findall(r"Replaced remote A2A catalog .*catalogSize=(\d+)", main_log)
    require(sizes and int(sizes[-1]) == len(dynamic | static), f"Wrong merged catalog size: {sizes}")
    registration = {}
    runtime_agents = {
        "mainplan": set(), "trip": {"travel-trip"}, "hotel": {"travel-hotel", "travel-hotel-alt"},
    }
    for role, agent_ids in runtime_agents.items():
        text = runtime_log(role)
        registered = set(re.findall(r"Registered agent '([^']+)' as instance", text))
        expected = dynamic & agent_ids
        require(registered == expected, f"{role}: unexpected registrations {registered}")
        registration[role] = sorted(registered)
    summary = {"result": "PASS", "mode": args.mode, "tenant": tenant,
               "dynamicAgents": sorted(dynamic), "staticAgents": sorted(static),
               "registeredByRuntime": registration, "resolved": resolved}
    save("registry-summary", summary)
    LOGGER.info("%s", json.dumps(summary, ensure_ascii=True, indent=2))


if __name__ == "__main__":
    main()
