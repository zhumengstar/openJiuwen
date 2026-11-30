"""Rule-based intent and slot extraction for CLI integration."""
from __future__ import annotations

import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .config import AMOUNT_MAX, AMOUNT_MIN
from .money_format import format_money_yuan
from .paths import SKILL_ROOT

PRODUCTS_PATH = SKILL_ROOT / "resources" / "data" / "products.json"

ARABIC_AMOUNT = re.compile(r"(\d+(?:\.\d+)?)\s*(?:元|块|块钱)")
CHINESE_NUM = {
    "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5,
    "六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
}
UNSUPPORTED_PATTERN = re.compile(r"(八卦|天气|新闻|笑话|明星)")


@dataclass(frozen=True)
class WealthProduct:
    product_id: str
    name: str
    min_amount: float
    max_amount: float

    @staticmethod
    def from_raw(raw: dict[str, Any]) -> "WealthProduct":
        return WealthProduct(
            product_id=raw["productId"],
            name=raw["name"],
            min_amount=float(raw.get("minAmount", AMOUNT_MIN)),
            max_amount=float(raw.get("maxAmount", AMOUNT_MAX)),
        )


class ProductCatalog:
    _cache: list[WealthProduct] | None = None

    @classmethod
    def all(cls) -> list[WealthProduct]:
        if cls._cache is None:
            with PRODUCTS_PATH.open(encoding="utf-8") as f:
                cls._cache = [WealthProduct.from_raw(p) for p in json.load(f)]
        return cls._cache

    @classmethod
    def find_by_name(cls, name: str | None) -> WealthProduct | None:
        if not name:
            return None
        for p in cls.all():
            if p.name == name:
                return p
        return None

    @classmethod
    def find_by_id(cls, product_id: str | None) -> WealthProduct | None:
        if not product_id:
            return None
        for p in cls.all():
            if p.product_id == product_id:
                return p
        return None


@dataclass(frozen=True)
class SlotSnapshot:
    amount: float | None = None
    product_name: str | None = None

    @staticmethod
    def empty() -> "SlotSnapshot":
        return SlotSnapshot()

    def merge(self, other: "SlotSnapshot | None") -> "SlotSnapshot":
        if other is None:
            return self
        amount = self.amount if self.amount is not None else other.amount
        product = self.product_name if self._has_product(self.product_name) else other.product_name
        return SlotSnapshot(amount, product)

    def is_complete(self) -> bool:
        return self.amount is not None and self._has_product(self.product_name)

    def is_empty(self) -> bool:
        return self.amount is None and not self._has_product(self.product_name)

    @staticmethod
    def _has_product(name: str | None) -> bool:
        return bool(name and name.strip())


class IntentSlotStore:

    def __init__(self) -> None:
        self._by_key: dict[str, SlotSnapshot] = {}

    def get(self, conversation_id: str | None, user_id: str | None) -> SlotSnapshot:
        conv = self._get_direct(self._conv_key(conversation_id))
        user = self._get_direct(self._user_key(user_id))
        if conv is None and user is None:
            return SlotSnapshot.empty()
        if conv is None:
            if user is None:
                raise RuntimeError("user snapshot expected when conv is absent")
            return user
        if user is None:
            return conv
        return conv.merge(user)

    def save(self, conversation_id: str | None, user_id: str | None, snapshot: SlotSnapshot) -> None:
        if snapshot.is_empty():
            return
        conv_key = self._conv_key(conversation_id)
        if conv_key:
            merged = snapshot
            user_key = self._user_key(user_id)
            if user_key and user_key in self._by_key:
                merged = self._by_key[user_key].merge(merged)
                del self._by_key[user_key]
            self._by_key[conv_key] = merged
            return
        user_key = self._user_key(user_id)
        if user_key:
            existing = self._by_key.get(user_key)
            self._by_key[user_key] = snapshot if existing is None else existing.merge(snapshot)

    def clear(self, conversation_id: str | None, user_id: str | None) -> None:
        conv_key = self._conv_key(conversation_id)
        if conv_key and conv_key in self._by_key:
            del self._by_key[conv_key]
        user_key = self._user_key(user_id)
        if user_key and user_key in self._by_key:
            del self._by_key[user_key]

    def _get_direct(self, key: str | None) -> SlotSnapshot | None:
        return None if key is None else self._by_key.get(key)

    @staticmethod
    def _conv_key(conversation_id: str | None) -> str | None:
        if not conversation_id or not conversation_id.strip():
            return None
        return f"c:{conversation_id.strip()}"

    @staticmethod
    def _user_key(user_id: str | None) -> str | None:
        if not user_id or not user_id.strip():
            return None
        return f"u:{user_id.strip()}"


def extract_slots_from_text(query: str) -> SlotSnapshot:
    if not query or not query.strip():
        return SlotSnapshot.empty()
    text = query.strip()
    product_name = _find_product_name(text)
    amount_text = _strip_product_name(text, product_name)
    amount = _parse_amount(amount_text)
    if amount is None and amount_text:
        match = ARABIC_AMOUNT.search(amount_text)
        if match:
            amount = float(match.group(1))
    return SlotSnapshot(amount, product_name)


def _find_product_name(text: str) -> str | None:
    for product in ProductCatalog.all():
        if product.name in text:
            return product.name
    return None


def _strip_product_name(text: str, product_name: str | None) -> str:
    if not product_name:
        return text
    stripped = text.replace(product_name, " ").strip()
    return "" if not stripped else stripped


def _parse_amount(text: str) -> float | None:
    if not text:
        return None
    match = ARABIC_AMOUNT.search(text)
    if match:
        return float(match.group(1))
    wan = re.search(r"(\d+(?:\.\d+)?)\s*万", text)
    if wan:
        return float(wan.group(1)) * 10_000
    stripped = text.strip()
    if re.fullmatch(r"\d+(?:\.\d+)?", stripped):
        return float(stripped)
    return None


def parse_purchase_amount(text: str) -> float | None:
    """Extract purchase amount from workflow HITL answer or natural language."""
    if not text or not str(text).strip():
        return None
    slots = extract_slots_from_text(str(text))
    if slots.amount is not None:
        return slots.amount
    return _parse_amount(str(text))


def _amount_bounds(
    product_name: str | None,
    amount_min: float,
    amount_max: float,
) -> tuple[float, float]:
    product = ProductCatalog.find_by_name(product_name)
    if product is None:
        return amount_min, amount_max
    return product.min_amount, min(product.max_amount, amount_max)


def build_invalid_amount_reply(
    product_name: str | None,
    amount_min: float = AMOUNT_MIN,
    amount_max: float = AMOUNT_MAX,
) -> str:
    product = ProductCatalog.find_by_name(product_name)
    min_amt = product.min_amount if product else amount_min
    lo, hi = _amount_bounds(product_name, amount_min, amount_max)
    return (
        f"该产品起步购买金额为{format_money_yuan(min_amt)}，"
        f"请重新修改购买金额（{lo:.0f}~{hi:.0f}元）"
    )


def validate_purchase_amount(
    amount: float,
    *,
    product_name: str | None = None,
    amount_min: float = AMOUNT_MIN,
    amount_max: float = AMOUNT_MAX,
) -> str | None:
    """Return error message if invalid, else None."""
    lo, hi = _amount_bounds(product_name, amount_min, amount_max)
    if amount < lo or amount > hi:
        return build_invalid_amount_reply(product_name, amount_min, amount_max)
    return None


def build_follow_up_reply(merged: SlotSnapshot) -> str:
    if merged.product_name and merged.amount is None:
        return f"您已选择{merged.product_name}，请问您需要购买多少金额？"
    if merged.amount is not None and not merged.product_name:
        names = "、".join(p.name for p in ProductCatalog.all())
        return f"请问您想购买哪款理财产品？目前可售产品有：{names}。"
    return "请说明要购买的产品名称和金额，例如：我要买10000块产品A产品。"


@dataclass(frozen=True)
class IntentResult:
    intent: str
    amount: float | None = None
    product_id: str | None = None
    product_name: str | None = None
    reply: str = ""
    reply_source: str = "rule"

    def is_purchase(self) -> bool:
        return self.intent == "purchase_wealth"

    @staticmethod
    def purchase(amount: float, product: WealthProduct, reply: str) -> "IntentResult":
        return IntentResult(
            intent="purchase_wealth",
            amount=amount,
            product_id=product.product_id,
            product_name=product.name,
            reply=reply,
        )

    @staticmethod
    def unsupported(reply: str) -> "IntentResult":
        return IntentResult(intent="unsupported", reply=reply)

    @staticmethod
    def invalid_amount(
        reply: str,
        *,
        amount: float | None = None,
        product_name: str | None = None,
    ) -> "IntentResult":
        return IntentResult(
            intent="invalid_amount",
            amount=amount,
            product_name=product_name,
            reply=reply,
        )

    @staticmethod
    def invalid_product(reply: str) -> "IntentResult":
        return IntentResult(intent="invalid_product", reply=reply)

    @staticmethod
    def missing_info(reply: str, amount: float | None = None, product_name: str | None = None) -> "IntentResult":
        return IntentResult(intent="missing_info", amount=amount, product_name=product_name, reply=reply)


class IntentService:

    def __init__(self, slot_store: IntentSlotStore | None = None):
        self._slots = slot_store or IntentSlotStore()

    def parse(
        self,
        query: str,
        *,
        conversation_id: str | None = None,
        user_id: str | None = None,
        amount_min: float = AMOUNT_MIN,
        amount_max: float = AMOUNT_MAX,
    ) -> IntentResult:
        known = self._slots.get(conversation_id, user_id)
        raw = self._rule_parse(query, amount_min, amount_max)
        if raw.intent == "unsupported":
            self._slots.clear(conversation_id, user_id)
            return raw
        if raw.intent == "invalid_product":
            self._slots.clear(conversation_id, user_id)
            return raw
        if raw.intent == "invalid_amount":
            slots = extract_slots_from_text(query)
            if slots.product_name:
                self._slots.save(
                    conversation_id,
                    user_id,
                    SlotSnapshot(None, slots.product_name),
                )
            else:
                self._slots.clear(conversation_id, user_id)
            return raw

        merged = known.merge(extract_slots_from_text(query)).merge(
            SlotSnapshot(raw.amount, raw.product_name)
        )
        completed = self._try_complete(merged, raw, amount_min, amount_max)
        if completed:
            if completed.intent == "invalid_amount":
                if completed.product_name:
                    self._slots.save(
                        conversation_id,
                        user_id,
                        SlotSnapshot(None, completed.product_name),
                    )
                else:
                    self._slots.clear(conversation_id, user_id)
                return completed
            self._slots.clear(conversation_id, user_id)
            return completed

        self._slots.save(conversation_id, user_id, merged)
        return IntentResult.missing_info(build_follow_up_reply(merged), merged.amount, merged.product_name)

    @staticmethod
    def _rule_parse(query: str, amount_min: float, amount_max: float) -> IntentResult:
        if not query or not query.strip():
            return IntentResult.missing_info("请说明要购买的产品名称和金额。")
        text = query.strip()
        if UNSUPPORTED_PATTERN.search(text):
            return IntentResult.unsupported("该功能尚不支持")
        slots = extract_slots_from_text(text)
        if slots.amount is None or slots.product_name is None:
            return IntentResult.missing_info(build_follow_up_reply(slots), slots.amount, slots.product_name)
        lo, hi = _amount_bounds(slots.product_name, amount_min, amount_max)
        if slots.amount < lo or slots.amount > hi:
            return IntentResult.invalid_amount(
                build_invalid_amount_reply(slots.product_name, amount_min, amount_max),
                amount=slots.amount,
                product_name=slots.product_name,
            )
        product = ProductCatalog.find_by_name(slots.product_name)
        if product is None:
            return IntentResult.invalid_product("此产品无法进行受理，请重新选择产品")
        return IntentResult.purchase(slots.amount, product, "已收到您的请求，正在为您处理。")

    @staticmethod
    def _try_complete(
        merged: SlotSnapshot,
        raw: IntentResult,
        amount_min: float,
        amount_max: float,
    ) -> IntentResult | None:
        if not merged.is_complete():
            return None
        if merged.amount is None:
            raise RuntimeError("merged snapshot marked complete but amount is missing")
        lo, hi = _amount_bounds(merged.product_name, amount_min, amount_max)
        if merged.amount < lo or merged.amount > hi:
            return IntentResult.invalid_amount(
                build_invalid_amount_reply(merged.product_name, amount_min, amount_max),
                amount=merged.amount,
                product_name=merged.product_name,
            )
        product = ProductCatalog.find_by_name(merged.product_name)
        if product is None:
            return IntentResult.invalid_product("此产品无法进行受理，请重新选择产品")
        reply = (
            raw.reply
            if raw.is_purchase()
            else "已收到您的请求，正在为您处理。"
        )
        return IntentResult.purchase(merged.amount, product, reply)
