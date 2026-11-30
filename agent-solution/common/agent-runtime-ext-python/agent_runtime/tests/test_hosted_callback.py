"""定向回调判据（§4.4.4；用例 T67）。

用替身直接驱动 `handle_push_callback`，锁定固定次序：体校验在先、鉴权先行、
通知标识校验、实例选择夹在通知标识校验与判重之间、不扫描其他实例、不回退默认。
"""

from __future__ import annotations

# pytest asyncio_mode=auto
from agent_runtime.adapters.inbound.a2a.hosted_ingress import SelectionError
from agent_runtime.adapters.inbound.a2a.push_receiver import CallbackRejected
from agent_runtime.bootstrap.hosted_callback import handle_push_callback


class _Req:
    def __init__(self, body, headers=None, path_params=None):
        self._body = body
        self.headers = headers or {}
        self.path_params = path_params or {}

    async def json(self):
        if self._body is _RAISE:
            raise ValueError("not json")
        return self._body


class _Inst:
    def __init__(self, receiver=None):
        self.callback_receiver = receiver


class _Catalog:
    def __init__(self, published=True, instances=None, default_id="b"):
        self._published = published
        self.instances = instances or {}
        self._default = default_id

    def resolve(self, agent_id):
        if not self._published:
            raise SelectionError(503, "AGENT_NOT_READY", "Agent is not ready")
        wanted = self._default if agent_id is None else agent_id
        inst = self.instances.get(wanted)
        if inst is None:
            raise SelectionError(404, "HOSTED_AGENT_NOT_FOUND", "Unknown agent")
        return inst


class _Receiver:
    def __init__(self, *, auth_configured=True, auth_ok=True, backfill=True):
        self._auth_cfg = auth_configured
        self._auth_ok = auth_ok
        self._backfill = backfill
        self.calls = []

    async def precheck(self, headers, body):
        self.calls.append("precheck")
        if not self._auth_cfg:
            raise CallbackRejected(403, "回调鉴权未配置")
        if not self._auth_ok:
            raise CallbackRejected(403, "回调鉴权未通过")
        nid = body.get("notificationId")
        if not nid:
            raise CallbackRejected(400, "回调缺少通知标识，无法幂等判重")
        return nid

    async def accept(self, body, notification_id):
        self.calls.append("accept")
        return {"status": "accepted", "backfilled": self._backfill}


_RAISE = object()


def _setup(default_receiver, target_receiver=None, catalog=None, **kw):
    inst_a = _Inst(kw.get("a_receiver"))
    inst_b = _Inst(target_receiver if target_receiver is not None else default_receiver)
    instances = {"a": inst_a, "b": inst_b}
    catalog = catalog if catalog is not None else _Catalog(instances=instances)
    return catalog, instances, "b"


def _body(nid="n1", **over):
    # JSON-RPC 回调形态（照 Java 投递件 `HttpPushNotificationSender`）：托管路由在选路前校验它。
    b = {"jsonrpc": "2.0", "notificationId": nid, "result": {"task": {"id": "t1"}}}
    b.update(over)
    return b


async def _run(catalog, instances, default_id, req, agent_id):
    return await handle_push_callback(
        req,
        catalog=catalog,
        instances=instances,
        default_agent_id=default_id,
        agent_id=agent_id,
    )


# —— 接收器未装配 → 501（进程级，先于体校验与实例选择） ——


async def test_t67_push_off_501():
    catalog, instances, default_id = _setup(default_receiver=None)
    r = await _run(catalog, instances, default_id, _Req(_body()), "b")
    assert r.status_code == 501


# —— 体校验在先：坏体加未知实例 → 400，不到实例选择 ——


async def test_t67_bad_body_400_before_selection():
    default_r = _Receiver()
    catalog = _Catalog(instances={}, default_id="b")  # 无实例
    catalog = _Catalog(instances={"b": _Inst(default_r)})
    r = await _run(catalog, catalog.instances, "b", _Req(_RAISE), "unknown")
    assert r.status_code == 400


async def test_t67_non_object_body_400():
    default_r = _Receiver()
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req([1, 2]), "b")
    assert r.status_code == 400


# —— 鉴权先行：未配鉴权件 / 鉴权未过 → 403，先于实例选择 ——


async def test_t67_no_authorizer_403_before_selection():
    default_r = _Receiver(auth_configured=False)
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req(_body()), "unknown")
    assert r.status_code == 403


async def test_t67_auth_fail_403():
    default_r = _Receiver(auth_ok=False)
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req(_body()), "b")
    assert r.status_code == 403


# —— 通知标识缺失 → 400，先于实例选择 ——


async def test_t67_missing_nid_400_before_selection():
    default_r = _Receiver()
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req(_body(nid=None)), "unknown")
    assert r.status_code == 400


# —— 实例选择：未知名 404 不扫描、非法名 400、未就绪 503（体带 notificationId） ——


async def test_t67_unknown_404_no_scan():
    default_r = _Receiver()
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req(_body()), "unknown")
    assert r.status_code == 404
    data = r.body.decode()
    assert "n1" in data and "Unknown agent" in data


async def test_t67_invalid_name_400():
    default_r = _Receiver()
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req(_body()), "bad!name")
    assert r.status_code == 400
    assert "Invalid agent ID" in r.body.decode()


async def test_t67_not_ready_503():
    default_r = _Receiver()
    catalog = _Catalog(published=False, instances={"a": _Inst(), "b": _Inst(default_r)})
    r = await _run(catalog, catalog.instances, "b", _Req(_body()), "b")
    assert r.status_code == 503
    assert "Agent is not ready" in r.body.decode()


# —— 目标实例无推送绑定：受理但不回灌，别的实例不变 ——


async def test_t67_target_no_binding_404_not_backfilled():
    """目标实例无推送绑定：不回灌，回 404 `callback binding not found`（照 Java `handleValidatedCallback`）。"""
    default_r = _Receiver(backfill=True)
    catalog, instances, default_id = _setup(default_receiver=default_r, target_receiver=None)
    # 目标是 a（无绑定），默认是 b（有绑定）
    catalog = _Catalog(instances={"a": _Inst(None), "b": _Inst(default_r)}, default_id="b")
    r = await _run(catalog, catalog.instances, "b", _Req(_body()), "a")
    assert r.status_code == 404
    assert "callback binding not found" in r.body.decode()


# —— 旧路径只推进默认实例 ——


async def test_t67_old_path_advances_default():
    default_r = _Receiver(backfill=True)
    catalog, instances, default_id = _setup(default_receiver=default_r)
    r = await _run(catalog, instances, default_id, _Req(_body()), None)
    assert r.status_code == 200
    assert "accept" in default_r.calls
