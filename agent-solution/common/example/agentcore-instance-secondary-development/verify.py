"""Verify packaged-library identity and real-model A2A behavior using Python's standard library."""

import argparse
import concurrent.futures
import copy
import hashlib
import io
import json
import logging
import pathlib
import posixpath
import re
import sys
import time
import urllib.parse
import urllib.request
import uuid
import zipfile


ROOT = pathlib.Path(__file__).resolve().parent
LOGGER = logging.getLogger(__name__)


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def check_packages():
    library = ROOT / "deepagent-a-library/target/deepagent-a-library-0.1.2.jar"
    executable = ROOT / "customer-agent-runtime/target/customer-agent-runtime-exec.jar"
    library_bytes = library.read_bytes()
    with zipfile.ZipFile(io.BytesIO(library_bytes)) as jar:
        names = jar.namelist()
        require(not any(name.startswith("BOOT-INF/") for name in names), "Library must be a normal JAR")
        require(not any("Customer" in name or "RuntimeApplication" in name for name in names),
                "Library must not contain customer extensions or a Boot entry point")
        require(any(name.endswith("/AgentAConfiguration.class") for name in names), "Library configuration missing")
    with zipfile.ZipFile(executable) as jar:
        nested = jar.read(posixpath.join("BOOT-INF", "lib", library.name))
        require(nested == library_bytes, "Embedded Agent Library JAR differs from the independently built library")
        dependencies = {}
        for artifact in ("agent-core-java-", "agent-service-app-", "agent-service-adapters-agentcore-",
                         "agent-service-adapters-agentcore-ext-"):
            # ZIP member names always use POSIX separators, including on Windows.
            prefix = posixpath.join("BOOT-INF", "lib", artifact)
            pattern = re.compile(rf"{re.escape(artifact)}\d.*\.jar")
            candidates = []
            for name in jar.namelist():
                if name.startswith(prefix) and pattern.fullmatch(posixpath.basename(name)):
                    candidates.append(name)
            require(len(candidates) == 1, f"Expected one packaged dependency for {artifact}: {candidates}")
            name = candidates[0]
            dependencies[posixpath.basename(name)] = sha256(jar.read(name))
    return {"library_sha256": sha256(library_bytes), "executable_sha256": sha256(executable.read_bytes()),
            "embedded_library_identical": True, "dependency_sha256": dependencies}


def dictionaries(value):
    if isinstance(value, dict):
        yield value
        for child in value.values():
            yield from dictionaries(child)
    elif isinstance(value, list):
        for child in value:
            yield from dictionaries(child)


def send_a2a(base_url, template, output, index, timeout):
    request = copy.deepcopy(template)
    conversation = f"library-extension-{uuid.uuid4()}"
    request["id"] = f"request-{index}-{uuid.uuid4()}"
    request["params"]["message"]["messageId"] = str(uuid.uuid4())
    request["params"]["message"]["contextId"] = conversation
    (output / f"request-{index}.json").write_text(
        json.dumps(request, ensure_ascii=False, indent=2), encoding="utf-8")
    http_request = urllib.request.Request(
        urllib.parse.urljoin(f"{base_url.rstrip('/')}/", "a2a/"),
        data=json.dumps(request, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json", "Accept": "text/event-stream"},
        method="POST")
    with urllib.request.urlopen(http_request, timeout=timeout) as response:
        raw = response.read().decode("utf-8")
    (output / f"response-{index}.sse").write_text(raw, encoding="utf-8")
    frames = [json.loads(line[5:].strip()) for line in raw.splitlines()
              if line.startswith("data:") and line[5:].strip() not in ("", "[DONE]")]
    require(frames, f"Request {index}: no A2A SSE events")
    require(not any("error" in frame for frame in frames), f"Request {index}: A2A returned an error")
    states = []
    texts = []
    task_ids = set()
    for frame in frames:
        for item in dictionaries(frame.get("result", {})):
            status = item.get("status")
            if isinstance(status, dict) and "state" in status:
                states.append(status["state"])
            if item.get("taskId"):
                task_ids.add(item["taskId"])
            if "artifact" in item:
                texts.extend(part["text"] for part in item["artifact"].get("parts", []) if "text" in part)
            if "artifacts" in item:
                for artifact in item["artifacts"]:
                    texts.extend(part["text"] for part in artifact.get("parts", []) if "text" in part)
    require(states and states[-1] == "TASK_STATE_COMPLETED",
            f"Request {index}: task did not complete successfully: {states}")
    text = "".join(texts)
    normalized = text.replace("**", "").replace("`", "")
    require("QUOTE_OK" in normalized and "LIBEXT-SKILL-7C" in normalized,
            f"Request {index}: Skill's final output marker missing")
    require(re.search(r"final_price\s*=\s*96(?:\.0+)?(?![0-9])", normalized),
            f"Request {index}: expected final_price=96")
    return {"request": index, "conversation": conversation, "task_ids": sorted(task_ids),
            "state": states[-1], "final_text": text}


def parse_events(text):
    result = []
    for line in text.splitlines():
        if "DEMO event=" in line:
            fields = dict(re.findall(r"(\w+)=([^\s]+)", line.split("DEMO ", 1)[1]))
            result.append(fields)
    return result


def check_events(events, responses):
    verified = []
    for response in responses:
        invocations = []
        for event in events:
            if event.get("event") == "invoked" and event.get("conversation") == response["conversation"]:
                invocations.append(event)
        require(len(invocations) == 1, f"Expected one Agent invocation for {response['conversation']}")
        instance = invocations[0]["instance"]
        owned = [event for event in events if event.get("instance") == instance]
        for name in ("customized", "base-rail-init", "customer-rail-init", "skill-registered",
                     "base-rail-uninit", "customer-rail-uninit", "instance-destroyed"):
            require(sum(event.get("event") == name for event in owned) == 1,
                    f"{instance}: expected exactly one {name}")
        for name in ("base-tool", "customer-tool", "skill-read", "model-response"):
            require(any(event.get("event") == name for event in owned), f"{instance}: missing {name}")
        for rail, tool in (("base-rail", "lookup_price"), ("customer-rail", "lookup_price"),
                           ("customer-rail", "apply_customer_discount")):
            matches = [event for event in owned if event.get("event") == rail and event.get("tool") == tool]
            calls = {event.get("callId") for event in matches}
            require(calls, f"{instance}: {rail} never observed {tool}")
            for call in calls:
                require(sorted(event.get("phase") for event in matches if event.get("callId") == call)
                        == ["after", "before"], f"{instance}: duplicate/missing callbacks for {rail}/{tool}/{call}")
        tool_results = [event for event in owned if event.get("event") == "customer-tool"]
        require(any(float(event["list_price"]) == 120 and float(event["discount_percent"]) == 20
                    and float(event["final_price"]) == 96 and event["rule_code"] == "LIBEXT-SKILL-7C"
                    for event in tool_results), f"{instance}: customer tool did not apply the Skill rule")
        verified.append({"conversation": response["conversation"], "instance": instance,
                         "original_tool_and_rail": True, "added_tool_and_rail": True,
                         "skill_read_and_applied": True, "initialized_once_and_released": True})
    require(len({item["instance"] for item in verified}) == len(responses), "Tasks shared an Agent instance")
    return verified


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)  # NOSONAR(S4792)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://localhost:18180")
    parser.add_argument("--log", type=pathlib.Path, default=ROOT / "customer-agent-runtime/target/runtime.log")
    parser.add_argument("--parallel", type=int, default=2)
    parser.add_argument("--timeout", type=int, default=240)
    args = parser.parse_args()
    require(1 <= args.parallel <= 4, "--parallel must be between 1 and 4")
    output = ROOT / "target" / f"verification-{time.strftime('%Y%m%d-%H%M%S')}"
    output.mkdir(parents=True)
    packages = check_packages()
    offset = len(args.log.read_text(encoding="utf-8", errors="replace"))
    template = json.loads((ROOT / "request.json").read_text(encoding="utf-8"))
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.parallel) as executor:
        futures = [executor.submit(send_a2a, args.base_url, template, output, index, args.timeout)
                   for index in range(1, args.parallel + 1)]
        responses = [future.result() for future in futures]
    # Completion of the SSE response can precede the task's final cleanup log.
    deadline = time.monotonic() + 10
    while True:
        log = args.log.read_text(encoding="utf-8", errors="replace")[offset:]
        events = parse_events(log)
        try:
            evidence = check_events(events, responses)
            break
        except AssertionError:
            if time.monotonic() >= deadline:
                (output / "events.json").write_text(json.dumps(events, indent=2), encoding="utf-8")
                raise
            time.sleep(0.2)
    report = {"packages": packages, "a2a_responses": responses, "verified_instances": evidence}
    (output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    (output / "events.json").write_text(json.dumps(events, ensure_ascii=False, indent=2), encoding="utf-8")
    LOGGER.info(json.dumps({"result": "PASS", "verified_instances": evidence, "evidence": str(output)},
                           ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
