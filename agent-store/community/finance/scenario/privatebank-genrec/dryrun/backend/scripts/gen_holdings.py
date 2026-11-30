# gen_holdings.py — 每客户 2-5 条持仓
# 向下兼容规则：只能分配 产品风险等级(R) <= 客户风险承受能力等级(C) 的产品
import logging
import json
import os
import random

logger = logging.getLogger(__name__)


def _load_json(path, default=None):
    if os.path.exists(path):
        with open(path, encoding='utf-8') as f:
            return json.load(f)
    return default or []


def main():
    base = os.path.dirname(os.path.abspath(__file__))
    data_dir = os.path.join(base, 'data')
    out = os.environ.get('OUT_PATH', os.path.join(data_dir, 'holdings.json'))

    customers = _load_json(os.path.join(data_dir, 'customers.json'))
    products = _load_json(os.path.join(data_dir, 'products.json'))

    # 客户 → 风险等级数字（C1-C5 取数字 1-5）
    cust_risk = {c['customer_id']: int(str(c.get('risk_level', 'C3'))[1]) for c in customers}
    # 产品 → 风险等级数字（R1-R5）
    prod_risk = {p['product_id']: p.get('risk_level_num', int(str(p.get('risk_level', 'R3'))[1])) for p in products}

    holdings = []
    for cid, cust_num in cust_risk.items():
        # 向下兼容：产品风险 <= 客户承受能力
        eligible = [pid for pid, num in prod_risk.items() if num <= cust_num]
        if not eligible:
            continue
        n = random.randint(2, 5)
        for pid in random.sample(eligible, min(n, len(eligible))):
            holdings.append({
                'customer_id': cid, 'product_id': pid,
                'amount': round(random.uniform(100000, 8000000), 2),
                'open_date': f'2026-{random.randint(1,8):02d}-{random.randint(1,28):02d}',
                'status': random.choice(['active', 'active', 'active', 'redeemed']),
            })

    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'w', encoding='utf-8') as f:
        json.dump(holdings, f, ensure_ascii=False, indent=2)
    logger.info(f'[OK] {len(holdings)} holdings (risk-matched) -> {out}')


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    main()