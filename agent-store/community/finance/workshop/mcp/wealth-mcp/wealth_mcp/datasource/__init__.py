"""数据源工厂：按 WEALTH_DATA_SOURCE 装配（rest | excel | bank-api，默认 rest）。"""

from __future__ import annotations

import os

from .bank_api import BankApiCustomerSource, BankApiProductSource
from .excel import ExcelCustomerSource, ExcelProductSource
from .modules_excel import ModulesCustomerSource, ModulesProductSource
from .rest import RestCustomerSource, RestProductSource


def create_customer_source():
    kind = os.environ.get("WEALTH_DATA_SOURCE", "rest").strip().lower()
    if kind == "excel":
        return ExcelCustomerSource()
    if kind == "modules":
        return ModulesCustomerSource()
    if kind in ("bank-api", "bank_api", "bankapi"):
        return BankApiCustomerSource()
    return RestCustomerSource()


def create_product_source():
    kind = os.environ.get("WEALTH_DATA_SOURCE", "rest").strip().lower()
    if kind == "excel":
        return ExcelProductSource()
    if kind == "modules":
        return ModulesProductSource()
    if kind in ("bank-api", "bank_api", "bankapi"):
        return BankApiProductSource()
    return RestProductSource()


__all__ = [
    "create_customer_source",
    "create_product_source",
    "ExcelCustomerSource",
    "ExcelProductSource",
    "ModulesCustomerSource",
    "ModulesProductSource",
    "RestCustomerSource",
    "RestProductSource",
    "BankApiCustomerSource",
    "BankApiProductSource",
]
