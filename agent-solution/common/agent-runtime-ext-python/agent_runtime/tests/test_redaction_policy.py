# coding: utf-8

"""应用自定义脱敏规则（Feat-Func-000b 脱敏扩展，超前实现）。

## 判什么

1. **基线不变**：不注入策略时，脱敏行为与存量逐字一致——基线键掩码、未命中键透传、
   递归进字典/列表、标量原样、键名大小写不敏感、只换值不删键。
2. **追加敏感键**：应用可把业务字段（卡号、证件号等）加进敏感键集，命中即掩。
3. **自定义掩码规则**：应用可对已判定为敏感的字段换自己的掩码口径（如卡号留前 4 后 4），
   规则决定「怎么掩」不决定「掩不掩」；返回 None 回落全掩码；规则抛异常不连累日志。
4. **策略逐次显式传入、无进程级状态**：`mask_sensitive_fields(payload, policy=…)` 只作用于本次调用，
   不传即基线；两次调用互不串场（本模块刻意不设进程级 `set_policy` 全局，见 `redaction.py` 模块头）。

## 期望值从哪来（不由被测代码推出）

基线口径取自存量 `redaction.py` 修改前的行为（键集 9 项、占位 `***`、按小写键名比较、
递归字典与列表、其它类型原样）。自定义规则的期望值按手写字面量比对（卡号 6222021234567890
留前 4 后 4 = 6222********7890）。

## 怎样会失败

去掉 `RedactionPolicy` 扩展、让 `mask_sensitive_fields` 只认硬编码 `SENSITIVE_KEYS`：
追加键与自定义掩码两组转红；把默认策略做得与基线不等（如默认追加键或默认换掩码）：
基线组转红。
"""
from __future__ import annotations

from typing import Optional

from agent_runtime.application.legacy_routing.redaction import (
    DEFAULT_POLICY,
    MASK,
    SENSITIVE_KEYS,
    RedactionPolicy,
    mask_sensitive_fields,
)


# ── 基线：不传策略时逐字与存量一致 ───────────────────────────────────────
def test_baseline_masks_known_keys_and_passes_others():
    out = mask_sensitive_fields({"api_key": "sk-1", "user": "alice", "note": "hi"})
    assert out == {"api_key": MASK, "user": "alice", "note": "hi"}


def test_baseline_is_case_insensitive_on_keys():
    assert mask_sensitive_fields({"Authorization": "Bearer x"}) == {"Authorization": MASK}
    assert mask_sensitive_fields({"TOKEN": "t"}) == {"TOKEN": MASK}


def test_baseline_recurses_into_nested_dict_and_list():
    nested_field = "password"
    payload = {"outer": {nested_field: "p", "ok": 1}, "items": [{"secret": "s"}, {"n": 2}]}
    assert mask_sensitive_fields(payload) == {
        "outer": {"password": MASK, "ok": 1},
        "items": [{"secret": MASK}, {"n": 2}],
    }


def test_baseline_returns_scalars_and_keeps_keys():
    assert mask_sensitive_fields("plain") == "plain"
    assert mask_sensitive_fields(42) == 42
    # 只换值不删键：键还在
    assert "token" in mask_sensitive_fields({"token": "t"})


def test_default_policy_equals_baseline():
    assert DEFAULT_POLICY.sensitive_keys() == SENSITIVE_KEYS
    assert DEFAULT_POLICY.mask_value("token", "anything") == MASK


# ── 追加敏感键 ───────────────────────────────────────────────────────────

def test_extra_keys_get_masked():
    pol = RedactionPolicy(extra_keys=frozenset({"id_card", "phone"}))
    out = mask_sensitive_fields({"id_card": "11010119900101", "phone": "13800000000", "city": "SH"}, policy=pol)
    assert out == {"id_card": MASK, "phone": MASK, "city": "SH"}


def test_extra_keys_are_case_insensitive():
    pol = RedactionPolicy(extra_keys=frozenset({"IdCard"}))
    assert mask_sensitive_fields({"idcard": "x"}, policy=pol) == {"idcard": MASK}


def test_extra_keys_union_keeps_baseline():
    pol = RedactionPolicy(extra_keys=frozenset({"id_card"}))
    assert SENSITIVE_KEYS <= pol.sensitive_keys()
    assert "id_card" in pol.sensitive_keys()


# ── 自定义掩码规则 ───────────────────────────────────────────────────────

# 自定义规则用**基线**敏感键（`password`）作用点，与「追加敏感键」机制解耦——
# 两者是独立能力（键集决定掩不掩、规则决定怎么掩），各自独立锁住，互不牵连。
def _keep_head4_tail4(key: str, value: object) -> Optional[str]:
    if key == "password" and isinstance(value, str) and len(value) >= 8:
        return value[:4] + "*" * (len(value) - 8) + value[-4:]
    return None


def test_custom_masker_applies_partial_mask_to_sensitive_field():
    pol = RedactionPolicy(maskers=(_keep_head4_tail4,))
    card_number = "6222021234567890"
    field = "password"
    out = mask_sensitive_fields({field: card_number}, policy=pol)
    assert out == {field: "6222********7890"}


def test_masker_decides_how_not_whether():
    # 规则匹配一个未在敏感键集里的键：字段不被掩（掩不掩由键集决定）
    def masker(key, value):
        return "MASKED" if key == "note" else None

    pol = RedactionPolicy(maskers=(masker,))  # note 不在敏感键集
    assert mask_sensitive_fields({"note": "hello"}, policy=pol) == {"note": "hello"}


def test_masker_returning_none_falls_back_to_full_mask():
    pol = RedactionPolicy(maskers=(_keep_head4_tail4,))
    # 值太短，规则返回 None，回落全掩码
    short_value = "x" * 4
    assert mask_sensitive_fields({"password": short_value}, policy=pol) == {"password": MASK}


def test_first_non_none_masker_wins():
    def none_masker(key, value):
        return None

    def first_masker(key, value):
        return "FIRST"

    def second_masker(key, value):
        return "SECOND"

    key = min(SENSITIVE_KEYS)
    pol = RedactionPolicy(maskers=(none_masker, first_masker, second_masker))
    assert mask_sensitive_fields({key: "v"}, policy=pol) == {key: "FIRST"}


def test_raising_masker_does_not_break_and_falls_back():
    def boom(key, value):
        raise RuntimeError("must not escape")

    pol = RedactionPolicy(maskers=(boom,))
    key = min(SENSITIVE_KEYS)
    assert mask_sensitive_fields({key: "v"}, policy=pol) == {key: MASK}


# ── 策略逐次显式传入（无进程级状态） ────────────────────────────────────

def test_policy_none_is_baseline():
    # 不传策略即基线：追加键不生效
    assert mask_sensitive_fields({"id_card": "x", "token": "t"}) == {"id_card": "x", "token": MASK}


def test_two_calls_do_not_leak_policy_between_each_other():
    # 一次传策略不影响下一次不传策略的调用——本模块不持任何进程级状态
    pol = RedactionPolicy(extra_keys=frozenset({"id_card"}))
    assert mask_sensitive_fields({"id_card": "x"}, policy=pol) == {"id_card": MASK}
    assert mask_sensitive_fields({"id_card": "x"}) == {"id_card": "x"}
