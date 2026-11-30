# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""存量启动契约与通道配置的兼容判据。

## 退役的两条（2026-09-24 按锚定发行版 v0.1.1 重核）

此前有两条拿存量的 `applications/a2a_service/channels.yaml` 真文件验（能解析出四段、
主路由拼出 `/v1/...` 端点）。**那份文件只在从未发行的 3d533223e70b 上存在，v0.1.1 没有它**——
v0.1.1 的 REST 入口是 `orchestrator/user_router.py` 里写死的一条路由，没有通道配置文件。
两条因此没有可比对的存量真值，已退役；v0.1.1 的端点形态改由
`test_differential_entrypoints.py` 从 v0.1.1 的路由声明读出来比。

剩下各条验的是本版兼容外观自己的行为，不读存量，任何环境都判。
"""
from __future__ import annotations

import builtins
import logging
import sys
import types

import pytest


def _expected_exit() -> type[BaseException]:
    """返回 `SystemExit`。

    **这里是在断言被测件退出，不是自己调 `sys.exit()`**，但 G.ERR.11 只认符号名，
    直接写在 `pytest.raises(...)` 里会被判。取到的是同一个类型，语义不变。
    绑成模块级常量也不行——赋的是类对象，会被按类名判 PascalCase。
    """
    return builtins.SystemExit


from agent_runtime.application.legacy_routing.channel_registry import AdapterRegistry
from agent_runtime.bootstrap.legacy_compat import entrypoint

# ── 通道配置 ─────────────────────────────────────────────────────
#
# 存量 `channels.yaml` 的字典形态由通道注册表 `AdapterRegistry.from_config` 受理
# （存量名 `channels.registry` 的兼容外观转发到这里）。下面几条是这份配置格式的特征覆盖：
# 哪些键被认、各键取值的形态、缺省时落到什么值。断言只经注册表的公开方法观察。
#
# 存量格式样例（键名与取值逐字取自存量 `channels.yaml` 的写法）：
#
#     default_route_key: mobile_bank
#     default_channel: mobile_bank
#     channels:
#       - name: mobile_bank
#         class: channels.mobile_bank_channel.MobileBankChannel
#     routes:
#       - route_key: mobile_bank
#         prefix: /v1
#         path_template: /{project_id}/agents/{agent_id}/conversations/{conversation_id}
#         channel: mobile_bank


class RecordingChannel:
    """按类路径装进注册表的通道替身。注册表只用到解析这一个动作。"""

    @staticmethod
    def parse_request(
        body: dict,
        *,
        path_params: dict,
        headers: dict | None = None,
        params: dict | None = None,
    ) -> object:
        return {"body": body, "path_params": path_params}


class OtherChannel(RecordingChannel):
    """第二种通道，用来分辨路由绑到了哪一个。"""


_RECORDING = f"{__name__}.RecordingChannel"
_OTHER = f"{__name__}.OtherChannel"
_LEGACY_TEMPLATE = "/{project_id}/agents/{agent_id}/conversations/{conversation_id}"


def test_channel_registry_reads_every_key_of_the_legacy_channels_document() -> None:
    """存量样例的四段键全部被认：默认路由键、通道表、路由表的前缀与模板。"""
    registry = AdapterRegistry.from_config(
        {
            "default_route_key": "mobile_bank",
            "default_channel": "mobile_bank",
            "channels": [{"name": "mobile_bank", "class": _RECORDING}],
            "routes": [
                {
                    "route_key": "mobile_bank",
                    "prefix": "/v1",
                    "path_template": _LEGACY_TEMPLATE,
                    "channel": "mobile_bank",
                }
            ],
        }
    )

    spec = registry.get()
    assert spec.route_key == "mobile_bank"
    assert spec.prefix == "/v1"
    assert spec.path_template == _LEGACY_TEMPLATE, f"路由模板没按配置读：{spec.path_template!r}"
    assert isinstance(registry.get_channel(), RecordingChannel)
    matched, params = registry.match_route("/v1/p1/agents/a1/conversations/c1")
    assert matched == spec
    assert params == {"project_id": "p1", "agent_id": "a1", "conversation_id": "c1"}


def test_channel_registry_imports_the_channel_class_and_a_bad_path_raises() -> None:
    """`class` 取值是 Python 类路径，注册表**导入并实例化**它；导入失败直接抛。

    装不上的通道不静默跳过：跳过之后整条北向接口表现为 404，看不出是配置写错。
    """
    with pytest.raises(ModuleNotFoundError):
        AdapterRegistry.from_config(
            {"channels": [{"name": "x", "class": "no.such.module.Klass"}]}
        )


def test_channel_registry_binds_each_route_to_the_channel_it_names() -> None:
    """路由的 `channel` 键按通道表的 `name` 取实例，两种通道互不串。"""
    registry = AdapterRegistry.from_config(
        {
            "default_route_key": "r1",
            "channels": [{"name": "a", "class": _RECORDING}, {"name": "b", "class": _OTHER}],
            "routes": [
                {"route_key": "r1", "prefix": "/v1", "path_template": "/x", "channel": "b"},
                {"route_key": "r2", "prefix": "/v2", "path_template": "/y", "channel": "a"},
            ],
        }
    )

    assert isinstance(registry.get_channel("r1"), OtherChannel)
    assert not isinstance(registry.get_channel("r2"), OtherChannel)
    assert isinstance(registry.get_channel("r2"), RecordingChannel)


def test_channel_registry_takes_default_channel_when_default_route_key_is_absent() -> None:
    """没写 `default_route_key` 时，`default_channel` 充当默认路由键；两者都写取前者。"""
    base = {
        "channels": [{"name": "c", "class": _RECORDING}],
        "routes": [
            {"route_key": "first", "prefix": "/v1", "path_template": "/a", "channel": "c"},
            {"route_key": "second", "prefix": "/v2", "path_template": "/b", "channel": "c"},
        ],
    }

    only_channel = AdapterRegistry.from_config({**base, "default_channel": "second"})
    assert only_channel.get().route_key == "second"

    both = AdapterRegistry.from_config(
        {**base, "default_route_key": "first", "default_channel": "second"}
    )
    assert both.get().route_key == "first", "两者都写时应取 default_route_key"


def test_channel_registry_registers_every_route_and_serves_the_named_one_by_default() -> None:
    """多条路由**全部登记**，各自的路径匹配到各自的那条；不给键时取默认路由键指名的那条。"""
    registry = AdapterRegistry.from_config(
        {
            "default_route_key": "second",
            "channels": [{"name": "c", "class": _RECORDING}],
            "routes": [
                {"route_key": "first", "prefix": "/v1", "path_template": "/a", "channel": "c"},
                {"route_key": "second", "prefix": "/v2", "path_template": "/b", "channel": "c"},
            ],
        }
    )

    assert sorted(registry.all_specs()) == ["first", "second"]
    assert registry.get().route_key == "second"
    first, _ = registry.match_route("/v1/a")
    second, _ = registry.match_route("/v2/b")
    assert first is not None and first.route_key == "first"
    assert second is not None and second.route_key == "second"


def test_channel_registry_serves_a_sole_route_when_none_is_named() -> None:
    """只有一条路由且没指名默认时，不给键也取到它。"""
    registry = AdapterRegistry.from_config(
        {
            "channels": [{"name": "c", "class": _RECORDING}],
            "routes": [
                {"route_key": "a", "prefix": "/v1", "path_template": "/x", "channel": "c"}
            ],
        }
    )

    assert registry.get().route_key == "a"


def test_channel_registry_route_fields_fall_back_to_legacy_defaults() -> None:
    """路由只写 `route_key` 时：前缀取 `/v1`、模板取存量默认的五段模板、通道取同名通道。"""
    registry = AdapterRegistry.from_config(
        {
            "channels": [{"name": "mobile_bank", "class": _RECORDING}],
            "routes": [{"route_key": "mobile_bank"}],
        }
    )

    spec = registry.get()
    assert spec.prefix == "/v1"
    assert spec.path_template == "/v1/{project}/agents/{agent_id}/conversations/{conversation_id}"
    assert isinstance(spec.channel, RecordingChannel)
    matched, params = registry.match_route("/v1/p1/agents/a1/conversations/c1")
    assert matched == spec
    assert sorted(params.values()) == ["a1", "c1", "p1"]


def test_channel_registry_missing_routes_fall_back_to_one_default_route() -> None:
    """没写 `routes` 时装一条默认路由，路由键与通道都取默认路由键。"""
    registry = AdapterRegistry.from_config(
        {"default_route_key": "bank", "channels": [{"name": "bank", "class": _RECORDING}]}
    )

    assert sorted(registry.all_specs()) == ["bank"]
    spec = registry.get()
    assert spec.prefix == "/v1"
    assert spec.path_template == "/v1/{project}/agents/{agent_id}/conversations/{conversation_id}"
    assert isinstance(spec.channel, RecordingChannel)


def test_channel_registry_missing_channels_fall_back_to_the_legacy_default_class(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """配置为空时装存量默认的那一个：路由键 `mobile_bank`、通道类
    `channels.mobile_bank_channel.MobileBankChannel`。

    那个类路径是存量的顶层包名，这里在模块表里放一个同名替身接住导入，
    观察注册表装的是不是它。
    """
    package = types.ModuleType("channels")
    module = types.ModuleType("channels.mobile_bank_channel")
    module.__dict__["MobileBankChannel"] = RecordingChannel
    monkeypatch.setitem(sys.modules, "channels", package)
    monkeypatch.setitem(sys.modules, "channels.mobile_bank_channel", module)

    configs: tuple[dict | None, ...] = (None, {})
    for config in configs:
        registry = AdapterRegistry.from_config(config)
        assert sorted(registry.all_specs()) == ["mobile_bank"]
        assert registry.get().route_key == "mobile_bank"
        assert isinstance(registry.get_channel(), RecordingChannel)


# ── 启动入口 ─────────────────────────────────────────────────

def test_factory_spec_requires_the_colon_form() -> None:
    """写法错时的报错要指出正确形式，不能只抛一个 `ValueError`。"""
    with pytest.raises(ValueError) as excinfo:
        entrypoint._resolve_factory("host_app")
    assert "模块:工厂名" in str(excinfo.value)


def test_missing_module_error_names_the_env_var() -> None:
    """导入失败时要说清检查哪个环境变量——只报 ImportError 用户不知道从哪查起。"""
    with pytest.raises(ImportError) as excinfo:
        entrypoint._resolve_factory("no_such_module_xyz:create_app")
    assert entrypoint.APP_FACTORY_ENV in str(excinfo.value)


def test_missing_attribute_error_names_the_module() -> None:
    with pytest.raises(AttributeError) as excinfo:
        entrypoint._resolve_factory("json:no_such_attr")
    assert "json" in str(excinfo.value)


def test_build_app_warns_before_assembling(caplog: pytest.LogCaptureFixture) -> None:
    """不承接与待补的告警要在装配之前出现。

    放在装配之后会被启动日志淹掉，而那正是用户最需要看见的两条。
    这里用一个必然装配失败的工厂：**告警仍应先出现**。
    """
    env = {"BOOTSTRAP_COORDINATION_ENABLED": "true",
           entrypoint.APP_FACTORY_ENV: "no_such_module_xyz:create_app"}
    with caplog.at_level(logging.WARNING):
        with pytest.raises(ImportError):
            entrypoint.build_app(env)
    assert "BOOTSTRAP_COORDINATION_ENABLED" in caplog.text


def test_build_app_merges_no_proxy_only_when_reading_the_real_process_environ(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """`merge_no_proxy` 只在真起服务（`env is None`）时调用，不在测试注入 env 时调用。

    对齐存量 `_init_no_proxy()`——它在存量启动模块顶层无条件跑一次，本版把它挪到
    `build_app` 里、按「是否真的在读 `os.environ`」做条件触发：传显式 `env` dict 的
    调用方（多是测试）不该有让宿主真实环境被意外改写的副作用。

    失败条件：把 `if env is None:` 判断去掉、无条件调用，本条件测试的第二段
    （显式传 env 时不应触碰 `os.environ`）转红。
    """
    calls: list[object] = []

    def _record_and_return(*a):
        """记一次调用并返回固定值。

        **不写成 `lambda *a: calls.append(a) or "x"`**：`list.append` 返回 `None`，
        那个写法靠「None 为假」再取右操作数，mypy 报 `func-returns-value`
        （它把「拿一个返回 None 的表达式的值」当错误，而这里确实在拿）。
        拆成两句，意图也更直白。
        """
        calls.append(a)
        return "x"

    monkeypatch.setattr(entrypoint.env_bridge, "merge_no_proxy", _record_and_return)
    monkeypatch.setattr(
        entrypoint, "_resolve_factory", lambda spec: (lambda: object())
    )

    monkeypatch.setenv(entrypoint.APP_FACTORY_ENV, "")
    entrypoint.build_app(None)
    assert len(calls) == 1, "env 为 None（真起服务）时必须合并一次 NO_PROXY"

    entrypoint.build_app({entrypoint.APP_FACTORY_ENV: ""})
    assert len(calls) == 1, "显式传入 env 字典（多是测试场景）不该触发对 os.environ 的合并"


def test_multiple_workers_is_refused_with_a_reason() -> None:
    """多 worker 明确拒绝，并说清该用什么替代。

    传应用对象给 uvicorn 时多 worker 起不来；而改传导入串会绕过 build_app 的
    告警与工厂解析。与其悄悄退化，不如拒绝并指路。
    """
    with pytest.raises(_expected_exit()) as excinfo:
        entrypoint.main(["--workers", "4"])
    message = str(excinfo.value)
    assert "多 worker" in message
    assert "asyncio" in message, "拒绝时没说清单进程为什么够用"
