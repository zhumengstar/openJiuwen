# coding: utf-8

"""Card 解析端口的绑定判据（依赖倒置：端口不得空挂）。

## 这组判据防的是什么

`agent_runtime/ports/remote.py:76` 的 `RemoteAgentCardResolver` 此前**全仓零处被当作类型
使用**：实现不声明继承、装配处构造具体类、消费处的形参类型直接写具体类。
那样的端口是空挂的——它规定的契约没有任何一处在静态检查或装配期被核对过，
换一个实现时也没有东西能告诉你要满足什么。

同一文件 `:88-94` 的 `normalize_card_url` 更直接：它自述「放在 ports 模块是因为
它是**契约的一部分**——不同 resolver 实现必须归一到同一形式，否则同一远端会因写法差异
（有无尾斜杠）在目录里占两个位置」，而它**零调用**，实现处用 `base_url.rstrip("/")`
就地又写了一遍同样的规则。**两份规则各自演进，就是那句话描述的后果本身。**

同一文件 `:64-69` 刚删掉两个方法，删除理由逐字是「另立一个续接方法等于在权威之外
多一条契约，而它无人实现——**端口空挂正是这么来的**」。同一个模块里，
一边认定这是缺陷形态，一边留着三处同形态的东西。

## 每条判据怎样会失败

- 实现取消继承声明 → 第一条红
- 装配处把解析器的类型标注改回具体类（或去掉标注）→ 第二条红
- 归一规则被就地重写 → 第三条读到两种写法产出不同的请求地址
"""
from __future__ import annotations

import ast
import asyncio
import inspect
from typing import Any

from agent_runtime.adapters.outbound.remote.card_resolver import RemoteCardResolver
from agent_runtime.ports.remote import RemoteAgentCardResolver, normalize_card_url


def test_the_implementation_declares_the_port() -> None:
    """实现**显式**声明继承端口——按方法解析顺序判，不按 `issubclass` 判。

    **`issubclass` 在这里是假锚点**：该端口是可运行时检查的协议，`issubclass`
    走的是**结构化**判定——只要有个同名同签名的方法就为真，
    去掉继承声明后读数一模一样。变异验证当场读出了这一点：
    第一版用 `issubclass` 写，把继承声明删掉时判据**一条不红**。

    **不用「有没有 fetch 方法」判**同理：那是鸭子类型，任何巧合同名的类都能过，
    测不出「这个实现认领了哪份契约」。认领这件事只写在继承链上。

    **这条判据能失败**：去掉继承声明立刻转红。
    """
    assert RemoteAgentCardResolver in RemoteCardResolver.__mro__, (
        f"实现没有显式继承端口，方法解析顺序是 {RemoteCardResolver.__mro__}"
    )


def test_the_consumer_is_typed_against_the_port() -> None:
    """消费处按**端口**标注解析器，不是按具体实现类。

    生产上拉卡片的消费处是装配入口 `build_remote_coordinator`：它构造具体实现，
    用的却应当是端口契约。标注写具体类（或不标）时，端口对这条路径毫无约束力——
    静态检查不会按端口核对实现，换实现时也没有东西告诉你要满足什么。

    读的是源码里的标注：局部变量的标注运行期取不到。

    **这条判据能失败**：把标注改回具体类或去掉标注立刻转红。
    """
    from agent_runtime.bootstrap import remote_wiring

    tree = ast.parse(inspect.getsource(remote_wiring.build_remote_coordinator))
    annotated = [
        node.annotation for node in ast.walk(tree)
        if isinstance(node, ast.AnnAssign) and getattr(node.target, "id", "") == "resolver"
    ]
    assert len(annotated) == 1, f"装配入口里解析器的带标注赋值应恰有一处，实际 {len(annotated)} 处"
    annotation = annotated[0]
    assert isinstance(annotation, ast.Name) and annotation.id == RemoteAgentCardResolver.__name__, (
        f"装配入口里解析器的类型标注是 {ast.unparse(annotation)!r}，不是端口"
    )


def test_url_normalization_has_exactly_one_rule() -> None:
    """带尾斜杠与不带尾斜杠的同一个远端，拉卡片时打到**同一个地址**。

    这是「归一规则只有一份」的可观察后果。规则被就地重写成第二份时，
    两份可以各自演进——那正是端口上那段说明所警告的：
    同一远端因写法差异在目录里占两个位置。

    **这条判据能失败**：把实现里的归一改回自己写一遍、且与端口那份不一致，立刻转红。
    """
    requested: list[str] = []

    class _Response:
        status_code = 404

        @staticmethod
        def json() -> dict:
            return {}

    class _Client:
        @staticmethod
        async def get(url: str, **_kwargs: Any) -> _Response:
            requested.append(url)
            return _Response()

    resolver = RemoteCardResolver(_Client())

    asyncio.run(resolver.fetch("https://remote.example:9000/"))
    with_slash = list(requested)
    requested.clear()
    asyncio.run(resolver.fetch("https://remote.example:9000"))
    without_slash = list(requested)

    assert with_slash, "未发起任何卡片拉取请求"
    assert with_slash == without_slash, (
        f"尾斜杠写法产出了不同的请求地址：{with_slash} 对 {without_slash}"
    )
    # 端口那份规则本身也钉住——它是两侧共用的那一份
    assert normalize_card_url("https://x/") == normalize_card_url("https://x") == "https://x"
