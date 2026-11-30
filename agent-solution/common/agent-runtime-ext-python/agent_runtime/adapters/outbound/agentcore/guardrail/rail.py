# coding: utf-8

"""带护栏的权限拦截 Rail（Feat-DFX-003b §4.5 / 关键判断 D1 / D5 / D7 / §4.5.5 / §4.5.6 / §4.5.7）。

## 它解决什么

护栏判定全部留在 agent-core（`PermissionInterruptRail` + `PermissionEngine`）；runtime
在出站适配层加一个**不改判定结论**的适配子类，做框架没有的五件事（下列三件，另有取消的
强制结束（§4.5.8）与确认终局的审计（§4.5.9））：

- **失败关闭（§4.5.5，C19）**：父类判定里的普通异常（非 `AbortError`）被子类捕获，
  转为拒绝（文本 ``[PERMISSION_DENIED] Guardrail evaluation failed``），审计记
  ``error_deny``；``AbortError``（中断机制本身）原样上抛。与启动期失败清单（§4.3.2）
  是两层防线。
- **审计取回（§4.5.6）**：读捕获型引擎写的 ``PermissionResult``（经 ContextVar），
  连同工具名、调用标识、时间戳组成 ``GuardrailDecision`` 交审计监听器（5 字段由分派器
  补，本件不碰身份）。
- **确认中断成形（§4.5.7，C09）**：父类返回「请求确认」决策时，就地补中断请求
  （``metadata["_interrupt_kind"]`` + ``metadata["guardrail_ask"]`` + ``message``），
  不重建（请求对象的 metadata 与 message 均可就地写）。
- **确认终局的审计（§4.5.9，C22）**：恢复分支不跑引擎，允许与拒绝（含取消）的终局记
  ``origin="confirmation"``，命中串用引擎的纯函数再评估一次取回（只用于审计，不改结论）。

**不改判定**（D1）：子类对放行/拒绝/请求确认的结论与父类逐格一致（T52 属性判据 +
变异兜底）；本件只对「异常」这一无结论状态做失败关闭处置，不改有结论的判定。

## 依赖

出站适配层依赖 agent-core（允许）：运行时 import ``PermissionInterruptRail`` 作基类、
``AbortError`` 作上抛区分、决策对象。捕获型引擎（``engine.py``）由构造注入。沿革见台账 NAR-0231。
"""

from __future__ import annotations

import json
import logging
import time
from typing import Any, Mapping, Optional

from openjiuwen.core.foundation.llm import ToolMessage
from openjiuwen.core.runner.callback.errors import AbortError
from openjiuwen.harness.rails.interrupt.interrupt_base import (
    ApproveResult,
    InterruptResult,
    RejectResult,
)
from openjiuwen.harness.rails.security.tool_security_rail import PermissionInterruptRail

from agent_runtime.adapters.outbound.agentcore.guardrail.ask_shape import (
    build_guardrail_ask,
    tool_args_of,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (
    GUARDRAIL_EVALUATION_FAILED_TEXT,
    CapturingPermissionEngine,
    captured_permission_result,
    clear_captured_permission_result,
    is_whitelist_rejected,
    normalize_shell_tool_name,
    set_whitelist_rejected,
)
from agent_runtime.domain.interrupt_anchor import (
    INTERRUPT_KIND_TOOL_PERMISSION_ASK as _INTERRUPT_KIND_TOOL_PERMISSION_ASK,
)
from agent_runtime.ports.guardrail import (
    GuardrailAuditListener,
    GuardrailDecision,
    GuardrailDecisionKind,
)

_logger = logging.getLogger(__name__)

#: 白名单短路拒绝的命中串标记（§4.5.4/§4.5.6）：场景钩子在引擎内拒绝，
#: 捕获结果命中串为 allowed_tools，区别于引擎三态拒绝（DENY）。
_WHITELIST_MATCHED_RULE = "allowed_tools"

#: 确认终局记录的来源（§4.5.9）；首判与其余记录为缺省的 ``"evaluation"``。
_ORIGIN_CONFIRMATION = "confirmation"

#: 纯函数无命中时的命中串，照引擎判定入口 ``check_permission`` 的同款回落（§4.5.9）。
_NO_RULE_MATCHED = "default"

#: 恢复分支上算作确认终局的结论种类：放行与拒绝（取消是拒绝加强制结束）。白名单短路与
#: 「恢复输入无法解析、重新请求确认」都不是确认终局。
_CONFIRMATION_TERMINAL_KINDS = frozenset(
    {GuardrailDecisionKind.ALLOW, GuardrailDecisionKind.DENY}
)




def _decision_kind(decision: Any, matched_rule: str) -> GuardrailDecisionKind:
    """父类决策对象 → 审计结论种类（不改判定，只投影）。

    白名单短路拒绝（§4.5.4/§4.5.6）：白名单钩子在引擎之前拒绝（不经引擎），引擎捕获
    结果无命中串可辨，故用同任务 ContextVar 标记（``is_whitelist_rejected``）判定，记
    ``SHORT_CIRCUIT_DENY``；其余拒绝记 ``DENY``。``matched_rule`` 参数保留供审计字段。
    """
    if isinstance(decision, InterruptResult):
        return GuardrailDecisionKind.ASK
    if isinstance(decision, RejectResult):
        if is_whitelist_rejected():
            return GuardrailDecisionKind.SHORT_CIRCUIT_DENY
        return GuardrailDecisionKind.DENY
    if isinstance(decision, ApproveResult):
        return GuardrailDecisionKind.ALLOW
    return GuardrailDecisionKind.DENY


def _resolve_tool_call_id(tool_call: Any) -> str:
    """工具调用标识（审计关联键，§4.5.6）；取不到时空串。"""
    if tool_call is None:
        return ""
    return str(getattr(tool_call, "id", "") or "")


#: 取消那一轮的终答（§4.5.8；文本取上游 `GuardrailPermissionRail.CANCELLED_OUTPUT`）。
_CANCELLED_FORCE_FINISH_RESULT: Mapping[str, str] = {
    "output": "已取消本次任务。",
    "result_type": "answer",
}


def _cancel_requested(user_input: Any) -> bool:
    """恢复输入是否带取消标记（§4.5.8：字典、可解析为字典的 JSON 字符串都要认）。

    runtime 线上走的是按调用标识定向的恢复输入，框架交到这里的是该调用对应的那一项；
    只认字典会把 JSON 字符串形态的取消静默当成拒绝。
    """
    value = user_input
    if isinstance(value, str):
        try:
            value = json.loads(value)
        except ValueError:
            return False
    return isinstance(value, Mapping) and value.get("cancel") is True


class GuardedPermissionRail(PermissionInterruptRail):
    """带护栏的权限拦截 Rail：失败关闭 + 审计取回 + 确认中断成形，不改判定结论。

    ``priority`` 高于现有拦截类 Rail（§4.3 / C04：护栏优先级高于现有拦截类 Rail）。
    构造须传捕获型引擎（``CapturingPermissionEngine``）与审计监听器；父类 ``__init__``
    的 ``engine`` 形参即本引擎。
    """

    priority: int = 200

    def __init__(
        self,
        config: Optional[Any] = None,
        *,
        engine: Optional[CapturingPermissionEngine] = None,
        tool_names: Optional[Any] = None,
        llm: Any = None,
        model_name: Optional[str] = None,
        host: Any = None,
        audit: Optional[GuardrailAuditListener] = None,
    ) -> None:
        super().__init__(
            config=config,
            engine=engine,
            tool_names=tool_names,
            llm=llm,
            model_name=model_name,
            host=host,
        )
        self._audit: Optional[GuardrailAuditListener] = audit

    def _emit_audit(
        self,
        *,
        kind: GuardrailDecisionKind,
        tool_name: str,
        tool_call_id: str,
        matched_rule: str,
        origin: str = "evaluation",
    ) -> None:
        """审计取回（§4.5.6）：交监听器；监听器缺省未配时静默跳过（不拖工具调用）。

        ``origin`` 缺省 "evaluation"；确认终局传 "confirmation"（§4.5.9）。
        """
        if self._audit is None:
            return
        try:
            self._audit.on_decision(
                GuardrailDecision(
                    kind=kind,
                    tool_name=tool_name,
                    tool_call_id=tool_call_id,
                    matched_rule=matched_rule,
                    timestamp_ms=int(time.time() * 1000),
                    origin=origin,
                )
            )
        except Exception:  # noqa: BLE001 - 审计绝不能拖住工具调用（§4.5.6）
            pass

    def _confirmation_matched_rule(self, tool_name: str, tool_args: Mapping[str, Any]) -> str:
        """确认终局的命中串（§4.5.9）：用引擎的纯函数再评估一次取回，只用于审计、不改结论。

        工具名走与首判同一条归一（框架别名表，再经捕获型引擎的 shell 名归一），否则
        ``execute_cmd`` 的终局记录与请求确认那条的命中串对不上；纯函数无命中时照引擎判定入口
        回落 ``default``。再评估抛异常时命中串记空串并记警告：这一步只服务审计，不能把已经
        由父类定下的结论变成异常。
        """
        name = normalize_shell_tool_name(self._normalize_tool_name(tool_name))
        try:
            _, matched_rule = self._engine.evaluate_global_policy_directly(name, dict(tool_args))
        except Exception:
            _logger.warning(
                "护栏确认终局的命中串再评估失败，审计记空命中串：工具=%s", name, exc_info=True
            )
            return ""
        return matched_rule or _NO_RULE_MATCHED

    async def resolve_interrupt(
        self,
        ctx: Any,
        tool_call: Any,
        user_input: Any,
        auto_confirm_config: Optional[Mapping[str, Any]] = None,
    ) -> Any:
        """父类判定 + 四件事：失败关闭、审计取回、确认中断成形、确认终局的审计（不改有结论的判定）。"""
        tool_name = tool_call.name if tool_call is not None else ""
        tool_call_id = _resolve_tool_call_id(tool_call)

        # M3b-2 修正 ①：§4.5.6「子类在调父类前清空上下文变量」——super() 前清，
        # 防并发/异常时读到陈旧捕获。
        clear_captured_permission_result()
        # 白名单标记同样**逐次调用复位**：它由场景钩子置真、由 `_decision_kind` 读。
        # 不复位时，同任务里第一次调用被白名单短路后标记一直为真，之后任何被引擎 deny 的
        # 调用都会被误标成 `SHORT_CIRCUIT_DENY`（命中串还会被盖成 `allowed_tools`）。
        # 复位放在调父类之前，与捕获结果同一处，语义是「本次调用的标记」。沿革见台账 NAR-0232。
        set_whitelist_rejected(False)
        try:
            decision = await super().resolve_interrupt(
                ctx=ctx,
                tool_call=tool_call,
                user_input=user_input,
                auto_confirm_config=auto_confirm_config,
            )
        except AbortError:
            # 中断机制本身：原样上抛（§4.5.5）。
            clear_captured_permission_result()
            raise
        except Exception:  # noqa: BLE001 - 失败关闭：判定抛普通异常转拒绝
            clear_captured_permission_result()
            self._emit_audit(
                kind=GuardrailDecisionKind.ERROR_DENY,
                tool_name=tool_name,
                tool_call_id=tool_call_id,
                matched_rule="",
            )
            # §4.5.5：同时置 tool_result 与 tool_message（否则模型上下文里这次调用没有结果；
            # 框架 _skip_tool 对 None 会从 tool_result 兑底，但设计要求显式置两字段）。
            return RejectResult(
                tool_result=GUARDRAIL_EVALUATION_FAILED_TEXT,
                tool_message=ToolMessage(
                    content=GUARDRAIL_EVALUATION_FAILED_TEXT,
                    tool_call_id=tool_call_id,
                ),
            )

        # 审计取回 + 确认中断成形（②③）。
        captured = captured_permission_result()
        clear_captured_permission_result()
        matched_rule = ""
        tool_args: Mapping[str, Any] = {}
        if captured is not None:
            _, result = captured
            matched_rule = result.matched_rule or ""
        if tool_call is not None:
            # **必须归一**：框架的 `ToolCall.arguments` 是 JSON 字符串，直接按映射取键会抛；
            # 而这里的调用方是框架回调，异常被吞后 ask 决策静默丢失、工具照跑（fail-open）。
            # 归一函数是全函数、任何输入都不抛，理由见 `tool_args_of`。
            tool_args = tool_args_of(
                getattr(tool_call, "arguments", None)
                if getattr(tool_call, "arguments", None) is not None
                else getattr(tool_call, "args", None)
            )

        if isinstance(decision, InterruptResult):
            request = decision.request
            request.metadata["_interrupt_kind"] = _INTERRUPT_KIND_TOOL_PERMISSION_ASK
            request.metadata["guardrail_ask"] = build_guardrail_ask(tool_args, matched_rule)
            request.message = f"工具 {tool_name} 请求确认"

        # **取消的强制结束**（§4.5.8）：恢复输入带取消标记、父类完成拒绝之后，
        # 请框架在下一次调模型前停下；结果类型必须是 `answer`（写 `canceled` 会被结果归一映射成
        # 失败、这一轮以错误帧收尾，取消接力落空）。随后编排层补发的取消帧把 Task 迁到取消终态。
        # 沿革见台账 NAR-0233。
        cancelled_by_user = (
            user_input is not None
            and isinstance(decision, RejectResult)
            and _cancel_requested(user_input)
        )
        if cancelled_by_user and callable(getattr(ctx, "request_force_finish", None)):
            ctx.request_force_finish(dict(_CANCELLED_FORCE_FINISH_RESULT))

        kind = _decision_kind(decision, matched_rule)
        # 白名单短路拒绝的命中串固定为 `allowed_tools`（§2.3.1 第 67-68 行：白名单拒绝为
        # `allowed_tools`，无则空串）。这条路径不经引擎，`captured.matched_rule` 是空的，
        # 不在这里补就只有一条「拒绝但说不清哪条理由拒的」审计。
        short_circuit = kind is GuardrailDecisionKind.SHORT_CIRCUIT_DENY
        audit_rule = _WHITELIST_MATCHED_RULE if short_circuit else matched_rule
        origin = "evaluation"
        # **确认终局的审计**（§4.5.9，C22）：恢复分支（`user_input` 非空）的放行与拒绝是用户确认的
        # 终局。父类在恢复分支不跑引擎，捕获结果为空，命中串要再评估一次才取得回来；与请求确认
        # 那条记录用同一个工具调用标识关联，每个终局恰一条。
        if user_input is not None and kind in _CONFIRMATION_TERMINAL_KINDS:
            origin = _ORIGIN_CONFIRMATION
            audit_rule = self._confirmation_matched_rule(tool_name, tool_args)
        self._emit_audit(
            kind=kind,
            tool_name=tool_name,
            tool_call_id=tool_call_id,
            matched_rule=audit_rule,
            origin=origin,
        )
        return decision
