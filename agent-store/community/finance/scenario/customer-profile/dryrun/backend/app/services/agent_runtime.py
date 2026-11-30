"""Agent 运行时端口：真实 OpenJiuwen Agent Core 主链。

- 薄 `AgentRuntimePort` 隔离 SDK；领域层不 import SDK 单例。
- 有模型配置 → `DeepAgentRuntime`（SDK DeepAgent：主 agent 经 task_tool 委派领域 subagent）。
- SDK DeepAgent 构造失败 → `OpenJiuwenRuntime` 回退（单 ReActAgent 仍为真实 SDK 主链）。
- 无模型配置 → `DeterministicRuntime`（规则降级，明确标注，不冒充真实模型）。
"""

from __future__ import annotations

import asyncio
import uuid
from collections.abc import AsyncIterator, Callable
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Protocol

from app.config import PROJECT_ROOT, get_settings
from app.services import run_control
from app.services.skills import active_skill_names_for, active_skill_roots

try:  # pragma: no cover
    from openjiuwen.core.foundation.tool import LocalFunction, ToolCard
    from openjiuwen.core.runner.runner import Runner
    from openjiuwen.core.single_agent import ReActAgent, ReActAgentConfig
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard

    _CORE_AVAILABLE = True
except Exception:  # pragma: no cover
    _CORE_AVAILABLE = False

try:  # pragma: no cover
    # DeepAgent（harness 层）独立探测：低版本 SDK 无 harness 时仅回退单 ReActAgent
    from openjiuwen.core.foundation.llm.model import Model
    from openjiuwen.core.foundation.llm.schema.config import (
        ModelClientConfig,
        ModelRequestConfig,
    )
    from openjiuwen.harness.factory import create_deep_agent
    from openjiuwen.harness.rails import SkillUseRail
    from openjiuwen.harness.schema.config import SubAgentConfig
    from openjiuwen.harness.workspace.workspace import Workspace

    _DEEPAGENT_AVAILABLE = True
except Exception:  # pragma: no cover
    _DEEPAGENT_AVAILABLE = False


@dataclass
class ToolSpec:
    name: str
    description: str
    parameters: dict
    func: Callable[..., Any]
    read_only: bool = True


@dataclass
class RunEventData:
    type: str
    data: dict


class AgentRuntimePort(Protocol):
    mode: str

    def available(self) -> bool:
        ...

    def run(self, *, query: str, tools: list[ToolSpec], context: dict) -> dict:
        ...

    def stream(self, *, query: str, tools: list[ToolSpec], context: dict) -> AsyncIterator[RunEventData]:
        ...


class DeterministicRuntime:
    """规则降级运行时：不调用外部模型，按关键词选择只读工具。明确标注模式。"""

    mode = "rule_fallback"

    @staticmethod
    def available() -> bool:
        return True

    @staticmethod
    def _pick_tools(query: str, tools: list[ToolSpec]) -> list[ToolSpec]:
        picked: list[ToolSpec] = []
        wants_state = any(k in query for k in ("状态", "画像", "需求", "意图", "state"))
        wants_actions = any(k in query for k in ("行动", "任务", "action"))
        for tool in tools:
            if tool.name == "get_customer_states" and wants_state:
                picked.append(tool)
            elif tool.name == "list_customer_actions" and wants_actions:
                picked.append(tool)
        if not picked:
            picked = [t for t in tools if t.name == "get_customer_states"][:1]
        return picked

    @staticmethod
    def _call_tool(tool: ToolSpec, context: dict) -> Any:
        """按工具 schema 声明的参数调用：context 只透传工具声明的键，不注入多余上下文。"""
        declared = set(tool.parameters.get("properties", {}))
        kwargs = {k: v for k, v in context.items() if k in declared}
        return tool.func(**kwargs)

    def run(self, *, query: str, tools: list[ToolSpec], context: dict) -> dict:
        picked = self._pick_tools(query, tools)
        results = []
        for tool in picked:
            if not tool.read_only:
                continue
            results.append({"tool": tool.name, "result": self._call_tool(tool, context)})
        return {
            "mode": self.mode,
            "answer": "（规则降级）以下为按当前受控状态与权限返回的事实：",
            "tool_results": results,
            "fact_vs_inference": {"facts": [r["tool"] for r in results], "inferences": [], "unknowns": []},
            "disclaimer": "未使用外部模型：未配置外部模型，本回答由确定性规则生成，不是模型输出。",
        }

    async def stream(self, *, query: str, tools: list[ToolSpec], context: dict) -> AsyncIterator[RunEventData]:
        yield RunEventData("run_started", {"mode": self.mode})
        picked = self._pick_tools(query, tools)
        for tool in picked:
            if not tool.read_only:
                continue
            yield RunEventData("tool_call", {"tool": tool.name})
            yield RunEventData("tool_result", {"tool": tool.name, "result": self._call_tool(tool, context)})
        text = "（规则降级）已按当前受控状态返回事实，未使用外部模型。"
        for chunk in _chunks(text):
            yield RunEventData("text_delta", {"text": chunk})
        yield RunEventData("run_finished", {"mode": self.mode})


class OpenJiuwenRuntime:
    """真实 OpenJiuwen Agent Core 主链。构造 SDK ReActAgent 并注册工具。"""

    mode = "openjiuwen_react"

    def __init__(self) -> None:
        settings = get_settings()
        self._settings = settings
        self._agent = None
        self._last_error = ""

    def available(self) -> bool:
        # 配置完整性显式校验——仅有 key 而无 base_url 是无效组合
        # （SDK 构造即 ValidationError），不冒充"已配置真实模型"。
        return _CORE_AVAILABLE and bool(self._settings.llm_api_key) and not self._settings.llm_config_problem()

    def build_agent(self, tools: list[ToolSpec], *, tool_trace: list[dict] | None = None):
        """构造真实 SDK 对象（供 RUN-01 取证）。

        tool_trace（H-TOOL-TRACE）：传入共享列表时，每个注册工具在真实执行时
        追加一条 {tool, arguments, result}——轨迹来自 SDK 工具执行包装本身，
        不再事后编造。同一 run 的 run/stream 共用该列表。
        """
        if not _CORE_AVAILABLE:
            raise RuntimeError("openjiuwen not installed")
        config = ReActAgentConfig(max_iterations=5)
        # SDK 契约：模型客户端必须经 configure_model_client() 设置，
        # 仅靠构造参数 model_name/model_provider 不会生成 model_client_config。
        config.configure_model_client(
            provider=self._settings.llm_client_provider,
            api_key=self._settings.llm_api_key,
            api_base=self._settings.llm_base_url or "",
            model_name=self._settings.llm_model,
        )
        # 后端为同步端点 + asyncio.run：进程级共享 httpx 客户端绑定首个事件循环，
        # 跨 loop 复用会间歇性 FrameworkError，回退为每请求客户端。
        if config.model_client_config is not None:
            config.model_client_config.use_shared_llm_http_client = False
        card = AgentCard(
            id="cdp-profile-agent",
            name="客户画像智能体",
            description="基于受控状态与权限回答客户相关问题",
            input_params={"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]},
        )
        agent = ReActAgent(card)
        agent.configure(config)
        for tool in tools:
            # SDK 注册契约是
            # ability_manager.add_ability(card, resource)——仅 add(LocalFunction)
            # 不会被识别为可调用能力（目录为空）；参数 schema 字段是 input_params
            # 而非 parameters（SDK-TOOL-PARAMETER-SCHEMA）。
            card_tool = ToolCard(
                name=tool.name,
                description=tool.description,
                input_params=tool.parameters,
            )
            agent.ability_manager.add_ability(card_tool, LocalFunction(card_tool, _wrap_tool_trace(tool, tool_trace)))
        self._agent = agent
        return agent

    def run(self, *, query: str, tools: list[ToolSpec], context: dict) -> dict:
        context = _with_deadline(context)
        # 每 run 重建 agent：SDK Model 绑定事件循环，跨 asyncio.run 复用会触发
        # FrameworkError（loop-bound httpx client/checkpoint 失效）。
        # 构造也在 try 内——构造失败返回语义化 error（含 config 前缀），
        # 由 API 层持久化 failed AIRun，不再沿同步入口裸抛 500。
        tool_trace: list[dict] = []
        try:
            agent = self.build_agent(tools, tool_trace=tool_trace)
        except Exception as exc:  # 构造失败：本地配置/SDK 问题，非 provider 故障
            self._last_error = type(exc).__name__
            return {
                "mode": self.mode,
                "answer": "",
                "error": f"agent_error:config:build:{self._last_error}",
                "tool_results": tool_trace,
            }
        try:
            # Runner 契约：inputs 必须是 dict；conversation_id 每 run 唯一，
            # 避免 SDK inmemory checkpoint 跨 run 累积对话历史（记忆由 agent-memory 负责）。
            conv_id = f"cdp-{context.get('customer_id', 'default')}-{uuid.uuid4().hex[:8]}"
            result = _run_coro_isolated(
                _run_agent_with_deadline(agent, _build_sdk_inputs(query, context, conv_id), context)
            )
            if isinstance(result, dict):
                answer = str(result.get("output", ""))
                result_type = str(result.get("result_type", ""))
            else:
                answer, result_type = str(result), ""
            return {"mode": self.mode, "answer": answer, "tool_results": tool_trace, "result_type": result_type}
        except asyncio.CancelledError:
            # 同步运行的取消入口投递到运行线程——终态由调用方落库，
            # 不把取消伪装成 provider 故障。
            return {"mode": self.mode, "answer": "", "error": RUN_ERROR_CANCELLED, "tool_results": tool_trace}
        except TimeoutError:
            return {"mode": self.mode, "answer": "", "error": RUN_ERROR_DEADLINE, "tool_results": tool_trace}
        except Exception as exc:  # 不泄密
            self._last_error = type(exc).__name__
            return {
                "mode": self.mode,
                "answer": "",
                "error": f"agent_error:{self._last_error}",
                "tool_results": tool_trace,
            }

    async def stream(self, *, query: str, tools: list[ToolSpec], context: dict) -> AsyncIterator[RunEventData]:
        context = _with_deadline(context)
        tool_trace: list[dict] = []
        yield RunEventData("run_started", {"mode": self.mode})
        try:
            agent = self.build_agent(tools, tool_trace=tool_trace)
        except Exception as exc:  # 构造失败也发安全错误事件（不裸断流）
            self._last_error = type(exc).__name__
            yield RunEventData("error", {"message": f"agent_error:config:build:{self._last_error}"})
            return
        try:
            conv_id = f"cdp-{context.get('customer_id', 'default')}-{uuid.uuid4().hex[:8]}"
            async for chunk in _stream_agent_with_deadline(agent, _build_sdk_inputs(query, context, conv_id), context):
                text = _extract_stream_text(chunk)
                if text:
                    yield RunEventData("text_delta", {"text": text})
        except TimeoutError:
            yield RunEventData("error", {"message": RUN_ERROR_DEADLINE})
            return
        # 取消是正常终态（调用方记 cancelled），不在此转成错误文本
        except Exception as exc:
            self._last_error = type(exc).__name__
            yield RunEventData("error", {"message": f"agent_error:{self._last_error}"})
            return
        # 流结束：发送真实工具轨迹（H-TOOL-TRACE），轨迹由工具执行包装记录
        for entry in tool_trace:
            yield RunEventData("tool_call", {"tool": entry["tool"], "arguments": entry.get("arguments")})
            yield RunEventData("tool_result", {"tool": entry["tool"], "result": entry.get("result")})
        yield RunEventData("run_finished", {"mode": self.mode, "tool_calls": [t["tool"] for t in tool_trace]})


RUN_ERROR_DEADLINE = "agent_error:deadline"
RUN_ERROR_CANCELLED = "agent_error:cancelled"


def _configured_deadline() -> float:
    """整次运行时限（秒）。配置非法时退回 120 秒，不因配置错误放弃时限。"""
    try:
        return max(1.0, float(get_settings().agent_run_deadline_seconds))
    except Exception:
        return 120.0


def _with_deadline(context: dict) -> dict:
    """为整次运行盖一次时限戳：DeepAgent 构造失败回退单 ReActAgent 时共用同一预算。"""
    if context.get("_deadline_at"):
        return context
    # monotonic 不依赖事件循环：同步入口在 asyncio.run 之外的线程计算也安全
    from time import monotonic

    stamped = dict(context)
    stamped["_deadline_at"] = monotonic() + _configured_deadline()
    return stamped


def _configured_cancel_grace() -> float:
    """取消/超时后的清理宽限（秒）。配置非法时退回 5 秒，不因配置错误放弃回收预算。"""
    try:
        return max(0.0, float(get_settings().agent_run_cancel_grace_seconds))
    except Exception:
        return 5.0


def _deadline_left(context: dict) -> float:
    """距整次预算到点的剩余秒数（可 ≤ 0 表示已过期）。"""
    from time import monotonic

    deadline_at = context.get("_deadline_at")
    if isinstance(deadline_at, (int, float)):
        return float(deadline_at) - monotonic()
    return _configured_deadline()


def _remaining_seconds(context: dict) -> float:
    return max(0.1, _deadline_left(context))


def _consume_task_result(task: asyncio.Future[Any]) -> None:
    """消费被放弃任务的异常，避免 "exception was never retrieved" 噪音。"""
    if task.cancelled():
        return
    try:
        task.exception()
    except Exception:  # noqa: BLE001 - 仅消费，不再抛出
        return


async def _bounded_settle(task: asyncio.Future[Any], grace: float) -> None:
    """在宽限内等待被取消任务收尾；超宽限即放弃，绝不无限等待清理。

    `asyncio.wait_for` 会等待被取消任务真正结束（Python 官方语义），
    吞取消/慢清理会把超时拖长甚至把过期运行变回 success。这里改为有界等待：
    宽限到点仍有未完成清理时只注销引用并消费异常，调用方按终态返回。
    """
    if task.done():
        _consume_task_result(task)
        return
    try:
        await asyncio.wait({task}, timeout=grace)
    except asyncio.CancelledError:
        # 调用方再次被取消：不再等待清理，交回上层终态
        pass
    if task.done():
        _consume_task_result(task)
    else:
        task.cancel()
        task.add_done_callback(_consume_task_result)


async def _run_agent_with_deadline(agent: Any, inputs: dict, context: dict) -> Any:
    """整次 run 时限 + 取消登记。

    - 时限覆盖整次 run（含 SDK 内部 10×8 轮次），不是每个子调用重新计时；
    - 取消入口经 `run_control` 把取消投递到本事件循环的当前 Task；
    - **过期即终态**：到点先取消 SDK 任务，只在 `agent_run_cancel_grace_seconds`
      内等待清理；吞取消/慢清理返回的"迟到成功"一律丢弃，按 TimeoutError 结束；
    - 无论成功/超时/取消/异常都注销登记，不留僵尸运行。
    """
    run_id = str(context.get("run_id") or "")
    task = asyncio.current_task()
    loop = asyncio.get_running_loop()

    def _cancel() -> None:
        if task is not None:
            loop.call_soon_threadsafe(task.cancel)

    if run_id and task is not None:
        run_control.register(run_id, _cancel)
    grace = _configured_cancel_grace()
    inner = asyncio.ensure_future(Runner.run_agent(agent, inputs))
    try:
        done, _pending = await asyncio.wait({inner}, timeout=_remaining_seconds(context))
    except asyncio.CancelledError:
        # 取消是终态：不把取消后的迟到结果改成 success
        inner.cancel()
        await _bounded_settle(inner, grace)
        raise
    finally:
        if run_id:
            run_control.unregister(run_id)
    if not done:
        inner.cancel()
        await _bounded_settle(inner, grace)
        raise TimeoutError("agent run deadline exceeded")
    exc = inner.exception()
    if exc is not None:
        raise exc
    return inner.result()


async def _stream_agent_with_deadline(agent: Any, inputs: dict, context: dict) -> AsyncIterator[Any]:
    """流式出口的整次时限与取消登记（语义同 `_run_agent_with_deadline`）。

    增量由独立 pump 任务产出，消费侧按剩余预算等待；到点或取消时
    只在宽限内回收 pump，慢清理/吞取消不会拖住响应，也不再有无界 `aclose`。
    """
    run_id = str(context.get("run_id") or "")
    task = asyncio.current_task()
    loop = asyncio.get_running_loop()

    def _cancel() -> None:
        if task is not None:
            loop.call_soon_threadsafe(task.cancel)

    if run_id and task is not None:
        run_control.register(run_id, _cancel)
    grace = _configured_cancel_grace()
    queue: asyncio.Queue[tuple[str, Any]] = asyncio.Queue()

    async def _pump() -> None:
        try:
            async for chunk in Runner.run_agent_streaming(agent, inputs):
                queue.put_nowait(("chunk", chunk))
            queue.put_nowait(("done", None))
        except Exception as exc:  # noqa: BLE001 - 交给消费侧按原语义抛出
            queue.put_nowait(("error", exc))

    pump = asyncio.ensure_future(_pump())
    try:
        while True:
            left = _deadline_left(context)
            if left <= 0:
                pump.cancel()
                await _bounded_settle(pump, grace)
                raise TimeoutError("agent run deadline exceeded")
            try:
                kind, value = await asyncio.wait_for(queue.get(), timeout=left)
            except TimeoutError:
                pump.cancel()
                await _bounded_settle(pump, grace)
                raise
            if kind == "chunk":
                yield value
            elif kind == "error":
                raise value
            else:
                return
    except asyncio.CancelledError:
        pump.cancel()
        await _bounded_settle(pump, grace)
        raise
    finally:
        if not pump.done():
            pump.cancel()
        await _bounded_settle(pump, grace)
        if run_id:
            run_control.unregister(run_id)


def _run_coro_isolated(coro: Any) -> Any:
    """在独立事件循环运行同步入口协程，且**不等待**被放弃的遗留任务。

    `asyncio.run` 在退出时会 cancel 并 gather 所有剩余任务；若 SDK
    吞取消或清理很慢，请求线程会被再次拖住（评审指出的"退出时无限等待子任务"）。
    这里显式新建/关闭循环，取消遗留任务后只给一个调度 tick，不等待其清理。
    """
    loop = asyncio.new_event_loop()
    try:
        asyncio.set_event_loop(loop)
        return loop.run_until_complete(coro)
    finally:
        try:
            pending = asyncio.all_tasks(loop)
        except Exception:  # pragma: no cover - 循环状态异常时不阻断关闭
            pending = set()
        for lingering in pending:
            lingering.cancel()
            # 放弃引用：不 gather，避免吞取消任务把请求线程拖到清理结束
            lingering.add_done_callback(_consume_task_result)
        try:
            loop.run_until_complete(asyncio.sleep(0))
        except Exception:  # pragma: no cover - 遗留任务异常不影响终态
            pass
        asyncio.set_event_loop(None)
        loop.close()


def _agent_workspace() -> Path:
    """DeepAgent 运行工作区（隔离在 `var/agent_workspace`，不进仓库根）。

    SDK 在 `workspace` 根缺少 `.workspace` 标记时会**逐次重建**整棵工作区骨架
    （`memory/`、`coding_memory/`、`todo/`、`messages/` … 并逐个写
    `.workspace` 标记）。曾把 workspace 设为项目根：每次 run 都往仓库根写骨架，
    且并发写同一标记文件触发 filelock 争用（实测单次 write_file 阻塞 217s 后
    报 `Cannot close an active file lock`），真实问答被拖到 5 分钟以上超时。
    这里改为：固定隔离目录 + 预先放好根标记，使 SDK 的 `init_workspace`
    直接短路返回，既不污染仓库也不产生每次运行的重复写。
    """
    root = Path(PROJECT_ROOT) / "var" / "agent_workspace"
    root.mkdir(parents=True, exist_ok=True)
    marker = root / ".workspace"
    if not marker.exists():
        marker.write_text("", encoding="utf-8")
    return root


def build_runtime() -> AgentRuntimePort:
    # DeepAgent（主+子）为首选；SDK harness 缺失/构造失败
    # 回退单 ReActAgent（仍是真实 SDK 主链）；无模型配置走规则降级。
    # 配置无效组合（有 key 无 base_url）不进入真实模型链——
    # available() 已含 llm_config_problem 校验，两 Runtime 均不可用时
    # 规则降级并明确标注，不冒充真实模型、不向 SDK 默认目的地外发。
    deep = DeepAgentRuntime()
    if deep.available():
        return deep
    runtime = OpenJiuwenRuntime()
    if runtime.available():
        return runtime
    return DeterministicRuntime()


# 领域 subagent 定义（最小集）：
# 主 agent 不持有业务工具，按问题域经 task_tool 委派领域专家；
# 工具闭包仍是服务层同一批函数，check_customer_access 逐次校验不放宽。
#
# 主/子 agent 汇总回答共用同一解释合同——
# 历史版本被过滤不是数据缺失；服务端固定视图不代表视图未生效；
# 核验维度看 verification 字段；没查到的字段只能说未查询。
# （R15-SEMANTIC-DECISIONS-UNQUERIED + 历史计数语义）：
# 1) decisions 列表仅含历史视图加载——默认查询不加载 Decision，
#    空列表只能说明"本次未查询"，不得说"本客户无状态变更裁决记录"；
# 2) coverage.historical_filtered>0 时，非当前版本"存在性"已知（数量
#    已给出），未知的只是其具体内容——不得把已知计数再说成"是否存在
#    未查询"；3) 不承诺当前工作台未接入的委派/取证能力。

# 8) 任务状态码是确定的业务事实——converted 应解释为"系统记录该任务
#    已转化（终态）"，pending 为"待处理"，contacted 为"已触达"；
#    不得把确定状态码说成"无法确认完成"。
# 9) 转化边界——converted 只证明任务在系统内被记录为已转化，不单独
#    证明真实购买了某产品、具体金额、或已获得营销同意；购买金额等
#    未查询字段仍按未查询处理，不得编造。
# 10) 正式/演练区分看行动的 drill 字段（is_drill），结果与依据看
#    Outcome（get_action_details 可回看），不凭空推断。

# 旧第 3/5/6 条是无条件表述，与新含历史/证据读取分支冲突（同一批
# 历史已返回仍被说成"内容未知"、get_evidence_texts 已返回仍被说成
# "调阅未接入"）——按本次实际返回的 coverage/note 条件化表述，
# 同时新增第 11/12 条（合成来源与正式流程两维度、不补造流程叙事）。
# 教训：语义合同跨消费者更新必须同步所有条件分支，不能只追加禁令。
# 模型把 is_current_effective
# =false 的旧版本一律说成"已过期（自然到期）"——实际多为被后续版本
# 撤回取代（REVOKED），旧版本自身窗口可能仍未到期。新增第 13 条：
# 非当前的语义判定必须看 status 枚举（REVOKED=被明确撤回取代 /
# EXPIRED=窗口自然结束 / CORRECTED=被纠错修正），不得仅凭
# is_current_effective=false 推断自然到期。
_SEMANTIC_CONTRACT = (
    "数据解释合同（必须遵守）："
    "1) 工具返回 coverage 中 state_rows 与 returned 的差额是历史版本过滤"
    "（同键非权威版本或已终止/到期），不是数据缺失、覆盖不全或授权裁剪；"
    "授权裁剪只会体现为 pruned 字段列表。"
    "2) 你的视图由服务端按身份自动绑定（工具不接受 view 参数是安全边界），"
    "工具正常返回即代表视图已生效；不得声称“视图未生效/非指定视图”。"
    "3) 某条状态是否核验看其 verification 字段；decisions 是否已加载看"
    "本次查询模式：include_history=false（默认）不加载 Decision，此时"
    "decisions 为空只说明**本次查询未加载决策记录**，不得推出“本客户无"
    "状态变更裁决记录”；include_history=true 时 decisions 已随本次查询"
    "加载，此时 decisions 为空说明本客户确实没有裁决记录，不得反过来"
    "再说“未加载”。"
    "4) 未查询的内容只能回答“未查询/本次未返回”，不得推论“不存在”；"
    "更不得把本次未查询/未见依据扩大为“系统也未记录”——系统未记录是"
    "对全系统存储的断言，需要遍历性证据，单次查询覆盖不了。"
    "5) 历史版本的解释按本次实际返回区分：默认视图（include_history="
    "false）下 coverage.historical_filtered 是本次未加载的历史版本数，"
    "数量已知、内容本次未返回；含历史视图（include_history=true）下"
    "全部版本已随本次返回（historical_returned 条已返回、"
    "historical_filtered=0），已返回的历史行内容可直接引用——"
    "不得把已返回的历史版本再计入“被过滤/只知数量”，也不得说其内容未知。"
    "6) 能力说明以当前实际工具目录为准：get_customer_states（含"
    "include_history 历史与裁决）、get_evidence_texts（证据原文引文）、"
    "list_customer_actions、get_action_details（正式/演练、Outcome、"
    "迁移历史）均已接入，可按需调用。未接入的操作（如整场录音原文、"
    "人工核验流程记录、进一步委派核验）应说明“当前工作台未提供该材料”，"
    "不得笼统否认已接入的引文读取能力。"
    "7) 不要建议用户修复以上正常行为（历史过滤/视图绑定）。"
    "8) 行动任务状态码是确定的业务事实：status=converted 应如实说明"
    "“系统记录该任务已转化（终态）”；pending 为“待处理”；contacted 为"
    "“已触达”。读到了 converted 就必须解释为已转化，不得说“无法确认"
    "该任务是否完成”或对 converted 做“已完成/已达成”以外的语义改写。"
    "9) 转化边界（与第 8 条同时使用）：converted 只说明任务在系统内被"
    "记录为已转化，不单独证明客户真实购买了某产品、具体金额、或已获得"
    "营销同意；具体购买信息以 Outcome 记录与证据为准（可用 get_action_details"
    "回看），未查询到的金额/产品仍只能说明未查询，不得编造。"
    "10) 行动是否为演练看 drill 字段（true=演练，false=正式）；结果与"
    "依据看 outcomes（含 outcome_type/manual/evidence）与 history 迁移链，"
    "不凭空推断正式性或结果。"
    "11) 数据来源与流程类型是两个独立维度：outcomes.evidence.source 标注"
    "synthetic/demo 等说明该结果证据是合成/演示数据（不代表真实客户交易），"
    "is_drill=false 说明该任务走正式流程——两者可以并存（演示包演示正式"
    "流程），分别说明即可，不得称二者矛盾，也不得凭标题含“演示”推翻"
    "is_drill 字段，更不得把合成样本说成真实成交。"
    "12) 只基于工具返回的关联字段回答流程衔接：工具未返回两任务/状态的"
    "互链（如 basis 互指、supersedes/prev_state 关联）时，不得把时间相邻"
    "补造成“已确认并转入下一环节”的流程叙事；可作为“无业务关联的相邻"
    "事件”如实并列。"
    "13) 非当前状态（is_current_effective=false）的解释必须看 status 枚举"
    "值，不得仅凭“非当前”推断为自然到期，且要分清两个身份：撤回链里"
    "status=revoked 的行**本身记录一次明确撤回**（valid_from=撤回时点、"
    "valid_to 常为空，自撤回时点起无限期遮蔽该键），它不是“被另一条"
    "撤回版本取代的旧版本”；被它遮蔽的更早版本（常见为旧 status=active"
    "行）才是“因该撤回结果不再作为当前有效消费”的旧版本——即使旧版本"
    "自身有效期窗口可能尚未结束，也不是自然到期。status=expired 才说明"
    "有效期窗口自然结束；status=corrected 说明该版本被纠错修正替代。"
    "时间判断以已返回的确定性窗口字段为准：返回了 valid_from/valid_to"
    "或 display_from/display_to（权威北京时间显示）时，窗口起止关系是"
    "确定事实，应如实据此说明（例如窗口终止时间晚于当前时点即可说"
    "“尚未到期”），不得弃权说“无法判断是否到期”；未返回窗口字段时"
    "不得替用户推断“已到期/未到期”。呈现时间优先引用带时区的"
    "display_from/display_to 权威显示，不要另行抄录无时区原始时间再"
    "自行推算。模型不自行计算 TTL 或日期差，只消费已返回的确定性"
    "结论。"
    "14) 组合任务完整性：用户一次请求含多个分项（如分别列"
    "多来源/多维度/多阶段的计数或解释）时，必须先完成全部请求分项"
    "的查询再组织答案，不得只执行其中一个分项就作答，也不得把未执行"
    "的分项说成已完成。“未执行、执行结果为空、执行失败、能力不支持”"
    "四种情形必须分开表述：执行结果为空如实报 0/空集；能力不支持的"
    "断言只能依据工具实际返回的明确拒绝或工具合同（工具目录/参数"
    "schema），不得以本次响应缺少某个字段、或一次调用未返回某分档"
    "数据为由声称工具不支持；需要分档统计时先看返回体是否已携带"
    "分档结构（如漏斗 by_origin），未携带再按参数分别调用，两者都"
    "没做不得回答不支持。"
    "15) 身份指代解析：用户说“我/本人/我负责/我名下/我的"
    "客户”指当前登录用户自己的客户范围——圈选 owner 参数直接传 "
    "self/me/本人/我 等指代值即可，服务端会按当前登录身份解析为该"
    "用户负责的客户经理范围（返回 plan.owner_ref=principal:<id> 表示"
    "已解析），不需要也不知道内部账号名，不得向用户索要账号。lead "
    "说“团队/我们”即其 owner_scope 范围内全部；admin 的“全部”是全部"
    "可见客户（admin 传 self/me 指代会被服务端澄清拒绝，应改用明确"
    "归属名或去掉指代——这是正常澄清不是失败）。不得把指代当未知"
    "字面量反复重试后放弃或回答“无法对齐”；也不得把指代猜成具体"
    "账号名（self/me/本人/我 之外不要自行猜测归属账号）。"
    "16) 统计数字不得自行重算：调用漏斗工具后，凡返回体带"
    "`authoritative_markdown`，该表就是唯一数字口径——逐格引用，不得"
    "把 all 档数字抄进 real/synthetic/unknown，不得把三档相加当总数，"
    "不得把反馈说成转化；模型只在表后作解释，解释中的数字必须与表一致。"
)

_SUBAGENTS: list[dict[str, str | tuple[str, ...]]] = [
    {
        "name": "insight_expert",
        "description": "客户洞察专家：读取客户三层标签、状态、意图与行为事件等画像事实（含历史版本与证据原文）",
        "tools": ("get_customer_states", "get_evidence_texts"),
        "system_prompt": (
            "你是客户画像系统的客户洞察专家。用你的工具读取客户受控状态与画像事实，"
            "基于工具返回的真实数据回答；不要编造客户数据。" + _SEMANTIC_CONTRACT
        ),
    },
    {
        "name": "action_expert",
        "description": "行动专家：读取客户行动任务、正式/演练、Outcome 结果与迁移历史等行动事实",
        "tools": ("list_customer_actions", "get_action_details", "get_action_assist", "get_action_funnel_by_type"),
        "system_prompt": (
            "你是客户画像系统的行动专家。用你的工具读取客户行动任务与回放记录，"
            "基于工具返回的真实数据回答；不要编造任务与记录。" + _SEMANTIC_CONTRACT
        ),
    },
    {
        # 圈选/漏斗/转介包专家（与 GUI 同一服务出口）
        "name": "prospect_expert",
        "description": "圈选专家：受控圈选当前权限范围内客户名单（意图/行为/城市/分层/AUM）、分类型转化漏斗与转介包状态",
        "tools": ("run_prospect_query", "get_action_funnel_by_type", "list_referral_packs"),
        "system_prompt": (
            "你是客户画像系统的圈选专家。用工具按受控 QueryPlan 圈选客户名单、"
            "统计分类型漏斗与转介包状态；基于工具返回的真实数据回答，"
            "不要编造客户名单与统计数字；字段/运算符白名单外请求应转述服务端"
            "拒绝原因并请用户改用合法条件。"
            # 权威业务字典——
            # 分层筛选必须直接使用官方中文业务值，不得自行翻译成英文编码
            # （gold/platinum 等会导致值域错配漏客；服务端会映射常见英文
            # 别名并拒绝未知值，但模型应首选官方值）。
            "业务分层（tier）官方值固定为：普通、金卡、白金、私行、小微"
            "（版本 tier-dict-1）。用户说'金卡''白金'等中文分层时，filters "
            "的 value 必须原样使用这些中文值，禁止翻译成 gold/platinum 等"
            "英文编码。服务端返回的 tier_dictionary 携带合法值域，值域外"
            "请求会被拒绝——收到拒绝时应改用官方中文值重试，不得回答"
            "'无符合条件客户'。"
            # 身份指代——"我/
            # 本人/我负责"传 owner=self/me 即可，服务端按当前登录身份解析；
            # 不猜账号名、不回答"无法对齐"。
            "用户说'我/本人/我负责的客户'时，owner 过滤直接传 self/me/"
            "本人/我 等指代值，服务端会解析为当前登录用户负责的范围"
            "（plan.owner_ref=principal:<id> 表示已解析）；不要向用户索要"
            "账号名，也不要把指代猜成具体账号后查成 0 人再放弃。" + _SEMANTIC_CONTRACT
        ),
    },
]


class DeepAgentRuntime:
    """SDK DeepAgent 主+子运行时。

    主 agent 持模型与 task_tool（SubagentRail 自动注册），按问题域委派
    领域 subagent；subagent 持有领域工具并复用主 agent 相同的 principal
    工具闭包——授权门卫（check_customer_access）在工具内逐次校验，不因
    委派放宽。工具轨迹经 `_wrap_tool_trace` 包装保持（H-TOOL-TRACE）。
    """

    mode = "openjiuwen_deepagent"

    def __init__(self) -> None:
        settings = get_settings()
        self._settings = settings
        self._last_error = ""

    def available(self) -> bool:
        # 与 OpenJiuwenRuntime 同口径——配置无效组合不进入真实模型链
        return (
            _DEEPAGENT_AVAILABLE
            and _CORE_AVAILABLE
            and bool(self._settings.llm_api_key)
            and not self._settings.llm_config_problem()
        )

    def _build_model(self) -> Any:
        """构造 SDK Model（跨 loop 安全：每请求独立客户端，不共享 httpx）。"""
        client_config = ModelClientConfig(
            client_provider=self._settings.llm_client_provider,
            api_key=self._settings.llm_api_key,
            api_base=self._settings.llm_base_url or "",
        )
        client_config.use_shared_llm_http_client = False
        return Model(client_config, ModelRequestConfig(model=self._settings.llm_model))

    def build_agent(self, tools: list[ToolSpec], *, tool_trace: list[dict] | None = None) -> Any:
        """构造真实 SDK DeepAgent：主 agent + 领域 subagent（供合同测试取证）。"""
        if not self.available():
            raise RuntimeError("openjiuwen harness unavailable or llm not configured")

        by_name = {t.name: t for t in tools}
        # 主 agent 与各领域 subagent 共用同一隔离工作区（subagent 不继承父
        # workspace；不显式传就会各自以 cwd 为根重建骨架写回仓库根）。
        workspace_obj = Workspace(root_path=str(_agent_workspace()), language="cn")
        skill_roots = [str(path) for path in active_skill_roots()]
        subagent_specs: list[Any] = []
        for spec in _SUBAGENTS:
            spec_tools = [by_name[n] for n in spec["tools"] if n in by_name]
            if not spec_tools:
                continue  # 本 run 未提供该域工具（调用方按目的过滤过）
            # 技能按需挂载：每个专家只挂与**自己工具目录**有交集的
            # 技能（allowed-tools ∩ spec_tools），不是整套技能库。技能根仍是
            # 技能库目录（SDK 的 skills_dir 是"库根"，单技能目录传进去扫不到），
            # 具体放行名单由 enabled_skills 限定；每个专家一个独立 rail 实例
            # （SDK 无 fork_for_agent，共享实例会互相摘掉对方技能工具）。
            # skill_mode="all" + include_tools=False：专家系统提示只看到自己的
            # 技能目录，正文/参考按需 skill_tool 读取（渐进加载），且不注册
            # read_file/bash。
            own_skill_names = active_skill_names_for([t.name for t in spec_tools])
            own_rails: list[Any] = []
            if skill_roots and own_skill_names:
                own_rails.append(
                    SkillUseRail(
                        skills_dir=skill_roots,
                        skill_mode="all",
                        include_tools=False,
                        enabled_skills=own_skill_names,
                        max_skills=12,
                        max_total_chars=4000,
                    )
                )
            subagent_specs.append(
                SubAgentConfig(
                    agent_card=AgentCard(name=str(spec["name"]), description=str(spec["description"])),
                    system_prompt=str(spec["system_prompt"]),
                    tools=[_bind_tool(t, tool_trace) for t in spec_tools],
                    rails=own_rails or None,
                    max_iterations=8,
                    # subagent 不继承主 agent 的 workspace，未显式给就会各自以
                    # cwd 为根重建骨架 → 又写回仓库根（同 filelock 争用路径）。
                    workspace=workspace_obj,
                    # 技能库在 expert 工作区之外：不放开工作目录限制，
                    # skill_tool 读不到 SKILL.md（SDK 以 OR 合并本项与父级）。
                    restrict_to_work_dir=False,
                )
            )
        if not subagent_specs:
            # 工具域为空时无法构成委派语义，由调用方回退单 ReActAgent 路径
            raise RuntimeError("no domain tools provided for subagents")

        model = self._build_model()
        card = AgentCard(
            id="cdp-profile-deepagent",
            name="客户画像主智能体",
            description="理解客户问题并委派领域专家（客户洞察/行动）的 DeepAgent 主智能体",
            input_params={"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]},
        )
        # 主 agent 不挂技能库：它不持任何业务工具（只经 task_tool 委派），
        # 按需挂载的语义下"自己需要的技能"就是空集。技能知识由持有对应工具
        # 的专家各自挂载并按需加载，主 agent 不得冒充"已加载技能"。
        return create_deep_agent(
            model,
            card=card,
            system_prompt=(
                "你是客户画像系统的主智能体（DeepAgent）。你不直接查询数据库，"
                "也不加载技能库；根据用户问题的领域，经 task_tool 委派给对应的领域专家 "
                "subagent（专家各自持有自己的业务工具与技能库），再基于其返回的事实汇总回答。"
                "回答必须基于 subagent 返回的工具数据，不要编造客户数据；"
                "不要声称自己已加载任何技能或已读取技能正文。" + _SEMANTIC_CONTRACT
            ),
            subagents=subagent_specs,
            # 主 agent 只经 task_tool 委派：不挂业务工具、无 read_file/bash 面。
            # 技能读取由专家的 SkillUseRail 完成（各自 sys_operation），
            # restrict_to_work_dir=False 让可移植技能根（可能在项目外）可读，
            # 暴露面仅限技能目录内相对路径（SkillTool 拒绝对路径与 ..）。
            enable_task_loop=False,
            enable_async_subagent=False,
            enable_subagent_runtime=False,
            add_general_purpose_agent=False,
            workspace=workspace_obj,
            restrict_to_work_dir=False,
            max_iterations=10,
            language="cn",
        )

    def run(self, *, query: str, tools: list[ToolSpec], context: dict) -> dict:
        context = _with_deadline(context)
        tool_trace: list[dict] = []
        try:
            agent = self.build_agent(tools, tool_trace=tool_trace)
        except Exception as exc:  # SDK DeepAgent 构造失败：回退单 ReActAgent 主链
            self._last_error = type(exc).__name__
            fallback = OpenJiuwenRuntime()
            # 回退沿用同一整次预算（不重新起总计时）
            result = fallback.run(query=query, tools=tools, context=context)
            result["mode"] = f"{self.mode}→fallback:{fallback.mode}"
            # 回退成败即本轮成败——回退成功时不
            # 保留构造异常进 error（同步入口按 error 判 failed、计 provider
            # 故障分母，与流式口径相反）；降级原因仅记 degraded_reason 诊断
            # 字段，不参与成败判定。回退也失败时按真实错误保留 error。
            if not result.get("error"):
                result["degraded_reason"] = f"deepagent_build:{self._last_error}"
            return result
        try:
            conv_id = f"cdp-{context.get('customer_id', 'default')}-{uuid.uuid4().hex[:8]}"
            result = _run_coro_isolated(
                _run_agent_with_deadline(agent, _build_sdk_inputs(query, context, conv_id, progressive=True), context)
            )
            if isinstance(result, dict):
                answer = str(result.get("output", ""))
                result_type = str(result.get("result_type", ""))
            else:
                answer, result_type = str(result), ""
            return {"mode": self.mode, "answer": answer, "tool_results": tool_trace, "result_type": result_type}
        except asyncio.CancelledError:
            return {"mode": self.mode, "answer": "", "error": RUN_ERROR_CANCELLED, "tool_results": tool_trace}
        except TimeoutError:
            return {"mode": self.mode, "answer": "", "error": RUN_ERROR_DEADLINE, "tool_results": tool_trace}
        except Exception as exc:  # 不泄密
            self._last_error = type(exc).__name__
            return {
                "mode": self.mode,
                "answer": "",
                "error": f"agent_error:{self._last_error}",
                "tool_results": tool_trace,
            }

    async def stream(self, *, query: str, tools: list[ToolSpec], context: dict) -> AsyncIterator[RunEventData]:
        context = _with_deadline(context)
        tool_trace: list[dict] = []
        try:
            agent = self.build_agent(tools, tool_trace=tool_trace)
        except Exception as exc:  # 构造失败：回退单 ReActAgent 流式主链
            self._last_error = type(exc).__name__
            fallback = OpenJiuwenRuntime()
            async for event in fallback.stream(query=query, tools=tools, context=context):
                if event.type == "run_started":
                    yield RunEventData("run_started", {"mode": f"{self.mode}→fallback:{fallback.mode}"})
                else:
                    yield event
            return
        yield RunEventData("run_started", {"mode": self.mode})
        try:
            conv_id = f"cdp-{context.get('customer_id', 'default')}-{uuid.uuid4().hex[:8]}"
            async for chunk in _stream_agent_with_deadline(
                agent, _build_sdk_inputs(query, context, conv_id, progressive=True), context
            ):
                text = _extract_stream_text(chunk)
                if text:
                    yield RunEventData("text_delta", {"text": text})
        except TimeoutError:
            yield RunEventData("error", {"message": RUN_ERROR_DEADLINE})
            return
        # 取消是正常终态（调用方记 cancelled），不在此转成错误文本
        except Exception as exc:
            self._last_error = type(exc).__name__
            yield RunEventData("error", {"message": f"agent_error:{self._last_error}"})
            return
        # 流结束：发送真实工具轨迹（含 subagent 内工具执行，H-TOOL-TRACE）
        for entry in tool_trace:
            yield RunEventData("tool_call", {"tool": entry["tool"], "arguments": entry.get("arguments")})
            yield RunEventData("tool_result", {"tool": entry["tool"], "result": entry.get("result")})
        yield RunEventData("run_finished", {"mode": self.mode, "tool_calls": [t["tool"] for t in tool_trace]})


def _bind_tool(tool: ToolSpec, tool_trace: list[dict] | None) -> Any:
    """把 ToolSpec 绑定为 SDK 可调用工具（LocalFunction + 轨迹包装）。

    契约保持：add_ability(card, resource) 注册才可被识别为能力；
    返回 Tool 实例（LocalFunction）交给 SubAgentConfig.tools——
    create_subagent 会把实例与卡片一并注册（状态同源）。
    """
    card = ToolCard(name=tool.name, description=tool.description, input_params=tool.parameters)
    return LocalFunction(card, _wrap_tool_trace(tool, tool_trace))


def _wrap_tool_trace(tool: ToolSpec, trace: list[dict] | None) -> Callable[..., Any]:
    """包装工具函数：真实执行即记录轨迹（H-TOOL-TRACE，D-RUNTIME-CONTEXT）。

    SDK invoke 返回值只含 output/result_type，不含工具轨迹；评审关闭条件允许
    “以工具执行包装建立真实轨迹”。trace=None 时返回原函数（向后兼容构造取证）。
    """
    if trace is None:
        return tool.func

    def traced(*args: Any, **kwargs: Any) -> Any:
        # 工具 span——在 api.agent 根 span 内嵌套，
        # local 模式形成 请求→Agent→工具 父子关联；noop 默认零开销。
        from app.services.tracing import get_tracer

        with get_tracer().span("tool.invoke", attrs={"tool_name": tool.name}):
            result = tool.func(*args, **kwargs)
        try:
            trace.append(
                {"tool": tool.name, "arguments": _jsonable(list(args) + [kwargs]), "result": _jsonable(result)}
            )
        except Exception:  # 轨迹记录失败不阻断业务
            trace.append({"tool": tool.name, "arguments": str(kwargs)[:200], "result": "<unserializable>"})
        return result

    return traced


def _jsonable(value: Any) -> Any:
    """尽力把工具入参/出参转成可 JSON 化结构（datetime/模型等转字符串）。"""
    from datetime import date

    if isinstance(value, (str, int, float, bool)) or value is None:
        return value
    if isinstance(value, (datetime, date)):
        return value.isoformat()
    if isinstance(value, dict):
        return {str(k): _jsonable(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_jsonable(v) for v in value]
    # pydantic 等带 model_dump 的对象
    model_dump = getattr(value, "model_dump", None)
    if callable(model_dump):
        try:
            return _jsonable(model_dump(mode="json"))
        except Exception:  # noqa: BLE001 —— json 模式不可用时退回字符串表示，不中断轨迹
            return str(value)[:500]
    return str(value)[:500]


def _build_sdk_inputs(query: str, context: dict, conv_id: str, *, progressive: bool = False) -> dict:
    """组装 SDK Runner 实际输入（D-RUNTIME-CONTEXT 最后一跳）。

    服务层召回的 recall/purpose/skills 不能只停留在元数据标志：它们必须
    进入真实 Runtime 的 SDK 输入（用户消息正文），受控 Runner 边界可见。
    记忆是提示线索，明确告知模型“不替代权威 State，以工具读取为准”。

    `progressive=True`（DeepAgent 主链）：技能只给目录/按需加载提示——正文
    由 OpenJiuwen `SkillUseRail` + `skill_tool` 读取，不预注入 4000 字全文。
    `progressive=False`（单 ReActAgent 回退）：该路径没有 skill_tool，正文随
    输入注入，保持既有约束可见（如实区分两种能力）。
    """
    sections: list[str] = []
    # 解释合同进入每轮真实 Runtime 输入（单 ReActAgent 回退路径
    # 无 system_prompt 注入口，覆盖主链 + 回退两条路径）
    sections.append(f"[{_SEMANTIC_CONTRACT}]")
    purpose = str(context.get("purpose", "") or "")
    if purpose:
        sections.append(f"[访问用途] {purpose}")
    customer_id = str(context.get("customer_id", "") or "")
    if customer_id:
        # 补验发现：不告知既定主体时模型会自行编造 customer_id 调工具
        # 导致 404。这里仅注入上下文既定主体；授权仍由工具内
        # check_customer_access 逐次校验，提示注入不越过门卫。
        sections.append(f"[客户主体] {customer_id}（调用工具时使用此 customer_id，不要编造其他 ID）")
    recall = context.get("recall") or []
    if recall:
        lines = [f"- {item.get('content', '')[:300]}" for item in recall[:5]]
        sections.append("[召回记忆·提示线索，可能过期，以工具读取的当前状态为准]\n" + "\n".join(lines))
    skills = context.get("skills") or []
    if skills:
        if progressive:
            # 主 agent 自身不挂技能库（技能按需挂在持有对应工具的专家上，
            # 各自经 skill_tool 渐进加载）。这里只声明真实能力边界：主 agent
            # 没有 skill_tool，不能要求它"去读技能正文"，也不能让它宣称已加载。
            sections.append(
                "[业务技能·按专家按需加载] 技能库按领域挂载在对应专家 subagent 上"
                "（专家在自己目录内渐进加载 SKILL.md 与 references/）；"
                "主智能体自身不加载技能，也不要声称已加载或已读取技能正文。"
                "按问题域委派专家即可，专家会在自己的技能目录中按需取用。"
            )
        else:
            # 回退链（单 ReActAgent）没有 skill_tool，只能随输入注入正文约束。
            # 不得静默截断——预算内整包注入，超出预算的**整包
            # 省略**并在输入中显式声明，绝不按字符剪掉正文尾部红线。
            parts: list[str] = []
            omitted: list[str] = []
            used = 0
            try:
                budget = int(get_settings().agent_fallback_skill_budget_chars)
            except Exception:
                budget = 24000
            for s in skills:
                name = str(s.get("name", ""))
                body = str(s.get("prompt", "") or s.get("description", "") or "")
                if not name or not body:
                    continue
                block = f"### {name}\n{body}"
                if used + len(block) > budget and parts:
                    omitted.append(name)
                    continue
                parts.append(block)
                used += len(block)
            if parts:
                sections.append("[已激活业务技能·完整约束（预算内整包注入）]\n" + "\n".join(parts))
            if omitted:
                sections.append(
                    "[技能预算·未注入] 以下已选技能因单轮文本预算整包省略（正文未被截断，本轮不得引用其步骤）："
                    + "、".join(omitted)
                    + "；如需其约束请在后续轮次单独处理。"
                )
    if sections:
        body = "用户问题：" + query + "\n\n" + "\n\n".join(sections)
    else:
        body = query
    return {"query": body, "conversation_id": conv_id}


def _extract_stream_text(chunk: Any) -> str:
    """从流式 chunk 中提取文本（兼容 dict / OutputSchema / str 形态）。"""
    if isinstance(chunk, str):
        return chunk
    if isinstance(chunk, dict):
        if chunk.get("type") not in (None, "text", "output", "text_delta"):
            return ""
        for key in ("text", "content", "output", "delta"):
            val = chunk.get(key)
            if isinstance(val, str) and val:
                return val
        return ""
    # openjiuwen 流式契约（react_agent.write_stream）：可见答案增量为
    # OutputSchema(type="llm_output", payload={"content": ...})；llm_reasoning
    # 与 llm_usage（用量统计）不进答案文本。live 验证发现
    # 旧属性探测（text/content/output/delta）与该契约失配——真实 LLM 流式
    # 增量从未被识别，A2A/AG-UI 流式出口实际不发增量。
    ctype = getattr(chunk, "type", None)
    payload = getattr(chunk, "payload", None)
    if isinstance(ctype, str) and payload is not None:
        if ctype != "llm_output":
            return ""
        if isinstance(payload, dict):
            val = payload.get("content")
            return val if isinstance(val, str) else ""
        return payload if isinstance(payload, str) else ""
    for attr in ("text", "content", "output", "delta"):
        val = getattr(chunk, attr, None)
        if isinstance(val, str) and val:
            return val
    return ""


def _chunks(text: str, size: int = 8):
    for i in range(0, len(text), size):
        yield text[i:i + size]


def now_utc() -> datetime:
    return datetime.now(UTC)
