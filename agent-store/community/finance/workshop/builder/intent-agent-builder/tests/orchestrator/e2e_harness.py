"""FEAT-005 / T003 E2E 验收公共基建（TEST-003）。

五进程真实装配形态（所有者决策②；PR #27 评审修正后四个下游全部真实）：

- Orchestrator：测试进程内真实装配（``assemble``），决策层注入规则/脚本引擎
  （``ScriptedDecisionEngine``，确定性），运行控制为真实 ``RunControlBridge``
  子类（仅注入测试必需的 RunConfig：候选实例入口模块与 PYTHONPATH——生产
  形态由受信调用方提供运行配置，见 ``deployment.runner.RunConfig``）；
- 四个专业 Agent 的真实服务端以**独立子进程**运行：Intent Ingestion 与
  Intent Agent Developer 经本期 A2A 薄绑定进程入口（``deployment/slots.py``
  启动计划原样取用），Data Factory 经既有 ``--serve-a2a`` 入口，Evaluation
  经既有 ``python -m evaluation_agent --config <yaml>`` 入口（PR #28 DF-01
  修复后真实参与：派发携带 ``evaluation_task`` 结构化输入，终态携带结论
  Data Part + Result/Report 相对引用）；
- 评测材料（标准清单/测试集）为**用户材料**：经受信调用方语义预登记进
  Session ``material_refs``（真实持久化层），经
  ``assemble_evaluation_task`` 的用户材料通道进入评测任务——/query 消息
  材料入口尚未实现（登记为 DF-02，回 Orchestrator FEAT-002）；
- 候选实例：运行控制真实拉起的 ``tests.orchestrator.e2e_candidate`` 进程
  （确定性判定）；其判定档位由 E2E 桥在每次拉起时读取**本轮产物内容**
  （修正标记）经运行配置环境白名单派生——模拟"产物质量决定评测结果"，
  评测执行/指标/报告全为真实 Evaluation；
- Ingestion/Developer 的真实业务调用需要 LLM：经确定性 E2E 模型服务端
  （``e2e_model_server.py``，tool_calls 脚本驱动真实技能链）注入，无凭据、
  无网络依赖。

Windows 端口/子进程抖动按 deployment 既有缓解模式：端口保留集互斥
（port+1 派生端点一并保留）、就绪等待、候选实例端口分配避开全部静态端口。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import os
import secrets
import socket
import subprocess
import sys
import uuid
from pathlib import Path
from typing import Any

import httpx
from finance_builder_base.runtime import spawn_process

from deployment.config import DeploymentConfig
from deployment.runner import RunConfig
from deployment.slots import ADAPTERS, subprocess_environ
from orchestrator.a2a.run_control import RunControlBridge
from transport_policy import loopback_service_url

AGENT_ROOT = Path(__file__).resolve().parents[2]
REPO_ROOT = Path(__file__).resolve().parents[6]
SRC_ROOTS = (
    AGENT_ROOT / "src",
    AGENT_ROOT.parent / "base" / "src",
    AGENT_ROOT / "src" / "intent-agent-developer",
)
#: 候选实例子进程的导入路径：AGENT_ROOT 使 ``tests.orchestrator.e2e_candidate``
#: 可导入（tests 为 package），其余为业务源码根。
CANDIDATE_PYTHONPATH: tuple[str, ...] = tuple(str(p) for p in (AGENT_ROOT, *SRC_ROOTS))
EVIDENCE_DIR = REPO_ROOT / ".specify" / "orchestrator-FEAT-005" / "evidence"
E2E_MODEL_SERVER = AGENT_ROOT / "tests" / "orchestrator" / "e2e_model_server.py"
CANDIDATE_ENTRY_MODULE = "tests.orchestrator.e2e_candidate"

#: 候选实例凭据环境变量名（测试占位，值只经运行配置白名单注入子进程）。
CANDIDATE_CREDENTIAL_ENV = "ORCHESTRATOR_E2E_CANDIDATE_LLM_API_KEY"
CANDIDATE_SECRET = "__YOUR_API_KEY__"
#: 真实 Evaluation 服务端子进程凭据（测试占位）。
EVALUATION_CREDENTIAL_ENV = "ORCHESTRATOR_E2E_EVALUATION_LLM_API_KEY"
EVALUATION_SECRET = "__YOUR_TOKEN__"

#: 评测用户材料（工作区相对引用）：标准 Intent 清单与测试集。
CATALOG_LOCATOR = "requirements/catalog.json"
TESTSET_LOCATOR = "testsets/ts-artifact-regression.json"
TESTSET_ID = "artifact-regression"
#: 候选产物内容中的修正标记（E2E 桥据此派生候选判定档位）。
CORRECTED_ARTIFACT_MARKER = "E2E-CORRECTED"

#: Data Factory 数据阶段载荷。检查器沿用生产默认 LLM 形态，但 E2E 子进程
#: 使用本文件注入的确定性本地模型服务，不访问外部网络。
E2E_DATA_FACTORY_INSPECTION_KEY = "__YOUR_API_KEY__"
DATA_STAGE_PAYLOAD = {
    "run_mode": "data_inspection",
    "intent_catalog": "data/catalog.csv",
    "sample_set": "data/samples.xlsx",
    "inspection_config": "data/inspection.json",
    "environment_config": {
        "work_dir": "data/out",
        "inspection_llm": {"api_key": E2E_DATA_FACTORY_INSPECTION_KEY},
    },
}

#: Data Factory reads task files only from the trusted AgentMessage workspace-path
#: channel.  The JSON operation envelope remains the goal, but is not a substitute
#: for these file references.
DATA_STAGE_MATERIAL_REFS = (
    {"kind": "workspace-path", "locator": "data/catalog.csv"},
    {"kind": "workspace-path", "locator": "data/samples.xlsx"},
    {"kind": "workspace-path", "locator": "data/inspection.json"},
)


_TEST_PORT_MIN = 20_000
_TEST_PORT_MAX = 45_000


def _bind_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        try:
            sock.bind(("127.0.0.1", port))
        except OSError:
            return False
        return True


class PortReservations:
    """端口保留集互斥（含 port+1 派生端点），防 Windows 端口抢占。"""

    def __init__(self) -> None:
        self._reserved: set[int] = set()

    def take(self, *, with_next: bool = False) -> int:
        # ``bind(..., 0)`` 通常从 Windows 的动态端口段挑选端口。套接字关闭后，
        # 该端口可能立刻被其他客户端抢占，导致稍后 uvicorn/A2A 实际绑定失败。
        # 测试服务显式使用受控非临时端口区间，并在返回前逐个验证所需端口。
        for _ in range(100):
            port = _TEST_PORT_MIN + secrets.randbelow(_TEST_PORT_MAX - _TEST_PORT_MIN)
            candidates = {port, port + 1} if with_next else {port}
            if port + 1 > 65535 or self._reserved & candidates:
                continue
            if not all(_bind_free(candidate) for candidate in candidates):
                continue
            self._reserved.update(candidates)
            return port
        raise RuntimeError("no free port available")

    @property
    def all(self) -> tuple[int, ...]:
        return tuple(sorted(self._reserved))


def write_workspace_materials(workspace: Path) -> None:
    """预置会话工作区输入材料：清单 CSV、数据阶段输入与评测用户材料。

    PR #27 评审修正（Major B）：**不预制候选产物**——``agents/`` 由真实
    Developer（确定性模型服务端脚本驱动真实技能链）在本轮生成。
    评测材料（``requirements/catalog.json`` 标准清单、``testsets/`` 测试集）
    是用户材料：经受信调用方语义预登记进 Session ``material_refs`` 后由
    ``assemble_evaluation_task`` 的用户材料通道进入评测任务。
    测试集标识携带归因关键词（``artifact``）：未达标轮的报告内容据此被
    FEAT-004 关键词计分确定性归类为产物问题（接口先行形态）。
    """
    from openpyxl import Workbook

    requirements = workspace / "requirements"
    requirements.mkdir(parents=True)
    ingestion_catalog_path = requirements / "intents.csv"
    with ingestion_catalog_path.open("w", encoding="utf-8-sig", newline="") as fh:
        fh.write("intent_name,intent_description,layer\n卡业务,银行卡相关服务,卡业务\n")
    catalog_path = workspace / "requirements" / "catalog.json"
    catalog_path.write_text(
        json.dumps(
            {
                "version": "c1",
                "intents": [
                    {"name": "账单查询", "description": "查询账单"},
                    {"name": "转账", "description": "转账汇款"},
                    {"name": "余额查询", "description": "查询余额"},
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    testset = workspace / TESTSET_LOCATOR
    testset.parent.mkdir(parents=True)
    testset.write_text(
        json.dumps(
            {
                "testset_id": TESTSET_ID,
                "version": "v1",
                "samples": [
                    {
                        "sample_id": "s1",
                        "query": "查账单",
                        "expected_intents": ["账单查询"],
                    },
                    {
                        "sample_id": "s2",
                        "query": "我要转账",
                        "expected_intents": ["转账"],
                    },
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    (workspace / "testsets" / "catalog_alignment_report.json").write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    # The real Intent Ingestion action consumes this exact
                    # fixture file, so the alignment report must use its
                    # identity rather than the separate Evaluation catalog.
                    "locator": "requirements/intents.csv",
                    "sha256": hashlib.sha256(ingestion_catalog_path.read_bytes()).hexdigest(),
                },
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    data_dir = workspace / "data"
    data_dir.mkdir()
    (data_dir / "catalog.csv").write_text("intent_name,intent_description\npay_bill,Pay a bill\n", encoding="utf-8")
    workbook = Workbook()
    sheet = workbook.active
    sheet.append(["query", "context", "intentlist"])
    sheet.append(["how to pay", "", '["pay_bill"]'])
    workbook.save(data_dir / "samples.xlsx")
    (data_dir / "inspection.json").write_text(json.dumps({"prompt": "check", "checker": "mock"}), encoding="utf-8")


def discover_artifact(workspace: Path) -> str | None:
    """工作区 ``agents/`` 下最新产物目录的工作区相对引用（无产物返回 None）。

    用于规则引擎脚本的可调用步骤：在构建阶段之后的决策时点发现本轮真实
    生成的产物（多个产物取名称排序最后者——artifact_id 为时间戳，序即新）。
    """
    root = workspace / "agents"
    if not root.is_dir():
        return None
    candidates = sorted(item.name for item in root.iterdir() if item.is_dir())
    if not candidates:
        return None
    return f"agents/{candidates[-1]}"


class FakeModelServer:
    """确定性 E2E 模型服务端子进程（tool_calls 脚本驱动真实装配链路）。

    ``scenario`` 控制修正标记的注入时机（``pass``/``fail-then-pass``/
    ``fail-always``），驱动真实 Evaluation 的达标/未达标/预算耗尽路径。
    """

    def __init__(self, port: int, template_root: Path, *, scenario: str = "pass") -> None:
        self.port = port
        self.api_base = loopback_service_url("127.0.0.1", port, "/v1")
        self._process = spawn_process(
            [sys.executable, str(E2E_MODEL_SERVER)],
            env={
                **dict(os.environ),
                "E2E_MODEL_PORT": str(port),
                "E2E_MODEL_SCENARIO": scenario,
                # 仅服务端进程内使用（assemble 的 template_root），不进入任何
                # 对 Orchestrator 可见的消息。
                "E2E_TEMPLATE_ROOT": str(template_root),
            },
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    def wait_ready(self, timeout: float = 15.0) -> None:
        import time

        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                httpx.get(loopback_service_url("127.0.0.1", self.port, "/health"), timeout=1.0)
                return
            except httpx.HTTPError:
                time.sleep(0.2)
        raise RuntimeError("fake model server did not start")

    def stop(self) -> None:
        self._process.terminate()
        try:
            self._process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self._process.kill()


class DownstreamProcess:
    """一个真实下游服务端子进程（argv 取自部署槽位适配器的启动计划）。"""

    def __init__(
        self,
        name: str,
        process: subprocess.Popen,
        *,
        a2a_url: str,
        log_path: Path,
    ) -> None:
        self.name = name
        self.process = process
        self.a2a_url = a2a_url
        self.log_path = log_path

    def stop(self) -> None:
        self.process.terminate()
        try:
            self.process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.process.kill()

    def log_tail(self, limit: int = 1500) -> str:
        if not self.log_path.is_file():
            return ""
        return self.log_path.read_text(encoding="utf-8", errors="replace")[-limit:]


async def start_downstreams(
    workspace: Path,
    state_root: Path,
    *,
    fake_model: FakeModelServer | None,
    reservations: PortReservations,
    credential_env: str,
    deployment_workspace_root: Path | None = None,
    model_api_base: str | None = None,
    model_name: str | None = None,
    credential_value: str = "__YOUR_API_KEY__",
) -> dict[str, DownstreamProcess]:
    """启动三个真实下游服务端子进程（Ingestion / Data Factory / Developer）。

    启动计划取自 ``deployment/slots.py`` 适配器（与五进程部署装配同一形状）；
    子进程 cwd 固定为会话工作区；部署工作区根可为其父目录，使 Data Factory
    按既有 ``{root}/{session_id}`` 跨进程契约解析同一会话材料，
    模型设置默认指向确定性 fake model server；``model_api_base``/``model_name``
    显式给出时使用真实模型端点（remote 可选用例）。
    """
    agents = {
        "intent-ingestion": {
            "module": "intent_ingestion",
            "host": "127.0.0.1",
            "port": reservations.take(with_next=True),
        },
        "data-factory": {
            "module": "data_factory",
            "host": "127.0.0.1",
            "port": reservations.take(with_next=True),
        },
        "intent-agent-developer": {
            "module": "developer",
            "host": "127.0.0.1",
            "port": reservations.take(with_next=True),
        },
    }
    config = DeploymentConfig.model_validate(
        {
            "state_root": str(state_root),
            "workspace_root": str(deployment_workspace_root or workspace),
            "credentials": {"llm_api_key": {"env": credential_env, "required": True}},
            "agents": agents,
        }
    )
    api_base = model_api_base or (fake_model.api_base if fake_model else None)
    if not api_base:
        raise ValueError("model endpoint is required (fake model or explicit api base)")
    child_env = dict(os.environ)
    child_env["PYTHONPATH"] = os.pathsep.join(str(p) for p in SRC_ROOTS)
    child_env.update(
        {
            "PYTHONUTF8": "1",
            "PYTHONDONTWRITEBYTECODE": "1",
            "BUILDER_LLM_PROVIDER": "openai",
            "BUILDER_LLM_MODEL": model_name or "e2e-fake-model",
            "BUILDER_LLM_API_BASE": api_base,
            credential_env: credential_value,
            # Data Factory's default inspection checker is LLM-backed.  The
            # existing deterministic local model server returns its documented
            # JSON result for this test-only no-tools request.  These values
            # are child-process-only and never enter deployment YAML, public
            # output, or production launch plans.
            "DF_INSPECTION_LLM_API_KEY": E2E_DATA_FACTORY_INSPECTION_KEY,
            "DF_INSPECTION_BASE_URL": api_base,
            "DF_INSPECTION_MODEL": model_name or "e2e-fake-model",
            # The deterministic server is local HTTP.  Keep TLS verification
            # disabled only in this test child; production defaults to verify.
            "DF_VERIFY_SSL": "0",
        }
    )
    processes: dict[str, DownstreamProcess] = {}
    try:
        for name, slot in config.agents.items():
            launch = ADAPTERS[name].build_launch(slot, config, python=sys.executable)
            argv = list(launch.argv)
            if name == "intent-agent-developer":
                # 确定性门禁：产物完整校验（wheel 构建 + 隔离安装）耗时长且
                # 依赖网络/包索引，E2E 以文件齐备性轻量校验代替（生产默认
                # full 不变；此增量只存在于 E2E 启动计划，槽位 argv 不动）。
                argv += ["--artifact-validator", "lite"]
            log_dir = state_root / name / "logs"
            log_dir.mkdir(parents=True, exist_ok=True)
            log_path = log_dir / "process.log"
            with log_path.open("wb") as log_file:
                process = spawn_process(
                    argv,
                    env=subprocess_environ(launch, base=child_env),
                    cwd=str(workspace),
                    stdout=log_file,
                    stderr=subprocess.STDOUT,
                )
            a2a_url = next(ep.base_url for ep in launch.endpoints if ep.kind == "a2a")
            processes[name] = DownstreamProcess(name, process, a2a_url=f"{a2a_url}/a2a/jsonrpc/", log_path=log_path)
        # 就绪等待（既有缓解模式）：逐槽位等 ready 端点。
        deadline = asyncio.get_event_loop().time() + 90.0
        async with httpx.AsyncClient() as client:
            for name, slot in config.agents.items():
                ready_url = loopback_service_url(slot.host, slot.port)
                ready_url = (
                    f"{ready_url}/health" if name != "data-factory" else f"{ready_url}/.well-known/agent-card.json"
                )
                while True:
                    if processes[name].process.poll() is not None:
                        raise RuntimeError(f"{name} exited early: {processes[name].log_tail()}")
                    try:
                        await client.get(ready_url, timeout=1.0)
                        break
                    except httpx.HTTPError as exc:
                        if asyncio.get_event_loop().time() > deadline:
                            raise RuntimeError(f"{name} not ready: {ready_url}") from exc
                        await asyncio.sleep(0.2)
        return processes
    except Exception:
        for item in processes.values():
            item.stop()
        raise


class E2ERunControlBridge(RunControlBridge):
    """真实运行控制桥：仅注入测试必需的 RunConfig（候选入口模块与 PYTHONPATH）。

    生产形态下运行配置由受信调用方提供（``RunConfig.pythonpath`` 的契约
    语义即"受信调用方声明的进程导入路径"）；测试环境包未经 pip 安装，
    经此注入与 tests/orchestrator/test_a2a_run_control.py 同一形态。
    授权/身份固定/健康检查/停止清理全部为真实 RunController 路径。

    候选判定档位派生：每次拉起时读取**本轮产物**的标准 Intent JSONL 是否
    携带修正标记，经环境白名单传给候选进程——模拟"产物质量决定评测结果"
    （修正后的产物判定改善）；候选代码与评测执行全为真实路径。
    """

    def __init__(self, *, state_root: Path, static_ports: tuple[int, ...]) -> None:
        super().__init__(state_root=state_root, environ=dict(os.environ))
        self._static_ports = static_ports
        #: 每次真实拉起的 LaunchOutcome（Major B：校验拉起的即本轮产物）。
        self.launch_outcomes: list[Any] = []

    @property
    def controllers(self):
        return self._controllers

    @staticmethod
    def _candidate_behavior(workspace_root: Any, artifact_path: str) -> str:
        intents = Path(workspace_root) / artifact_path / "data" / "standard-intents.jsonl"
        try:
            content = intents.read_text(encoding="utf-8")
        except OSError:
            content = ""
        return "pass" if CORRECTED_ARTIFACT_MARKER in content else "fail"

    async def launch_for_evaluation(
        self, *, workspace_root, session_id, evaluation_run_id, artifact_path, run_config=None
    ):
        del run_config
        behavior = self._candidate_behavior(workspace_root, artifact_path)
        outcome = await super().launch_for_evaluation(
            workspace_root=workspace_root,
            session_id=session_id,
            evaluation_run_id=evaluation_run_id,
            artifact_path=artifact_path,
            run_config=RunConfig(
                entry_module=CANDIDATE_ENTRY_MODULE,
                pythonpath=CANDIDATE_PYTHONPATH,
                credential_specs={"llm_api_key": CANDIDATE_CREDENTIAL_ENV},
                env_whitelist={
                    CANDIDATE_CREDENTIAL_ENV: CANDIDATE_SECRET,
                    "E2E_CANDIDATE_BEHAVIOR": behavior,
                },
                health_timeout_seconds=90.0,
                static_ports=self._static_ports,
            ),
        )
        self.launch_outcomes.append(outcome)
        return outcome

    def run_records(self) -> list[dict[str, Any]]:
        """全部 Run 的公共安全登记快照（核验实例停止与端口释放）。"""
        records: list[dict[str, Any]] = []
        for controller in self._controllers.values():
            records.extend(dict(record) for record in controller.records)
        return records


async def seed_session_materials(
    assembly: Any,
    session_id: str,
    locators: list[str],
    *,
    correction_budget: int | None = None,
) -> None:
    """经受信调用方语义把用户材料预登记进 Session（真实持久化层）。

    生产形态由 WebUI 后端在会话建立时登记用户材料；``/query`` 消息材料
    入口尚未实现（DF-02，回 Orchestrator FEAT-002），E2E 经真实
    ``SessionStateStore.save`` 播种等价状态——``assemble_evaluation_task``
    的用户材料通道（``testsets/``/``requirements/`` 前缀）据此取得评测
    材料。材料文件本身真实存在于工作区，Evaluation 真实加载（快照摘要
    可核验）。
    """
    from finance_builder_base.contracts import ResourceRef

    from orchestrator.session.state import CorrectionBudget, SessionState

    state = SessionState(
        session_id=session_id,
        material_refs=[ResourceRef.model_validate({"kind": "workspace-path", "locator": loc}) for loc in locators],
    )
    if correction_budget is not None:
        state.correction_budget = CorrectionBudget(system_default=correction_budget)
    await assembly.state_store.save(session_id, state)


async def post_query_e2e(
    app_base: str,
    conversation_id: str,
    text: str,
    *,
    workspace: Path,
    token: str,
    timeout: float = 300.0,
) -> list[dict[str, Any]]:
    """E2E 版 /query SSE 客户端：候选实例拉起期间无进度事件，读取超时放宽。"""
    payload = {
        "messages": [{"role": "user", "content": text}],
        "conversation_id": conversation_id,
        "space_id": str(workspace),
    }
    chunks: list[dict[str, Any]] = []
    async with httpx.AsyncClient() as client:
        async with client.stream(
            "POST",
            f"{app_base}/query",
            json=payload,
            headers={"Authorization": f"Bearer {token}"},
            timeout=httpx.Timeout(timeout, read=120.0),
        ) as response:
            if response.status_code != 200:
                raise AssertionError(f"E2E query failed: {response.status_code}")
            async for line in response.aiter_lines():
                if line.startswith("data:"):
                    chunks.append(json.loads(line[5:].strip()))
    return chunks


# ------------------------------------------------------------ 验收证据


def write_evidence(name: str, payload: Any) -> Path:
    """写验收证据文件（公共安全：写入前断言无凭据/绝对路径，调用方保证）。"""
    EVIDENCE_DIR.mkdir(parents=True, exist_ok=True)
    path = EVIDENCE_DIR / name
    path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2, default=str) + "\n",
        encoding="utf-8",
    )
    return path


def evidence_ref(path: Path) -> str:
    """证据文件的仓库相对 POSIX 引用（证据内容不出现绝对路径）。"""
    return path.relative_to(REPO_ROOT).as_posix()


# ------------------------------------------------------------ 安全扫描


def collect_texts(value: Any) -> list[str]:
    """递归采集对象中的全部原始字符串（VER-005 扫描在原始文本上做：

    JSON 序列化会把 Windows 路径反斜杠转义成 \\，导致绝对路径在序列化
    文本中"看不见"——必须先还原为原始字符串再扫描）。
    """
    if isinstance(value, str):
        return [value]
    if isinstance(value, dict):
        items: list[str] = []
        for key, item in value.items():
            items.extend(collect_texts(key))
            items.extend(collect_texts(item))
        return items
    if isinstance(value, (list, tuple)):
        items = []
        for item in value:
            items.extend(collect_texts(item))
        return items
    return []


def assert_public_safe(text: str, *, forbidden: list[str], label: str) -> None:
    """VER-005：公共文本不得含凭据值、用户目录与服务端绝对路径、完整 Prompt。"""
    for item in forbidden:
        if item in text:
            raise AssertionError(f"{label} 含违禁内容: {item[:40]}...")
    home = str(Path.home())
    if home:
        if home in text:
            raise AssertionError(f"{label} 含用户目录路径")


def new_session_id(prefix: str) -> str:
    return f"{prefix}-{uuid.uuid4().hex[:8]}"
