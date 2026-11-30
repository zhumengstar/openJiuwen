# coding: utf-8

"""字典类型的配置字段**逐条按声明类型绑定**——从 YAML 一路判到对外出口。

## 缺陷

配置加载器的类型转换没有字典那一支，字典字段绑完仍是 YAML 解析出的原始值。
用户可观察到的后果有两处，都经真实加载器实测：

| 配置 | 此前 | 出口上的后果 |
|---|---|---|
| `otel.headers` 写 `x-scope-orgid: 1001` | 绑成整数 | 启动照常成功，此后每一次上报都在请求准备阶段失败，轨迹静默丢失 |
| `extensions.handler.impl: my_handler` | 绑成裸字典 | `config.extensions["handler"].impl` 抛属性不存在；按名选取拿不到名字、静默返回空 |

## 期望值来源（不由被测代码推出）

- 上游 Java 扩展 `OtelTrajectoryProperties.headers` 声明为 `Map<String, String>`，由 Spring
  绑定器逐条转换：整数 1001 按 `Integer.toString` 成 `"1001"`，布尔按 `Boolean.toString`
  成 `"true"`，YAML 空值由 Spring 的 YAML 读取写成空字符串。
- 上游 Java 核心 `A2AProperties.agents`（`Map<String, HostedCardProperties>`）一类字段：
  值逐字段绑成对象，标量顶替对象即绑定失败、启动失败。
- 权威 DFX-001（轨迹可观测性）L2 §5.3（错误、取消、降级处理）：「headers 非法 | 格式无法解析 |
  启动期快速失败（指明问题段） | 不带病运行」；§6.2（配置默认值与语义）：http 协议端点缺省
  `http://localhost:4318`，自动补 `/v1/traces`。
- 我方 Feat-Func-000b §6.2（配置属性表）：扩展点「指定但未发现该名称即启动失败，不回退」。

**本机没有 JDK，上面 Spring 的转换行为未经实跑**，依据是声明类型与各类型的文本化契约。

## 出口

轨迹的出口是导出器发往 Collector 的那条 HTTP 请求。判据替掉的只有传输层最后一跳
（`HTTPAdapter.send`）：请求照常经会话准备——请求头合法性校验正是在这一步，此前整数请求头
就在这里失败——只是不上网。扩展点的出口是 `resolve_extension` 交还宿主的那个实现。
"""
from __future__ import annotations

import importlib
import logging
import os
import sys
from pathlib import Path

import pytest
import requests

from agent_runtime.bootstrap.config.loader import (
    ConfigError,
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import ExtensionConfig, RuntimeConfig
from agent_runtime.bootstrap.discovery import ExtensionDiscoverer
from agent_runtime.bootstrap.errors import ExtensionNotFound
from agent_runtime.bootstrap.extension_wiring import resolve_extension
from agent_runtime.bootstrap.registry import ExtensionRegistry
from agent_runtime.bootstrap.trajectory import maybe_assemble

_DEPLOY = Path(__file__).resolve().parents[2] / "deploy"


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    """加载器始终读环境变量，轨迹装配读 `OTEL_*`：判据只认本条写下的来源。"""
    for name in list(os.environ):
        if name.startswith(("OPENJIUWEN__", "RUNTIME__", "OTEL_")):
            monkeypatch.delenv(name)


def _load(tmp_path: Path, text: str) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))


# ── 轨迹上报：请求头从 YAML 到 Collector ─────────────────────────


#: 拦的是 OTLP HTTP 导出器自己的传输库 `requests`：测试依赖组里声明了它，这里直接导入。
#: 同一进程里一个模块只有一个对象，这里导入的就是导出器发请求时经过的那一个，
#: 替掉它的 `HTTPAdapter.send`，拦到的正是导出器的真实请求。
#:
#: **为什么拦在这一跳**：此前整数请求头失败的地方是这个库的请求准备阶段
#: （`PreparedRequest.prepare_headers` 逐项做请求头合法性校验），判据必须让请求走完
#: 这一步、又不真的上网，所以拦在它最后一跳 `HTTPAdapter.send`。`httpx` 不在
#: 导出器的请求路径上，拦它什么也拦不到；在本机起一个标准库的 HTTP 服务能收到请求，
#: 但「端点为空取缺省」那条判据要求请求发往固定端口 `localhost:4318`，测试进程占用
#: 固定端口会与本机真实的 Collector 或并行跑的测试冲突。
@pytest.fixture
def collector(monkeypatch: pytest.MonkeyPatch) -> list:
    """记下导出器真正发出去的请求，回 200；不建连接、不解析域名。"""
    sent: list = []

    def _send(self, request, **kwargs):  # noqa: ANN001, ANN202, ARG001
        sent.append(request)
        response = requests.Response()
        response.status_code = 200
        response.request = request
        response.url = request.url
        return response

    monkeypatch.setattr(requests.adapters.HTTPAdapter, "send", _send)
    return sent


def _export_one_span(config: RuntimeConfig) -> None:
    """走宿主启动时那条装配路径，产出一个 span 并收尾（收尾即同步导出）。"""
    assembly = maybe_assemble(config)
    assert assembly is not None, "开了轨迹却没装配出来——后面的读数无从谈起"
    try:
        with assembly.provider.tracer.start_as_current_span("config-binding-probe"):
            pass
    finally:
        assembly.provider.shutdown()
        from openjiuwen.core.session.tracer.tracer import TracerHandlerRegistry

        try:
            TracerHandlerRegistry.unregister_handler("otel_agent")
        except Exception:  # noqa: BLE001  未注册时忽略
            pass


_OTEL_HTTP = (
    "openjiuwen:\n"
    "  service:\n"
    "    otel:\n"
    "      enabled: true\n"
    "      protocol: http\n"
    "      endpoint: http://collector.test:4318\n"  # NOSONAR(S5332)
)


#: 上游 Spring 宽松绑定的实测读数（`OtelTrajectoryProperties.headers`，`Map<String, String>`，Spring Boot 4.0.7，
#: JDK 17，2026-09-25；YAML 为 `x-scope-orgid: a`）。Spring 环境变量 `…_HEADERS_X_SCOPE_ORGID` 对应本侧
#: `OPENJIUWEN__SERVICE__OTEL__HEADERS__X_SCOPE_ORGID`（本侧以双下划线分段，段内单下划线即 Spring 名里的下划线）。
_SPRING_TABLE = [
    (True, {"X_SCOPE_ORGID": "b"}, {"x-scope-orgid": "b", "x.scope.orgid": "b"}),
    (True, {"XSCOPEORGID": "b"}, {"x-scope-orgid": "b", "xscopeorgid": "b"}),
    (
        True,
        {"X_SCOPE_ORGID": "b", "XSCOPEORGID": "c"},
        {"x-scope-orgid": "c", "x.scope.orgid": "b", "xscopeorgid": "c"},
    ),
    (False, {"X_SCOPE_ORGID": "b"}, {"x.scope.orgid": "b"}),
    (False, {"XSCOPEORGID": "b"}, {"xscopeorgid": "b"}),
]


@pytest.mark.parametrize(
    ("with_yaml", "env", "expected"),
    _SPRING_TABLE,
    ids=["legacy-form", "canonical-form", "both-canonical-wins", "no-yaml-legacy", "no-yaml-canonical"],
)
def test_an_environment_override_of_a_header_binds_as_spring_does(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, with_yaml: bool, env: dict, expected: dict
) -> None:
    """环境变量覆盖请求头：既有键被覆盖，同时多出 Spring 派生的键；两种写法同设时去横杠的那种赢（待修清单 N19）。

    **这条判据能失败**：退回只改写既有键、不产生派生键（72ddf6143 的做法），前三组少了派生键、后两组键名
    是 `x_scope_orgid`；退回逐字合并，`x_scope_orgid` 与 `x-scope-orgid` 并存。
    """
    for suffix, value in env.items():
        monkeypatch.setenv(f"OPENJIUWEN__SERVICE__OTEL__HEADERS__{suffix}", value)
    headers = "      headers:\n        x-scope-orgid: a\n" if with_yaml else ""
    config = _load(tmp_path, _OTEL_HTTP + headers)
    assert dict(config.otel.headers) == expected, dict(config.otel.headers)


@pytest.mark.parametrize(
    ("new_suffix", "legacy_suffix"),
    [("X_SCOPE_ORGID", "XSCOPEORGID"), ("XSCOPEORGID", "X_SCOPE_ORGID"), ("X_SCOPE_ORGID", "X_SCOPE_ORGID")],
    ids=["new-underscored-legacy-joined", "new-joined-legacy-underscored", "same-spelling"],
)
def test_the_new_prefix_wins_over_the_legacy_prefix_whatever_the_spelling(
    tmp_path: Path, collector: list, monkeypatch: pytest.MonkeyPatch, new_suffix: str, legacy_suffix: str
) -> None:
    """新旧两个前缀对同一请求头都设、拼法不同：以新前缀为准，结果与只设新前缀相同（待修清单 N135）。

    期望值来源：`_read_env` 的约定「两边都配时以新前缀为准」与其告警文案；只设新前缀时的读数取上表
    （上游 Spring 实测），旧前缀是本侧兼容件、上游没有这一层。**怎样才会失败**：两个前缀按逐键覆盖并存，
    请求头按宽松绑定固定先取去横杠拼法——旧前缀写 `XSCOPEORGID` 时 YAML 原键取了旧前缀的值。
    """
    monkeypatch.setenv(f"OPENJIUWEN__SERVICE__OTEL__HEADERS__{new_suffix}", "new")
    monkeypatch.setenv(f"RUNTIME__OTEL__HEADERS__{legacy_suffix}", "old")
    config = _load(tmp_path, _OTEL_HTTP + "      headers:\n        x-scope-orgid: a\n")
    expected = next(want for yaml, env, want in _SPRING_TABLE if yaml and list(env) == [new_suffix])
    assert dict(config.otel.headers) == {key: "new" for key in expected}, dict(config.otel.headers)
    _export_one_span(config)
    assert len(collector) == 1
    headers = {key: value for key, value in collector[0].headers.items() if key.lower().startswith("x")}
    assert headers == {key: "new" for key in expected}


def test_the_derived_header_key_is_sent_to_the_collector(
    tmp_path: Path, collector: list, monkeypatch: pytest.MonkeyPatch
) -> None:
    """派生键经宿主装配与导出器真实请求原样作为请求头发出（上游未测这一步，本侧读数）。"""
    monkeypatch.setenv("OPENJIUWEN__SERVICE__OTEL__HEADERS__X_SCOPE_ORGID", "2002")
    config = _load(tmp_path, _OTEL_HTTP + "      headers:\n        x-scope-orgid: 1001\n")

    _export_one_span(config)

    assert len(collector) == 1
    sent = {k.lower(): v for k, v in collector[0].headers.items()}
    assert sent.get("x-scope-orgid") == "2002", sent
    assert sent.get("x.scope.orgid") == "2002", sent
    assert "x_scope_orgid" not in sent, sent


@pytest.mark.parametrize("source_case", ["implicit-env", "explicit-env", "missing-parent", "null-parent"])
@pytest.mark.parametrize("prefix_case", ["new", "legacy", "both"])
def test_environment_only_headers_reach_the_collector_as_spring_keys(
    tmp_path: Path, collector: list, monkeypatch: pytest.MonkeyPatch, source_case: str, prefix_case: str
) -> None:
    """缺少文件父段或显式列 ENV 时，真实导出请求仍只发 Spring 派生头。

    期望来自原版 OtelTrajectoryProperties 的 Spring Boot 4.0.7 实跑：无 YAML 时
    X_SCOPE_ORGID 只生成 x.scope.orgid。略过缺失父段递归或丢 ENV 来源标记都会让本条变红。
    """
    otel_env = {
        "ENABLED": "true", "PROTOCOL": "http",
        "ENDPOINT": "http://collector.test:4318",  # NOSONAR(S5332)
    }
    for name, value in otel_env.items():
        monkeypatch.setenv(f"OPENJIUWEN__SERVICE__OTEL__{name}", value)
    if prefix_case in {"legacy", "both"}:
        value = "stale-value" if prefix_case == "both" else "2002"
        monkeypatch.setenv("RUNTIME__OTEL__HEADERS__X_SCOPE_ORGID", value)
    if prefix_case in {"new", "both"}:
        monkeypatch.setenv("OPENJIUWEN__SERVICE__OTEL__HEADERS__X_SCOPE_ORGID", "2002")
    sources: tuple[ConfigSource, ...] = ()
    if source_case == "explicit-env":
        sources = (ConfigSource(SourceKind.ENV),)
    elif source_case in {"missing-parent", "null-parent"}:
        path = tmp_path / "runtime.yaml"
        text = ("openjiuwen:\n  service:\n    otel: null\n" if source_case == "null-parent"
                else "openjiuwen:\n  service: {}\n")
        path.write_text(text, encoding="utf-8")
        sources = (ConfigSource(SourceKind.FILE, str(path)),)
    config = ConfigLoader().load(RuntimeConfig, sources=sources)

    _export_one_span(config)

    assert len(collector) == 1
    headers = {key: value for key, value in collector[0].headers.items() if key.lower().startswith("x")}
    assert headers == {"x.scope.orgid": "2002"}


def test_extension_fields_from_the_environment_are_not_rewritten(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """值为对象的字典字段（`extensions`）不走派生键规则：扩展条目内的字段名照常按字段匹配。"""
    monkeypatch.setenv("OPENJIUWEN__SERVICE__EXTENSIONS__HANDLER__IMPL", "from_env")
    config = _load(tmp_path, "openjiuwen:\n  service:\n    extensions:\n      handler:\n        impl: from_file\n")
    assert config.extensions["handler"].impl == "from_env", config.extensions


@pytest.mark.parametrize(
    ("yaml_value", "on_the_wire"),
    [
        ("1001", "1001"),    # Integer.toString(1001)
        ("true", "true"),    # Boolean.toString(true)——不是 Python 的 "True"
        ("1.5", "1.5"),      # Double.toString(1.5)
        ("", ""),            # YAML 空值：Spring 的 YAML 读取写成空字符串
    ],
    ids=["integer", "boolean", "decimal", "null"],
)
def test_a_non_text_yaml_header_reaches_the_collector_as_upstream_text(
    tmp_path: Path, collector: list, caplog, yaml_value: str, on_the_wire: str
) -> None:
    """YAML 里写成数字、布尔、空值的请求头，**发到 Collector 时是上游会给出的那段文本**。

    此前整数与布尔原样透传，导出器在请求准备阶段因请求头不是字符串而失败，
    启动却照常成功——每一次上报都失败，只留一条导出器错误日志。

    **这条判据能失败**：去掉加载器的字典分支，数字与布尔两个参数一条请求都发不出去；
    字符串转换改回 `str()`，布尔参数读到 `"True"`、空值参数读到 `"None"`。
    """
    config = _load(
        tmp_path,
        _OTEL_HTTP
        + "      headers:\n"
        + "        authorization: Bearer tok\n"
        + f"        x-scope-orgid: {yaml_value}\n",
    )
    with caplog.at_level(logging.ERROR):
        _export_one_span(config)

    assert len(collector) == 1, (
        f"导出器没有把请求发出去；错误日志：{[r.getMessage() for r in caplog.records]}"
    )
    sent = collector[0]
    assert sent.url == "http://collector.test:4318/v1/traces"  # NOSONAR(S5332)
    assert sent.headers["authorization"] == "Bearer tok"
    assert sent.headers["x-scope-orgid"] == on_the_wire
    assert not [r for r in caplog.records if r.levelno >= logging.ERROR], (
        [r.getMessage() for r in caplog.records]
    )


def test_an_empty_endpoint_in_yaml_falls_back_to_the_protocol_default(
    tmp_path: Path, collector: list
) -> None:
    """`endpoint:` 只写键不写值时按协议取缺省端点——**不是把字符串 `"None"` 当端点**。

    此前空值被转成 `"None"`，那是一个看似正常的非空值，「空即取缺省」的判断因此不成立，
    导出请求打到 `None/v1/traces`，每一次都失败。

    **这条判据能失败**：字符串转换改回 `str()`，请求发不出去，本条转红。
    """
    config = _load(
        tmp_path,
        "openjiuwen:\n"
        "  service:\n"
        "    otel:\n"
        "      enabled: true\n"
        "      protocol: http\n"
        "      endpoint:\n",
    )
    _export_one_span(config)

    assert [r.url for r in collector] == ["http://localhost:4318/v1/traces"]


def test_an_emptied_headers_section_still_falls_back_to_the_standard_variable(
    tmp_path: Path, collector: list, monkeypatch: pytest.MonkeyPatch
) -> None:
    """请求头逐条注释掉、只剩 `headers:` 时**照旧回退到 `OTEL_EXPORTER_OTLP_HEADERS`**，不报错。

    这是既有配置的常见形态。此前它绑成空值、各处按空处理；新的字典分支若把空值当成
    「标量顶替对象」报错，这类配置就起不来了。

    **这条判据能失败**：字典分支对空值也报「应为对象」，本条在加载时转红。
    """
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_HEADERS", "x-env=1")
    config = _load(tmp_path, _OTEL_HTTP + "      headers:\n")
    _export_one_span(config)

    assert len(collector) == 1
    assert collector[0].headers["x-env"] == "1"


# ── 启动期：标量顶替字典即失败，并指明是哪一段 ─────────────────────


@pytest.fixture
def host_on_path(monkeypatch: pytest.MonkeyPatch):
    monkeypatch.syspath_prepend(str(_DEPLOY))
    sys.modules.pop("host_app", None)
    yield
    sys.modules.pop("host_app", None)


def test_the_reference_host_refuses_to_start_on_a_scalar_headers_section(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, host_on_path
) -> None:
    """把请求头写成一行字符串（环境变量的写法搬进了 YAML），**参考宿主启动即失败并点名 `otel.headers`**。

    权威 DFX-001 L2 §5.3：headers 非法时启动期快速失败、指明问题段。此前加载器把这行字符串
    原样收下，到轨迹装配时才以一条与配置无关的报错失败（「dictionary update sequence」），
    读不出是哪一段配置写错了。

    **这条判据能失败**：去掉字典分支，抛出的不是配置错误、也不含字段路径，本条转红。
    """
    path = tmp_path / "runtime.yaml"
    path.write_text(
        _OTEL_HTTP + "      headers: authorization=Bearer tok\n", encoding="utf-8"
    )
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", str(path))

    with pytest.raises(ConfigError) as exc:
        importlib.import_module("host_app")
    assert "otel.headers 应为对象" in str(exc.value), str(exc.value)


# ── 扩展点选型：从 YAML／环境变量到交还宿主的实现 ──────────────────


class _Impl:
    """某个已安装的执行处理器实现。"""


class _OtherImpl:
    """另一个扩展点选择的独立实现。"""


class _EntryPoint:
    """入口点替身，字段面与标准库的入口点对象一致。"""

    def __init__(self, name: str, target: type) -> None:
        self.name = name
        self._target = target

    def load(self) -> type:
        return self._target


class _InstalledDiscoverer(ExtensionDiscoverer):
    """只替与包元数据的接缝；选取与加载走产品代码。"""

    def __init__(self, installed: dict[str, type]) -> None:
        super().__init__()
        self._installed = installed

    def _raw_entry_points(self, group: str) -> list:  # noqa: ARG002
        return [_EntryPoint(name, target) for name, target in self._installed.items()]


def _registry() -> ExtensionRegistry:
    return ExtensionRegistry(discoverer=_InstalledDiscoverer({"my_handler": _Impl}))


_EXTENSIONS = "openjiuwen:\n  service:\n    extensions:\n"


def test_an_extension_named_in_yaml_is_the_one_handed_to_the_host(tmp_path: Path) -> None:
    """YAML 写 `extensions.handler.impl: my_handler`，**宿主拿到的就是那个实现**。

    此前该段绑成裸字典：`config.extensions["handler"].impl` 抛属性不存在，
    按名选取读不到名字、静默返回空——配了等于没配。

    **这条判据能失败**：去掉字典分支，属性访问那一行转红。
    """
    config = _load(tmp_path, _EXTENSIONS + "      handler:\n        impl: my_handler\n")

    assert config.extensions["handler"].impl == "my_handler"
    assert isinstance(resolve_extension(config, "handler", registry=_registry()), _Impl)


def test_an_extension_named_by_environment_variable_is_the_one_handed_to_the_host(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """环境变量来源同一条路：`OPENJIUWEN__SERVICE__EXTENSIONS__HANDLER__IMPL`。

    **这条判据能失败**：去掉字典分支，选取返回空，本条转红。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__EXTENSIONS__HANDLER__IMPL", "my_handler")
    config = ConfigLoader().load(RuntimeConfig)

    assert isinstance(resolve_extension(config, "handler", registry=_registry()), _Impl)


@pytest.mark.parametrize("explicit_env", [False, True], ids=["implicit-env", "explicit-env"])
@pytest.mark.parametrize(
    "prefix_case", ["old-underscore", "new-underscore", "both-new", "both-old", "same-name", "field-alias"]
)
def test_distinct_extension_points_reach_the_public_host_wiring(
    monkeypatch: pytest.MonkeyPatch, prefix_case: str, explicit_env: bool
) -> None:
    """对象映射的键是扩展点名；规范化名字会把一个已配置实现静默变成未配置。

    走公共宿主装配入口 resolve_extension；这不代表默认参考宿主已经调用该入口。
    同名扩展里的 impl 字段仍按配置字段规范名匹配，新前缀胜出。
    """
    left_prefix = "RUNTIME" if prefix_case in {"old-underscore", "both-old"} else "OPENJIUWEN__SERVICE"
    right_prefix = "RUNTIME" if prefix_case in {"new-underscore", "both-old"} else "OPENJIUWEN__SERVICE"
    suffix = "IM_PL" if prefix_case == "field-alias" else "IMPL"
    monkeypatch.setenv(f"{left_prefix}__EXTENSIONS__AGENT_HANDLER__{suffix}", "left")
    monkeypatch.setenv(f"{right_prefix}__EXTENSIONS__AGENTHANDLER__IMPL", "right")
    if prefix_case in {"same-name", "field-alias"}:
        monkeypatch.setenv("RUNTIME__EXTENSIONS__AGENT_HANDLER__IMPL", "uninstalled-stale")
    sources = (ConfigSource(SourceKind.ENV),) if explicit_env else ()
    config = ConfigLoader().load(RuntimeConfig, sources=sources)
    registry = ExtensionRegistry(discoverer=_InstalledDiscoverer({"left": _Impl, "right": _OtherImpl}))

    assert isinstance(resolve_extension(config, "agent_handler", registry=registry), _Impl)
    assert isinstance(resolve_extension(config, "agenthandler", registry=registry), _OtherImpl)


def test_an_extension_named_in_yaml_but_not_installed_fails_at_wiring(tmp_path: Path) -> None:
    """配了没装的实现名，**装配期抛出，不回退**（Feat-Func-000b §6.2）。

    此前名字读不到，选取静默返回空，宿主以为没配。

    **这条判据能失败**：去掉字典分支，不抛出，本条转红。
    """
    config = _load(tmp_path, _EXTENSIONS + "      handler:\n        impl: not_installed\n")

    with pytest.raises(ExtensionNotFound, match="not_installed"):
        resolve_extension(config, "handler", registry=_registry())


@pytest.mark.parametrize(
    ("text", "reported"),
    [
        # 条目写成标量：少了一层 `impl`
        (_EXTENSIONS + "      handler: my_handler\n", "extensions.handler 应为对象"),
        # 条目只写键不写值
        (_EXTENSIONS + "      handler:\n", "extensions.handler 应为对象"),
        # 整段写成标量
        ("openjiuwen:\n  service:\n    extensions: my_handler\n", "extensions 应为对象"),
    ],
    ids=["entry-scalar", "entry-null", "section-scalar"],
)
def test_a_scalar_where_an_extension_object_belongs_fails_at_load(
    tmp_path: Path, text: str, reported: str
) -> None:
    """扩展条目或整段写成标量，**加载即失败并点名那一段**。

    上游 Spring 对 `Map<String, 对象>` 的同形输入同样绑定失败、启动失败。此前这里照单收下，
    选取静默返回空。

    **这条判据能失败**：去掉字典分支，不抛出，本条转红。
    """
    with pytest.raises(ConfigError) as exc:
        _load(tmp_path, text)
    assert reported in str(exc.value), str(exc.value)


def test_a_misspelled_key_inside_an_extension_entry_is_reported(tmp_path: Path, caplog) -> None:
    """条目内层键拼错（`implementation`）时**告警并点名那一段**，名字不生效、选取返回空。

    值是配置数据类，逐字段绑定才有未知键告警；此前内层照单收下、一声不吭。

    **这条判据能失败**：字典分支里值不按声明类型绑定（原样保留），告警消失，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        config = _load(tmp_path, _EXTENSIONS + "      handler:\n        implementation: my_handler\n")

    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "extensions.handler" in logged and "implementation" in logged, logged
    assert config.extensions["handler"] == ExtensionConfig()
    assert resolve_extension(config, "handler", registry=_registry()) is None


# ── 既有配置不变 ─────────────────────────────────────────────


def test_without_any_source_both_mapping_fields_stay_empty() -> None:
    """什么都不配时两个字典字段仍是空——与改动前一致。"""
    config = ConfigLoader().load(RuntimeConfig)

    assert dict(config.extensions) == {}
    assert dict(config.otel.headers) == {}


def test_text_headers_keep_their_keys_and_values_verbatim(tmp_path: Path) -> None:
    """本来就是字符串的请求头**键与值逐字不变**，大小写也不改——键是用户数据，不是字段名。"""
    config = _load(
        tmp_path,
        "openjiuwen:\n  service:\n    otel:\n      headers:\n"
        "        Authorization: Bearer tok\n        X-Tenant: t-1\n",
    )

    assert dict(config.otel.headers) == {"Authorization": "Bearer tok", "X-Tenant": "t-1"}
