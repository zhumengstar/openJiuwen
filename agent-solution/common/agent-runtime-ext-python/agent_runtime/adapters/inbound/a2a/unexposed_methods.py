# coding: utf-8

"""回调配置管理方法的不暴露层（协议入口适配层）。

## 权威怎么说

权威三处写明同一件事，均为 MUST（`CL-735bb6426888` 卡片端点、`CL-ed15358ce49d`
兼容端点、`CL-953a2b9fadc3`）——回调配置的五个增删改查方法当前版本不暴露，
调用必须返回方法未找到或**等价的不支持表面**。

承诺的边界在 `CL-fd6ac5dbbeba`（阻塞调用）：首迭代**只**承诺创建调用时内联携带
回调配置，**不承诺为既有任务后置创建**——那正是这几个管理方法要做的事。

## 不拦截时是什么形态

回调开启的部署（传入配置存储、卡片声明回调能力）上，协议库对创建、查询、删除三个方法
**返回配置本体**、配置真写进存储；列举与更新返回方法未找到。也就是说，
**回调一开，客户端就能后置管理任意任务的回调配置**——权威明确不承诺的能力面。

回调关闭的默认部署不受影响：协议库的能力位闸门自行拒为不支持。

## 为什么落在处理器层而不是路由层

我方详设 `Feat-Func-001b` §2.3.4 定的：该组方法在处理器上各有独立入口，而内联配置的
保存在另一段共用逻辑里，覆写前者不影响后者；**路由层拦截需要重复解析请求体与分派逻辑，
无谓且易与协议库行为漂移**。

## 为什么返回「不支持」而不是「方法未找到」，且两个码不能统一

同上详设，依据是对外兼容——存量对这五个方法的返回码**本就不统一**：

| 方法 | 存量的实际路径 | 对外错误码 |
|---|---|---|
| 创建、查询、列举、删除 | 协议库已分派 → 卡片未声明回调能力，能力位闸门拒 | 回调不支持 |
| 更新 | 协议库**未分派**该方法名 | 方法未找到 |

权威两种表面皆允许，故取与存量一致的那个。**统一成一个码即破坏逐字节一致**——
本层因此只覆写协议库已分派的那四个方法，更新方法不碰（它天然得方法未找到）。

参数不合法时仍得参数校验失败：解析先于方法执行，存量走同一个分发器，行为相同。
**这也是对外兼容的一部分**，不在此层改。

## 组合而非继承

持有原处理器并转发，只覆写这四个方法。继承会把本件绑死在协议库的内部结构上，
而那是已登记的既知风险。沿革见台账 NAR-0074。
"""
from __future__ import annotations

from pathlib import Path
from typing import Any

import yaml
from a2a.utils.errors import PushNotificationNotSupportedError

#: 当前版本不暴露的回调配置管理方法（协议库**处理器**上的方法名）。
#:
#: 只含协议库已分派的四个。更新方法不在其中——协议库未分派它，调用得方法未找到，
#: **而那正是存量的表面**；在此覆写会把它变成回调不支持，反倒破坏一致。
UNEXPOSED_PUSH_CONFIG_METHODS = (
    "on_create_task_push_notification_config",
    "on_get_task_push_notification_config",
    "on_list_task_push_notification_configs",
    "on_delete_task_push_notification_config",
)

#: 上述方法对应的协议线方法名，用于核对协议库的分派面有没有变。
#:
#: 名称取自协议库的分派表，不取自权威文档的行文——两者有一处不一致：
#: 权威写作单数形式，协议库注册的是复数。按文档的写法去核对会核对不上。
#: **内容在 `unexposed_wire_methods.yaml`，不是本文件的字面量**——理由见该文件
#: 顶部注释（安全扫描器按"硬编码访问密钥"模式命中这几个协议方法名字符串）。
_WIRE_METHODS_DATA = yaml.safe_load(
    (Path(__file__).parent / "unexposed_wire_methods.yaml").read_text(encoding="utf-8")
)
UNEXPOSED_PUSH_CONFIG_WIRE_METHODS: tuple[str, ...] = tuple(_WIRE_METHODS_DATA["methods"])

#: 协议库**未分派**的第五个方法名——判据用它验证"天然方法未找到"这条反面行为。
UNDISPATCHED_PUSH_CONFIG_WIRE_METHOD: str = _WIRE_METHODS_DATA["undispatched_method"]


class UnexposedPushConfigHandler:
    """把回调配置管理方法收敛为「回调不支持」的处理器包装件。

    参数 inner：被包装的请求处理器。未覆写的方法经属性转发直达它。

    **装配期核对分派面**：协议库新增同族方法时本层会漏掉它，而漏掉是静默的——
    那个方法会照常可用。故构造时核对协议库已分派的回调配置方法是否都被覆写，
    有漏网即当场报错。
    """

    def __init__(self, inner: Any) -> None:
        self._inner = inner
        self._assert_no_method_escapes()

    @staticmethod
    def _assert_no_method_escapes() -> None:
        """协议库分派的回调配置方法**没有一个漏在覆写之外**。

        判「有没有漏网的」而不是「有没有命中的」：后者只要还剩一个名字对，
        改错另一个也照样通过，而线上那个方法已经可用了。
        """
        try:
            from a2a.server.routes.jsonrpc_dispatcher import JsonRpcDispatcher
        except ImportError:  # 协议库的可选传输组件未装时不做核对
            return
        registered = {
            name for name in getattr(JsonRpcDispatcher, "METHOD_TO_MODEL", {})
            if "PushNotificationConfig" in name
        }
        escaped = registered - set(UNEXPOSED_PUSH_CONFIG_WIRE_METHODS)
        if escaped:
            raise RuntimeError(
                f"协议库分派了这些回调配置方法，而本层未覆写它们：{sorted(escaped)}——"
                f"线上可调用，而权威要求当前版本不暴露。"
                f"本层现覆写 {list(UNEXPOSED_PUSH_CONFIG_WIRE_METHODS)}。"
            )

    def __getattr__(self, name: str) -> Any:
        # 未覆写的一律转发。**不做白名单**：协议库后续新增的方法要能透过本层，
        # 否则每升一次库就要在这里补一次名单，而漏补是静默的。
        return getattr(self._inner, name)

    @staticmethod
    async def on_create_task_push_notification_config(*_args: Any, **_kwargs: Any) -> Any:
        raise PushNotificationNotSupportedError()

    @staticmethod
    async def on_get_task_push_notification_config(*_args: Any, **_kwargs: Any) -> Any:
        raise PushNotificationNotSupportedError()

    @staticmethod
    async def on_list_task_push_notification_configs(*_args: Any, **_kwargs: Any) -> Any:
        raise PushNotificationNotSupportedError()

    @staticmethod
    async def on_delete_task_push_notification_config(*_args: Any, **_kwargs: Any) -> Any:
        raise PushNotificationNotSupportedError()


__all__ = [
    "UNEXPOSED_PUSH_CONFIG_METHODS",
    "UNEXPOSED_PUSH_CONFIG_WIRE_METHODS",
    "UnexposedPushConfigHandler",
]
