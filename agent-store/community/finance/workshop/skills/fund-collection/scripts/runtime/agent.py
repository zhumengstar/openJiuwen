"""
Fund collection orchestrator — collection-only, Handoff on success.

Flow:
  1. GET_MYCARD_NO(理财尾号) → GET_ACCOUNT_BALANCE(完整卡号) — 查理财可用余额
  2. 充足 → COLLECTION_SUCCESS + Handoff
  3. 不足 → COLLECTION_PROMPT 确认是否归集
  4. 用户确认 → GET_MYALLCARD_INFO + 逐卡 GET_ACCOUNT_BALANCE → PLAN → QUICK_TRANSFER
"""
from __future__ import annotations

from typing import Any

from . import strategy
from .adapter import AccountAdapter, MockAdapter, VersatileMockAdapter
from .config import AMOUNT_MAX, AMOUNT_MIN, MAX_AMOUNT_MODIFICATIONS, MONEY_EPS
from .intent import ProductCatalog, parse_purchase_amount, validate_purchase_amount
from .money_format import format_log_kv, format_money_yuan, money_round
from .pan import display_card_row, sanitize_conversation_id
from .response_formats import bank_cards_unified_page_card, guidance_page_card
from .state import SessionStore, WorkflowSession
from .statuses import FailureReason, ResultStatus
from .trace_log import TraceLogger
from .models import CollectionPlanItem, Plan, WaitingConfirm
from .workflow_events import (
    build_completed_response,
    build_confirm_card,
    build_interact_payload,
    build_reply_only,
    build_waiting_response,
    merge_page_cards_delta,
)


def _is_approved(answer: object) -> bool:
    value = "" if answer is None else str(answer).strip().lower()
    return value in {"yes", "y", "确认", "是", "同意"}


def _is_recovery_change(answer: object) -> bool:
    value = "" if answer is None else str(answer).strip().lower()
    return value in {"change", "revise", "adjust", "更改", "更改方案"}


def _is_recovery_cancel(answer: object) -> bool:
    value = "" if answer is None else str(answer).strip().lower()
    return value in {"cancel", "no", "n", "取消", "彻底取消"}


def _is_declined(answer: object) -> bool:
    value = "" if answer is None else str(answer).strip().lower()
    return value in {"no", "n", "cancel", "取消", "否", "暂不归集", "不归集"}


class FundCollectionAgent:

    def __init__(
        self,
        *,
        use_mock: bool = True,
        adapter: AccountAdapter | None = None,
        store: SessionStore | None = None,
        trace: TraceLogger | None = None,
        versatile_trace: bool = True,
    ):
        self._trace = trace
        if adapter is not None:
            self._adapter = adapter
        elif use_mock and versatile_trace:
            self._adapter = VersatileMockAdapter(trace=trace)
        elif use_mock:
            self._adapter = MockAdapter()
        else:
            self._adapter = VersatileMockAdapter(trace=trace)
        self._sessions = store or SessionStore()

    @property
    def adapter(self) -> AccountAdapter:
        """公开账户适配器，供测试注入/替换。"""
        return self._adapter

    def get_call_records(self):
        """Public accessor for Versatile call records (tests / diagnostics)."""
        getter = getattr(self._adapter, "get_call_records", None)
        return getter() if getter is not None else []

    def start_conversation(self, input_data: dict[str, Any]) -> dict[str, Any]:
        try:
            user_id = str(input_data["userId"]).strip()
            product_id = str(input_data["productId"]).strip()
            conversation_id = sanitize_conversation_id(str(input_data["conversationId"]))
            amount = money_round(float(input_data["amount"]))
        except KeyError as exc:
            missing = str(exc).strip("'")
            return build_reply_only(
                str(input_data.get("conversationId") or "invalid"),
                f"缺少必要入参: {missing}",
            )
        except (TypeError, ValueError) as exc:
            return build_reply_only(
                str(input_data.get("conversationId") or "invalid"),
                f"入参无效: {exc}",
            )

        if not user_id or not product_id:
            return build_reply_only(conversation_id, "userId / productId 不能为空")
        if amount < AMOUNT_MIN or amount > AMOUNT_MAX:
            return build_reply_only(
                conversation_id,
                f"购买金额须在 {format_money_yuan(AMOUNT_MIN)}~{format_money_yuan(AMOUNT_MAX)} 范围内",
            )

        session = WorkflowSession(
            user_id=user_id,
            product_id=product_id,
            target_amount=amount,
            conversation_id=conversation_id,
        )
        if self._trace:
            self._trace.log(
                "WORKFLOW",
                f"start user={user_id} product={product_id} {format_log_kv('target', amount)}",
            )

        # Step 1: 查询理财账户余额（call_versatile GET_ACCOUNT_BALANCE）
        session.log("check_wealth_balance: GET_MYCARD_NO → GET_ACCOUNT_BALANCE")
        balance_result = self._adapter.query_wealth_balance(user_id, conversation_id)
        for pc in balance_result.get("pageCards") or []:
            if pc.get("type") == "guidance":
                session.guidance.append(pc["text"])
            session.page_cards.append(pc)

        session.wealth_balance = float(balance_result.get("balance", 0))
        session.log(
            f"wealth balance queried = {format_money_yuan(session.wealth_balance)} "
            f"target = {format_money_yuan(amount)}"
        )
        if self._trace:
            self._trace.log(
                "WORKFLOW",
                f"{format_log_kv('wealth_balance', session.wealth_balance)} "
                f"{format_log_kv('target', amount)}",
                node="check_wealth_balance",
            )

        if session.wealth_balance + MONEY_EPS >= amount:
            session.needed_collection = False
            session.result_status = ResultStatus.COLLECTION_SUCCESS
            session.add_guidance("理财账户余额充足，无需从银行卡归集。")
            session.log("trigger_collection: sufficient, skip collection")
            self._sessions.save(session)
            return self._completed(session)

        # Step 2: 余额不足 — 先确认是否进行归集（理财账户仅对应一张卡，无绑定卡列表）
        session.needed_collection = True
        gap = amount - session.wealth_balance
        session.log(f"trigger_collection: insufficient, gap={format_money_yuan(gap)}")
        guidance = (
            f"您的理财账户当前可用余额为 {format_money_yuan(session.wealth_balance)}，"
            f"距离目标金额还差 {format_money_yuan(gap)}。是否从名下银行卡进行资金归集？"
        )
        interact_cards = [
            guidance_page_card(
                f"当前理财账户余额不足（可用 {format_money_yuan(session.wealth_balance)}，"
                f"需 {format_money_yuan(amount)}）。"
            ),
        ]
        interact = build_interact_payload("COLLECTION_PROMPT", guidance, cards=interact_cards)
        session.waiting = WaitingConfirm(
            node_id="trigger_collection",
            confirm_type="COLLECTION_PROMPT",
            guidance_text=guidance,
            interact=interact,
        )
        session.log("trigger_collection: awaiting user confirm")
        self._sessions.save(session)
        return self._waiting(session)

    def continue_conversation(self, conversation_id: str, answer: object) -> dict[str, Any]:
        session = self._sessions.get(conversation_id)
        if session is None:
            return {
                "conversationId": conversation_id,
                "workflowStatus": "FAILED",
                "error": "Unknown conversation",
            }
        if self._trace:
            self._trace.log("WORKFLOW", f"continue answer={answer!r}")

        if session.waiting is None:
            return self._completed(session)

        confirm_type = session.waiting.confirm_type
        if confirm_type == "COLLECTION_PROMPT":
            return self._handle_collection_prompt(session, answer)
        if confirm_type == "PLAN":
            return self._handle_plan(session, answer)
        if confirm_type == "TRANSFER":
            return self._handle_transfer(session, answer)
        if confirm_type == "TRANSFER_RECOVERY":
            return self._handle_recovery(session, answer)
        if confirm_type == "AMOUNT_ADJUSTMENT":
            return self._handle_amount_adjustment(session, answer)
        return self._completed(session)

    def _handle_collection_prompt(
        self, session: WorkflowSession, answer: object
    ) -> dict[str, Any]:
        if _is_declined(answer):
            session.cancelled = True
            session.result_status = ResultStatus.COLLECTION_CANCELLED
            session.add_guidance("您已取消本次资金归集。")
            session.waiting = None
            session.log("user declined collection at COLLECTION_PROMPT")
            self._sessions.save(session)
            return self._completed(session)

        session.add_guidance("好的，正在为您查询名下银行卡并生成归集方案……")
        session.log("user confirmed collection, fetching all cards")
        session.waiting = None
        return self._offer_plan(session)

    def _offer_plan(self, session: WorkflowSession) -> dict[str, Any]:
        session.cards, _card_pages = self._adapter.fetch_all_cards_with_balances(
            session.user_id, session.conversation_id
        )
        session.log(f"fetch_bank_cards: GET_MYALLCARD_INFO count={len(session.cards)}")
        return self._proceed_after_cards_loaded(session)

    def _proceed_after_cards_loaded(self, session: WorkflowSession) -> dict[str, Any]:
        total_funds = strategy.total_available_funds(session.cards, session.wealth_balance)
        if not strategy.can_satisfy_purchase(
            session.cards, session.wealth_balance, session.target_amount
        ):
            session.log(
                f"collection_plan: {format_log_kv('totalFunds', total_funds)} < "
                f"{format_log_kv('target', session.target_amount)}"
            )
            return self._begin_amount_adjustment(session, total_funds)

        plans = strategy.build_plans(
            session.cards, session.wealth_balance, session.target_amount
        )
        if not plans:
            session.result_status = ResultStatus.COLLECTION_FAILED
            session.failure_reason = FailureReason.INSUFFICIENT_FUNDS
            session.add_guidance("名下银行卡暂无可归集资金，无法完成本次归集。")
            self._sessions.save(session)
            return self._completed(session)

        session.candidate_plans = plans
        plan_views = [p.to_view() for p in plans]
        plan_intro = "为您生成了以下资金归集方案，推荐「最少操作」方案，您也可以自行选择："
        card_rows = [display_card_row(c) for c in session.cards]
        interact_cards = [
            bank_cards_unified_page_card(card_rows),
            guidance_page_card(plan_intro),
        ]
        interact = build_interact_payload(
            "PLAN",
            "请选择资金归集方案",
            cards=interact_cards,
            plans=plan_views,
        )
        session.waiting = WaitingConfirm(
            node_id="collection_plan",
            confirm_type="PLAN",
            guidance_text="请选择资金归集方案",
            plans=plan_views,
            interact=interact,
        )
        session.log(f"collection_plan: offered {len(plans)} plans")
        self._sessions.save(session)
        return self._waiting(session)

    def _begin_amount_adjustment(
        self, session: WorkflowSession, total_funds: float, *, announce: bool = True
    ) -> dict[str, Any]:
        remaining = MAX_AMOUNT_MODIFICATIONS - session.amount_modify_count
        if remaining <= 0:
            return self._fail_amount_adjustment_exhausted(session)

        if announce:
            session.add_guidance("可用资金总额不足，请修改购买金额。")
        guidance = _build_amount_adjustment_guidance(
            session, total_funds, remaining_attempts=remaining
        )
        card_rows = [display_card_row(c) for c in session.cards]
        interact_cards = [
            bank_cards_unified_page_card(card_rows),
            guidance_page_card(
                f"可用资金总额 {format_money_yuan(total_funds)}，"
                f"当前购买金额 {format_money_yuan(session.target_amount)}。"
            ),
        ]
        interact = build_interact_payload("AMOUNT_ADJUSTMENT", guidance, cards=interact_cards)
        session.waiting = WaitingConfirm(
            node_id="amount_adjustment",
            confirm_type="AMOUNT_ADJUSTMENT",
            guidance_text=guidance,
            interact=interact,
        )
        session.log(
            f"amount_adjustment: awaiting new target "
            f"(used={session.amount_modify_count}/{MAX_AMOUNT_MODIFICATIONS})"
        )
        self._sessions.save(session)
        return self._waiting(session)

    def _handle_amount_adjustment(
        self, session: WorkflowSession, answer: object
    ) -> dict[str, Any]:
        if _is_declined(answer):
            session.cancelled = True
            session.result_status = ResultStatus.COLLECTION_CANCELLED
            session.add_guidance("您已取消本次资金归集。")
            session.waiting = None
            session.log("user cancelled at AMOUNT_ADJUSTMENT")
            self._sessions.save(session)
            return self._completed(session)

        raw = "" if answer is None else str(answer).strip()
        new_amount = parse_purchase_amount(raw)
        if new_amount is None:
            session.add_guidance("请输入有效的购买金额，例如 15000 或 15000元。")
            total_funds = strategy.total_available_funds(session.cards, session.wealth_balance)
            return self._begin_amount_adjustment(session, total_funds, announce=False)

        product = ProductCatalog.find_by_id(session.product_id)
        amount_error = validate_purchase_amount(
            new_amount,
            product_name=product.name if product else None,
        )
        if amount_error:
            session.add_guidance(amount_error)
            total_funds = strategy.total_available_funds(session.cards, session.wealth_balance)
            return self._begin_amount_adjustment(session, total_funds, announce=False)

        session.amount_modify_count += 1
        old_target = session.target_amount
        session.target_amount = float(new_amount)
        session.log(
            f"amount_adjustment: {format_log_kv('oldTarget', old_target)} → "
            f"{format_log_kv('newTarget', session.target_amount)} "
            f"(count={session.amount_modify_count}/{MAX_AMOUNT_MODIFICATIONS})"
        )
        session.waiting = None

        if session.wealth_balance + MONEY_EPS >= session.target_amount:
            session.needed_collection = False
            session.result_status = ResultStatus.COLLECTION_SUCCESS
            session.add_guidance("已更新购买金额，理财账户余额充足，无需从银行卡归集。")
            session.log("amount_adjustment: sufficient wealth after target change")
            self._sessions.save(session)
            return self._completed(session)

        total_funds = strategy.total_available_funds(session.cards, session.wealth_balance)
        if strategy.can_satisfy_purchase(
            session.cards, session.wealth_balance, session.target_amount
        ):
            session.add_guidance(
                f"已更新购买金额为 {format_money_yuan(session.target_amount)}，"
                f"正在为您生成归集方案……"
            )
            return self._proceed_after_cards_loaded(session)

        if session.amount_modify_count < MAX_AMOUNT_MODIFICATIONS:
            session.log(
                f"amount_adjustment: still insufficient after "
                f"{format_log_kv('target', session.target_amount)}"
            )
            return self._begin_amount_adjustment(session, total_funds, announce=False)

        return self._fail_amount_adjustment_exhausted(session)

    def _fail_amount_adjustment_exhausted(self, session: WorkflowSession) -> dict[str, Any]:
        session.result_status = ResultStatus.COLLECTION_FAILED
        session.failure_reason = FailureReason.INSUFFICIENT_FUNDS
        session.add_guidance(
            f"可用资金总额不足，且已修改购买金额 {MAX_AMOUNT_MODIFICATIONS} 次仍无法满足，"
            f"本次资金归集已终止。"
        )
        session.waiting = None
        session.log("amount_adjustment: exhausted modification attempts")
        self._sessions.save(session)
        return self._completed(session)

    def _handle_plan(self, session: WorkflowSession, answer: object) -> dict[str, Any]:
        chosen = strategy.resolve_plan_index(answer, len(session.candidate_plans))
        if chosen < 0:
            session.cancelled = True
            session.result_status = ResultStatus.COLLECTION_CANCELLED
            session.add_guidance("您已取消本次资金归集。")
            session.waiting = None
            session.log("user cancelled at PLAN")
            self._sessions.save(session)
            return self._completed(session)

        selected: Plan = session.candidate_plans[chosen]
        session.selected_plan = list(selected.items)
        session.leg_index = 0
        session.decided_legs = 0
        session.add_guidance(f"已采用{selected.title}：{selected.summary}。正在为您归集资金……")
        session.log(f"user selected {selected.plan_id}")
        return self._advance_transfer(session)

    def _advance_transfer(self, session: WorkflowSession) -> dict[str, Any]:
        plan = session.selected_plan
        while session.leg_index < len(plan):
            if session.cancelled:
                break
            item = plan[session.leg_index]
            still_needed = session.still_needed()
            planned_amount = min(item.amount, max(still_needed, 0))
            first = session.leg_index == 0 and session.transfer_count == 0
            guidance = _build_transfer_guidance(item, planned_amount, first)
            session.waiting = WaitingConfirm(
                node_id="aggregate_funds",
                confirm_type="TRANSFER",
                guidance_text=guidance,
                interact=build_interact_payload("TRANSFER", guidance),
            )
            self._sessions.save(session)
            return self._waiting(session)

        return self._finalize(session)

    def _handle_transfer(self, session: WorkflowSession, answer: object) -> dict[str, Any]:
        plan = session.selected_plan
        i = session.leg_index
        item = plan[i]
        still_needed = session.still_needed()
        planned_amount = min(item.amount, max(still_needed, 0))

        if _is_approved(answer) and planned_amount > 0:
            session.log(
                f"aggregate_funds: QUICK_TRANSFER {item.label} "
                f"{format_log_kv('amount', planned_amount)}"
            )
            result = self._adapter.transfer_to_wealth(
                session.user_id,
                session.conversation_id,
                item.full_card_no,
                planned_amount,
                idempotency_key=f"{session.conversation_id}-leg{i}-{planned_amount}",
            )
            if result.get("success"):
                session.add_aggregated(planned_amount)
                session.wealth_balance = money_round(
                    float(result.get("wealthBalance", session.wealth_balance + planned_amount))
                )
                session.transfer_count += 1
                session.extend_page_cards(result.get("pageCards") or [])
                self._sync_cards_from_store(session)
                session.log(f"transfer success from {item.label}")
            else:
                session.log(f"transfer failed from {item.label}: {result.get('failCause', '')}")
                session.result_status = ResultStatus.COLLECTION_FAILED
                session.failure_reason = FailureReason.TRANSFER_FAILED
                session.add_guidance(
                    f"从{item.label}转账失败，本次资金归集已终止。"
                    f"{('原因：' + str(result['failCause'])) if result.get('failCause') else ''}"
                )
                session.waiting = None
                self._sessions.save(session)
                return self._finalize(session)
            session.decided_legs = i + 1
            session.leg_index = i + 1
            session.waiting = None
            if session.wealth_balance + MONEY_EPS >= session.target_amount:
                return self._finalize(session)
            return self._advance_transfer(session)

        if i not in session.rejection_announced:
            session.add_guidance(f"您已拒绝从{item.label}转账。")
            session.rejection_announced.add(i)
        session.rejected_card_ids.add(item.card_id)
        session.log(f"user rejected transfer from {item.label}")

        if strategy.should_offer_recovery(plan, i, still_needed):
            session.waiting = WaitingConfirm(
                node_id="aggregate_funds",
                confirm_type="TRANSFER_RECOVERY",
                guidance_text=_build_recovery_guidance(item, still_needed),
                interact=build_interact_payload(
                    "TRANSFER_RECOVERY",
                    _build_recovery_guidance(item, still_needed),
                ),
            )
            self._sessions.save(session)
            return self._waiting(session)

        session.decided_legs = i + 1
        session.leg_index = i + 1
        session.waiting = None
        return self._advance_transfer(session)

    def _handle_recovery(self, session: WorkflowSession, answer: object) -> dict[str, Any]:
        plan = session.selected_plan
        i = session.leg_index
        still_needed = session.still_needed()
        item = plan[i]

        if _is_recovery_cancel(answer):
            session.cancelled = True
            session.result_status = ResultStatus.COLLECTION_CANCELLED
            session.add_guidance("您已彻底取消本次资金归集。")
            session.waiting = None
            session.log("user cancelled after transfer rejection")
            self._sessions.save(session)
            return self._completed(session)

        if _is_recovery_change(answer):
            candidates = strategy.build_recovery_plans(
                session.cards, still_needed, session.rejected_card_ids
            )
            max_collectable = strategy.max_collectable(
                session.cards, session.rejected_card_ids
            )
            if max_collectable + MONEY_EPS < still_needed or not candidates:
                session.cancelled = True
                session.result_status = ResultStatus.COLLECTION_FAILED
                session.failure_reason = FailureReason.INSUFFICIENT_FUNDS
                session.add_guidance(
                    f"名下其余银行卡合计可归集 {format_money_yuan(max_collectable)}，"
                    f"不足以凑足所需的 {format_money_yuan(still_needed)}，本次资金归集已终止。"
                )
                session.waiting = None
                session.log("plan adjustment failed: insufficient funds")
                self._sessions.save(session)
                return self._completed(session)

            session.candidate_plans = candidates
            replan_guidance = "已为您基于全部可用银行卡重新生成归集方案，请选择："
            plan_views = [p.to_view() for p in candidates]
            interact = build_interact_payload(
                "PLAN",
                "请选择资金归集方案",
                cards=[guidance_page_card(replan_guidance)],
                plans=plan_views,
            )
            session.waiting = WaitingConfirm(
                node_id="collection_plan",
                confirm_type="PLAN",
                guidance_text="请选择资金归集方案",
                plans=plan_views,
                interact=interact,
            )
            session.log("offering replan after rejection")
            self._sessions.save(session)
            return self._waiting(session)

        session.decided_legs = i + 1
        session.leg_index = i + 1
        session.waiting = None
        return self._advance_transfer(session)

    def _finalize(self, session: WorkflowSession) -> dict[str, Any]:
        if session.cancelled:
            if not session.result_status:
                session.result_status = ResultStatus.COLLECTION_CANCELLED
        elif session.wealth_balance + MONEY_EPS >= session.target_amount:
            session.result_status = ResultStatus.COLLECTION_SUCCESS
            if session.aggregated_amount > 0:
                session.add_guidance(
                    f"资金归集完成，共归集 {format_money_yuan(session.aggregated_amount)}。"
                )
        else:
            session.result_status = ResultStatus.COLLECTION_FAILED
            if not session.failure_reason:
                session.failure_reason = FailureReason.INSUFFICIENT_FUNDS
                session.add_guidance("归集后理财账户余额仍不足，本次资金归集失败。")
                session.log("insufficient funds after collection")
            else:
                session.log(f"finalize failed reason={session.failure_reason}")

        session.waiting = None
        if self._trace:
            self._trace.log("WORKFLOW", f"completed status={session.result_status}")
        self._sessions.save(session)
        return self._completed(session)

    @staticmethod
    def _waiting(session: WorkflowSession) -> dict[str, Any]:
        if session.waiting is None:
            raise ValueError("session.waiting is required for waiting response")
        interact = getattr(session.waiting, "interact", None) or build_interact_payload(
            session.waiting.confirm_type,
            session.waiting.guidance_text,
            plans=session.waiting.plans,
        )
        confirm = build_confirm_card(session.waiting.node_id, interact)
        page_cards = merge_page_cards_delta(session.take_new_page_cards(), interact)
        return build_waiting_response(
            session.conversation_id,
            confirm_cards=[confirm],
            page_cards=page_cards,
            workflow_logs=list(session.logs),
        )

    def _completed(self, session: WorkflowSession) -> dict[str, Any]:
        self._append_final_account_snapshot(session)
        handoff = session.build_handoff()
        return build_completed_response(
            session.conversation_id,
            result_status=session.result_status,
            page_cards=session.take_new_page_cards(),
            collection_status=session.collection_status(),
            handoff_state=handoff.to_dict() if handoff else None,
            workflow_logs=list(session.logs),
        )

    def _sync_cards_from_store(self, session: WorkflowSession) -> None:
        getter = getattr(self._adapter, "get_current_cards", None)
        if getter is not None:
            fresh = {c.card_id: c for c in getter(session.user_id)}
            for card in session.cards:
                updated = fresh.get(card.card_id)
                if updated is not None:
                    card.balance = updated.balance
        wealth_getter = getattr(self._adapter, "get_wealth_balance", None)
        if wealth_getter is not None:
            session.wealth_balance = float(wealth_getter(session.user_id))

    def _append_final_account_snapshot(self, session: WorkflowSession) -> None:
        if session.transfer_count == 0 and not session.cards:
            if session.result_status == ResultStatus.COLLECTION_SUCCESS:
                session.extend_page_cards([
                    guidance_page_card(
                        f"理财账户余额 {format_money_yuan(session.wealth_balance)}"
                    ),
                ])
            return
        if session.transfer_count == 0:
            return
        if not session.cards:
            return
        self._sync_cards_from_store(session)
        rows = [display_card_row(c) for c in session.cards]
        session.extend_page_cards([
            bank_cards_unified_page_card(rows, narration="归集后账户余额如下："),
            guidance_page_card(
                f"理财账户余额 {format_money_yuan(session.wealth_balance)}"
            ),
        ])


def _build_transfer_guidance(item: CollectionPlanItem, amount: float, first: bool) -> str:
    card_desc = f"{item.label}（{item.masked_number}）"
    amount_text = format_money_yuan(amount)
    if first:
        return f"接下来启动转账，将从 {card_desc} 转 {amount_text} 到理财账户，请确认。"
    return f"将从 {card_desc} 转 {amount_text} 到理财账户，请确认。"


def _build_recovery_guidance(item: CollectionPlanItem, still_needed: float) -> str:
    return (
        f"您已拒绝从{item.label}转账，按当前方案已无法凑足所需的 "
        f"{format_money_yuan(still_needed)}。是否更改归集方案（将从全部可用银行卡重新规划），"
        f"还是彻底取消资金归集？"
    )


def _build_amount_adjustment_guidance(
    session: WorkflowSession, total_funds: float, *, remaining_attempts: int
) -> str:
    return (
        f"您的可用资金总额为 {format_money_yuan(total_funds)}（含理财账户与名下银行卡），"
        f"不足以购买 {format_money_yuan(session.target_amount)} 的产品。"
        f"请修改购买金额（还可修改 {remaining_attempts} 次），"
        f"输入 cancel 可取消归集。"
    )
