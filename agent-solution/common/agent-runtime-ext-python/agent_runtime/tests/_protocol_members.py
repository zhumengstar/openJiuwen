"""运行期可检查协议的成员面，3.11 与 3.12 同一读法。

`Protocol.__protocol_attrs__` 是 3.12 才有的属性（测试团队 2026-10-28：三个判据文件 11 处在 3.11 上收集即失败，
而部署镜像与 `requires-python` 都是 3.11）。这里按 `typing` 自己的算法从协议类及其协议基类的 `__dict__`
与 `__annotations__` 收成员，剔除 `typing` 的特殊名；3.12 上另有判据核它与 `__protocol_attrs__` 逐字相等。
**不手写清单**——手写的会随契约演进而过期且过期时判据仍绿。
"""
from __future__ import annotations

#: `typing._SPECIAL_NAMES`（3.11）与 3.12 新增的几项并集：协议对象自带、不属契约的名字。
_SPECIAL_NAMES = frozenset({
    "__abstractmethods__", "__annotations__", "__dict__", "__doc__", "__init__", "__module__", "__new__",
    "__slots__", "__subclasshook__", "__weakref__", "__class_getitem__", "__match_args__", "__protocol_attrs__",
    "__non_callable_proto_members__", "__type_params__", "__parameters__", "__orig_bases__", "__orig_class__",
    "__firstlineno__", "__static_attributes__",
    # `typing._get_protocol_attrs`（3.11）另行跳过的两个协议内部标记
    "_is_protocol", "_is_runtime_protocol",
})


def protocol_members(proto: type) -> set[str]:
    """协议 `proto` 声明的成员名集合（方法、属性与标注），不含 `typing` 特殊名与 `_abc_` 内部名。"""
    members: set[str] = set()
    for base in proto.__mro__[:-1]:
        if base.__name__ in ("Protocol", "Generic"):
            continue
        names = list(getattr(base, "__dict__", {}).keys())
        names += list(getattr(base, "__annotations__", {}).keys())
        for name in names:
            if name.startswith("_abc_") or name in _SPECIAL_NAMES:
                continue
            members.add(name)
    return members


def same_as_runtime_attrs_when_available(proto: type) -> bool:
    """3.12 及以上：本函数的读数须与 `__protocol_attrs__` 逐字相等；更低版本没有该属性，恒真。"""
    runtime = getattr(proto, "__protocol_attrs__", None)
    if runtime is None:
        return True
    return set(runtime) == protocol_members(proto)


__all__ = ["protocol_members", "same_as_runtime_attrs_when_available"]
