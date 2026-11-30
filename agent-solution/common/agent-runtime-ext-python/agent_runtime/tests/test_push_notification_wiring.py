# coding: utf-8
# 判据要读参考宿主装配出的内部件（投递件持有的客户端、装配函数本身），
# 与仓内其余装配判据同一惯例。
# pylint: disable=protected-access

"""终态回调（webhook 推送）**能不能被部署方打开**，以及**只由哪一个键打开**。

## 这一组判据补的是哪个盲区

回调家族此前的判据只测机件本身：`test_a2a_webhook.py` 测投递件的行为、
`test_push_config_outlives_task.py` 测配置的存活期、
`test_push_callback_receiver.py` 测回灌端点。**没有一条问过「部署方怎么把它打开」。**

而实际情况是：`WebhookSettings` 默认 `enabled=False`，配置根里没有对应段，
参考宿主也不构造 `push_config_store`／`push_sender` 这两件——
**机件齐、装配缺、配置无声明**。三样凑在一起，读数上看起来这项能力在那儿，
事实是它永远关着，而且没有任何一条判据会红。

所以这一组测的不是「投递对不对」，是「**开关在不在、只有一个、打开后装到了哪里**」。

## 开关的形态取权威

权威 FEAT-001 L2 §6.2「配置默认值与语义」：键 `openjiuwen.service.a2a.push-notifications`，
布尔，默认 `false`，是 push 能力的输入之一，为 false 时回调接收入口不暴露。
上游同一位置是 `A2AProperties` 的 `isPushNotifications`（前缀 `openjiuwen.service.a2a`）。

**实际可用的拼法**：加载器按宽松绑定匹配键名（与上游 Spring Boot 同语义），照权威 YAML
写的 `openjiuwen.service.a2a.push-notifications` 与蛇形、驼峰写法等价；环境变量写
`OPENJIUWEN__SERVICE__A2A__PUSH_NOTIFICATIONS`。横杠写法能绑上由
`test_config_loader.py` 的权威拼法判据守。

**已撤的旧键**是 `a2a_access.capabilities.push_notifications`（默认开的否决位），
它不再参与判定由 `test_a2a_access_config.py` 的 `test_the_authority_switch_gates_push_notifications` 守。

## 开关打开不等于能力可用

参考宿主在开关打开且有共享存储时只补上投递两件（配置存储与投递件），**不注入回灌通路**
（批次执行件）；组合根的能力门要求回灌通路在场，故卡片仍不声明、接收入口仍回未实现。
上游能力门同样要求回灌处理器不是空操作实现（`A2aPushNotificationCapabilityGate` 的
`isPushNotificationsEnabled`）。
"""
from __future__ import annotations

import asyncio
import importlib
import logging
import sys
from pathlib import Path

from agent_runtime.adapters.inbound.a2a.webhook import RedisPushNotificationConfigStore
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.tests.doubles import ConformingCache

_DEPLOY = Path(__file__).resolve().parents[2] / "deploy"


#: 按权威键打开回调能力的最小配置文件。
_SWITCH_ON = """
openjiuwen:
  service:
    a2a:
      push_notifications: true
"""


def _config_from_yaml(tmp_path, text: str) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(text, encoding="utf-8")
    return ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))


def test_the_switch_defaults_to_off() -> None:
    """不配任何东西时回调能力开关是关的。

    期望值来源：权威 FEAT-001 L2 §6.2 该键的默认值 `false`；上游 `A2AProperties` 同。

    怎样才会失败：把默认值改成开即红。
    """
    assert RuntimeConfig().a2a.push_notifications is False, "回调能力开关的默认值必须是关"


def test_the_authority_key_turns_it_on_from_a_config_file(tmp_path) -> None:
    """部署方按实际可用的拼法写一份配置文件，开关真的被打开。

    怎样才会失败：`openjiuwen.service.a2a` 段下没有这个键（键名或层级不对）即红。
    """
    cfg = _config_from_yaml(tmp_path, _SWITCH_ON)
    assert cfg.a2a.push_notifications is True


class _FakeRedis:
    """只用来占位——本组判据不碰投递行为，只看装不装得起来。"""


def _pair(runtime_config, redis_client):
    """装配结果的**前两件**（配置存储与投递件）。

    装配方 2026-09-23 起还交出第三件——那个 HTTP 客户端的关停钩子
    （社区评审指出它此前不会被主动关闭）。本组既有判据问的是「两件造不造得起来」，
    与关停无关，故在这里丢掉第三件；关停由 `_close_hook_of` 那条单独判。
    """
    return _triple(runtime_config, redis_client)[:2]


def _triple(runtime_config, redis_client):
    from deploy.host_app import _build_push_notification_pair  # noqa: PLC0415

    return _build_push_notification_pair(runtime_config, redis_client)


def test_off_means_nothing_is_constructed() -> None:
    """关着的时候两件都不造，即便有共享存储。

    怎样才会失败：无条件构造即红——开关关着，参考宿主却把两件都注入进去。
    """
    store, sender = _pair(RuntimeConfig(), _FakeRedis())
    assert store is None and sender is None


def test_on_without_shared_storage_refuses_and_says_why(tmp_path, caplog) -> None:
    """打开了但没有共享存储时**不装**，并说清缺的是什么。

    **这里不给进程内兜底是刻意的**：入站判重那一侧给兜底是为了让端点在黑盒下可达，
    而出站这一侧兜底会造出一个「配了却投不到」的形态——回调配置写在一个副本、
    任务在另一个副本到达终态时读到空，通知永远投不出去，且没有任何错误信号。
    比不开更难查。

    怎样才会失败：静默返回空（不留痕）即红——部署方会以为自己配好了。
    """
    cfg = _config_from_yaml(tmp_path, _SWITCH_ON)
    with caplog.at_level(logging.WARNING):
        store, sender = _pair(cfg, None)
    assert store is None and sender is None
    assert any("跨副本" in r.message % r.args if r.args else "跨副本" in r.message
               for r in caplog.records), "拒装必须留痕，且说清缺的是共享存储"


def test_on_without_an_http_client_refuses_and_says_why(tmp_path, caplog, monkeypatch) -> None:
    """三个前提的最后一个：开关开了、存储也有，但装不上 HTTP 客户端时**不装**，并说清缺的是它。

    期望值来源：`_build_push_notification_pair` 的文档串把三个前提并列写死——
    「配置里打开」「有共享存储」「装得上 httpx」，缺一即如实返回空并说清缺的是哪一个。
    前两个前提各自已有判据（开关关着、存储缺席），**只有这一个没有**，
    于是那一支的三行代码在任何一轮里都没被判据碰过。

    怎么让它缺：把 `sys.modules["httpx"]` 置空——解释器在 `import httpx` 处读到 None
    就抛 `ImportError`，与该包真的没装时同一条路径。这比卸载依赖可控，也不污染别的判据。

    怎样才会失败：把那一支改成继续往下造件（或静默返回空、不留痕）即红——
    前者会在投递时炸在一个与配置无关的地方，后者让部署方以为自己配好了。
    """
    cfg = _config_from_yaml(tmp_path, _SWITCH_ON)
    #: **先把被测模块导入这件事做完，再置空 httpx。**
    #: 开关关着时这一次调用在第一个前提处就返回空，不碰 httpx，却已经把
    #: 参考宿主及其顶层依赖导入好了。少了这一步，本条**单独跑**时会连带让
    #: SDK 自己的模块导入失败（它们也 import httpx），红在一个与本判据无关的地方；
    #: 而整文件跑时前面的判据已经导入过，于是又是绿的——**一条随执行顺序变色的判据
    #: 比没有判据更坏**，它在单跑时诬告、在全跑时失明。
    assert _pair(RuntimeConfig(), _FakeRedis()) == (None, None)
    monkeypatch.setitem(sys.modules, "httpx", None)
    with caplog.at_level(logging.WARNING):
        store, sender = _pair(cfg, _FakeRedis())
    assert store is None and sender is None, "装不上 HTTP 客户端时两件都不该造出来"
    assert any("httpx" in r.getMessage() for r in caplog.records), \
        "拒装必须留痕，且说清缺的是 HTTP 客户端"


def test_on_with_shared_storage_constructs_both(tmp_path) -> None:
    """打开且有共享存储时**两件一起造出来**。

    **两件必须成对**：`create_a2a_app` 的能力门把配置存储与投递件都列为条件，
    只造一件就是「开关开了但能力不成立」。

    怎样才会失败：只返回其中一件即红。
    """
    cfg = _config_from_yaml(tmp_path, _SWITCH_ON)
    store, sender = _pair(cfg, _FakeRedis())
    assert store is not None and sender is not None
    assert isinstance(store, RedisPushNotificationConfigStore)
    assert type(sender).__name__ == "TrustedWebhookSender"


def test_the_settings_the_pair_shares_are_one_object(tmp_path) -> None:
    """配置存储与投递件共用**同一份** `WebhookSettings`。

    分成两份时，改一处设置只有一侧生效——注册那一侧按新上限校验、
    投递那一侧还按旧上限截断，两者的分歧没有任何东西会报出来。

    **用 `getattr` 读内部字段，不写 `obj._settings`**：本条判据要证的正是
    装配这一层的内部不变式，而为了让它可读就给生产件加一个公开属性，
    是拿对外接口面换判据的方便。

    怎样才会失败：各造一份即红。
    """
    cfg = _config_from_yaml(tmp_path, _SWITCH_ON)
    store, sender = _pair(cfg, _FakeRedis())
    assert getattr(store, "_settings") is getattr(sender, "_settings")  # noqa: B009  理由见文档串


def _load_host(monkeypatch):
    """把参考宿主按当前环境变量重新导入一次。

    **必须重新导入**：该模块在导入时就把配置文件路径读成模块级常量，沿用上一次的导入
    等于沿用上一次的环境（同 `test_host_concurrency_wiring.py` 的 `host` 夹具）。
    """
    monkeypatch.syspath_prepend(str(_DEPLOY))
    monkeypatch.delenv("OPENJIUWEN__SERVICE__CONFIG_FILE", raising=False)
    sys.modules.pop("host_app", None)
    return importlib.import_module("host_app")


def test_the_http_client_the_pair_opens_gets_a_shutdown_hook(tmp_path) -> None:
    """投递件那个 HTTP 客户端要**交出关停钩子**，并且钩子真的关得掉它。

    组合根嵌在宿主进程里，谁开谁关是宿主的决定——`_build_remote_orchestration`
    早就这么做了（社区评审 2026-09-18 指出过同一条），而 2026-09-22 新开的这个
    客户端没跟着整改：交给投递件就不管了，进程关停时连接池不会被主动归还。
    社区评审 2026-09-23 指出。

    **判到「关得掉」，不止判到「有一个可调用对象」**：只判非空时，
    交一个什么都不做的钩子照样全绿。

    怎样才会失败：装配方不返回钩子（解包即红），或返回一个不关客户端的钩子（断言红）。
    """
    cfg = _config_from_yaml(tmp_path, _SWITCH_ON)
    store, sender, close = _triple(cfg, _FakeRedis())
    assert store is not None and sender is not None, "开关打开、存储齐备时两件该造出来"
    assert close is not None, "装配方没交出关停钩子——那个客户端到进程退出都不会被关"

    client = sender._client if hasattr(sender, "_client") else None
    assert client is not None, "取不到投递件持有的客户端，本条判不了关停"
    assert client.is_closed is False, "还没关就已经是关闭态，判据分辨不出钩子有没有生效"
    asyncio.run(close())
    assert client.is_closed is True, "钩子跑完客户端仍未关闭"


def test_a_failing_sender_construction_closes_the_client_it_opened(monkeypatch) -> None:
    """投递件构造抛异常时，刚开的 HTTP 客户端当场收回——它还没交给任何人。

    **能失败**：去掉构造处那圈 `try/except`，本条转红。
    """
    from types import SimpleNamespace

    from agent_runtime.adapters.inbound.a2a import webhook

    module = _load_host(monkeypatch)
    seen: list = []

    def _boom(client, *_args, **_kwargs):  # noqa: ANN001,ANN002,ANN003,ANN202
        seen.append(client)
        raise RuntimeError("故障注入：投递件构造失败")

    try:
        monkeypatch.setattr(webhook, "TrustedWebhookSender", _boom)
        cfg = SimpleNamespace(a2a=SimpleNamespace(push_notifications=True, callback_allowed_hosts=()))
        raised = False
        try:
            module._build_push_notification_pair(cfg, ConformingCache())
        except RuntimeError:
            raised = True
        assert raised, "故障注入没生效，本条判据落空"
        assert seen, "没走到投递件构造，本条判据落空"
        assert seen[0].is_closed is True, "投递件构造失败了，客户端却没被收回"
    finally:
        sys.modules.pop("host_app", None)


def test_one_failing_closer_does_not_stop_the_others_or_escape(monkeypatch) -> None:
    """装配失败后逐个收回客户端：某一个出错只记告警，其余照收，异常不外抛。

    外抛会盖住调用方正要重新抛出的装配错误。**能失败**：去掉逐个收回处的 `try/except`，本条转红。
    """
    module = _load_host(monkeypatch)
    closed: list = []

    async def _bad() -> None:
        raise RuntimeError("故障注入：收回失败")

    async def _good() -> None:
        closed.append(True)

    try:
        module._close_clients_now(_bad, _good)
        assert closed == [True], "前一个收回出错，后一个没被执行"
    finally:
        sys.modules.pop("host_app", None)


def test_a_missing_closer_is_skipped(monkeypatch) -> None:
    """空值跳过：装配半途失败时某些客户端还没造出来（`None`），收回跳过它、不抛、不影响其余。

    第 15 轮：`close_now` 改收「带 `aclose` 的资源」后，宿主在这里先把零参关闭协程函数包一层；
    空值若被包成对象再交下去，等于凭空造一个关闭目标，故先判空跳过。
    """
    module = _load_host(monkeypatch)
    closed: list = []

    async def _good() -> None:
        closed.append(True)

    try:
        module._close_clients_now(None, _good, None)
        assert closed == [True], f"空值应跳过、其余照收，实收 {closed}"
    finally:
        sys.modules.pop("host_app", None)
