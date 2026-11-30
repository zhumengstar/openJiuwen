"""
openJiuwen 工作流事件载荷。

权威来源：agent-core-java
  - NodeSessionApi.interact(value) → InteractionOutput(id, value)
  - WorkflowExecutionState.INPUT_REQUIRED
  - InteractiveInput.update(nodeId, answer)

HTTP 字段 pageCards / confirmCards 为接入层适配（非内核 API），
本模块模拟 fund-consolidation InteractiveWorkflowRunner 的映射行为。
详见 resources/contracts/openjiuwen-interaction.md
"""
from __future__ import annotations

from typing import Any


def build_reply_only(conversation_id: str, reply: str, *, reply_source: str = "rule") -> dict[str, Any]:
    return {
        "conversationId": conversation_id,
        "workflowStatus": "REPLY_ONLY",
        "assistantMessage": reply,
        "replySource": reply_source,
        "confirmCards": [],
        "pageCards": [],
        "resultStatus": None,
        "workflowLogs": [],
    }


def build_interact_payload(
    confirm_type: str,
    guidance_text: str,
    *,
    cards: list[dict[str, Any]] | None = None,
    plans: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """对齐 Java WorkflowInteract.payload(confirmType, guidance, cards, plans)."""
    return {
        "confirmType": confirm_type,
        "guidance": guidance_text or "",
        "cards": cards or [],
        "plans": plans or [],
    }


def build_confirm_card(
    node_id: str,
    interact: dict[str, Any],
) -> dict[str, Any]:
    """从 interact 载荷生成 API confirmCard（对齐 ChatResponse.ConfirmCard，无 cards 字段）。"""
    guidance = interact.get("guidance", "")
    return {
        "nodeId": node_id,
        "confirmType": interact["confirmType"],
        "guidanceText": guidance,
        "promptText": guidance,
        "plans": interact.get("plans") or [],
    }


def merge_page_cards_delta(
    message_delta: list[dict[str, Any]],
    interact: dict[str, Any] | None,
) -> list[dict[str, Any]]:
    """对齐 InteractiveWorkflowRunner：侧信道增量 + interact.cards 合并为当次 pageCards。"""
    merged = list(message_delta)
    if interact:
        merged.extend(interact.get("cards") or [])
    return merged


def build_waiting_response(
    conversation_id: str,
    *,
    confirm_cards: list[dict[str, Any]],
    page_cards: list[dict[str, Any]],
    workflow_logs: list[str] | None = None,
    assistant_message: str = "",
) -> dict[str, Any]:
    return {
        "conversationId": conversation_id,
        "workflowStatus": "WAITING_CONFIRM",
        "assistantMessage": assistant_message,
        "confirmCards": confirm_cards,
        "pageCards": page_cards,
        "workflowLogs": workflow_logs or [],
    }


def build_completed_response(
    conversation_id: str,
    *,
    result_status: str,
    page_cards: list[dict[str, Any]],
    collection_status: dict[str, Any],
    handoff_state: dict[str, Any] | None = None,
    workflow_logs: list[str] | None = None,
    assistant_message: str = "",
) -> dict[str, Any]:
    resp: dict[str, Any] = {
        "conversationId": conversation_id,
        "workflowStatus": "COMPLETED",
        "resultStatus": result_status,
        "assistantMessage": assistant_message,
        "pageCards": page_cards,
        "collectionStatus": collection_status,
        "workflowLogs": workflow_logs or [],
        "confirmCards": [],
    }
    if handoff_state:
        resp["handoffState"] = handoff_state
    return resp
