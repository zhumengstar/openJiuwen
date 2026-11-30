# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""参考宿主对 Skill Hub 的接线判据（Feat-Func-005b §11.2 的新增面表、§12.1 的 V14）。

**它补的是哪一段**：T-19／V14 此前只在装配工厂那一层有判据——工厂在未启用时返回空，
这一条是绿的。但「宿主装出来的对象图里到底有没有多一层」没有任何判据看着：
工厂返回空之后，宿主完全可以照样把装饰层套上去，而工厂那侧的判据一个字都不会说。
**这正是分段判据的缝**，与端到端那层抓出移交分档漏项同源。

**期望值来源是独立事实源**：「未配置本特性时，runtime 的启动、请求处理与关停行为与
没有本特性时逐字相同」取自详设 §2.3.3 的行为承诺；「装饰处理器只在启用时套上，
不启用时装配根不构造它」取自 §11.2 的新增面表第三行。

**这组判据必须能红**：让宿主无条件套装饰层、或让它在配置齐备时忘了套，
对应判据立刻失败。
"""
from __future__ import annotations

import importlib
import sys
from pathlib import Path

import pytest

from agent_runtime.adapters.outbound.skillhub.handler import SkillHubProxyHandler

_DEPLOY = Path(__file__).resolve().parents[2] / "deploy"


@pytest.fixture
def host(monkeypatch):
    """把参考宿主按当前环境变量重新导入一次。

    **必须重新导入**：该模块在导入时就把环境变量读成模块级常量，沿用上一次的导入
    等于沿用上一次的环境——判据会在「改了环境变量却没生效」的情况下照样报绿。
    """
    if str(_DEPLOY) not in sys.path:
        sys.path.append(str(_DEPLOY))

    def _load():
        sys.modules.pop("host_app", None)
        return importlib.import_module("host_app")

    return _load


def _clear_skill_hub_env(monkeypatch):
    for key in list(sys.modules.get("os").environ):  # type: ignore[union-attr]
        if key.startswith("OPENJIUWEN__SERVICE__SKILL_HUB__"):
            monkeypatch.delenv(key, raising=False)


def test_v14_unconfigured_host_wires_no_decorator_layer(host, monkeypatch):
    """未配置 `skill_hub` 时，宿主装出来的对象图里**没有装饰层**（V14、T-19 的装配根一侧）。

    这是「未配置即零影响」这条承诺真正的落点：工厂返回空只说明它自己没造东西，
    宿主有没有照样套一层，得在这里判。
    """
    _clear_skill_hub_env(monkeypatch)
    module = host()

    handler = module._build_handler()

    assert not isinstance(handler, SkillHubProxyHandler)


def test_configured_host_wires_the_decorator_layer(host, monkeypatch, tmp_path):
    """配齐 `endpoint` 与 `local_dir` 并开启开关后，宿主**确实**套上了装饰层。

    反向也要判：只判「不配就没有」时，一个恒不装配的宿主同样全绿——那条判据
    就只是在描述一个坏掉的实现。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENABLED", "true")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENDPOINT", "https://hub.invalid")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__LOCAL_DIR", str(tmp_path))
    module = host()

    handler = module._build_handler()

    assert isinstance(handler, SkillHubProxyHandler)


def test_enabled_without_endpoint_fails_when_the_host_starts(host, monkeypatch):
    """开了开关却没配地址：**宿主起不来**，不拖到运行期（V13 在装配根一侧）。

    该宿主在导入时就把应用装配出来，故「装配期失败」的真实形态就是**导入即抛**。
    判据对准这个形态，而不是对准某个内部函数——进程起不来才是运维看得见的那一层，
    也才是「就绪探测始终不通过」在这一侧的落点。

    `FEAT-005:123`（endpoint 配置缺失）要求 required 场景快速失败，且**诊断必须说明
    配置缺失**。两半都判：抛的位置在启动而非首次下载，消息里指名到具体配置项。
    """
    from agent_runtime.ports.skill_hub import SkillHubConfigError

    _clear_skill_hub_env(monkeypatch)
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENABLED", "true")

    with pytest.raises(SkillHubConfigError) as caught:
        host()

    assert "skill_hub.endpoint" in str(caught.value)


def test_the_host_supplies_the_material_installer(host, monkeypatch, tmp_path):
    """移交实现由**宿主**给出——那正是把它做成必填入参时留给组合根的活儿。

    工厂落在 Skill Hub 子包里，不得跨包去构造框架子包的移交实现（详设 §3.3）；
    组合根不受那条约束，它的职责就是把两侧的件装到一起。
    """
    from agent_runtime.adapters.outbound.agentcore.skill_install import (
        AgentCoreSkillInstaller,
    )

    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENABLED", "true")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENDPOINT", "https://hub.invalid")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__LOCAL_DIR", str(tmp_path))
    module = host()

    handler = module._build_handler()

    coordinator = handler._coordinator  # type: ignore[attr-defined]
    assert isinstance(coordinator._installer, AgentCoreSkillInstaller)  # type: ignore[attr-defined]


def test_the_inner_handler_is_untouched_by_the_wrapping(host, monkeypatch, tmp_path):
    """套装饰层不改内层处理器——**内层是谁，套之前套之后是同一个对象**。

    这条挡的是「顺手把内层也换掉」那种接线：装饰是加一层，不是替换。

    **两次都从同一次导入里取**：重新导入会把内层处理器的类对象也重建一份，
    那时 `type(a) is type(b)` 恒为假——判据会因为一个与被判事实无关的原因而红。
    这也顺带验了接线是**按次生效**的：同一个模块实例，改了环境就该改结果。
    """
    _clear_skill_hub_env(monkeypatch)
    module = host()
    bare = module._build_handler()

    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENABLED", "true")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENDPOINT", "https://hub.invalid")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__LOCAL_DIR", str(tmp_path))
    wrapped = module._build_handler()

    assert not isinstance(bare, SkillHubProxyHandler)
    assert isinstance(wrapped, SkillHubProxyHandler)
    assert type(wrapped._inner) is type(bare)  # type: ignore[attr-defined]


# ── 配置来自哪里（2026-08-23 补）────────────────────────────────
#
# 上面每一条都用环境变量喂配置，于是**「配置文件读不到」这一维一条判据都没有**：
# 宿主此前逐字段手抄环境变量名，部署方把值写进配置文件时一项都不生效且不报错，
# 而全仓 2322 条判据一条不红。
#
# `SkillHubConfig` 的类文档逐字写着它「同时是配置绑定目标与 SPI 入参类型」——
# 手抄有两处代价：配置文件整个读不到，以及 `fetch` 与 `retry` 两组嵌套字段
# **在手抄里根本没出现，无法配置**。


def _capture_config(module, monkeypatch) -> list:
    """截下**宿主实际交给工厂的那个配置对象**。

    **不在判据里自己调一遍 `ConfigLoader`**：那样测的是加载器，不是宿主——
    宿主退回逐字段手抄时，判据照样绿（实测：变异「环境变量不再覆盖文件」
    与「退回手抄」在自调形态下都存活）。替的是最外层那一个工厂调用，
    绑定与开关判定仍是被测件在跑。
    """
    import agent_runtime.adapters.outbound.skillhub as hub

    seen: list = []
    real = hub.build_skill_hub_coordinator

    def _spy(config, **kwargs):
        seen.append(config)
        return real(config, **kwargs)

    monkeypatch.setattr(hub, "build_skill_hub_coordinator", _spy)
    return seen


def _write_config(tmp_path, payload: dict) -> str:
    import json

    path = tmp_path / "runtime.json"
    path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
    return str(path)


def test_config_file_alone_can_enable_skill_hub(host, monkeypatch, tmp_path):
    """只写配置文件、一个环境变量都不设时也能启用。

    **这条锁的是短路判定的位置**：`enabled` 若判在绑定之前，读的只有环境变量，
    配置文件里的 `enabled` 会被直接挡掉——配了、没生效、不报错。
    """
    _clear_skill_hub_env(monkeypatch)
    local = tmp_path / "skills"
    local.mkdir()
    path = _write_config(
        tmp_path,
        {"enabled": True, "endpoint": "https://hub.invalid", "local_dir": str(local)},
    )
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", path)

    module = host()
    assert module._build_skill_hub_coordinator() is not None, (
        "配置文件里写了 enabled，宿主却没装配——配置文件这一路读不到"
    )


def test_nested_fetch_and_retry_are_configurable(host, monkeypatch, tmp_path):
    """嵌套的 `fetch` 与 `retry` 能从配置文件配进去。

    手抄字段的形态下这两组**在代码里根本没出现**，取值恒为默认，
    而部署方写了什么都没有反馈。
    """
    _clear_skill_hub_env(monkeypatch)
    local = tmp_path / "skills"
    local.mkdir()
    path = _write_config(
        tmp_path,
        {
            "enabled": True,
            "endpoint": "https://hub.invalid",
            "local_dir": str(local),
            "retry": {"period_s": 7},
        },
    )
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", path)

    module = host()
    got = _capture_config(module, monkeypatch)
    module._build_skill_hub_coordinator()
    assert got, "宿主没走到装配"
    assert got[0].retry.period_s == 7, "嵌套子配置没绑进来"


def test_env_overrides_the_config_file(host, monkeypatch, tmp_path):
    """两处都写了同一项时环境变量赢——**部署时最后一道调整手段**。

    反过来会让部署方无法覆盖文件里写死的值，而那正是环境变量存在的理由
    （加载器定的合并顺序：文件 → 机密目录 → 环境变量）。
    """
    _clear_skill_hub_env(monkeypatch)
    local = tmp_path / "skills"
    local.mkdir()
    path = _write_config(
        tmp_path,
        {"enabled": True, "endpoint": "https://from-file.invalid", "local_dir": str(local)},
    )
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", path)
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENDPOINT", "https://from-env.invalid")

    module = host()
    got = _capture_config(module, monkeypatch)
    module._build_skill_hub_coordinator()
    assert got, "宿主没走到装配"
    assert got[0].endpoint == "https://from-env.invalid"


def test_config_file_saying_disabled_wires_nothing(host, monkeypatch, tmp_path):
    """配置文件里写 `enabled: false` 时整条链路不装配——**不是装一个关掉的**。"""
    _clear_skill_hub_env(monkeypatch)
    path = _write_config(tmp_path, {"enabled": False, "endpoint": "https://hub.invalid"})
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", path)

    module = host()
    assert module._build_skill_hub_coordinator() is None


# ── 装配入口的注入口经装饰层到达内层（独立检视 2026-09-24 第 1 条）────────
#
# 开了 Skill Hub，宿主交给装配入口的是装饰层。装配入口按名字探测注入口
# （远端代理工具的 `set_remote_tools`、轨迹的 `set_trajectory`），装饰层不透传时探测落空：
# 远端代理工具一个都装不上，只留一条告警。上游没有这层装饰——`AgentCoreExtAutoConfiguration`
# 直接对持有 SkillHub 的同一个处理器调 `setRemoteA2aToolInstaller`，两者并存。
#
# **这组判据必须能红**：装饰层不透传注入口，第一、三条即红；透传时把「内层没有」吞掉，第二条即红。


class _InnerWithInjectionPoints:
    """内层处理器：带两个注入口，按到达顺序记下注进来的东西。其余方法面照替身。"""

    agent_id = "inner-agent"
    priority = 0

    def __init__(self) -> None:
        from agent_runtime.tests.doubles import ConformingHandler

        self._double = ConformingHandler()
        self.remote_tools: list = []
        self.trajectories: list = []

    def set_remote_tools(self, installer) -> None:  # noqa: ANN001
        self.remote_tools.append(installer)

    def set_trajectory(self, assembly) -> None:  # noqa: ANN001
        self.trajectories.append(assembly)

    @staticmethod
    def is_healthy() -> bool:
        return True

    def stream_query(self, request):  # noqa: ANN001, ANN201
        return self._double.stream_query(request)

    async def query(self, request):  # noqa: ANN001, ANN201
        return await self._double.query(request)

    async def start(self) -> None:
        return None

    async def stop(self) -> None:
        return None

    async def clear_session(self, conversation_id: str) -> None:
        return None


def _enable_skill_hub_and_one_endpoint(monkeypatch, tmp_path) -> None:
    """开 Skill Hub（环境变量）并在配置文件里声明一个远端端点——两样都开，才走得到被判的那一段。"""
    _clear_skill_hub_env(monkeypatch)
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENABLED", "true")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__ENDPOINT", "https://hub.invalid")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__SKILL_HUB__LOCAL_DIR", str(tmp_path))
    config = tmp_path / "runtime.yaml"
    config.write_text(
        "openjiuwen:\n"
        "  service:\n"
        "    a2a:\n"
        "      remote_invocation:\n"
        "        endpoints:\n"
        "          - agent_id: weather\n"
        "            url: http://127.0.0.1:19001\n",
        encoding="utf-8",
    )
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", str(config))


def test_the_trajectory_assembly_reaches_the_inner_handler_through_the_skill_hub_layer(
    host, monkeypatch, tmp_path
):
    """同一类注入口的另一个：轨迹装配件经自定义 REST 入口的组合根注入装饰层，落到内层处理器上。

    组合根按名字探测 `set_trajectory`（`bootstrap/rest_app.py`，标准协议入口同形）。装饰层是宿主
    `_build_handler` 在 Skill Hub 开启时装出来的那一个。装配件用一个显式注入的替身：被判的是它
    有没有到达内层，不是轨迹本身。
    """
    from types import SimpleNamespace

    from opentelemetry.trace import NoOpTracer

    from agent_runtime.bootstrap.rest_app import create_rest_app

    _enable_skill_hub_and_one_endpoint(monkeypatch, tmp_path)
    module = host()
    inner = _InnerWithInjectionPoints()
    wrapped = module._build_handler(inner)
    assert isinstance(wrapped, SkillHubProxyHandler), "前提：Skill Hub 开启时宿主应套上装饰层"
    assembly = SimpleNamespace(tracer=NoOpTracer(), shutdown=lambda: None)

    create_rest_app(wrapped, trajectory=assembly)

    assert inner.trajectories == [assembly], f"内层没有收到轨迹装配件：{inner.trajectories}"
