# coding: utf-8

"""影子任务的对外视图过滤（总体设计 §5「对外兼容锁」第 3 条）。

## 为什么必须是装饰器，而不是在入站拦

JSON-RPC 的方法分发整个交给了协议库的默认请求处理器，入站适配器里**没有拦截点**；
而影子任务又必须留在同一个任务存储里（上游详设明写不新增批次存储接口）。
两条路都堵死，只剩「装配时注入两个视图」这一种形态：

- **对外视图** —— 本装饰器，交给协议库的请求处理器
- **内部视图** —— 未过滤的原始存储，供内部编排读取

过滤只作用于对外视图。内部消费方必须能读到影子任务，否则批次协调无法工作。

**当前状态**：影子任务的**内部读取方尚未接线**——`domain/remote/delegation.py` 定义了
`ShadowTask` 数据结构，但没有任何生产代码从存储读取影子任务。故组合根目前只有一个
消费方（协议库），拿的是对外视图。等批次协调接线时，它必须取未包装的原始存储，
**并同时补一条判据考核这一点**——否则隔离做过头（内部也读不到）与做不到同样是缺陷。

## 为什么返回「不支持的操作」而非另两种

| 备选 | 为什么不用 |
|---|---|
| 任务不存在 | **掩盖事实**——客户端会以为自己拼错了标识，转而去排查调用方 |
| 拒绝访问 | 协议库的标准错误面中无授权类类型；且该措辞隐含身份判断，而 runtime 无授权模型——影子任务是对**所有**客户端一律不可见，与调用方身份无关 |

## 覆盖范围

本版对外受支持的方法只有三个：发送消息、流式发送消息、按标识查询任务。
其中只有查询会按标识读取存储，故本装饰器覆盖 `get`。

**列表方法本版对外不支持**；将来若支持，`list` 必须一并过滤——否则影子任务会整批泄漏。
本装饰器已实现 `list` 过滤，但它当前不在对外路径上，属前置准备。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

from a2a.types.a2a_pb2 import Task
from a2a.utils.errors import UnsupportedOperationError

_logger = logging.getLogger(__name__)

# 影子任务的标识约定**在领域层**——它被进站与出站两个方向共用，
# 放在任一侧都会让另一侧反向依赖。此处重导出，既有调用方无需改动。
from agent_runtime.adapters.shadow import SHADOW_PREFIX, is_shadow  # noqa: E402

#: **显式声明重导出面**。只 import 不用会被判「未用导入」，而这两个名字
#: 正是本模块要转出去的——写进 `__all__` 才是「对外提供」而不是「忘了删」。
__all__ = ["SHADOW_PREFIX", "OutwardTaskStoreView", "is_shadow"]


class OutwardTaskStoreView:
    """任务存储的对外视图：拒绝影子任务，其余原样委派。

    实现者必须保证：**除影子任务外，本视图与原始存储行为完全一致**。
    它不是访问控制层，不做身份判断，也不改写任何非影子任务的数据。
    """

    def __init__(self, delegate: Any) -> None:
        self._delegate = delegate

    async def get(self, task_id: str, context: Any = None) -> Optional[Task]:
        """按标识读取任务。命中影子前缀时抛出「不支持的操作」。

        **不返回 None**：那等价于「任务不存在」，正是上面表格里排除的那种掩盖。
        """
        if is_shadow(task_id):
            _logger.info("对外视图拒绝影子任务读取：%s", task_id)
            raise UnsupportedOperationError(message="影子任务对外不可见")
        return await self._delegate.get(task_id, context)

    async def save(self, task: Task, context: Any = None) -> None:
        """写入原样委派。

        **写不过滤**：影子任务由内部编排组件写入，而内部持有的是未过滤的原始存储，
        不经本视图。此处若也拒绝，只会在将来某个内部调用误接对外视图时制造难查的故障。
        """
        return await self._delegate.save(task, context)

    async def delete(self, task_id: str, context: Any = None) -> None:
        """删除同样拒绝影子任务——它属内部编排状态，对外不可见即不可删。"""
        if is_shadow(task_id):
            _logger.info("对外视图拒绝影子任务删除：%s", task_id)
            raise UnsupportedOperationError(message="影子任务对外不可见")
        return await self._delegate.delete(task_id, context)

    async def list(self, params: Any, context: Any = None) -> Any:
        """列表结果剔除影子任务。

        本版对外不支持列表方法，故该路径当前不可达；实现它是为了「将来支持列表时
        不必回头补」——补的时机往往在支持列表的那次改动之后，中间那段窗口会整批泄漏。
        """
        resp = await self._delegate.list(params, context)
        tasks = getattr(resp, "tasks", None)
        if tasks is None:
            return resp
        kept = [t for t in tasks if not is_shadow(getattr(t, "id", ""))]
        dropped = len(tasks) - len(kept)
        if dropped:
            _logger.info("对外视图从列表结果剔除影子任务 %d 条", dropped)
            del resp.tasks[:]
            resp.tasks.extend(kept)
        return resp

    def __getattr__(self, name: str) -> Any:
        """未显式覆盖的成员透传给被装饰对象。

        这让本视图可与其他存储装饰器叠加，且不必随被装饰者新增方法而同步修改——
        但**新增的读取类方法必须回来显式覆盖**，否则会绕过过滤。
        """
        return getattr(self._delegate, name)
