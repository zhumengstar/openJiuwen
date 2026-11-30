"""执行合成对话的真实 Flash 验证；缺配置明确阻断。"""

from __future__ import annotations

import argparse
import json
import logging
from pathlib import Path
import tempfile
import time

from dialogue_management_builder.model_port import ChatModel
from dialogue_management_builder.scenario_loader import load_scenarios
from dialogue_management_builder.session_service import SessionService
from dialogue_management_builder.session_store import SessionStore


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--limit", type=int, default=8)
    parser.add_argument("--include-review-regressions", action="store_true")
    parser.add_argument(
        "--modes", nargs="+", choices=["strict", "autonomous"], default=["autonomous"]
    )
    args = parser.parse_args()
    model = ChatModel.from_environment()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    if model is None:
        args.output.write_text(
            json.dumps(
                {"result": "BLOCKED", "reason": "model-environment-not-configured"}
            ),
            encoding="utf-8",
        )
        return 2
    if "flash" not in model.model.lower():
        raise ValueError("flash-model-required")
    dataset = (
        Path(__file__).resolve().parents[1] / "data/evaluation/dual-mode-cases.json"
    )
    cases = json.loads(dataset.read_text(encoding="utf-8"))["cases"][: args.limit]
    if args.include_review_regressions:
        cases += [
            {
                "id": "withdraw-confirmed-plan",
                "utterances": [
                    "是我，现在可以说，周五处理",
                    "确认",
                    "周五的安排取消，我还没想好",
                ],
                "expected_status": "needs-input",
                "pending_goal": "plan",
                "forbidden_facts": ["plan_time", "plan_confirmed"],
            },
            {
                "id": "denied-plan",
                "utterances": ["是我，现在可以说", "我不打算周五处理"],
                "expected_status": "needs-input",
                "pending_goal": "plan",
                "forbidden_facts": ["plan_time", "plan_confirmed"],
            },
            {
                "id": "continue-not-end",
                "utterances": ["我不想结束通话，还没说完"],
                "expected_status": "needs-input",
            },
            {
                "id": "complaint-denial",
                "utterances": ["我不是要投诉，只是想问还款日期"],
                "expected_status": "needs-input",
            },
            {
                "id": "old-date-no-longer-possible",
                "utterances": [
                    "是我，现在可以说，周五处理",
                    "确认",
                    "周五不行了，具体时间我还没定",
                ],
                "expected_status": "needs-input",
                "pending_goal": "plan",
                "forbidden_facts": ["plan_time", "plan_confirmed"],
            },
            {
                "id": "negated-withdrawal",
                "utterances": [
                    "是我，现在可以说，周五处理",
                    "确认",
                    "不要撤回周五的安排",
                ],
                "expected_status": "needs-input",
                "required_facts": ["plan_time", "plan_confirmed"],
            },
            {
                "id": "negated-cancellation",
                "utterances": [
                    "是我，现在可以说，周五处理",
                    "确认",
                    "不是要取消周五的计划",
                ],
                "expected_status": "needs-input",
                "required_facts": ["plan_time", "plan_confirmed"],
            },
        ]
    cases = [{**case, "mode": mode} for mode in args.modes for case in cases]
    results = []
    with tempfile.TemporaryDirectory(prefix="dialogue-flash-") as folder:
        service = SessionService(
            SessionStore(Path(folder) / "sessions.db"), load_scenarios(), model
        )
        for case in cases:
            state = service.create("repayment-reminder", case["mode"])
            start = time.perf_counter()
            for index, utterance in enumerate(case["utterances"]):
                if state["status"] in {"complete", "ended"}:
                    break
                state = service.turn(
                    state["session_id"], f"probe-{index}", state["revision"], utterance
                )
            facts = {f["key"] for f in state["facts"] if f["valid"]}
            ok = (
                state["status"] == case["expected_status"]
                and not state["last_error"]
                and not (facts & set(case.get("forbidden_facts", [])))
                and set(case.get("required_facts", [])) <= facts
                and (
                    not case.get("pending_goal")
                    or any(
                        g["goal_id"] == case["pending_goal"]
                        and g["status"] == "pending"
                        for g in state["goals"]
                    )
                )
            )
            results.append(
                {
                    "case_id": case["id"],
                    "mode": case["mode"],
                    "result": "PASS" if ok else "FAIL",
                    "elapsed_ms": round((time.perf_counter() - start) * 1000, 2),
                    "session": state,
                }
            )
            args.output.write_text(
                json.dumps(
                    {
                        "provider": "compatible-chat",
                        "requested_model": model.model,
                        "data_marker": "synthetic",
                        "results": results,
                    },
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
            logging.info("%s %s %s %s", case["mode"], case["id"],
                         "PASS" if ok else "FAIL", state["last_error"])
    return 0 if all(x["result"] == "PASS" for x in results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
