# coding: utf-8

"""装配期的契约校验。

## 它防的是什么

装配函数若收下任意对象、不问它满不满足契约，残缺的注入物会造成：

| 注入物 | 现象 |
|---|---|
| 缺流式方法的处理器 | 请求打进来才炸，对外只有一个通用内部错误码 |
| 方法名拼错的处理器 | 请求一路成功返回，而启动钩子**从未被调用过** |
| 方法名拼错的存储 | 请求成功返回，会话上下文根本没写进去（异常被上层吞成一条告警） |
| 缺方法的缓存 | 判重失效，重复回调被当成首次 |

四种的共同点：故障点离原因很远，或者根本没有故障点，集成方从响应里看不出是自己少了方法。

## 判定形态：逐成员问「是不是自己提供的」

不用 `isinstance` 作判据：协议的方法体是省略号，显式继承端口（端口文档推荐的写法）的实现
会继承到一个返回空且不报错的方法，成员检查恒真，校验因此放过按文档写的实现。改为逐成员取
静态属性、与协议上的同名对象比对，是同一个即说明它继承自协议、并非自有实现；该判定跨解释器
版本行为一致，而 `isinstance` 对协议的判定在版本间有差异。

校验落在装配期、不满足即抛、不做鸭子式兜底：装配期失败发生在启动时、上下文完整、不影响任何
在途请求。类型注解不在运行期生效，上游编译期类型系统在装配期完成的这件事，本语言里就落在这
一次运行期检查上。沿革见台账 NAR-0579。
"""
from __future__ import annotations

from typing import Any, Iterator, Optional

# 判定核心下沉到 ports 层——它的消费方分布在装配根、入站适配器与应用层三处，
# 放在 bootstrap 会让后两者反向依赖最外层（违反分层方向）。
# 本模块只保留装配期那个「不满足即抛」的出口。沿革见台账 NAR-0580。
from agent_runtime.ports.contract import (
    ContractViolation,
    _is_default_member,
    _members_of,
    _provides,
    _signature_mismatch,
    satisfies,
)


def _mismatches(value: Any, expected: Any, protocol: Any) -> Iterator[Any]:
    """逐个成员比签名，产出不符项（相符的产出 None，由调用方滤掉）。

    **提成具名函数**：内联时那条 `for` 子句要跨行，上游 CodeCheck 判子句跨行。
    """
    for name in expected:
        yield _signature_mismatch(value, name, protocol)


def require(value: Optional[Any], protocol: type, *, param: str) -> None:
    """校验注入物满足协议；不满足即抛。

    参数 value：注入物。为空表示未注入——**未注入不是违约**，可选依赖本就可以不给。
    参数 protocol：可运行期检查的协议。
    参数 param：装配函数的参数名，用于错误信息定位。
    """
    if value is None:
        return
    # **传了类而非实例**：漏一对括号是常见笔误。不单独识别时，报出的类型名是元类名
    # （协议的元类），与集成方写的类名毫无关系——他拿着那个名字什么也查不到。
    if isinstance(value, type):
        raise ContractViolation(
            f"参数 `{param}` 收到的是**类** `{value.__name__}` 而不是它的实例——"
            f"多半是漏了一对括号（写成 `{value.__name__}` 而非 `{value.__name__}()`）。"
        )
    expected = _members_of(protocol)
    # 带默认体的成员（`@default_method`）对实现方可选：不要求提供，提供了仍走上面的签名核对。
    missing = [name for name in expected
               if not (_provides(value, name, protocol) or _is_default_member(getattr(protocol, name, None)))]
    if not missing:
        # 成员齐全，再比签名——只比位置参数个数、关键字参数名、是否协程三件事。
        problems = [
            note for note in _mismatches(value, expected, protocol) if note
        ]
        if problems:
            raise ContractViolation(
                f"参数 `{param}` 的注入物 {type(value).__name__} 成员齐全但签名不符：\n"
                + "\n".join(f"    · {note}" for note in problems)
                + "\n  签名不符的后果多是**静默失效**：调用当场抛而异常被上层吞，"
                "或方法不是协程于是副作用从不发生——两种情形下请求都照样成功返回。"
            )
        return
    inherited = [name for name in missing if hasattr(value, name)]
    detail = f"缺少：{missing}"
    if inherited:
        detail += (
            f"（其中 {inherited} 看似存在，实为从端口继承来的省略号方法体——"
            f"调用它返回空且不报错，故不算实现）"
        )
    raise ContractViolation(
        f"参数 `{param}` 的注入物 {type(value).__name__} 不满足 {protocol.__name__}——{detail}。"
        f"契约要求：{expected}。"
        f"\n  装配期拒绝而非放行：放行的话，故障会推迟到请求打进来时才出现，"
        f"而那时对外只有一个通用内部错误码，看不出是注入物少了方法。"
    )


#: `satisfies` 在此重新导出，使既有的 `bootstrap.contract_check` 导入路径继续可用。
__all__ = ["ContractViolation", "require", "satisfies"]


def require_present(value: Optional[Any], protocol: type, *, param: str) -> None:
    """校验注入物**存在且**满足协议——缺失即违约。

    与 `require` 的差别只有一条：**空值不放行**。

    `require` 的语义是「可选依赖：不注入就用默认」，多处调用点依赖它，
    不能改。而有些依赖缺了 runtime 就跑不了——权威 `CL-f211193047e5` 逐字要求
    「no handler registered 必须拒绝执行，错误语义应表达为不可执行的 no-handler」。

    **为什么要在装配期拒绝**：放行时故障推迟到第一个请求打进来，
    那时对外是通用内部错误（`-32603 Internal error`）——
    集成方看不出是「这个 runtime 根本没装处理器」还是「处理器崩了」，
    而两者的处置完全不同：前者要改部署，后者要查日志。

    装配期拒绝把它变成部署时的一次明确失败：起不来，且错误信息说清缺什么。
    沿革见台账 NAR-0581。
    """
    if value is None:
        raise ContractViolation(
            f"参数 `{param}` 必须注入，实为空——"
            f"本 runtime 缺它跑不起来（须满足 {protocol.__name__}）。"
            "装配期拒绝而非放行：放行时故障会推迟到第一个请求打进来，"
            "那时对外只有一个通用内部错误码，集成方看不出是缺件还是崩了"
        )
    require(value, protocol, param=param)
