"""显式的合成场景与审核样例装配，旧资产 Schema 保持不变。"""

from __future__ import annotations

import copy
import hashlib
import json
from pathlib import Path
import tempfile

from .gate import GateRequest, gate_output_checked
from .models import AssetRef, CallFlow, NodeRef, ReusableNode, ScriptAsset, VoiceAsset
from .release import RunManager
from .store import VersionedStore


DEFAULT_SCENARIOS = (
    Path(__file__).resolve().parent / "data/dual-mode-scenarios.json"
)


def load_scenarios(path: Path = DEFAULT_SCENARIOS) -> dict[str, dict]:
    payload = json.loads(path.read_text(encoding="utf-8"))
    if payload.get("schema") != "dual-mode-scenario/v1":
        raise ValueError("unsupported-scenario-schema")
    result = {}
    for item in payload["items"]:
        item = copy.deepcopy(item)
        if item["data_marker"] not in {"synthetic", "anonymized"}:
            raise ValueError("non-reference-data")
        goals = item["goals"]
        ids = [g["id"] for g in goals]
        if len(ids) != len(set(ids)) or not ids or ids[0] != "identity":
            raise ValueError("invalid-goal-order")
        if item["scenario_id"] in result:
            raise ValueError("duplicate-scenario")
        if not all(a.get("status") == "approved" for a in item["utterances"].values()):
            raise ValueError("unapproved-scenario-utterance")
        item["snapshot_sha256"] = hashlib.sha256(
            json.dumps(item, sort_keys=True, ensure_ascii=False).encode()
        ).hexdigest()
        result[item["scenario_id"]] = item
    return result


def approved_reply(scenario: dict, session_id: str, action: str) -> tuple[str, dict]:
    """将新场景的已审核合成样例通过原有资产闭包和输出门禁。"""
    with tempfile.TemporaryDirectory(prefix="dialogue-assets-") as folder:
        store = VersionedStore(Path(folder))
        bindings = []
        for name, entry in scenario["utterances"].items():
            script_id, node_id = f"DUAL-{name}", f"DUAL-NODE-{name}"
            voice = VoiceAsset(
                voice_id=f"DUAL-VOICE-{name}",
                version=1,
                matched_script_id=script_id,
                matched_script_version=1,
                data_marker="synthetic",
            )
            store.register("voice", voice)
            store.register(
                "script",
                ScriptAsset(
                    script_id=script_id,
                    version=1,
                    cluster_id="DUAL",
                    action=name,
                    status=entry["status"],
                    text=entry["text"],
                    voice=voice,
                    data_marker="synthetic",
                ),
            )
            ref = AssetRef(asset_id=script_id, version=1)
            store.register(
                "node",
                ReusableNode(
                    node_id=node_id,
                    version=1,
                    purpose=name,
                    actions=[name],
                    asset_refs=[ref],
                    status="approved",
                ),
            )
            bindings.append(
                {"stage": name, "node_ref": {"node_id": node_id, "version": 1}}
            )
        flow = CallFlow(
            flow_id="DUAL-" + scenario["scenario_id"],
            version=scenario["version"],
            title=scenario["title"],
            entry_stage="identity",
            stages=bindings,
            status="approved",
        )
        store.register("flow", flow)
        manager = RunManager(store)
        manager.bind(session_id, flow)
        response = gate_output_checked(
            manager,
            GateRequest(
                run_id=session_id,
                node_ref=NodeRef(node_id=f"DUAL-NODE-{action}", version=1),
                script_ref=AssetRef(asset_id=f"DUAL-{action}", version=1),
                basis="dual-mode-approved-scene",
            ),
        )
        if response["outcome"] != "released":
            raise ValueError("approved-output-denied")
        return response["record"]["rendered_text"], response["record"]
