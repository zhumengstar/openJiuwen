# coding: utf-8

"""存量启动契约的兼容入口：让用户的启动命令只改模块名。

## 它解决什么

存量用 `python main.py` 起服务，host 与 port 从 `Settings` 读环境变量
（`.legacy-oracle/applications/a2a_service/main.py` 的 `uvicorn.run("app:app", host=…, port=…)`）。

本版是嵌入宿主的 SDK，服务由宿主起——`deploy/host_app.py` + 外部 uvicorn 命令行。
**两侧的启动方式不兼容**：用户的启动脚本、systemd 单元、容器 CMD 全要改。

本模块补上那一段：提供一个可 `python -m` 启动的入口，从**同名环境变量**取
host／port／workers，用户的命令只改模块名。

    存量：  python main.py
    本版：  python -m agent_runtime.bootstrap.legacy_compat

## 它不越界

**起服务的仍然是宿主，不是 runtime。** 本模块属兼容外观，与同目录其余件一样
已从发行包排除；新用户不装它，直接用自己的宿主。

它读 `FASTAPI_*` 那几项，但那几项在去向表里登记为「归宿主」——**读它不等于
runtime 承接了它**。本模块此刻扮演的正是宿主那一角，故它读是合适的。

## 宿主应用从哪来

默认用本包 `host.py` 的 `create_app`：参考宿主 `deploy/host_app.py` 的装配，
加上按存量导入名 `agents.EDPAgent` 装载的宿主 Agent（`host_agent.py`）——
与存量 `app.py` 的 `from agents.EDPAgent import initialize` 同一导入名、同一落位，
升级方的 Agent 代码原位不动。可用 `RUNTIME_LEGACY_APP` 指向别的工厂
（形如 `包.模块:工厂名`）——真实部署里用户多半有自己的宿主。
"""

from __future__ import annotations

import importlib
import logging
import os
import sys
from typing import Any, Callable, Mapping, Optional
from urllib.parse import quote

from agent_runtime.bootstrap.legacy_compat import env_bridge

_logger = logging.getLogger(__name__)

#: 默认宿主工厂：存量形态的宿主——参考宿主的装配 + 按存量导入名装载的宿主 Agent
#: （`host.py`）。真实部署可用 RUNTIME_LEGACY_APP 指向自己的工厂。
DEFAULT_APP_FACTORY = "agent_runtime.bootstrap.legacy_compat.host:create_app"

#: 覆盖宿主工厂的环境变量名。取本版前缀，不占用存量的命名空间。
APP_FACTORY_ENV = "RUNTIME_LEGACY_APP"


#: 选装 `upgrade/` 下兼容补丁的环境变量名。逗号分隔，留空即不装。
#: 取本版前缀，与 `RUNTIME_LEGACY_APP` 同族。
PATCHES_ENV = "RUNTIME_LEGACY_PATCHES"

#: 补丁名到「模块路径, 中间件类名」的映射。**顺序即包裹顺序**，见 `_wrap_patches`。
_PATCHES = {
    "heartbeat": ("upgrade.legacy_compat_patch.heartbeat", "HeartbeatMiddleware"),
    "rate_limit": ("upgrade.legacy_compat_patch.rate_limit", "RateLimitMiddleware"),
}


#: 限流补丁的构造参数 ← 存量环境变量名。键是补丁的关键字参数名。
#: **取存量那套名字**：部署方的 `.env` 原样保留，不能要求他为补丁另起一套。
_RATE_LIMIT_ENV = {
    "session_max_requests": "RATE_LIMIT_MAX_REQUESTS",
    "session_window_seconds": "RATE_LIMIT_WINDOW_SECONDS",
    "global_max_requests": "GLOBAL_RATE_LIMIT_MAX_REQUESTS",
    "global_window_seconds": "GLOBAL_RATE_LIMIT_WINDOW_SECONDS",
}


def _redis_url_from_env() -> Optional[str]:
    """按存量的 `REDIS_*` 拼出连接串。缺 host 即返回 None。

    **缺 host 时不报错、返回 None**：限流补丁拿不到 Redis 会按存量语义 fail-open
    （不限流），这与存量 `_check_rate_limit` 开头「Redis 未配置时按 fail-open 放行」
    逐字对应。在这里报错反而与存量不同构。
    """
    host = (os.environ.get("REDIS_HOST") or "").strip()
    if not host:
        return None
    port = (os.environ.get("REDIS_PORT") or "6379").strip()
    db = (os.environ.get("REDIS_DB") or "0").strip()
    pwd = os.environ.get("REDIS_PASSWORD") or ""
    auth = f":{quote(pwd, safe='')}@" if pwd else ""
    return f"redis://{auth}{host}:{port}/{db}"


def _patch_kwargs(name: str) -> dict:
    """某个补丁的构造参数。**从存量环境变量取，取不到就用补丁自己的默认值。**

    不传时限流补丁的 `redis_url` 与 `redis_client` 双双为 None，中间件装上了却一律放行，
    而启动日志照样打「已装兼容补丁 rate_limit」：装上不等于生效。

    心跳没有对应项：v0.1.1 的 `config.py` 里本就没有 heartbeat 相关配置
    （框架层没有这件能力），故它只用补丁自己的默认值。沿革见台账 NAR-0592。
    """
    if name != "rate_limit":
        return {}
    kwargs: dict = {}
    url = _redis_url_from_env()
    if url:
        kwargs["redis_url"] = url
    for arg, env_name in _RATE_LIMIT_ENV.items():
        raw = (os.environ.get(env_name) or "").strip()
        if not raw:
            continue
        try:
            kwargs[arg] = int(raw)
        except ValueError:
            # **不静默吞掉**：写错了值却按默认跑，读数会让人以为配置生效了。
            raise ValueError(
                f"{env_name} 的值 {raw!r} 不是整数，限流参数无法装配。") from None
    return kwargs


def _wrap_patches(app: Any) -> Any:
    """按 `RUNTIME_LEGACY_PATCHES` 把 `upgrade/` 下的兼容补丁包在宿主应用外层。

    ## 为什么必须有这个开关

    升级手册给的是「改一行启动命令」的 CLI（即本模块），补丁手册的装配方法却要求手工拿到
    `app` 对象再包中间件，两条路互不相容；没有本开关时照手册部署的服务没有限流，而存量有限流。
    补开关而不是补文档，是因为这条 CLI 的全部价值就在「只改启动命令那一行」。

    ## 包裹顺序

    **限流必须在最外层。** ASGI 里后包的在外，所以字典按「心跳在前、限流在后」排，
    逐个包下来限流落在最外。存量的拓扑是限流在进入编排之前就拦掉、被拒请求不经过
    任何心跳介入；顺序反了会让被限流拒绝的响应也流经心跳中间件，与存量不同构。

    ## 不装就完全不生效

    留空（默认）时本函数原样返回，一个中间件都不导入——`upgrade/` 不在发行包内，
    没装它的环境也不会因为本函数而报错。沿革见台账 NAR-0593。
    """
    raw = (os.environ.get(PATCHES_ENV) or "").strip()
    if not raw:
        return app
    wanted = [x.strip() for x in raw.split(",") if x.strip()]
    unknown = [x for x in wanted if x not in _PATCHES]
    if unknown:
        raise ValueError(
            f"{PATCHES_ENV} 里有不认识的补丁名 {unknown}；"
            f"可选值：{', '.join(sorted(_PATCHES))}。")
    # **按 `_PATCHES` 的声明顺序装，不按用户写的顺序**——包裹顺序决定行为，
    # 让它取决于环境变量里逗号两边谁在前，等于把一个正确性问题交给拼写习惯。
    for name, (mod_path, cls_name) in _PATCHES.items():
        if name not in wanted:
            continue
        try:
            mod = importlib.import_module(mod_path)
        except ImportError as exc:
            raise ImportError(
                f"装不上补丁 `{name}`：导入 `{mod_path}` 失败（{exc}）。"
                f"`upgrade/` 不在发行包内，需要让它在 `PYTHONPATH` 上——"
                f"通常是把仓根加进去。") from exc
        app = getattr(mod, cls_name)(app, **_patch_kwargs(name))
        _logger.info("已装兼容补丁 %s（%s）", name, cls_name)
    return app


def _resolve_factory(spec: str) -> Callable[[], Any]:
    """把 `包.模块:工厂名` 解析成可调用对象。

    解析失败时抛出**带原始指向的错误**——只报 `ImportError` 会让用户不知道是哪个
    环节配错了：模块名、工厂名、还是 `PYTHONPATH`。
    """
    if ":" not in spec:
        raise ValueError(
            f"宿主工厂的写法应为 `模块:工厂名`，实际收到 {spec!r}。例如 `host_app:create_app`。"
        )
    module_name, _, attr = spec.partition(":")
    try:
        module = importlib.import_module(module_name)
    except ImportError as exc:
        raise ImportError(
            f"导入宿主模块 {module_name!r} 失败：{exc}。"
            f"检查 {APP_FACTORY_ENV} 的取值与 PYTHONPATH。"
        ) from exc
    try:
        return getattr(module, attr)
    except AttributeError as exc:
        raise AttributeError(f"模块 {module_name!r} 里没有 {attr!r}。可用的名字见该模块。") from exc


def build_app(env: Optional[Mapping[str, str]] = None) -> Any:
    """按存量环境变量装配宿主应用。

    **先告警再装配**：不承接与待补两类的告警要在服务起来之前出现，否则它们会被
    启动日志淹掉，而那正是用户最需要看见的两条。
    """
    source: Mapping[str, str] = os.environ if env is None else env
    if env is None:
        # 只在真起服务（`env is None` 意味着读写的就是进程自己的 `os.environ`）
        # 时做这一步——对齐存量 `_init_no_proxy`，且必须先于其余装配发生，
        # 因为出站 httpx 客户端在 `trust_env=True` 下会读这两个变量。
        env_bridge.merge_no_proxy()
    env_bridge.warn_on_ineffective(source)
    spec = source.get(APP_FACTORY_ENV, "").strip() or DEFAULT_APP_FACTORY
    factory = _resolve_factory(spec)
    _logger.info("按存量环境变量装配宿主应用：%s", spec)
    return factory()


def main(argv: Optional[list[str]] = None) -> int:
    """入口：读存量环境变量，起服务。

    命令行参数**只接受覆盖**，不接受必填项——存量的启动命令没有参数，
    要求参数会让「只改模块名」这句话不成立。
    """
    import argparse

    parser = argparse.ArgumentParser(
        prog="python -m agent_runtime.bootstrap.legacy_compat",
        description="按存量 a2a_service 的环境变量契约起本版 runtime",
    )
    host_d, port_d, workers_d = env_bridge.serve_address()
    parser.add_argument("--host", default=None, help=f"覆盖 FASTAPI_HOST（当前 {host_d}）")
    parser.add_argument(
        "--port", type=int, default=None, help=f"覆盖 FASTAPI_PORT（当前 {port_d}）"
    )
    parser.add_argument(
        "--workers", type=int, default=None, help=f"覆盖 FASTAPI_WORKERS（当前 {workers_d}）"
    )
    args = parser.parse_args(argv)

    host = args.host or host_d
    port = args.port or port_d
    workers = args.workers or workers_d

    try:
        import uvicorn
    except ImportError as exc:  # pragma: no cover - 依赖缺失属环境问题
        raise ImportError(
            "起服务需要 uvicorn。它在本包的依赖清单里；"
            "若你用自己的宿主，请直接调用 build_app() 而不是本入口。"
        ) from exc

    # **传应用对象而不是导入串**：多 worker 时 uvicorn 要求可导入串，但那会绕过
    # build_app 的告警与工厂解析。故 worker 数大于 1 时明确拒绝，让用户改用进程管理器。
    if workers > 1:
        raise SystemExit(
            f"FASTAPI_WORKERS={workers}：本入口不起多 worker。"
            f"多进程属部署编排关注点，请用进程管理器或容器编排的副本数。"
            f"单进程内的并发由 asyncio 承担，不需要多 worker。"
        )

    # 告警要落在用户看得见的地方，而配置日志的权力属宿主——两条约束同时成立。
    #
    # `uvicorn.run()` 会用自带的 LOGGING_CONFIG 做一次 `dictConfig`，把此前的
    # handler 全部换掉，之前发出的告警随被换掉的 handler 一起丢弃；
    # 静默失效正是本模块要防的。
    #
    # 解法不是在库里配 root logger（`test_logging_discipline` 明禁，配置权是宿主的），
    # 而是把本包的日志器接进 uvicorn 自己的配置：在它的 LOGGING_CONFIG 里加一项，
    # 由 uvicorn 的 dictConfig 一并生效。这样既不碰 root，告警也不会被吞。
    # 注入手法已下沉为公开助手（`bootstrap/log_wiring.py`，DEFECT-DFX-D3）：
    # 工厂直建 app 的部署形态经它获得同等待遇。沿革见台账 NAR-0594。
    from agent_runtime.bootstrap.log_wiring import with_agent_runtime_logging  # noqa: PLC0415

    log_config = with_agent_runtime_logging()

    # 告警必须发在 handler 装好之后：`build_app()` 早于此处时，`agent_runtime`
    # 日志器还没有 handler，「不承接」那条告警会被丢弃。
    #
    # 故这里先手动挂一个与 `log_config["handlers"]["default"]` 同规格的 handler，再装配。
    # uvicorn 之后 `uvicorn.run(log_config=log_config)` 还会再走一次它自己的配置流程，
    # 同一份配置、对显式列出的 logger 是替换不是叠加，两次配置之间不会重复挂 handler，
    # 也不会丢告警。不直接调用声明式配置入口，写法与逐项手动装配 handler/formatter 等价。
    #
    # 用直接导入而不是从 `log_config["formatters"]["default"]["()"]` 解析——
    # 那个键的值是**字符串**（`"uvicorn.logging.DefaultFormatter"`），是给
    # dictConfig 自己做导入解析用的，不是可调用对象。沿革见台账 NAR-0595。
    from uvicorn.logging import DefaultFormatter

    _formatter_kwargs = {
        k: v for k, v in log_config["formatters"]["default"].items() if k != "()"
    }
    _default_handler = logging.StreamHandler(sys.stderr)
    _default_handler.setFormatter(DefaultFormatter(**_formatter_kwargs))
    # 取的是包根日志器，不是 __name__（那会是本文件自己的子日志器）——
    # 本包所有子日志器沿层级往上传播到这一个包根，装一次 handler 全包生效。
    _agent_logger = logging.getLogger("agent_runtime")
    _agent_logger.setLevel(logging.INFO)
    _agent_logger.propagate = False
    _agent_logger.addHandler(_default_handler)
    app = build_app()
    app = _wrap_patches(app)

    _logger.info("监听 %s:%s，worker 数 %s", host, port, workers)
    uvicorn.run(app, host=host, port=port, log_config=log_config)
    return 0


if __name__ == "__main__":  # pragma: no cover - 由 __main__.py 转调
    raise SystemExit(main())
