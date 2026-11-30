# coding: utf-8

"""单实例装配基线快照的采集（Feat-Func-037b §4.3.2，用例 T23、T25）。

「把闭包拆成 `assemble_instance`」这一步的零影响判据：抽取**之前**把 `create_a2a_app`
的全部可观察面录成逐字基线，抽取后由 `test_single_instance_baseline.py` 重取比较，
任一字节不同即回退该步。

可观察面与钉死方式（§4.3.2 基线取法，逐条对应）：

- 路由表（方法加路径，含 FastAPI 文档路由、站点根两条 Card、挂载点内部路由）
  → 按（路径，方法）排序后序列化；
- Card 的 JSON 形态与 `url` 三级来源（显式形参；公开地址加 JSON-RPC 路径加 `/`；
  按请求地址推导）与尾斜杠形态 → 三种来源各一份逐字快照；
- `app.state` 的导出 → 键集合与各值的类型名（默认七项；批一装配成功时多第八项）；
- `lifespan_context` 是 `functools.partial` 且 `.keywords` 可读 → 键集；
- 开启轨迹时返回根跨度包装对象且属性透传 → 类型名与 `state`、`routes` 读取；
- `create_a2a_app` 签名（形参名、种类、默认值）→ 逐字快照。

采集只走 `create_a2a_app` 这一个入口与它产出的应用对象，不读装配函数的内部
变量——基线若依赖内部实现，抽取一改名基线就假红，判据就失去了「逐字比较」
的意义。重新采集必须由人显式执行（`python -m agent_runtime.tests.
capture_single_instance_baseline`），且只能在**抽取完成并全量单测绿**之后。
"""
from __future__ import annotations

import asyncio
import inspect
import json
import logging
from functools import partial
from pathlib import Path
from urllib.parse import urlunsplit

import pytest

pytest.importorskip("a2a")
pytest.importorskip("sse_starlette")
pytest.importorskip("grpc")

from starlette.routing import Mount  # noqa: E402

from agent_runtime.bootstrap.a2a_app import create_a2a_app  # noqa: E402
from agent_runtime.bootstrap.config.runtime_config import (  # noqa: E402
    A2AAccessConfig,
    OtelConfig,
    RuntimeConfig,
)

#: 基线夹具（入库文件，逐字比较的期望值来源）。
_logger = logging.getLogger(__name__)
FIXTURE = Path(__file__).parent / "single_instance_baseline.json"

#: 采集用的固定身份。夹具逐字钉死这些值，改这里必须连带重采并说明理由。
NAME = "BaselineAgent"
DESCRIPTION = "基线装配"
VERSION = "1.0.0"
SKILLS = [{"id": "s1", "name": "S1", "description": "基线技能"}]

#: 按请求推导卡片地址用的固定请求地址（§4.3.2 第三级来源）。
REQUEST_BASE = urlunsplit(("http", "cardhost.example:9911", "", "", ""))


def _route_table(routes: list, prefix: str = "") -> list[dict]:
    """路由表按（路径，方法）排序后的逐字形态。

    挂载点展开成其内部路由加前缀——对外可请求的路径集合才是路由表，
    「挂了一个子应用」这个事实单独不构成对外契约。
    """
    entries: list[dict] = []
    for route in routes:
        path = prefix + getattr(route, "path", "")
        if isinstance(route, Mount):
            entries.extend(_route_table(list(getattr(route.app, "routes", [])), path))
        else:
            entries.append(
                {"methods": sorted(getattr(route, "methods", None) or ()), "path": path}
            )
    return sorted(entries, key=lambda entry: (entry["path"], entry["methods"]))


def _card_json(card) -> str:
    """Card 按键排序序列化（§4.3.2：Card 按键排序序列化为 JSON）。"""
    from a2a.server.routes.agent_card_routes import agent_card_to_dict  # noqa: PLC0415

    return json.dumps(agent_card_to_dict(card), sort_keys=True, ensure_ascii=False)


async def _card_via_request(app) -> str:
    """第三级来源：不配任何地址，按本次请求地址推导（`CL-72445263acf0`、`:104`）。"""
    import httpx  # noqa: PLC0415

    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url=REQUEST_BASE) as client:
        response = await client.get("/.well-known/agent-card.json")
    if response.status_code != 200:
        raise AssertionError(f"卡片发现端点未应答 200：{response.status_code}")
    return json.dumps(response.json(), sort_keys=True, ensure_ascii=False)


def _app_state(app) -> dict:
    """`app.state` 的键集合与各值的类型名（§4.3.2）。

    Starlette 的 `State` 把数据存在私有 `_state` 字典里；键与类型名都是
    装配面的可观察事实，不读值本身（值含调用方对象，类型名足以钉死形状）。
    """
    return {key: type(app.state[key]).__name__ for key in app.state}


def _lifespan_shape(app) -> dict:
    """`lifespan_context` 必须是 `functools.partial` 且 `.keywords` 可读（§4.3.2）。

    这是既有判据依赖的读取形状（`test_config_reaches_the_wiring.py`、
    `test_host_readiness_exposure.py`），此处只钉「键集」——值含钩子可调用，
    逐字比较会把宿主无关的可调用对象焊进基线。
    """
    context = app.router.lifespan_context
    if not isinstance(context, partial):
        raise TypeError(f"lifespan_context 退化为 {type(context).__name__}，.keywords 不可读")
    return {"is_partial": True, "keywords": sorted(context.keywords)}


def _signature() -> dict:
    """`create_a2a_app` 的签名：形参名、种类与默认值（§4.3.2，T25）。"""
    parameters = [
        {
            "name": param.name,
            "kind": str(param.kind).split(".")[-1],
            "default": None
            if param.default is inspect.Parameter.empty
            else repr(param.default),
        }
        for param in inspect.signature(create_a2a_app).parameters.values()
    ]
    return {"count": len(parameters), "params": parameters}


def capture() -> dict:
    """重取全部可观察面。采集顺序无依赖，每个应用各用一个全新处理器。"""
    from agent_runtime.tests.doubles import ConformingHandler  # noqa: PLC0415

    default_app = create_a2a_app(
        ConformingHandler(), name=NAME, description=DESCRIPTION, version=VERSION, skills=SKILLS
    )
    explicit_app = create_a2a_app(
        ConformingHandler(),
        url="https://cardhost.example.com/a2a/",
        name=NAME, description=DESCRIPTION, version=VERSION, skills=SKILLS,
    )
    public_app = create_a2a_app(
        ConformingHandler(),
        config=RuntimeConfig(a2a_access=A2AAccessConfig(public_url="https://gw.example.com")),
        name=NAME, description=DESCRIPTION, version=VERSION, skills=SKILLS,
    )
    trajectory_app = create_a2a_app(
        ConformingHandler(),
        name=NAME,
        config=RuntimeConfig(otel=OtelConfig(enabled=True)),
    )

    return {
        "routes": _route_table(default_app.routes),
        "cards": {
            "static_default": _card_json(default_app.state.agent_card),
            "explicit_url": _card_json(explicit_app.state.agent_card),
            "public_url": _card_json(public_app.state.agent_card),
            "request_derived": asyncio.run(_card_via_request(default_app)),
        },
        "app_state_default": _app_state(default_app),
        "app_state_trajectory": _app_state(trajectory_app),
        "trajectory_wrapper": {
            "type": type(trajectory_app).__name__,
            "routes_readable": len(trajectory_app.routes),
            "state_readable": "agent_card" in list(trajectory_app.state),
        },
        "lifespan_context": _lifespan_shape(default_app),
        "signature": _signature(),
    }


def main() -> None:
    """显式重采基线。只在抽取完成且全量单测绿之后运行，结果入库。"""
    payload = json.dumps(capture(), indent=2, ensure_ascii=False, sort_keys=True)
    FIXTURE.write_text(payload + "\n", encoding="utf-8")
    _logger.info("基线已写入 %s", FIXTURE)


if __name__ == "__main__":
    main()
