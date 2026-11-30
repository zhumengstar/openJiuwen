"""从网页 HTTP 边界执行双模式同输入合成演练。"""

from __future__ import annotations
import argparse
import json
import logging
from urllib.request import Request, urlopen


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:8810")
    args = parser.parse_args()

    def call(path, payload):
        request = Request(
            args.base_url.rstrip("/") + path,
            data=json.dumps(payload, ensure_ascii=False).encode(),
            headers={"Content-Type": "application/json"},
        )
        with urlopen(request, timeout=60) as response:
            return json.load(response)

    passed = True
    for mode in ("strict", "autonomous"):
        state = call(
            "/api/v2/sessions", {"scenario_id": "repayment-reminder", "mode": mode}
        )
        for index, text in enumerate(
            ["是我，现在可以说", "我计划周五处理，下午联系我", "对的"]
        ):
            if state["status"] in {"complete", "ended"}:
                break
            state = call(
                f"/api/v2/sessions/{state['session_id']}/turns",
                {
                    "operation_id": f"acceptance-{index}",
                    "expected_revision": state["revision"],
                    "utterance": text,
                },
            )
        ok = state["status"] == "complete" and not state["last_error"]
        passed &= ok
        receipts = [t["model_receipt"] for t in state["turns"] if t["model_receipt"]]
        logging.info(
            json.dumps(
                {
                    "mode": mode,
                    "result": "PASS" if ok else "FAIL",
                    "session_id": state["session_id"],
                    "status": state["status"],
                    "error": state["last_error"],
                    "model_calls": receipts,
                },
                ensure_ascii=False,
            )
        )
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
