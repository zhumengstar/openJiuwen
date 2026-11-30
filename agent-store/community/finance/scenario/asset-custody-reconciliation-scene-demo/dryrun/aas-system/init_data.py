import json
import logging
import os
from datetime import datetime

logger = logging.getLogger(__name__)

DATA_DIR = os.path.join(os.path.dirname(__file__), "data")
os.makedirs(DATA_DIR, exist_ok=True)

portfolios = [
    {
        "id": "PF001",
        "name": "示例企业1年金计划-A组合",
        "type": "enterprise_annuity",
        "plan_id": "PN001",
        "trustee": "示例银行",
        "manager": "示例基金1",
        "total_assets": 1250000000.00,
        "currency": "CNY",
        "status": "active",
        "created_at": "2024-01-15T09:00:00",
        "updated_at": "2026-07-15T10:30:00"
    },
    {
        "id": "PF002",
        "name": "示例企业2职业年金计划-稳健组合",
        "type": "occupational_annuity",
        "plan_id": "PN002",
        "trustee": "示例银行",
        "manager": "示例基金2",
        "total_assets": 2380000000.00,
        "currency": "CNY",
        "status": "active",
        "created_at": "2023-06-20T08:00:00",
        "updated_at": "2026-07-15T10:30:00"
    },
    {
        "id": "PF003",
        "name": "示例养老金组合A-权益投资组合",
        "type": "basic_pension",
        "plan_id": "PN003",
        "trustee": "示例理事会",
        "manager": "示例基金3",
        "total_assets": 5600000000.00,
        "currency": "CNY",
        "status": "active",
        "created_at": "2022-03-10T09:00:00",
        "updated_at": "2026-07-15T10:30:00"
    },
    {
        "id": "PF004",
        "name": "示例理事会-固定收益组合",
        "type": "social_security",
        "plan_id": "PN004",
        "trustee": "示例理事会",
        "manager": "示例基金4",
        "total_assets": 8900000000.00,
        "currency": "CNY",
        "status": "active",
        "created_at": "2021-11-05T10:00:00",
        "updated_at": "2026-07-15T10:30:00"
    },
    {
        "id": "PF005",
        "name": "养老保障产品-混合型",
        "type": "pension_product",
        "plan_id": "PN005",
        "trustee": "示例银行",
        "manager": "示例基金5",
        "total_assets": 3200000000.00,
        "currency": "CNY",
        "status": "active",
        "created_at": "2024-09-01T09:00:00",
        "updated_at": "2026-07-15T10:30:00"
    },
    {
        "id": "PF006",
        "name": "QDII海外股票组合",
        "type": "qdii",
        "plan_id": "PN006",
        "trustee": "示例银行",
        "manager": "示例基金6",
        "total_assets": 1500000000.00,
        "currency": "USD",
        "status": "active",
        "created_at": "2023-04-15T08:00:00",
        "updated_at": "2026-07-15T10:30:00"
    }
]

transactions = [
    {
        "id": "TX001",
        "portfolio_id": "PF001",
        "type": "buy",
        "asset_type": "stock",
        "asset_code": "CO001",
        "asset_name": "示例企业1",
        "quantity": 1000000,
        "price": 48.50,
        "amount": 48500000.00,
        "transaction_date": "2026-07-14T09:30:00",
        "settle_date": "2026-07-16T16:00:00",
        "counterparty": "示例企业5",
        "status": "completed",
        "created_at": "2026-07-14T09:30:00"
    },
    {
        "id": "TX002",
        "portfolio_id": "PF001",
        "type": "sell",
        "asset_type": "bond",
        "asset_code": "CO002",
        "asset_name": "示例企业2",
        "quantity": 5000,
        "price": 102.35,
        "amount": 5117500.00,
        "transaction_date": "2026-07-14T10:15:00",
        "settle_date": "2026-07-15T16:00:00",
        "counterparty": "示例企业6",
        "status": "completed",
        "created_at": "2026-07-14T10:15:00"
    },
    {
        "id": "TX003",
        "portfolio_id": "PF002",
        "type": "buy",
        "asset_type": "fund",
        "asset_code": "CO003",
        "asset_name": "示例企业3",
        "quantity": 500000,
        "price": 1.2850,
        "amount": 642500.00,
        "transaction_date": "2026-07-14T14:00:00",
        "settle_date": "2026-07-15T15:00:00",
        "counterparty": "示例企业7",
        "status": "completed",
        "created_at": "2026-07-14T14:00:00"
    },
    {
        "id": "TX004",
        "portfolio_id": "PF003",
        "type": "buy",
        "asset_type": "deposit",
        "asset_code": "CO004",
        "asset_name": "同业存单-3个月",
        "quantity": 10000,
        "price": 99.85,
        "amount": 998500.00,
        "transaction_date": "2026-07-14T11:00:00",
        "settle_date": "2026-07-14T16:00:00",
        "counterparty": "示例银行B",
        "status": "completed",
        "created_at": "2026-07-14T11:00:00"
    },
    {
        "id": "TX005",
        "portfolio_id": "PF006",
        "type": "buy",
        "asset_type": "stock",
        "asset_code": "CO005",
        "asset_name": "示例企业4",
        "quantity": 50000,
        "price": 198.50,
        "amount": 9925000.00,
        "transaction_date": "2026-07-14T21:30:00",
        "settle_date": "2026-07-16T17:00:00",
        "counterparty": "示例企业8",
        "status": "pending",
        "created_at": "2026-07-14T21:30:00"
    }
]

valuations = [
    {
        "id": "VAL_20260714_PF001",
        "portfolio_id": "PF001",
        "valuation_date": "2026-07-14T00:00:00",
        "nav": 125273972.60,
        "total_assets": 125273972.60,
        "total_liabilities": 0.0,
        "unit_value": 1.2527,
        "share_count": 100000000,
        "created_at": "2026-07-14T18:00:00"
    },
    {
        "id": "VAL_20260714_PF002",
        "portfolio_id": "PF002",
        "valuation_date": "2026-07-14T00:00:00",
        "nav": 238517260.27,
        "total_assets": 238517260.27,
        "total_liabilities": 0.0,
        "unit_value": 2.3852,
        "share_count": 100000000,
        "created_at": "2026-07-14T18:00:00"
    },
    {
        "id": "VAL_20260714_PF003",
        "portfolio_id": "PF003",
        "valuation_date": "2026-07-14T00:00:00",
        "nav": 561206849.32,
        "total_assets": 561206849.32,
        "total_liabilities": 0.0,
        "unit_value": 5.6121,
        "share_count": 100000000,
        "created_at": "2026-07-14T18:00:00"
    },
    {
        "id": "VAL_20260713_PF001",
        "portfolio_id": "PF001",
        "valuation_date": "2026-07-13T00:00:00",
        "nav": 125244520.55,
        "total_assets": 125244520.55,
        "total_liabilities": 0.0,
        "unit_value": 1.2524,
        "share_count": 100000000,
        "created_at": "2026-07-13T18:00:00"
    },
    {
        "id": "VAL_20260713_PF002",
        "portfolio_id": "PF002",
        "valuation_date": "2026-07-13T00:00:00",
        "nav": 238461095.89,
        "total_assets": 238461095.89,
        "total_liabilities": 0.0,
        "unit_value": 2.3846,
        "share_count": 100000000,
        "created_at": "2026-07-13T18:00:00"
    }
]

reconciliations = [
    {
        "id": "REC_20260714_PF001",
        "portfolio_id": "PF001",
        "reconcile_date": "2026-07-14T00:00:00",
        "type": "daily",
        "status": "matched",
        "differences": [],
        "manager_data": {"total_assets": 125273972.60, "nav": 125273972.60},
        "custodian_data": {"total_assets": 125273972.60, "nav": 125273972.60},
        "created_at": "2026-07-14T20:00:00"
    },
    {
        "id": "REC_20260714_PF002",
        "portfolio_id": "PF002",
        "reconcile_date": "2026-07-14T00:00:00",
        "type": "daily",
        "status": "matched",
        "differences": [],
        "manager_data": {"total_assets": 238517260.27, "nav": 238517260.27},
        "custodian_data": {"total_assets": 238517260.27, "nav": 238517260.27},
        "created_at": "2026-07-14T20:00:00"
    },
    {
        "id": "REC_20260714_PF003",
        "portfolio_id": "PF003",
        "reconcile_date": "2026-07-14T00:00:00",
        "type": "daily",
        "status": "matched",
        "differences": [],
        "manager_data": {"total_assets": 561206849.32, "nav": 561206849.32},
        "custodian_data": {"total_assets": 561206849.32, "nav": 561206849.32},
        "created_at": "2026-07-14T20:00:00"
    }
]

pension_payments = [
    {
        "id": "PY001",
        "plan_id": "PN001",
        "participant_id": "EMP0001",
        "participant_name": "客户甲",
        "type": "pension",
        "amount": 12500.00,
        "payment_date": "2026-07-15T09:00:00",
        "status": "processed",
        "created_at": "2026-07-14T16:00:00"
    },
    {
        "id": "PY002",
        "plan_id": "PN001",
        "participant_id": "EMP0002",
        "participant_name": "客户乙",
        "type": "pension",
        "amount": 15800.00,
        "payment_date": "2026-07-15T09:00:00",
        "status": "processed",
        "created_at": "2026-07-14T16:00:00"
    },
    {
        "id": "PY003",
        "plan_id": "PN002",
        "participant_id": "EMP0003",
        "participant_name": "客户丙",
        "type": "contribution",
        "amount": 5000.00,
        "payment_date": "2026-07-15T10:00:00",
        "status": "pending",
        "created_at": "2026-07-15T08:00:00"
    },
    {
        "id": "PY004",
        "plan_id": "PN002",
        "participant_id": "EMP0004",
        "participant_name": "客户丁",
        "type": "pension",
        "amount": 18200.00,
        "payment_date": "2026-07-15T09:00:00",
        "status": "processed",
        "created_at": "2026-07-14T16:00:00"
    },
    {
        "id": "PY005",
        "plan_id": "PN001",
        "participant_id": "EMP0005",
        "participant_name": "客户戊",
        "type": "management_fee",
        "amount": 50000.00,
        "payment_date": "2026-07-15T11:00:00",
        "status": "pending",
        "created_at": "2026-07-15T09:00:00"
    }
]


def initialize_data():
    """
    初始化示例数据函数
    将所有示例数据写入对应的JSON文件
    """
    # 写入投资组合数据
    with open(os.path.join(DATA_DIR, "portfolios.json"), 'w', encoding='utf-8') as f:
        json.dump(portfolios, f, ensure_ascii=False, indent=2)
    
    # 写入交易数据
    with open(os.path.join(DATA_DIR, "transactions.json"), 'w', encoding='utf-8') as f:
        json.dump(transactions, f, ensure_ascii=False, indent=2)
    
    # 写入估值数据
    with open(os.path.join(DATA_DIR, "valuations.json"), 'w', encoding='utf-8') as f:
        json.dump(valuations, f, ensure_ascii=False, indent=2)
    
    # 写入对账数据
    with open(os.path.join(DATA_DIR, "reconciliations.json"), 'w', encoding='utf-8') as f:
        json.dump(reconciliations, f, ensure_ascii=False, indent=2)
    
    # 写入养老金支付数据
    with open(os.path.join(DATA_DIR, "pension_payments.json"), 'w', encoding='utf-8') as f:
        json.dump(pension_payments, f, ensure_ascii=False, indent=2)
    
    logger.info("初始数据初始化成功！")
    logger.info("投资组合数量: %d", len(portfolios))
    logger.info("交易记录数量: %d", len(transactions))
    logger.info("估值记录数量: %d", len(valuations))
    logger.info("对账记录数量: %d", len(reconciliations))
    logger.info("养老金支付记录数量: %d", len(pension_payments))

# 如果直接运行此脚本，则自动初始化数据
if __name__ == "__main__":
    initialize_data()