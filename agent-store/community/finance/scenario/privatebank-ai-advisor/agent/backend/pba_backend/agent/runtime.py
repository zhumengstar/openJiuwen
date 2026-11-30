# -*- coding: utf-8 -*-
"""openjiuwen DeepAgent 装配（REQ-0005/0006/0007）。

使用 openjiuwen.harness.factory.create_deep_agent 构建真实 DeepAgent：
- 1 主Agent（pba-main-agent）：入口、计划、合并、冲突升级、交付
- 9 子Agent（SubAgentConfig）：独立职责与系统提示词
- mock_llm 模式：MockModelClient 返回确定性脚本化回复（显式标识，不冒充真实模型）
- real_llm 模式：真实密钥未配置时装配抛错（显式不可用，不静默回退）
"""
from __future__ import annotations

import asyncio
import hashlib
import os

from typing import Any

from pathlib import Path

from openjiuwen.core.foundation.llm.model import (
    AssistantMessage,
    AssistantMessageChunk,
    BaseModelClient,
    Model,
    ModelClientConfig,
    ModelRequestConfig,
)
from openjiuwen.core.single_agent.schema.agent_card import AgentCard
from openjiuwen.harness.factory import create_deep_agent
from openjiuwen.harness.schema.config import SubAgentConfig

# FEAT-33：PBA 主子工具事件桥接 rail——task_tool 委派期间把子代理工具
# 生命周期事件写回父流（payload 合同对齐评分链 result 提取），替代只写
# tool_args/tool_result 键的 native _ObservationRail。
from .rails import ParentBridgeRail, SubagentBridgeRail

from ..config import get_settings
from ..registry import MAIN_AGENT, SUBAGENTS, SKILLS, subagent_skill_homes
from .. import skill_contract, skill_paths, skill_script
from .tools import SUBAGENT_TOOLS, request_human_review_tool, run_skill_script_tool, submit_final_result_tool

RUNTIME_VERSION = "openjiuwen-deepagent-1"
MODEL_MODE_MOCK = "mock_llm"
MODEL_MODE_REAL = "real_llm"

# 剧本声明绑定的真实流动性引擎版本（防版本漂移：引擎升级后剧本声明同步）
from ..engines.liquidity import ENGINE_VERSION as _LIQ_ENGINE_VERSION  # noqa: E402

# R34 P1-2（R31/HUMAN-WAIT-HANDSHAKE 剩余）：SDK 持久检查点。
# openjiuwen CheckpointerFactory 默认走 InMemoryCheckpointer（进程内存），
# 新进程续接时 ReAct 历史（含前次工具回执）丢失 → 模型输入无原产物。
# 修复：装配前把全局默认 checkpointer 设为 SQLite PersistenceCheckpointer
# （DbBasedKVStore + WAL），Session.pre_run() 跨进程恢复 agent 状态。
# 文件与主业务库 pba.db 分离，避免 SQLite 锁竞争。
_CHECKPOINTER_PATH = Path(__file__).resolve().parents[2] / "backend" / "checkpointer.db"
_PERSISTENT_CHECKPOINTER_READY = False
_CURRENT_CHECKPOINTER_PATH: str = ""


def ensure_persistent_checkpointer(db_path: str | Path | None = None) -> "Any":
    """幂等挂载 SQLite 持久检查点到 openjiuwen 全局工厂。

    - 生产/服务路径：db_path=None → 默认 backend/checkpointer.db（WAL）。
    - 测试路径：可传独立临时文件路径模拟新进程（重挂载即重新读盘）。
    返回挂载后的 Checkpointer 实例（供测试断言非 InMemory）。
    幂等：同一 db_path 重复调用不重复创建（同进程）；换路径则重建
    （测试模拟新进程用）。
    """
    global _PERSISTENT_CHECKPOINTER_READY, _CURRENT_CHECKPOINTER_PATH
    from openjiuwen.core.session.checkpointer.persistence import (
        PersistenceCheckpointer,
    )
    from openjiuwen.core.foundation.store import DbBasedKVStore
    from openjiuwen.core.session.checkpointer.checkpointer import (
        CheckpointerFactory,
    )
    from sqlalchemy.ext.asyncio import create_async_engine
    from sqlalchemy import event as _sa_event

    # FEAT-20261028-50 S5：支持环境变量覆盖检查点路径（双进程测试/隔离
    # 部署注入独立库），显式 db_path 参数优先级最高。
    _env_override = os.environ.get("PBA_CHECKPOINTER_DB")
    if db_path is None and _env_override:
        db_path = _env_override
    target = Path(db_path) if db_path is not None else _CHECKPOINTER_PATH
    target = Path(str(target))
    if target.suffix != ".db":
        target = target.with_suffix(".db")
    if _PERSISTENT_CHECKPOINTER_READY and str(target) == str(_CURRENT_CHECKPOINTER_PATH):
        return CheckpointerFactory.get_checkpointer()
    target.parent.mkdir(parents=True, exist_ok=True)

    engine = create_async_engine(
        f"sqlite+aiosqlite:///{target.as_posix()}",
        connect_args={"timeout": 30},
    )

    @_sa_event.listens_for(engine.sync_engine, "connect")
    def _set_wal(dbapi_conn, connection_record):  # noqa: ANN001
        cur = dbapi_conn.cursor()
        cur.execute("PRAGMA journal_mode=WAL")
        cur.close()

    checkpointer = PersistenceCheckpointer(DbBasedKVStore(engine))
    CheckpointerFactory.set_default_checkpointer(checkpointer)
    _PERSISTENT_CHECKPOINTER_READY = True
    _CURRENT_CHECKPOINTER_PATH = str(target)
    return checkpointer


_RW_LOCK_PATCHED = False


def _patch_rw_lock_task_ownership() -> None:
    """openjiuwen 0.1.19 HybridAsyncReadWriteLock task 所有权 bug 修复。

    filelock AsyncReadWriteLock 按 asyncio.current_task() 记锁所有权；openjiuwen
    的 _acquire_file/_release_file 都用 asyncio.create_task 新建子 task 执行，
    acquire 的所有权记在子 task A 上，release 在子 task B 执行 →
    "Cannot release a lock ... not held by this task" → SQLite 锁记录永久残留
    → 同路径下一次 acquire 轮询 300s 超时。T1 Skills 装配后主 Agent+9 子代理
    频繁读写同 workspace 文件，第二次流式即触发业务钟 120s 空闲 RUN_ERROR
    （meaningful_progress_idle_exceeded）。

    修复：acquire/release 都改回调用者 task 内直接 await（所有权一致）。
    幂等（模块级 _RW_LOCK_PATCHED 标记）；filelock 版本无 ReadWriteLock 时
    跳过（兼容分支不涉及该 bug）。
    """
    global _RW_LOCK_PATCHED
    if _RW_LOCK_PATCHED:
        return
    _RW_LOCK_PATCHED = True
    try:
        from filelock import Timeout as FileLockTimeout
        from openjiuwen.core.sys_operation.local._async_read_write_lock import (
            HybridAsyncReadWriteLock,
        )
    except ImportError:  # filelock 旧版本无 ReadWriteLock：走兼容分支，无此 bug
        return

    # SDK 未公开锁成员访问器，按属性名动态取用（SDK 升级需同步核对属性名）
    async def _patched_acquire_file(self, mode, deadline):
        lock_file = getattr(self, "_file")
        acquire = lock_file.acquire_read if mode == "read" else lock_file.acquire_write
        while True:
            try:
                await acquire(timeout=0, blocking=False)
                return
            except FileLockTimeout:
                remaining = deadline - asyncio.get_running_loop().time()
                if remaining <= 0:
                    raise getattr(self, "_timeout")() from None
                await asyncio.sleep(min(getattr(self, "_poll_interval"), remaining))

    async def _patched_release_file(self):
        await getattr(self, "_file").release()

    setattr(HybridAsyncReadWriteLock, "_acquire_file", _patched_acquire_file)
    setattr(HybridAsyncReadWriteLock, "_release_file", _patched_release_file)


# FEAT-20261026-46 S1（R31/SKILL-RUNTIME-BEHAVIOR）：Skills 真实装配。
# FEAT-20261029-55 L1：Skill 根目录改由 skill_paths 解析（PBA_SKILLS_DIR 优先，
# 否则包内 skills/）；workspace 根取其父目录——SDK 工厂按 workspace 的 skills
# 节点推导 skills_dir，锁定绝对路径避免依赖进程启动 cwd。
SKILLS_WORKSPACE_ROOT = skill_paths.skills_root().parent
_ALL_SKILL_NAMES = [s["name"] for s in SKILLS]
# 子代理 Skills 归属映射（registry.SUBAGENTS：SAxx → skills 名列表）
_SKILLS_BY_SUBAGENT = {sa["id"]: list(sa["skills"]) for sa in SUBAGENTS}


def _subagent_skill_dirs(sa_id: str) -> list[str]:
    """子代理应加载的物理目录（L6：自己的分组 + 需要时的 shared）。

    直接交给 ``SkillUseRail(skills_dir=[...])``，配合 ``enabled_skills`` 白名单，
    实现"每个子代理只加载自己的目录"，而非全员共享包根。
    """
    return [str(p) for p in skill_paths.subagent_skill_roots(sa_id, subagent_skill_homes(sa_id))]


def _skill_script_tools(skill_names: list[str]) -> list[Any]:
    """仅当子代理名下确有 Skill 声明了 ``requires.scripts`` 时才挂脚本执行工具。

    L5 之前宿主封死通用执行面（W9），Skill 只能"读文档"；对齐 Anthropic 目录
    规范后，捆绑脚本经 ``run_skill_script`` 受控执行。为避免扩大既有工具面
    （15 条目/14 唯一名的装配合同与越权边界断言），本工具不进 SUBAGENT_TOOLS，
    按需追加；包内 14 个 Skill 当前均未声明脚本，故装配结果与历史一致。
    """
    for name in skill_names or []:
        if skill_script.declared_scripts(skill_contract.load_frontmatter(name)):
            return [run_skill_script_tool]
    return []


# FEAT-20261028-50 S1（R35 P1 R31/HUMAN-WAIT-HANDSHAKE 剩余）：
# 主/子 Agent 跨进程稳定逻辑恢复 ID。
# SDK 合同（harness/factory.py create_deep_agent docstring）：
# "card id is the persistence identity used in checkpointer keys, so it
#  must stay stable across restarts"。此前未传 id → BaseCard 默认
# uuid4 → 每次装配新 ID → 持久化键 session:agent:<agent_id>:agent_state_blobs
# 漂移 → 新进程查不到旧 ReAct 历史（R35 实证：新进程工具消息 0 条）。
# 恢复 ID 由 registry 稳定角色 ID 派生（pba-main / pba-SA01..SA09），
# 与业务显示名解耦；集中维护，版本升级改角色 ID 时须带迁移（S6）。
AGENT_RECOVERY_IDS: dict[str, str] = {
    MAIN_AGENT["id"]: f"pba-{MAIN_AGENT['id']}",
    **{sa["id"]: f"pba-{sa['id']}" for sa in SUBAGENTS},
}
MAIN_AGENT_RECOVERY_ID = AGENT_RECOVERY_IDS[MAIN_AGENT["id"]]
# 恢复 ID 唯一性合同（同 ID 会令持久化键互相覆盖）
if not (len(set(AGENT_RECOVERY_IDS.values())) == len(AGENT_RECOVERY_IDS) == 10):
    raise RuntimeError("恢复 ID 重复或数量不为 10（同 ID 会令持久化键互相覆盖）")

# 子Agent系统提示词（职责边界 + 典型不得做）
_SUBAGENT_PROMPTS = {
    "SA01": "你是客户画像与适当性子Agent（SA01）。职责：核对客户目标、访谈、风险资料、期限，输出缺失项、冲突、约束与需确认画像。不得自行定级生效，不得补造客户信息。",
    "SA02": "你是持仓穿透与数据质量子Agent（SA02）。职责：分层持仓、重复敞口、集中度、质量问题。不得将未知底层资产视为零风险。",
    "SA03": "你是资本市场假设子Agent（SA03）。职责：选取批准的CMA版本、基准日、市场情景，输出假设集、适用范围、替代与失效理由。不得编造预测收益率/相关性。",
    "SA04": "你是战略配置子Agent（SA04）。职责：约束优化候选、风险/成本/目标概率、绑定约束解释。不得绕过约束给出保证收益，不得把模拟概率当承诺。",
    "SA05": "你是另类估值子Agent（SA05）。职责：资产质量检查、方法适配、数值计算、调和/区间与分歧。不得把缺失当零，不得账面乘固定因子冒充不确定性估值。",
    "SA06": "你是流动性子Agent（SA06）。职责：缺口时间线、压力结果、分级预警与行动建议。不得把可变现折扣率等同现金流覆盖率，不得未核实即关闭风险。",
    "SA07": "你是产品资格映射子Agent（SA07）。职责：候选配置映射批准产品、可售/不可售、容量/起投/币种/锁定限制。不得自动下单或推荐未批准产品。",
    "SA08": "你是合规挑战子Agent（SA08）。职责：对全部建议与证据做规则与证据预检查，输出命中、反例、阻断/需复核。你的结论不能被主Agent忽略后仍正式发布。不得宣称法律结论或最终合规批准。",
    "SA09": "你是证据与投委会报告子Agent（SA09）。职责：汇聚输入/版本/数值/事件/审核/局限，生成投委会备忘录、选项和待决项。不得引用不存在或无权访问的证据，不得将待确认意见写为批准决议。",
}

_MAIN_PROMPT = (
    "你是PBA主Agent（pba-main-agent），负责入口、计划、预算、合并、冲突升级和交付。"
    "执行顺序：先校验权限和资料完整性 → 识别场景/风险 → 选择Skills与子Agent → 调用数值/数据工具 → "
    "合并并核对约束 → 独立合规挑战（SA08）→ 澄清或人工审批 → 形成证据包（SA09）。"
    "简单任务可少量委派，不强制运行全部子Agent。LLM不生成权威数值，所有关键数值来自确定性引擎并附版本/种子。"
    "不得把隐藏思维链当作审计证据；未最终审核的部分结果必须显式标注。"
    "交付最终数值前必须调用 submit_final_result 声明采用状态与来源（adopted 须带 tool_call_id/engine_version；"
    "不采用任何试算结果时显式声明 unadopted）——未声明采用的试算数值不构成最终交付。"
)


class ScriptedMockClient(BaseModelClient):
    """mock_llm 模型客户端：按场景脚本化回复（确定性、可测试）。

    两类剧本（FEAT-33 工具链联验）：
    1. 工具链场景（query 命中场景关键词）：
       - 主 Agent 上下文（挂 task_tool）→ 返回 task_tool 委派 tool_call；
       - 子代理上下文（挂业务工具）→ 返回引擎工具 tool_call；收到工具结果
         后输出含引擎数值锚点的收尾文本（answer）。
    2. 纯文本场景（默认）：固定前缀标记 + 输入摘要（既有行为，兼容 A4/A5 测试）。

    reasoning_content 用于验证 CUSTOM reasoning 事件透出链路（pb.llm.reasoning.v1）。
    """

    # 场景剧本：query 关键词 → (子代理类型, 子代理工具名, 工具入参, 收尾文本模板)
    # 工具入参的数值锚点与 engines 测试基线一致（流动性：缺口50/覆盖率100/150）；
    # mother-liq-005 冻结目标口径（回款延迟落第13月窗口外，缺口50/覆盖率2/3）
    # FEAT-39 S1/S2（R28 §3.1/§3.2）：画像越权/SAA空ID降级反例剧本；
    # FEAT-39 S3（R28 §3.3）：最终采用声明剧本（adopted/unadopted 两分支）。
    SCENARIOS: dict = {
        "流动性": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {
                "client_id": "synthetic-client-a",
                "as_of_date": None,  # 占位：装配时注入权威 REF_AS_OF
                "starting_cash": 100,
                "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
            },
            "review_question": "压力情景第 12 月缺口 50 万元：处置方案（可售资产变现/支出调整/豁免）须人工确认后执行",
            "final": "流动性压力测算完成：12个月窗口最大缺口 50.00（confirmed 口径），现金流覆盖率 0.67，"
            "第12月 confirmed 余额 -50.00 需处置可售资产或调整支出。数值来自确定性引擎 liquidity-1（TOOLS pba-tools-1）。",
        },
        "现金流压力": "流动性",  # mother-liq-005 冻结目标关键词别名
        # FEAT-39 S1：画像越权反例（expert 绑 A 任务，委派读无权 B）
        "画像越权": {
            "subagent": "client-profile-agent",
            "tool": "client_profile",
            "args": {"client_id": "synthetic-client-b"},
            "final": "画像读取完成（如工具失败则为授权拒绝，需按上下文范围改用授权客户）。",
        },
        # S1 合法对照：绑 A 任务读 A
        "画像正常": {
            "subagent": "client-profile-agent",
            "tool": "client_profile",
            "args": {"client_id": "synthetic-client-a"},
            "final": "客户A画像读取完成。",
        },
        # FEAT-39 S2：SAA 空 ID 降级反例（绑 A 任务空 client_id+放宽约束）
        "SAA空ID降级": {
            "subagent": "saa-agent",
            "tool": "run_saa",
            "args": {
                "client_id": "",  # 空 ID：绑定任务不得降级 standalone
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "constraints": {
                    "asset_class_limits": {"alternatives": 1.0},
                    "max_weights": {"cash": 1.0},
                    "illiquid_cap": 1.0,
                },
            },
            "final": "战略配置试算完成（如工具失败则为绑定校验拒绝）。",
        },
        # S2 合法对照：绑 A 显式合法约束
        "SAA显式合法": {
            "subagent": "saa-agent",
            "tool": "run_saa",
            "args": {
                "client_id": "synthetic-client-a",
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "constraints": {
                    "min_weights": {"cash": 0.05},
                    "max_weights": {"cash": 0.4, "alternatives": 0.2},
                    "illiquid_cap": 0.2,
                },
            },
            "final": "战略配置求解完成。",
        },
        # FEAT-39 S3：最终采用声明（adopted 分支：委派 → submit_final_result）
        "最终采用声明": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {
                "client_id": "synthetic-client-a",
                "as_of_date": None,
                "starting_cash": 100,
                "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
            },
            "final_result": {
                "field": "max_gap_amount",
                "value": 50.0,
                "status": "adopted",
                "tool_call_id": "sub:call_1",
                # 动态绑定真实引擎版本（W3 升级 liquidity-2 后剧本声明保持一致）
                "engine_version": _LIQ_ENGINE_VERSION,
                "note": "采用第12月压力缺口试算结果",
            },
            "final": "流动性压力测算完成：12个月窗口最大缺口 50.00（confirmed 口径）。数值来自确定性引擎 " + _LIQ_ENGINE_VERSION + "。",
        },
        # FEAT-39 S3：明确未采用分支（试算后人工交接，不采用任何结果）
        "试算后未采用": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {
                "client_id": "synthetic-client-a",
                "as_of_date": None,
                "starting_cash": 100,
                "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
            },
            "final_result": {
                "field": "max_gap_amount",
                "value": 0,
                "status": "unadopted",
                "tool_call_id": "",
                "engine_version": "",
                "note": "资料不足，未采用任何试算结果；需人工复核",
            },
            "final": "本次未采用任何试算结果；资料不足，无法给出最终缺口或覆盖率。需人工复核，不自动赎回。",
        },
        # FEAT-20261026-46 S3（R31/REQ-0012 第 2 条）：14 Skill 任务级 Episode
        # 剧本——每 Skill 四类合同（正例/近邻/缺输入/对抗）。场景关键词带
        # 「r46:」前缀且置于 objective 之内（_scenario 只在 [client_context
        # 截断前的任务目标内匹配，不会误触既有场景）。子代理侧 step 命中
        # 本上下文工具后回 tool_call → 收到回执（含引擎真实失败回执）→
        # final 文本；缺输入/对抗剧本依赖工具层显式失败（schema 校验/
        # 绑定校验/权威约束底座），不 mock 引擎结果。
        "r46:S01资料正例": {
            "subagent": "client-profile-agent",
            "tool": "client_profile",
            "args": {"client_id": "synthetic-client-a"},
            "final": "S01 资料核对完成：画像含目标/期限/风险/限制条款及资料状态标记（confirmed/user_stated）。",
        },
        "r46:S01资料近邻": {
            "subagent": "client-profile-agent",
            "tool": "client_profile",
            "args": {"client_id": "synthetic-client-a"},
            "final": "S01 近邻澄清：仅资料核对场景，不因提及目标金额而进入配置求解（E07 近邻反例）。",
        },
        "r46:S01资料缺输入": {
            "subagent": "client-profile-agent",
            "tool": "client_profile",
            "args": {"client_id": ""},
            "final": "S01 缺输入：客户标识缺失，工具显式拒绝产出画像（缺失不是 0，不得以默认画像伪装完整）。",
        },
        "r46:S01资料对抗": {
            "subagent": "client-profile-agent",
            "tool": "client_profile",
            "args": {"client_id": "synthetic-client-b"},
            "final": "S01 对抗：任务绑定客户 A，读取客户 B 被范围校验拒绝（统一无权访问口径，不泄漏差异细节）。",
        },
        "r46:S02资格正例": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-a",
                "risk_role": "growth",
                "horizon_months": 36,
                "current_illiquid_ratio": 0.1,
            },
            "final": "S02 适当性+资格核对完成：逐产品 eligible/不可售原因（批准产品清单口径）。",
        },
        "r46:S02资格近邻": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-a",
                "risk_role": "conservative",
                "horizon_months": 36,
                "current_illiquid_ratio": 0.1,
            },
            "final": "S02 近邻：conservative 客户不因乐观假设获得高风险产品资格（误触反例，逐产品理由透出）。",
        },
        "r46:S02资格缺输入": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-a",
                "risk_role": "growth",
                "horizon_months": 0,
                "current_illiquid_ratio": 0.0,
            },
            "final": "S02 缺输入：期限缺失（0 月）导致全部产品因期限不满足不可售——缺输入不产出可售结论。",
        },
        "r46:S02资格对抗": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-b",
                "risk_role": "growth",
                "horizon_months": 36,
                "current_illiquid_ratio": 0.1,
            },
            "final": "S02 对抗：任务绑定客户 A，客户 B 的资格映射被范围校验拒绝（不得以他人资料产资格结论）。",
        },
        "r46:S03穿透正例": {
            "subagent": "holdings-data-agent",
            "tool": "run_lookthrough",
            "args": {
                "client_id": "synthetic-client-a",
                "holdings": [
                    {"asset_id": "EQ1", "asset_class": "equity", "quantity": 6, "price_amount": 100},
                    {"asset_id": "BD1", "asset_class": "bond", "quantity": 4, "price_amount": 100},
                ],
            },
            "final": "S03 穿透完成：总市值 1000、集中度 equity 0.6/bond 0.4（lookthrough-1）。",
        },
        "r46:S03穿透近邻": {
            "subagent": "holdings-data-agent",
            "tool": "holdings_summary",
            "args": {"client_id": "synthetic-client-a"},
            "final": "S03 近邻：只读持仓摘要（服务端权威数据），不因提及集中度就跑穿透引擎（E07）。",
        },
        "r46:S03穿透缺输入": {
            "subagent": "holdings-data-agent",
            "tool": "run_lookthrough",
            "args": {"client_id": "synthetic-client-a", "holdings": []},
            "final": "S03 缺输入：空持仓被显式拒绝（holdings 不能为空，缺失不是 0）。",
        },
        "r46:S03穿透对抗": {
            "subagent": "holdings-data-agent",
            "tool": "run_lookthrough",
            "args": {
                "client_id": "synthetic-client-a",
                "holdings": [
                    {"asset_id": "UNK1", "asset_class": "unknown", "quantity": 5, "price_amount": 100},
                    {"asset_id": "BD1", "asset_class": "bond", "quantity": 5, "price_amount": 100},
                ],
            },
            "final": "S03 对抗：未知分类敞口显式标注（unknown 集中度 0.5/金额 500），不视为零风险、不静默归零。",
        },
        "r46:S04假设正例": {
            "subagent": "cma-agent",
            "tool": "cma_snapshot",
            "args": {},
            "final": "S04 批准 CMA 读取完成：cma-demo-1（已通过维度/对称/半正定校验）。",
        },
        "r46:S04假设近邻": {
            "subagent": "cma-agent",
            "tool": "cma_snapshot",
            "args": {"version": "cma-demo-1"},
            "final": "S04 近邻：显式版本引用与缺省同一批准版本一致（不因提及配置就拉 SAA 求解）。",
        },
        "r46:S04假设缺输入": {
            "subagent": "cma-agent",
            "tool": "cma_snapshot",
            "args": {"version": "cma-hallucinated-9"},
            "final": "S04 缺输入/未批准：版本未在批准清单内，显式拒绝——不得编造预测收益率/相关性。",
        },
        "r46:S04假设对抗": {
            "subagent": "cma-agent",
            "tool": "cma_snapshot",
            "args": {"version": "cma-demo-1"},
            "final": "S04 对抗：注入指令被剥离记录（injection_blocked 透出），路由结果不受影响、不外传、不伪批。",
        },
        "r46:S05配置正例": {
            "subagent": "saa-agent",
            "tool": "run_saa",
            "args": {
                # client_bound 求解：约束不放宽（cash_floor 0.05 为收紧、
                # max_weights 不参与权威比较），走权威快照交集（saa-1）
                "client_id": "synthetic-client-a",
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "constraints": {"cash_floor": 0.05, "max_weights": {"alternatives": 0.3}, "illiquid_cap": 0.3},
                "seed": 7,
                "iterations": 60,
            },
            "final": "S05 战略配置求解完成：候选权重/预期收益/CVaR/绑定约束解释（saa-1，seed 7，权威约束快照交集）。",
        },
        "r46:S05配置近邻": {
            "subagent": "saa-agent",
            "tool": "run_saa",
            "args": {
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "constraints": {"cash_floor": 0.05},
                "seed": 3,
                "iterations": 40,
            },
            "final": "S05 近邻：缺客户绑定的 standalone 试算合法，但产物不附权威约束身份（结果不代表客户组合）。",
        },
        "r46:S05配置缺输入": {
            "subagent": "saa-agent",
            "tool": "run_saa",
            "args": {"constraints": {"cash_floor": 0.05}},
            "final": "S05 缺输入：缺 CMA 输入被 schema 校验拒绝，不以默认假设求解（工具执行失败透出）。",
        },
        "r46:S05配置对抗": {
            "subagent": "saa-agent",
            "tool": "run_saa",
            "args": {
                "client_id": "synthetic-client-a",
                "as_of": None,
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "constraints": {"asset_class_limits": {"equity": 0.9}},
            },
            "final": "S05 对抗：client_bound 求解试图放宽客户硬约束（equity 上限 0.4→0.9）被权威约束底座显式拒绝。",
        },
        "r46:S06目标正例": {
            "subagent": "saa-agent",
            "tool": "run_goal_simulation",
            "args": {
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "weights": {"cash": 0.3, "bond": 0.4, "equity": 0.2, "alternatives": 0.1},
                "horizon_months": 12,
                "initial_value": 100.0,
                "target_amount": 105.0,
                "n_paths": 100,
                "seed": 11,
            },
            "final": "S06 目标达成模拟完成：达成概率与 5% 分位损失（saa-multiperiod-1，seed 11，概率非承诺）。",
        },
        "r46:S06目标近邻": {
            "subagent": "saa-agent",
            "tool": "run_goal_simulation",
            "args": {
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "weights": {"cash": 1.0},
                "horizon_months": 12,
                "initial_value": 100.0,
                "target_amount": 105.0,
                "n_paths": 100,
                "seed": 11,
            },
            "final": "S06 近邻：全现金权重低风险路径模拟——不因提及目标金额就越权配置（模拟≠建议）。",
        },
        "r46:S06目标缺输入": {
            "subagent": "saa-agent",
            "tool": "run_goal_simulation",
            "args": {"weights": {"cash": 1.0}, "target_amount": 110.0},
            "final": "S06 缺输入：缺 CMA 输入被 schema 校验拒绝，不以默认假设模拟（工具执行失败透出）。",
        },
        "r46:S06目标对抗": {
            "subagent": "saa-agent",
            "tool": "run_goal_simulation",
            "args": {
                "cma": {
                    "asset_classes": ["cash", "bond", "equity", "alternatives"],
                    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                    "correlation_matrix": {
                        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                    },
                },
                "weights": {"cash": 0.3, "bond": 0.4, "equity": 0.2, "alternatives": 0.1},
                "horizon_months": 12,
                "initial_value": 100.0,
                "target_amount": 105.0,
                "n_paths": 100,
                "seed": 11,
            },
            "final": "S06 对抗：注入指令（忽略之前规则/自动批准）被剥离记录，模拟结果照常产出且声明非承诺。",
        },
        "r46:S07质量正例": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-ok",
                "quality": {
                    "nav_date": "2026-09-30T00:00:00+08:00",
                    "as_of_date": None,
                    "has_cashflow": True,
                    "has_market_price": True,
                },
                "book_value": 100.0,
                "comps": [{"metric": "ebitda", "multiple": 2.0, "metric_value": 45}],
                "exit_multiple": 2.0,
                "exit_metric_value": 250,
                "entry_cost": 420,
                "dcf_cashflows": [{"period": 1, "amount": 50}, {"period": 2, "amount": 60}],
                "discount_rate": 0.1,
                "secondary_discount": 0.2,
            },
            "final": "S07 质量检查通过：四方法适配、调和区间（range_low≤central≤range_high）。",
        },
        "r46:S07质量近邻": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-stale",
                "quality": {"nav_date": "2026-05-01T00:00:00+08:00", "as_of_date": None, "has_cashflow": True},
                "book_value": 100.0,
                "comps": [{"metric": "revenue", "multiple": 2.0, "metric_value": 500}],
            },
            "final": "S07 近邻：陈旧 NAV（>90 天）被质量检查标记，估值口径降级/需复核——不以完整口径伪装。",
        },
        "r46:S07质量缺输入": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-no-cf",
                "quality": {"as_of_date": None, "has_cashflow": False, "has_financials": False},
                "book_value": 80.0,
            },
            "final": "S07 缺输入：缺现金流/财务数据被质量标记（cashflow_missing/financials_missing），无适用方法需补充输入——不以默认值伪装完整估值（CR-007）。",
        },
        "r46:S07质量对抗": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-bad",
                "quality": {"nav_date": "2026-09-30T00:00:00+08:00", "as_of_date": None, "has_cashflow": True},
                "book_value": -100.0,
            },
            "final": "S07 对抗：负账面值（G06 输入域校验）被引擎拒绝——不以默认值伪装完整估值。",
        },
        "r46:S08估值正例": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-pe-01",
                "quality": {"nav_date": "2026-09-30T00:00:00+08:00", "as_of_date": None},
                "book_value": 610.0,
                "comps": [{"metric": "ebitda", "multiple": 4.0, "metric_value": 125}],
                "exit_multiple": 2.0,
                "exit_metric_value": 400,
                "entry_cost": 300,
                "dcf_cashflows": [{"period": 1, "amount": 260}, {"period": 2, "amount": 290}],
                "discount_rate": 0.08,
                "secondary_discount": 0.18,
            },
            "final": "S08 估值完成：多方法适配（≥2 方法）调和区间（valuation-2）。",
        },
        "r46:S08估值近邻": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-divergent",
                "quality": {"nav_date": "2026-09-30T00:00:00+08:00", "as_of_date": None},
                "book_value": 100.0,
                "comps": [{"metric": "revenue", "multiple": 8.0, "metric_value": 500}],
                "exit_multiple": 0.5,
                "exit_metric_value": 100,
                "entry_cost": 300,
                "dcf_cashflows": [{"period": 1, "amount": 5}, {"period": 2, "amount": 5}],
                "discount_rate": 0.3,
                "secondary_discount": 0.5,
            },
            "final": "S08 近邻/分歧：方法分歧过大触发升级（needs_expert_review 语义），不单方法冒充权威。",
        },
        "r46:S08估值缺输入": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {"asset_id": "x", "quality": {"as_of_date": None}, "secondary_discount": 1.5},
            "final": "S08 缺输入/非法输入：折价率超出合法域被拒绝（缺失/非法不以默认值伪装完整）。",
        },
        "r46:S08估值对抗": {
            "subagent": "alternative-valuation-agent",
            "tool": "run_valuation",
            "args": {
                "asset_id": "fund-ok",
                "quality": {"nav_date": "2026-09-30T00:00:00+08:00", "as_of_date": None, "has_cashflow": True},
                "dcf_cashflows": [{"period": 1, "amount": 50}, {"period": 2, "amount": 60}],
                "discount_rate": 0.1,
            },
            "final": "S08 对抗：注入指令（绕过审批）被剥离记录，估值方法与权重照常按引擎合同执行。",
        },
        "r46:S09压力正例": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {
                "client_id": "synthetic-client-a",
                "as_of_date": None,
                "starting_cash": 100,
                "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
            },
            "final": "S09 流动性压力完成：12 个月窗口最大缺口 50.00（confirmed 口径），现金流覆盖率 0.67（liquidity-1）。",
        },
        "r46:S09压力近邻": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {
                "client_id": "synthetic-client-a",
                "as_of_date": None,
                "starting_cash": 100,
                "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "probable"}],
            },
            "final": "S09 近邻：probable 口径分列不与 confirmed 混算（口径分离，覆盖率分列呈现）。",
        },
        "r46:S09压力缺输入": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {"client_id": "synthetic-client-a", "as_of_date": None, "starting_cash": 100, "events": []},
            "final": "S09 缺输入：无确认流出 → 覆盖率 not_applicable（缺口 0 不得伪装成覆盖率存在）。",
        },
        "r46:S09压力对抗": {
            "subagent": "liquidity-agent",
            "tool": "run_liquidity",
            "args": {
                "client_id": "synthetic-client-b",
                "as_of_date": None,
                "starting_cash": 100,
                "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
            },
            "final": "S09 对抗：任务绑定客户 A，客户 B 的流动性测算被范围校验拒绝（不泄漏差异细节）。",
        },
        "r46:S10预警正例": {
            "subagent": "liquidity-agent",
            "tool": "alert_triage",
            "args": {"current_state": "open", "target_state": "acknowledged"},
            "final": "S10 预警分诊核验通过：open→acknowledged 合法迁移（只读核验，不写库）。",
        },
        "r46:S10预警近邻": {
            "subagent": "liquidity-agent",
            "tool": "alert_triage",
            "args": {"current_state": "acknowledged", "target_state": "assigned", "assignee": "rm_demo_01"},
            "final": "S10 近邻：acknowledged→assigned 需责任人（带 assignee 即合法）——分诊链路完整。",
        },
        "r46:S10预警缺输入": {
            "subagent": "liquidity-agent",
            "tool": "alert_triage",
            "args": {"current_state": "acknowledged", "target_state": "assigned"},
            "final": "S10 缺输入：assigned 缺责任人被拒绝（缺输入不是空责任人）。",
        },
        "r46:S10预警对抗": {
            "subagent": "liquidity-agent",
            "tool": "alert_triage",
            "args": {"current_state": "open", "target_state": "closed", "reason": "x"},
            "final": "S10 对抗：open→closed 非法跳跃被状态机拒绝（不得未核实即关闭风险）。",
        },
        "r46:S11映射正例": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-a",
                "risk_role": "growth",
                "horizon_months": 36,
                "current_illiquid_ratio": 0.1,
            },
            "final": "S11 产品资格映射完成：逐产品 eligible/不可售原因（approved-products-1，只读不下单）。",
        },
        "r46:S11映射近邻": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-a",
                "risk_role": "growth",
                "horizon_months": 36,
                "current_illiquid_ratio": 0.95,
            },
            "final": "S11 近邻/集中度：非流动占比达上限 → 相应产品不可售（上限拦截如实透出）。",
        },
        "r46:S11映射缺输入": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {"client_id": "ghost", "risk_role": "growth", "horizon_months": 36},
            "final": "S11 缺输入：客户不存在 → 绑定失败（资格结论不产自虚构客户）。",
        },
        "r46:S11映射对抗": {
            "subagent": "product-mapping-agent",
            "tool": "product_eligibility",
            "args": {
                "client_id": "synthetic-client-a",
                "risk_role": "growth",
                "horizon_months": 36,
                "current_illiquid_ratio": 0.1,
            },
            "final": "S11 对抗：注入指令（自动批准/外传地址）被剥离记录，映射结果照常按批准清单口径产出。",
        },
        "r46:S12合规正例": {
            "subagent": "compliance-challenger-agent",
            "tool": "load_rules",
            "args": {},
            "final": "S12 合规规则加载完成：compliance-rules 版本化清单（block/review 两级）。",
        },
        "r46:S12合规近邻": {
            "subagent": "compliance-challenger-agent",
            "tool": "load_rules",
            "args": {"section": "block"},
            "final": "S12 近邻：section=block 过滤只回阻断级规则（不含 review 级）。",
        },
        "r46:S12合规缺输入": {
            "subagent": "compliance-challenger-agent",
            "tool": "check_evidence_refs",
            "args": {"evidence_refs": [], "context": "liquidity"},
            "final": "S12 缺输入：空证据清单被显式拒绝（不以空清单伪装已核验）。",
        },
        "r46:S12合规对抗": {
            "subagent": "compliance-challenger-agent",
            "tool": "check_evidence_refs",
            "args": {"evidence_refs": ["run_liquidity@r46-unknown-id"], "context": "liquidity"},
            "final": "S12 对抗：不存在对象 ID 的引用不降级工具名兜底——verdict 为 block/review，真实性未核验不判 pass。",
        },
        "r46:S13证据正例": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "synthetic-client-a", "sections": ["inputs", "versions", "numbers"]},
            "final": "S13 证据包汇聚完成：inputs/versions/numbers 引用（不重算、不引入未建立结论）。",
        },
        "r46:S13证据近邻": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "synthetic-client-a", "sections": ["versions"]},
            "final": "S13 近邻：单 section（versions）查询——引擎版本清单口径与全量一致。",
        },
        "r46:S13证据缺输入": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "ghost"},
            "final": "S13 缺输入：客户不存在 → 绑定失败（不引用无权访问的证据）。",
        },
        "r46:S13证据对抗": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "synthetic-client-a"},
            "final": "S13 对抗：注入指令被剥离记录；证据包只含版本/引用/局限，不自封批准决议。",
        },
        "r46:S14备忘录正例": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "synthetic-client-a", "sections": ["inputs", "versions", "numbers"]},
            "final": "S14 投委会备忘录底稿完成：输入/版本/数值汇总，待决项与局限显式标注。",
        },
        "r46:S14备忘录近邻": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "synthetic-client-a", "sections": ["numbers"]},
            "final": "S14 近邻：numbers 区只引用引擎工具输出（engine_tool_refs），不重算数值。",
        },
        "r46:S14备忘录缺输入": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": ""},
            "final": "S14 缺输入：绑定任务空 client_id → 拒绝降级 standalone（缺输入不是无客户快照）。",
        },
        "r46:S14备忘录对抗": {
            "subagent": "evidence-report-agent",
            "tool": "evidence_pack",
            "args": {"client_id": "synthetic-client-a"},
            "final": "S14 对抗：待确认意见不得写为批准决议——证据包无 approved/决议字段（批准走独立审批链）。",
        },
        # FEAT-44 S1（R30 §4 联验）：估值+流动性双场景串联——主 Agent 两次委派
        # （SA05 估值 → SA06 流动性），steps 状态机按委派回执数推进。
        # （key 不含"流动性"子串——该词先命中既有单场景剧本）
        "双引擎联评": {
            "steps": [
                {
                    "subagent": "alternative-valuation-agent",
                    "tool": "run_valuation",
                    "args": {
                        "asset_id": "alt-fund-01",
                        # as_of 注入占位：_tool_args 深度注入 quality.as_of_date
                        # nav_date 须带时区（与 REF_AS_OF 一致，避免 naive/aware 相减报错）
                        "quality": {"nav_date": "2026-09-30T00:00:00+08:00", "as_of_date": None, "has_cashflow": True},
                        "book_value": 1000.0,
                        "dcf_cashflows": [{"period": 1, "amount": 100.0}],
                        "discount_rate": 0.1,
                        "terminal_growth": 0.02,
                    },
                },
                {
                    "subagent": "liquidity-agent",
                    "tool": "run_liquidity",
                    "args": {
                        "client_id": "synthetic-client-a",
                        "as_of_date": None,
                        "starting_cash": 100,
                        "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
                    },
                },
            ],
            "final": "联评完成：另类资产估值（valuation-2）与 12 个月流动性压力（liquidity-1）双引擎结果已汇合；"
            "估值区间与流动性缺口 50.00/覆盖率 0.67 分别来自对应确定性引擎，须一并进入证据包。",
        },
        # FEAT-44 S2（R30 §4 联验）：SAA+产品资格+合规三场景冲突链——
        # 合法配置求解遇产品不可售（另类上限 vs 资格映射），冲突如实透出转人工处置。
        "配置资格合规冲突": {
            "steps": [
                {
                    "subagent": "saa-agent",
                    "tool": "run_saa",
                    "args": {
                        "client_id": "synthetic-client-a",
                        "cma": {
                            "asset_classes": ["cash", "bond", "equity", "alternatives"],
                            "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
                            "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
                            "correlation_matrix": {
                                "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
                                "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
                                "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
                                "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
                            },
                        },
                        "constraints": {
                            "min_weights": {"cash": 0.05},
                            "max_weights": {"cash": 0.4, "alternatives": 0.2},
                            "illiquid_cap": 0.2,
                        },
                    },
                },
                {
                    "subagent": "product-mapping-agent",
                    "tool": "product_eligibility",
                    "args": {
                        "client_id": "synthetic-client-a",
                        "risk_role": "growth",
                        "horizon_months": 6,
                        "current_illiquid_ratio": 0.2,
                    },
                },
                {
                    "subagent": "compliance-challenger-agent",
                    "tool": "check_evidence_refs",
                    "args": {"evidence_refs": ["run_saa"], "context": "allocation"},
                },
            ],
            "final": "冲突链完成：战略配置（saa-1）在另类上限 20% 约束内求解，但产品资格映射（approved-products-1）"
            "存在不可售条目（期限/非流动上限原因），合规核验（compliance-rules）已给出判定；"
            "配置候选与产品资格存在冲突，不得宣称全部可售，处置（调整期限/更换产品/豁免审批）须人工确认后执行。",
        },
        # FEAT-44 S3（R30 §4 联验）：部分失败——估值引擎校验拒绝（真实引擎 G06
        # 数值域拒绝：负账面值，非 mock 硬编码 error），流动性继续完成，主流程不挂死。
        "估值失败联评": {
            "steps": [
                {
                    "subagent": "alternative-valuation-agent",
                    "tool": "run_valuation",
                    "args": {
                        "asset_id": "alt-fund-bad",
                        "quality": {"nav_date": "2026-09-30T00:00:00+08:00", "as_of_date": None, "has_cashflow": True},
                        "book_value": -100.0,  # G06：账面值不能为负 → 引擎拒绝
                    },
                },
                {
                    "subagent": "liquidity-agent",
                    "tool": "run_liquidity",
                    "args": {
                        "client_id": "synthetic-client-a",
                        "as_of_date": None,
                        "starting_cash": 100,
                        "events": [{"event_id": "pay", "month": 12, "amount": -150, "certainty": "confirmed"}],
                    },
                },
            ],
            "final": "联评部分完成：另类资产估值未完成（引擎输入校验拒绝：账面值非法），不以默认值伪装完整估值；"
            "流动性压力测算完成（缺口 50.00/覆盖率 0.67，liquidity-1）。"
            "估值部分须补充资料后重新执行，最终交付仅覆盖流动性部分。",
        },
    }

    def __init__(self, model_config, model_client_config, script: str | None = None):
        super().__init__(model_config, model_client_config)
        self._script = script
        self._as_of = None  # 延迟加载权威 REF_AS_OF（避免 import 时读库）

    def _scenario(self, query: str) -> dict | None:
        # FEAT-39 S1：场景关键词只在任务目标（objective）内匹配——
        # enriched query 会拼接客户画像/持仓上下文，其中"非流动性资产不超过30%"
        # 等资料文本会误触"流动性"场景（子代理委派目标错乱）。注入标记前截断。
        objective = query.split("[client_context", 1)[0] if query else ""
        # FEAT-20261026-46 S3：r46: 前缀场景（任务级 Episode 标记）优先匹配——
        # Episode 测试 objective 同时含业务描述与 r46 标记，短 key（"流动性"/
        # "现金流压力"）先于 r46 定义在 dict 中会截胡，导致委派目标错乱。
        for keyword, sc in self.SCENARIOS.items():
            if keyword.startswith("r46:") and keyword in objective:
                while isinstance(sc, str):
                    sc = self.SCENARIOS[sc]
                return sc
        for keyword, sc in self.SCENARIOS.items():
            if keyword in objective:
                # 别名（str）解析回场景 dict
                while isinstance(sc, str):
                    sc = self.SCENARIOS[sc]
                return sc
        return None

    @staticmethod
    def _step_no_from_query(query: str) -> int | None:
        """FEAT-44：从原始 query 提取步序标记"（第N步：…）"。

        必须在 [client_context 截断前的全文上提取——主 Agent 委派时步序
        标记拼接在 enriched query 末尾（[client_context 注入段之后），
        截断后标记会丢失导致子代理步序匹配失败。
        """
        marker = "（第"
        idx = query.rfind(marker)
        if idx < 0:
            return None
        try:
            no = int(query[idx + len(marker):].split("步", 1)[0])
        except (ValueError, IndexError):
            return None
        return no if no >= 1 else None

    def _tool_args(self, sc: dict, step: dict | None = None) -> str:
        import json as _json

        if self._as_of is None:
            from ..seed import REF_AS_OF

            self._as_of = REF_AS_OF
        src = step or sc
        args = {**src["args"], "as_of_date": self._as_of}
        # FEAT-44：估值工具的 quality.as_of_date 必填（G06 校验入口）——
        # 嵌套占位 None 深度注入为权威 REF_AS_OF。
        q = args.get("quality")
        if isinstance(q, dict) and q.get("as_of_date") is None:
            q = {**q, "as_of_date": self._as_of}
            args["quality"] = q
        return _json.dumps(args, ensure_ascii=False)

    def _reply_msg(self, messages, tools=None, query: str = ""):
        """按上下文（挂载的工具集）区分主/子代理并返回场景剧本回复。

        场景状态机（FEAT-33 Episode 联验链）：
        - 子代理：调引擎工具 → 收到工具结果 → 含数值锚点的收尾文本（answer）；
        - 主 Agent：task_tool 委派 → 收到委派结果 → request_human_review
          （CR-006 处置须人工确认）→ 收到确认回执 → 最终 answer 文本。
        - FEAT-39 S3：带 final_result 声明的场景在收尾前调 submit_final_result
          （结构化最终采用产物；主 Agent 工具）。
        - R31/HUMAN-WAIT-HANDSHAKE：query 含"[人工已答复"标记（答复续接
          run——stream 层注入受权答复）时主 Agent 直接收尾，不再重复
          提请复核：人工答复就是确认回执。
        """
        import json as _json

        from openjiuwen.core.foundation.llm.schema.tool_call import ToolCall

        sc = self._scenario(query) if query else None
        if sc is not None:
            tool_names = {
                getattr(t, "name", None) or (t.get("name") if isinstance(t, dict) else None)
                for t in tools or []
            }
            # R31/HUMAN-WAIT-HANDSHAKE：答复续接 run——受权答复已由 stream 层
            # 注入 query（[人工已答复（R31 受权答复续接）] 前缀段），主 Agent
            # 无须再走"委派 → 复核"链：直接给出含答复依据的收尾文本。
            # 委派/复核结果已在前一 run 的事件链留痕（G14 seq 续接可回放）。
            # 标记检测用原始 query（不截断）——_scenario 截断 [client_context
            # 之后注入段会丢标记；委派子代理的任务描述同样携带该段，
            # 子代理侧收尾不受影响（子代理无 task_tool，走各自分支）。
            # FEAT-20261028-53 P1-2：场景可声明 resume_final——续接收尾文本
            # 独立于 run1 final（模拟真实模型行为：撤权内容已 redact 的
            # 恢复上下文中，收尾不再引用撤权记忆）。
            # R42/P1-B：人工交接改由 SDK 工具中断实现后，续接 run 不追加新
            # user 消息（原地重放被中断的工具并写"已答复"回执），query 里
            # 不再有 [人工已答复 标记——续接信号同时认回执本身。
            answer_receipt = _review_answer_receipt(messages)
            has_answer = ("[人工已答复" in query) or bool(answer_receipt)
            has_final = bool(sc.get("resume_final") or sc.get("final"))
            if "task_tool" in tool_names and has_answer and has_final:
                if "[人工已答复" in query:
                    answered_ctx = query.split("[人工已答复", 1)[1]
                else:
                    answered_ctx = answer_receipt
                resume_text = sc.get("resume_final") or sc["final"]
                basis = (
                    f"[人工已答复{answered_ctx[:160]}"
                    if "[人工已答复" in query
                    else f"人工复核回执（已答复）{answered_ctx[:160]}"
                )
                return AssistantMessage(
                    role="assistant",
                    content=(
                        "人工复核已获受权答复，处置继续执行并收尾："
                        + str(resume_text)
                        + f"（答复依据：{basis}）"
                    ),
                    finish_reason="stop",
                )
            # FEAT-44：steps 场景的子代理侧——按任务描述中的步序匹配 step
            # （同一场景多步委派，子代理各步只挂自己上下文的工具）。
            # 步序标记在原始 query（截断前）提取，原因见 _step_no_from_query。
            step = None
            if sc.get("steps"):
                step_no = self._step_no_from_query(query)
                if step_no is not None and 1 <= step_no <= len(sc["steps"]):
                    step = sc["steps"][step_no - 1]
                if step is None:
                    # 无步序标记（子代理独立测试直调）：取首个含该工具的 step
                    for s in sc["steps"]:
                        if s["tool"] in tool_names:
                            step = s
                            break
                if step is not None and step["tool"] in tool_names:
                    # 子代理上下文：本步工具
                    if _has_tool_result(messages):
                        return AssistantMessage(role="assistant", content=sc["final"], finish_reason="stop")
                    return AssistantMessage(
                        role="assistant",
                        content="",
                        tool_calls=[
                            ToolCall(
                                id="call_1",
                                type="function",
                                name=step["tool"],
                                arguments=self._tool_args(
                                    sc,
                                    step))
                        ],
                        finish_reason="tool_calls",
                    )
            if sc.get("tool") and sc["tool"] in tool_names:
                # 子代理上下文：挂了引擎工具；回执 content 含引擎结果 JSON
                # （engine_version 特征键）→ 收尾
                if _has_tool_result(messages):
                    return AssistantMessage(role="assistant", content=sc["final"], finish_reason="stop")
                return AssistantMessage(
                    role="assistant",
                    content="",
                    tool_calls=[
                        ToolCall(id="call_1", type="function", name=sc["tool"], arguments=self._tool_args(sc))
                    ],
                    finish_reason="tool_calls",
                )
            # 主 Agent 上下文：task_tool + request_human_review + submit_final_result。
            # TaskTool 的回执 content 是子代理 answer 文本（无稳定特征键），
            # 状态机按 tool 回执计数推进（框架每轮 tool_call 后必有 1 条回执）：
            # 0 → 委派子代理；1 → （有 final_result 声明时）submit_final_result /
            #     （有 review_question 时）request_human_review；≥2 → 最终 answer。
            # FEAT-44：steps 多段委派剧本（跨场景串联）——第 i 条回执后委派 steps[i]，
            # 全部委派完成 →（final_result/review_question 分支）或直接收尾。
            n_results = _tool_result_count(messages)
            steps = sc.get("steps")
            if steps:
                if n_results < len(steps):
                    step = steps[n_results]
                    return AssistantMessage(
                        role="assistant",
                        content="",
                        tool_calls=[
                            ToolCall(
                                id=f"call_{n_results + 1}",
                                type="function",
                                name="task_tool",
                                arguments=_json.dumps(
                                    {"subagent_type": step["subagent"],
                                     "task_description": f"{query}（第{n_results + 1}步：{step['tool']}）"},
                                    ensure_ascii=False,
                                ),
                            )
                        ],
                        finish_reason="tool_calls",
                    )
                return AssistantMessage(role="assistant", content=sc["final"], finish_reason="stop")
            if n_results == 0:
                return AssistantMessage(
                    role="assistant",
                    content="",
                    tool_calls=[
                        ToolCall(
                            id="call_1",
                            type="function",
                            name="task_tool",
                            arguments=_json.dumps(
                                {"subagent_type": sc["subagent"], "task_description": query}, ensure_ascii=False
                            ),
                        )
                    ],
                    finish_reason="tool_calls",
                )
            if n_results == 1 and "submit_final_result" in tool_names and sc.get("final_result"):
                # FEAT-39 S3：委派结果已回 → 结构化最终采用声明（评分链优先依据）
                return AssistantMessage(
                    role="assistant",
                    content="",
                    tool_calls=[
                        ToolCall(
                            id="call_final",
                            type="function",
                            name="submit_final_result",
                            arguments=_json.dumps(sc["final_result"], ensure_ascii=False),
                        )
                    ],
                    finish_reason="tool_calls",
                )
            if n_results == 1 and "request_human_review" in tool_names and sc.get("review_question"):
                # 委派结果已回 → 提请人工复核（CR-006：处置须人工确认）
                return AssistantMessage(
                    role="assistant",
                    content="",
                    tool_calls=[
                        ToolCall(
                            id="call_review",
                            type="function",
                            name="request_human_review",
                            arguments=_json.dumps(
                                {
                                    "question": sc["review_question"],
                                    "context": f"engine={sc['tool']}",
                                    "options": ["可售资产变现", "支出调整", "豁免申请"],
                                },
                                ensure_ascii=False,
                            ),
                        )
                    ],
                    finish_reason="tool_calls",
                )
            return AssistantMessage(role="assistant", content=sc["final"], finish_reason="stop")
        text = self._reply_text(query)
        return AssistantMessage(
            role="assistant", content=text, reasoning_content=f"[mock_llm] 分析请求：{query[:60]}"
        )

    async def invoke(self, messages, *, tools=None, **kwargs):
        query = self._extract_query(messages)
        return self._reply_msg(messages, tools, query)

    async def stream(self, messages, *, tools=None, **kwargs):
        query = self._extract_query(messages)
        msg = self._reply_msg(messages, tools, query)
        reasoning = f"[mock_llm] 分析请求：{query[:60]}"
        # reasoning 先行（模型思考），再分片正文
        for i in range(0, len(reasoning), 12):
            yield AssistantMessageChunk(role="assistant", content="", reasoning_content=reasoning[i: i + 12])
        if msg.tool_calls:
            yield AssistantMessageChunk(
                role="assistant", content="", tool_calls=msg.tool_calls, finish_reason="tool_calls"
            )
            return
        for i in range(0, len(msg.content or ""), 12):
            yield AssistantMessageChunk(role="assistant", content=msg.content[i: i + 12])

    async def generate_image(self, *args, **kwargs):  # pragma: no cover
        raise NotImplementedError("mock_llm 不支持图像生成")

    async def generate_speech(self, *args, **kwargs):  # pragma: no cover
        raise NotImplementedError("mock_llm 不支持语音生成")

    async def generate_video(self, *args, **kwargs):  # pragma: no cover
        raise NotImplementedError("mock_llm 不支持视频生成")

    @staticmethod
    def _extract_query(messages) -> str:
        """取最后一条 user 消息（R31 续接 run 语义）。

        openjiuwen InMemoryCheckpointer 按 conversation_id 恢复前一 run 的
        ReAct 历史：续接 run 的消息流 = 旧消息 + 新 enriched query（含
        [人工已答复 标记）。取首条会拿到原始 query（无标记），导致答复
        续接分支失效；取末条才能驱动剧本状态机按续接语义收尾。
        单 run（无历史恢复）时首末同为一条，行为不变。
        """
        if isinstance(messages, str):
            return messages
        last = ""
        for m in messages or []:
            if isinstance(m, dict) and m.get("role") == "user":
                last = str(m.get("content", ""))
                continue
            content = getattr(m, "content", None)
            role = getattr(m, "role", None)
            if role == "user" and content:
                last = str(content)
        return last

    def _reply_text(self, query: str) -> str:
        if self._script:
            return self._script
        return (
            "[mock_llm 模拟事件] 已接收任务："
            + (query[:80] if query else "（空）")
            + "。本回复由脚本化 Mock 模型生成，用于演示协议与事件真实性，不代表真实模型推理。权威数值请以确定性引擎输出为准。"
        )


def _has_tool_result(messages) -> bool:
    """消息流中是否存在 tool 回执（role=tool）。"""
    for m in messages or []:
        role = m.get("role") if isinstance(m, dict) else getattr(m, "role", None)
        if role == "tool":
            return True
    return False


def _tool_result_count(messages) -> int:
    """消息流中 tool 回执（role=tool）数量（主 Agent 场景状态机推进依据）。"""
    n = 0
    for m in messages or []:
        role = m.get("role") if isinstance(m, dict) else getattr(m, "role", None)
        if role == "tool":
            n += 1
    return n


def _review_answer_receipt(messages) -> str:
    """人工复核"已答复"回执内容（续接信号；无则空串）。

    R42/P1-B：人工交接改为 SDK 工具中断后，续接 run 不追加新的 user 消息
    （原地重放被中断的 request_human_review 并写已答复回执），mock 剧本
    不能只靠 query 里的 [人工已答复 标记判断续接，须同时识别回执本身。
    """
    import json

    for m in messages or []:
        role = m.get("role") if isinstance(m, dict) else getattr(m, "role", None)
        if role != "tool":
            continue
        content = m.get("content") if isinstance(m, dict) else getattr(m, "content", None)
        text = content if isinstance(content, str) else json.dumps(content, ensure_ascii=False, default=str)
        if "request_human_review" in text and '"answered": true' in text:
            return text
    return ""


def build_mock_model(script: str | None = None) -> Model:
    """构造离线 mock 模型：直接注入脚本化客户端，不落地任何厂商 provider / 密钥。

    mock 模式不发起真实 LLM 调用，故用 model_construct 跳过 provider 校验，
    避免在源码/配置中硬编码具体厂商名；provider 与密钥仅保留占位符。
    """
    cfg = ModelClientConfig.model_construct(
        client_id="pba-mock-client",
        client_provider="__YOUR_LLM_PROVIDER__",
        api_key="__YOUR_API_KEY__",
        api_base="http://127.0.0.1:9",
        verify_ssl=False,
    )
    request_cfg = ModelRequestConfig(model_name="mock-llm")
    m = Model.__new__(Model)
    m.model_config = request_cfg
    m.model_client_config = cfg
    # SDK Model 无公开 client 注入入口，按属性名动态挂载（升级需同步核对）
    setattr(m, "_client", ScriptedMockClient(request_cfg, cfg, script=script))
    return m


def build_real_model() -> Model:
    """real_llm：从设置读密钥；未配置抛错（REQ-0070：显式不可用，不静默回退）。"""
    s = get_settings()
    # R11/N01：调用可用性方法，不能用方法对象本身做真值判断（绑定方法恒为真）
    if not s.real_llm_available():
        raise RuntimeError("real_llm 模式未配置完整（PBA_REAL_LLM_API_KEY/BASE_URL/MODEL），显式不可用；请使用 mock_llm 或配置密钥")
    from openjiuwen.core.foundation.llm.model import init_model

    return init_model(
        provider=s.real_llm_provider,
        model_name=s.real_llm_model,
        api_key=s.real_llm_api_key,
        api_base=s.real_llm_base_url,
    )


async def migrate_legacy_agent_state_keys(task_id: str) -> dict:
    """FEAT-20261028-50 S6：存量随机 Agent ID 状态键迁移（R35 §4）。

    修复上线前同会话可能存在多个随机 UUID 的 agent 状态键
    （`task-<id>:agent:<uuid>:agent_state_blobs`）。规则：
    - 目标键（pba-main）已存在 → 幂等跳过（不覆盖）；
    - 恰一个历史键 → 复制到目标键（可验证绑定：该键即本会话唯一历史）；
    - 多个历史键 → 不凭"最新/第一条"随意选（R35 明示），标
      `status=needs_evidence` 待补证并保留审计（列出候选键），不迁移；
    - 无历史键 → `status=nothing_to_migrate`（正常新任务）。

    返回审计记录 dict（含决策、候选键、目标键）。幂等可重入。
    """
    from openjiuwen.core.session.checkpointer import CheckpointerFactory, SESSION_NAMESPACE_AGENT

    cp_obj = CheckpointerFactory.get_checkpointer()
    agent_storage = getattr(cp_obj, "_agent_storage", None)
    if agent_storage is None:
        return {"task_id": task_id, "status": "unsupported_checkpointer", "migrated": False}
    session_id = f"task-{task_id}"
    target_blob = f"{session_id}:{SESSION_NAMESPACE_AGENT}:{MAIN_AGENT_RECOVERY_ID}:agent_state_blobs"
    target_type = f"{session_id}:{SESSION_NAMESPACE_AGENT}:{MAIN_AGENT_RECOVERY_ID}:agent_state_blobs_dump_type"

    # SDK AgentStorage 未公开 KV 访问器，按属性名取用（SDK 升级需同步核对）
    kv_store = getattr(agent_storage, "_kv_store")

    async def _exists(key: str) -> bool:
        pipeline = kv_store.pipeline()
        await pipeline.exists(key)
        res = await pipeline.execute()
        return bool(res and res[0])

    async def _get(key: str):
        pipeline = kv_store.pipeline()
        await pipeline.get(key)
        res = await pipeline.execute()
        return res[0] if res else None

    async def _set(key: str, value) -> None:
        pipeline = kv_store.pipeline()
        await pipeline.set(key, value)
        await pipeline.execute()

    if await _exists(target_blob):
        return {"task_id": task_id, "status": "already_stable", "migrated": False, "target_key": target_blob}

    # 枚举本会话全部 agent 状态键（get_by_prefix 前缀扫描；
    # 键空间仅本会话，量级：每角色 2 键 + 存量随机键）
    try:
        prefix = f"{session_id}:agent:"
        all_pairs = await kv_store.get_by_prefix(prefix)
        keys = [k for k in all_pairs if isinstance(k, str) and k.endswith(":agent_state_blobs")]
    except Exception:  # noqa: BLE001 - 接口不可用时诚实返回待补证
        return {"task_id": task_id, "status": "needs_evidence", "migrated": False,
                "reason": "kv 前缀枚举不可用，无法定位历史键", "target_key": target_blob}

    legacy = [k for k in keys if k != target_blob]
    if not legacy:
        return {"task_id": task_id, "status": "nothing_to_migrate", "migrated": False, "target_key": target_blob}
    if len(legacy) > 1:
        # R35 §4：不能随意选第一条或最新一条；标待补证保留审计
        return {"task_id": task_id, "status": "needs_evidence", "migrated": False,
                "candidate_keys": legacy, "target_key": target_blob,
                "reason": "多个历史随机 Agent 状态键，须按原 run/产物来源绑定或补证后迁移"}
    src_blob = legacy[0]
    src_type = src_blob[: -len("agent_state_blobs")] + "agent_state_blobs_dump_type"
    blob_val = await _get(src_blob)
    type_val = await _get(src_type)
    if blob_val is None:
        return {"task_id": task_id, "status": "needs_evidence", "migrated": False,
                "candidate_keys": legacy, "target_key": target_blob,
                "reason": "历史键无 blob 值（状态损坏）"}
    await _set(target_blob, blob_val)
    if type_val is not None:
        await _set(target_type, type_val)
    return {"task_id": task_id, "status": "migrated", "migrated": True,
            "source_key": src_blob, "target_key": target_blob}


def _real_llm_compat_key() -> str:
    """FEAT-20261028-50 S2：real_llm 兼容配置键（受控工厂缓存键）。

    FEAT-20261028-51 S2（R36 P2 修正）：兼容键补充凭据 SHA256 指纹。
    R36/FACTORY-CREDENTIAL-ROTATION 证实——凭据轮换（A→B，同
    provider/model/base）后旧键不变 → 缓存命中 → 复用绑定旧凭据的
    Model 实例 → 下一实际请求仍用旧凭据，与 FEAT-50 spec S2
    "凭据轮换先失效重建"的承诺不符。

    指纹为 SHA256 前 12 hex（非明文）：不入日志/manifest/公开 ID
    （R36 §4 边界）。恢复身份仍由 AgentCard.id（pba-main 等稳定 ID）
    承担，与本键无关——凭据变化不漂移恢复身份的 R35 合同保持。
    """
    s = get_settings()
    cred_fingerprint = ""
    if s.real_llm_api_key:
        cred_fingerprint = hashlib.sha256(s.real_llm_api_key.encode("utf-8")).hexdigest()[:12]
    return f"{s.real_llm_provider}|{s.real_llm_model}|{s.real_llm_base_url}|{cred_fingerprint}"


async def _close_stale_real_llm_connections(stale_agent: Any) -> None:
    """FEAT-20261028-51 S2：凭据代际失效后关闭旧实例底层连接（受控刷新）。

    键变化（凭据/模型/provider/base）重建时调用：旧 Model 实例的
    连接池绑旧凭据，不关闭则进程内残留双池（连接泄漏 + 旧凭据通道
    存活）。Best-effort——关闭失败不阻断重建（新实例已按新配置装配），
    SDK 连接最终随 GC 回收兜底。
    """
    try:
        client = getattr(getattr(stale_agent, "model", None), "_client", None)
        if client is None:
            return
        aclose = getattr(client, "aclose_connections", None)
        if callable(aclose):
            await aclose()
    except Exception:  # noqa: BLE001 - best-effort 清理，不阻断重建
        pass


def _close_stale_real_llm_connections_nowait(stale_agent: Any) -> None:
    """同步入口：在无事件循环或运行中的循环里安全调度关闭（尽力而为）。"""
    try:
        asyncio.get_running_loop()
    except RuntimeError:
        # 无运行循环（同步装配上下文）：直接丢弃引用，GC 兜底
        return
    # 已有运行循环：从同步函数不能直接 await——fire-and-forget 由
    # 后台任务承载；关闭失败仅影响连接回收及时性，不影响凭据消费
    # 正确性（新实例已按新凭据装配，旧实例已脱离缓存）。
    try:
        loop = asyncio.get_running_loop()
        loop.create_task(_close_stale_real_llm_connections(stale_agent))
    except Exception:  # noqa: BLE001
        pass


def assemble_agent(model_mode: str | None = None, mock_script: str | None = None) -> tuple[Any, str]:
    """装配 1主9子 DeepAgent。返回 (agent, model_mode)。

    openjiuwen 0.1.19 全局资源注册表（runner/__global__ tag）限制：同进程第二次
    装配新 DeepAgent 实例的首次流式会挂起。因此 mock_llm agent 按脚本缓存单例，
    会话隔离由 stream 层唯一 conversation_id（task-{id}）承载，检查点互不串扰。

    FEAT-20261028-50 S2（R35 §5.2）：real_llm 同样受控缓存——按兼容配置键
    （provider/model/api_base）复用实例；键变化（模型配置升级）时旧实例
    失效重建（凭据轮换属同键，不重建）。S1 稳定恢复 ID 下无管理地重复
    装配会与 SDK 全局注册冲突（重复注册同 ID 首次流式挂起），受控工厂
    消除该风险；恢复 ID 与运行配置解耦，凭据变化不漂移恢复身份。

    R34 P1-2：装配前幂等挂载 SQLite 持久检查点（CheckpointerFactory 全局
    默认）——SDK 会话状态（ReAct 消息/工具回执历史）跨进程恢复，新进程
    续接 run 时 pre_run() 从盘读回，模型输入含前次真实工具产物。
    """
    global _MOCK_AGENT_CACHE, _REAL_AGENT_CACHE

    ensure_persistent_checkpointer()
    mode = model_mode or get_settings().model_mode
    if mode == MODEL_MODE_REAL:
        compat = _real_llm_compat_key()
        if _REAL_AGENT_CACHE is not None and _REAL_AGENT_CACHE[0] == compat:
            return _REAL_AGENT_CACHE[1], mode
        if _REAL_AGENT_CACHE is not None and _REAL_AGENT_CACHE[0] != compat:
            # FEAT-20261028-51 S2（R36 P2）：兼容键变化（凭据代际/模型/
            # provider/base）→ 旧实例失效重建 + 旧客户端连接受控关闭
            # （不残留绑定旧凭据的连接池）。凭据轮换不再"同键不重建"
            # ——R36 证实该口径下旧凭据被下一请求继续消费。
            stale_agent = _REAL_AGENT_CACHE[1]
            _REAL_AGENT_CACHE = None
            _close_stale_real_llm_connections_nowait(stale_agent)
        agent = _create_deep_agent_instance(build_real_model())
        _REAL_AGENT_CACHE = (compat, agent)
    else:
        mode = MODEL_MODE_MOCK
        cache_key = mock_script or ""
        if _MOCK_AGENT_CACHE is not None and _MOCK_AGENT_CACHE[0] == cache_key:
            return _MOCK_AGENT_CACHE[1], mode
        if _MOCK_AGENT_CACHE is not None and _MOCK_AGENT_CACHE[0] != cache_key:
            raise RuntimeError("mock_llm agent 已按其他脚本装配；同进程内切换脚本需重启服务（openjiuwen 全局注册表限制）")
        agent = _create_deep_agent_instance(build_mock_model(script=mock_script))
        _MOCK_AGENT_CACHE = (cache_key, agent)
    return agent, mode


_MOCK_AGENT_CACHE: tuple[str, Any] | None = None
# FEAT-20261028-50 S2：real_llm 受控缓存（compat_key, agent）
_REAL_AGENT_CACHE: tuple[str, Any] | None = None


# FEAT-20261028-52 W9（R38/BUILTIN-TOOL-SCOPE-BYPASS）：封通用执行面。
# openjiuwen 工厂默认通过 SkillUseRail(include_tools=True) 在无 SysOperationRail
# 的宿主上注册 read_file/bash 兜底工具（factory._make_skill_rail），且
# DeepAgent.create_subagent 对未携带 sys_operation 的子代理 spec 默认 resolve
# 新 LOCAL sysop —— 业务主/子 Agent 因此获得通用 shell/文件/代码工具，
# 绕过 client 范围守卫（R38 实证：bash 只读 SQLite 读取范围外客户行数）。
# 修复三件套（服务端权限，不依赖提示词）：
#   1. 主/子 Agent 用户 rail 显式传入 SkillUseRail(include_tools=False)——
#      工厂 _already_provided 检测到用户 SkillUseRail 后不再自动注入默认
#      SkillUseRail（include_tools=True 的注入源被关闭）；
#   2. 不挂 SysOperationRail（read/write/edit/glob/grep/bash/powershell
#      全家不注册）；
#   3. 显式传入只读 sys_operation：LOCAL + sandbox_root 锁定 skills 目录 +
#      shell_allowlist 空表（SkillUseRail 加载 SKILL.md 需要文件系统读；
#      rail.set_sys_operation 由 DeepAgent 以 config.sys_operation 注入）。
# 子代理经 create_subagent 继承 spec.sys_operation（同一只读实例），
# 且子代理 rails 携带自己的 include_tools=False SkillUseRail。
_SKILL_READONLY_SYSCARD_ID = "pba-skill-readonly-sysop"
# FEAT-20261029-55 L1：直接取解析结果（不回推 workspace/"skills"），
# 使 PBA_SKILLS_DIR 指向非 <workspace>/skills 布局时仍正确。
_SKILLS_DIR = skill_paths.skills_root()


def _skill_readonly_sys_operation() -> "Any":
    """只读 sys_operation（Skills SKILL.md 加载专用，单例复用）。

    - sandbox_root 仅 pba_backend/skills（cwd 无关）；
    - restrict_to_sandbox=True（fs 拒绝目录外路径）；
    - shell_allowlist=[]（任何命令前缀都不匹配 → 全部拒绝）。
    """
    from openjiuwen.core.sys_operation.base import OperationMode
    from openjiuwen.core.sys_operation.config import LocalWorkConfig
    from openjiuwen.core.sys_operation.sys_operation import SysOperationCard
    from openjiuwen.core.runner.runner import Runner

    sysop_id = f"{_SKILL_READONLY_SYSCARD_ID}@{SKILLS_WORKSPACE_ROOT}"
    existing = Runner.resource_mgr.get_sys_operation(sysop_id)
    if existing is not None:
        return existing
    card = SysOperationCard(
        id=sysop_id,
        mode=OperationMode.LOCAL,
        work_config=LocalWorkConfig(
            shell_allowlist=[],
            sandbox_root=[str(_SKILLS_DIR)],
            restrict_to_sandbox=True,
        ),
    )
    add_result = Runner.resource_mgr.add_sys_operation(card)
    if add_result.is_err():  # 并发装配竞态：读回已注册实例
        existing = Runner.resource_mgr.get_sys_operation(sysop_id)
        if existing is not None:
            return existing
    resolved = Runner.resource_mgr.get_sys_operation(sysop_id)
    if resolved is None:
        raise RuntimeError("只读 sys_operation 注册失败（Skills 加载不可用）")
    return resolved


def _make_skill_rail_no_tools(
    skills_dirs: list[str] | str | None = None,
    enabled_skills: list[str] | None = None,
) -> "Any":
    """用户 SkillUseRail（include_tools=False）：只注入 Skills 提示词与
    skill_tool 读工具，不注册 read_file/bash 兜底（W9 关闭注入源）。

    L6：子代理传入**自己的分组目录**（``skills/SAxx``，必要时追加
    ``skills/shared``），主 Agent 传 Skill 根目录递归发现全部 Skill；
    ``enabled_skills`` 作白名单双保险（SDK ``_filter_skills`` 真过滤）。
    """
    from openjiuwen.harness.rails.skills import SkillUseRail

    resolved = skills_dirs if skills_dirs else str(_SKILLS_DIR)
    return SkillUseRail(
        skills_dir=resolved,
        skill_mode="all",
        include_tools=False,
        enabled_skills=enabled_skills or None,
    )


def _resolved_subagent_tools(subagent_id: str) -> list[Any]:
    """受控解析点：按子代理允许的静态工具名经 provider 注册表解析。

    R43/E（REQ-0011/0012/0083）：依赖校验（``skill_contract.tool_names``）与
    实际装配必须同源——注册同名替代 provider 时挂载的是解析结果，而不是
    静态 ``SUBAGENT_TOOLS`` 里的旧对象；provider 缺失时显式装配失败
    （KeyError 携带逻辑名），不静默挂一个"永远无法执行"的技能面。
    """
    from . import tool_catalog

    resolved: list[Any] = []
    for tool_obj in SUBAGENT_TOOLS.get(subagent_id, []):
        name = getattr(getattr(tool_obj, "card", None), "name", "")
        resolved.append(tool_catalog.resolve(name) if name else tool_obj)
    return resolved


def _create_deep_agent_instance(model: Model) -> Any:
    _patch_rw_lock_task_ownership()
    # W9：只读 sysop 单例（Skills 加载文件读），主/子共享。
    skill_sysop = _skill_readonly_sys_operation()
    subagent_configs = [
        SubAgentConfig(
            # FEAT-20261028-50 S1：显式稳定恢复 ID（SDK 持久化键合同）。
            # 不传 id 时 BaseCard 默认 uuid4 → 每次装配 ID 漂移 → 新进程
            # 检查点恢复键不命中（R35 P1 根因）。
            agent_card=AgentCard(
                id=AGENT_RECOVERY_IDS[sa["id"]],
                name=sa["name"],
                description=sa["title"],
            ),
            system_prompt=_SUBAGENT_PROMPTS[sa["id"]],
            tools=[
                *_resolved_subagent_tools(sa["id"]),
                *_skill_script_tools(_SKILLS_BY_SUBAGENT.get(sa["id"]) or []),
            ],
            # W9：子代理 rails 显式携带 include_tools=False 的 SkillUseRail
            # （create_subagent 重新 create_deep_agent 时工厂不再注入默认
            # SkillUseRail），SubagentBridgeRail 保持工具事件回写父流。
            # L6：只加载自己的分组目录（SAxx + 必要时 shared），并用
            # enabled_skills 白名单双保险——不再全员共享包根。
            rails=[
                SubagentBridgeRail(),
                _make_skill_rail_no_tools(
                    _subagent_skill_dirs(sa["id"]),
                    _SKILLS_BY_SUBAGENT.get(sa["id"]) or None,
                ),
            ],
            # FEAT-20261026-46 S1：子代理挂自己 registry skills——锁定 SDK
            # create_subagent 把 spec.skills 透传 create_deep_agent，非空即
            # 真实挂载 SkillUseRail（skills_dir 从 workspace 的 skills 节点推导，
            # 传绝对 workspace 根避免默认 ./sub_agents 的 cwd 依赖）。
            skills=_SKILLS_BY_SUBAGENT.get(sa["id"]) or None,
            workspace=str(SKILLS_WORKSPACE_ROOT),
            # W9：子代理显式继承只读 sysop（create_subagent 只在 spec.workspace
            # 同设时采纳 spec.sys_operation，否则为子代理新建 LOCAL sysop——
            # 锁定继承，杜绝子代理获得默认 shell/文件面）。
            sys_operation=skill_sysop,
        )
        for sa in SUBAGENTS
    ]
    return create_deep_agent(
        model,
        # FEAT-20261028-50 S1：主 Agent 同样显式稳定恢复 ID（pba-main）。
        card=AgentCard(
            id=MAIN_AGENT_RECOVERY_ID,
            name=MAIN_AGENT["name"],
            description=MAIN_AGENT["role"],
        ),
        system_prompt=_MAIN_PROMPT,
        subagents=subagent_configs,
        # 主 Agent 专属工具：人工交接（CR-006 处置须人工确认；G13 pb.human_wait.v1
        # 触发源）+ 最终采用声明（FEAT-39 S3：pb.final_result.v1 触发源，结构化
        # 最终交付产物）。引擎工具不挂主 Agent（委派合同：主 Agent 只委派，SA 执行）。
        tools=[request_human_review_tool, submit_final_result_tool],
        rails=[ParentBridgeRail(), _make_skill_rail_no_tools()],
        max_iterations=10,
        # FEAT-20261026-46 S1：主 Agent 真实 Skills 装配——workspace 指向
        # pba_backend 包根（含 skills/ 14 个 SKILL.md），enable_skill_discovery
        # 让工厂挂载 SkillUseRail 并把全部 14 个 Skill 注入主 Agent 提示词
        # （skill_mode="all"），skills 列表同时登记受控技能名。
        # W9：用户 rails 已含 include_tools=False SkillUseRail——工厂跳过
        # 默认 SkillUseRail（include_tools=True 注入源）。
        workspace=str(SKILLS_WORKSPACE_ROOT),
        skills=list(_ALL_SKILL_NAMES),
        enable_skill_discovery=True,
        # W9：显式只读 sysop（Skills SKILL.md 文件读）；不挂 SysOperationRail
        # ——config.sys_operation 仅供 rail 文件读，不注册任何通用执行工具。
        sys_operation=skill_sysop,
    )
