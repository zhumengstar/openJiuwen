# coding: utf-8

"""协议满足性的判定核心（ports 层，所有层可依赖）。

## 为什么在 ports 而不在 bootstrap

判定「一个对象满不满足某个端口协议」是**关于端口的工具**，它的消费方分布在三层：
装配根（`bootstrap/a2a_app.py` 的能力位）、入站适配器（`adapters/inbound/a2a/push_receiver.py`
的回灌通道判定）、应用层（`application/active_streams.py` 的中断通知判定）。
放在 bootstrap 会让后两者反向依赖最外层，架构守门器会拦下这一形态。

本模块只用标准库（`inspect`／`typing`／`dataclasses`），无任何框架依赖，
满足 `.importlinter` 的 `inner-no-frameworks` 契约。

## 两个出口，一份判定

- `satisfies(value, protocol) -> bool`：能力判定用，不满足返回假
- `bootstrap/contract_check.py` 的 `require(...)`：装配期用，不满足即抛并给出可定位说明

**判定逻辑只有一份**——两份会各自演进，于是「装配期收下了」与「能力位认可了」
可能给出不同答案。

## 为什么不能用 `isinstance`

`@runtime_checkable` 协议的 `isinstance` **只查成员存不存在**，不看它是不是方法、
签名对不对。下面两例都为真：

    class BogusRunner:  claim_callback = "我不是方法，只是个字符串"
    isinstance(BogusRunner(), CallbackBackfiller)   -> True

    class BogusSink:
        can_backfill_callback = True
        def accept_push_callback(self): return True   # 少两个参数
    isinstance(BogusSink(), CallbackSink)            -> True

而这类布尔位驱动的是 Agent Card 的 `pushNotifications` 能力位与回调接收入口——
「对客户端声称支持完成回调」这件事，其判据不该是「有没有一个叫这个名字的属性」。
端口 `agent_runtime/ports/callback.py` 的 `CallbackSink` 自己写着「**由类型回答，不由探测回答**」。
沿革见台账 NAR-0685。
"""
from __future__ import annotations

from typing import Any, Optional, TypeVar


def _members_of(protocol: type) -> list[str]:
    """协议要求的成员名，用于错误信息。

    **不读解释器的内部属性**：那个属性在 3.12 才有，3.11 下取到空——错误信息会变成
    「契约要求：[]」，读的人无从判断少了什么。

    改按公开语义推导：协议类自己定义的、非私有的成员名（含注解声明的数据成员）。
    沿革见台账 NAR-0686。
    """
    names: set[str] = set()
    for klass in getattr(protocol, "__mro__", (protocol,)):
        if klass in (object,) or getattr(klass, "__module__", "") == "typing":
            continue
        names |= {name for name in vars(klass) if not name.startswith("_")}
        names |= {name for name in getattr(klass, "__annotations__", {}) if not name.startswith("_")}
    return sorted(names)


def _provides(value: Any, name: str, protocol: type) -> bool:
    """该成员是实现方**自己提供的**，而非从协议继承来的省略号方法体。

    取静态属性再与协议上的同名对象比对：是同一个对象就说明它来自协议本身。
    用静态取值而非普通取值，是为了不触发描述符与动态代理——判的是「有没有定义」，
    不是「取得到什么」。

    **校验的对象是实例，不是类**：数据成员常在构造期赋值（`self.agent_id = ...`），
    按类查会判成缺失、按实例查才准。

    **动态代理（以 `__getattr__` 提供成员）会被判为未提供，这是有意的**：静态取值
    看不见它，而那类实现的方法面在运行前不可知，装配期无从校验，放行等于把校验变成
    看运气；它跨解释器版本的行为也不一致。**替代路径**：在类上显式声明要暴露的方法
    （哪怕方法体只是转发给代理），装配即通过——显式声明本身就是这类实现该付的代价。
    沿革见台账 NAR-0687。
    """
    import inspect as _inspect

    try:
        got = _inspect.getattr_static(value, name)
    except AttributeError:
        return False
    return got is not getattr(protocol, name, object())


def _signature_mismatch(value: Any, name: str, protocol: type) -> Optional[str]:
    """该成员的签名与协议是否兼容；兼容返回空，否则返回一句可定位的说明。

    **只比三件事**：位置参数个数、关键字参数名集合、是不是协程。
    参数改名不算不符——位置调用不受影响，强求同名会拒掉正当的实现。
    类型标注也不比——协议的标注是意图，实现方可以写得更宽。

    这三件事各自对应一种静默失效：参数个数不对（调用当场抛，异常被上层吞）、
    关键字写成位置（同上）、方法不是协程（返回一个协程对象、副作用从不发生，
    而请求照样成功返回）。沿革见台账 NAR-0688。
    """
    import inspect as _inspect

    expected = getattr(protocol, name, None)
    if not callable(expected):
        return None
    try:
        got = _inspect.getattr_static(value, name)
    except AttributeError:
        return None
    got = getattr(got, "__func__", got)
    if not callable(got):
        # **协议要求它可调用，而实现方给的不是**：不拦时，用一个字符串冒充方法能同时骗过
        # `require()` 与 `isinstance()`（例见模块文档）。这不是「签名不同」，是根本不能调用
        # ——调用它当场抛属性错误或类型错误，而那是装配期这道门本该拦住的第一类形态。
        # 沿革见台账 NAR-0689。
        return (
            f"`{name}` 不是可调用对象（实得 {type(got).__name__}），而协议要求它是——"
            "调用它会当场抛，且异常多半被上层吞成一个与真实原因无关的内部错误"
        )
    # **签名从「实际会被调用的那个对象」取**：`getattr_static` 拿到的是未绑定的描述符，
    # `@classmethod` 的 `__func__` 首参是 `cls` 而不是 `self`，只剥 `self` 会把绑定后的
    # `(session, request)` 当成缺一个参数、在装配期误拒合法宿主。故取实例访问（`getattr`）
    # 得到的绑定形态：`classmethod` 的 `cls` 与普通方法的 `self` 已由描述符协议消掉；
    # `staticmethod` 本无接收者首参、原样返回。沿革见台账 NAR-0690。
    try:
        want_sig = _inspect.signature(expected)
    except (TypeError, ValueError):
        return None
    _static = _inspect.getattr_static(value, name)
    if getattr(_static, "__get__", None) is not None:
        try:
            have_sig = _inspect.signature(getattr(value, name))
        except ValueError:
            # 绑定签名读不出（invalid method signature，如无接收者的普通函数被当类属性
            # 赋值）：回退未绑定形态（fb80f7ebd 路径），仍读不出才拒。
            try:
                have_sig = _inspect.signature(got)
            except (TypeError, ValueError):
                return (
                    f"`{name}` 签名读不出——实际调用会当场抛，装配期即拒"
                    "（绑定签名读不出的提供者方法装配期拒绝，恢复 fb80f7ebd）"
                )
        except TypeError:
            return None  # 签名不可检视（个别内置），放行
        bound = False  # 不再剥首参：绑定签名读出（已绑定）或回退未绑定 got（fb80f7ebd 路径）
    else:
        # 非描述符（如 `functools.partial(P.method)`、实例属性里的普通函数）：
        # 接收者与调用参数都还在签名里，**不能剥首参**——剥了会把「实际调不通」
        # 的注入物放行（如 `partial(P.response_metadata)` 装配放行、调用时缺一个位置参数）。
        # 沿革见台账 NAR-0691。
        try:
            have_sig = _inspect.signature(got)
        except (TypeError, ValueError):
            return None
        bound = False

    # **判据是「能不能被协议的调用形态调用」，不是「签名长得一不一样」**。
    # 比得比协议还严会拒掉合法实现：多一个带默认值的关键字参数、多一个带默认值的位置参数、
    # 构造期把协程赋成实例属性（闭包式）、静态方法，都能被正常调用，端口文档也明写允许
    # 鸭型满足。沿革见台账 NAR-0692。
    try:
        probe = have_sig
        if bound and "self" in probe.parameters:
            probe = probe.replace(
                parameters=[x for n, x in probe.parameters.items() if n != "self"]
            )
        want = want_sig.replace(
            parameters=[x for n, x in want_sig.parameters.items() if n != "self"]
        )
        positional = len([
            param for param in want.parameters.values()
            if param.kind in (param.POSITIONAL_ONLY, param.POSITIONAL_OR_KEYWORD)
        ])
        #: **协议带变参（`hdel(key, *fields)`、`eval(script, keys, *args)`）时实现方也必须带变参**：去掉变参写成
        #: `hdel(self, key)` 照样能按固定参数绑上，调用时却一传字段就抛；写成恰好 N 个固定参数时，按「多给几个
        #: 实参试绑」的判法又会碰巧绑上（镜像检视 2026-10-27 实测），传多一个、少一个就对不上。
        variadic = any(x.kind is x.VAR_POSITIONAL for x in want.parameters.values())
        if variadic and not any(x.kind is x.VAR_POSITIONAL for x in probe.parameters.values()):
            return f"`{name}` 少了变参——协议签名 {want_sig} 带变参，实现方写成固定参数，传的个数一变就调用失败"
        #: **带变参时，协议的仅关键字参数在实现方不得是「可位置可关键字」的**：写在变参前面（`sadd(self, key, ttl_s, *members)`、
        #: `sadd(self, key, m1=None, ttl_s=None, *members)`）时，调用方多传几个成员就会按位置填到它、再与关键字实参冲突。
        #: 同名的**仅位置**参数不冲突（`sadd(self, ttl_s, /, *members, **options)`：位置的 `ttl_s` 接键，关键字的进
        #: `**options`，全量检视 2026-10-27 实测），不拦；没有 `**options` 接时关键字实参绑不上，由下面的最小试绑拦。
        #: 只判这一条与下面的最小试绑：变参前多出的必填参数（`eval(self, script, keys, arg1, *args)`）最小试绑即缺参；
        #: 多出的可选参数（`hdel(self, key, first=None, *fields)`）与把固定参数收进变参的转发（`hdel(self, *args, **kwargs)`）
        #: 协议允许的每种调用都接得住，照收。按参数个数判的写法连续几轮误放或误拒（两路检视 2026-10-27），判定与
        #: 「0 至 6 个变参逐个试绑」的结果逐写法对拍一致（见判据）。
        if variadic:
            for kw in (n for n, x in want.parameters.items() if x.kind is x.KEYWORD_ONLY):
                have = probe.parameters.get(kw)
                if have is not None and have.kind is have.POSITIONAL_OR_KEYWORD:
                    return (f"`{name}` 把协议的仅关键字参数 `{kw}` 写成了可按位置传的参数（协议签名 {want_sig}）——"
                            "调用方多传几个变参就会填到它、再与关键字实参冲突")
        #: 最小试绑。协议的仅关键字参数在实现方是同名**仅位置**参数、实现方又有 `**options` 时，真实调用把关键字实参
        #: 收进 `**options`，`inspect.Signature.bind` 却在该仅位置参数未被位置实参填上时报错（`sadd(self, key,
        #: ttl_s=None, /, *members, **options)`，全量检视 2026-10-27 在 3.12.3 实测）——这类名字不交给试绑；
        #: 实现方没有 `**options` 时真实调用同样报错，照常交给试绑拦下。
        var_keyword = any(x.kind is x.VAR_KEYWORD for x in probe.parameters.values())
        keywords: dict[str, None] = {}
        for n, x in want.parameters.items():
            if x.kind is not x.KEYWORD_ONLY:
                continue
            have = probe.parameters.get(n)
            if var_keyword and have is not None and have.kind is have.POSITIONAL_ONLY:
                continue
            keywords[n] = None
        probe.bind(*[None] * positional, **keywords)
    except TypeError as exc:
        return f"`{name}` 无法按协议的调用形态调用——{exc}（协议签名 {want_sig}）"

    if _inspect.iscoroutinefunction(expected) and not _inspect.iscoroutinefunction(got):
        return (
            f"`{name}` 不是协程，而协议要求它是——调用它只会拿到一个协程对象，"
            "副作用从不发生，而调用方看到的是「成功返回」"
        )
    return None


class ContractViolation(TypeError):
    """注入物不满足声明的契约。

    继承自类型错误：它就是一次类型不符，只是发生在运行期。
    """


def satisfies(value: Optional[Any], protocol: type) -> bool:
    """注入物是否满足协议——**布尔版，供能力判定使用**。

    未注入（`None`）返回假：没有这个件就没有这个能力。这与 `require` 视 `None` 为
    「不违约」是两回事——那里问的是「给的东西对不对」，这里问的是「有没有这个能力」。

    ## 为什么不返回 `TypeGuard`

    `TypeGuard[_P]` 需要把参数标成 `type[_P]`，而静态检查不允许把 `Protocol` 类
    传给 `type[X]`（`type-abstract`），只能靠全局放宽那条检查来压。
    **收窄由调用点用 `cast` 局部完成**，代价只在那几处。沿革见台账 NAR-0693。
    """
    if value is None or isinstance(value, type):
        return False
    expected = _members_of(protocol)
    if any(not _provides(value, name, protocol) for name in expected):
        return False
    return not any(
        _signature_mismatch(value, name, protocol) is not None for name in expected
    )


T = TypeVar("T")


def default_method(func: T) -> T:
    """标注**带默认体的成员**：装配期契约校验不要求实现方提供这类成员。

    Java default 方法的 Python 对位：实现类可以不写，写了仍核对签名。
    读取方是 `bootstrap/contract_check.py` 的 `require`（经 `_is_default_member`）。
    标注不改函数本体，协议的结构化子类型行为不变；成员名仍出现在协议成员清单里。
    """
    func.runtime_default_member = True  # type: ignore[attr-defined]
    return func


def _is_default_member(member: object) -> bool:
    """该成员是否带 `default_method` 标注（装配期校验用，见 `default_method`）。"""
    return bool(getattr(member, "runtime_default_member", False))


__all__ = ["satisfies", "default_method", "_is_default_member"]
