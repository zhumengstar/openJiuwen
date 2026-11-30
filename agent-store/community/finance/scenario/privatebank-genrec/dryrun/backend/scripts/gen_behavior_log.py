# gen_behavior_log.py — 每客户 20-50 条行为，C4/C5 偏权益，C1/C2 偏固收
import logging
import json
import os
import random
import datetime

logger = logging.getLogger(__name__)

# 与 gen_customers.py 一致的预设画像（用于 fallback 计算 C4/C5 客户）
PRESET_RISK = {
    'CUST-00001': 'C4', 'CUST-00002': 'C2', 'CUST-00003': 'C3',
    'CUST-00004': 'C5', 'CUST-00005': 'C1',
}
RISK_LEVELS = ['C1', 'C2', 'C3', 'C4', 'C5']


def _get_risky_customers():
    """返回 C4/C5 客户集合。优先读取 customers.json，否则按 gen_customers.py 相同逻辑计算。"""
    cust_path = os.environ.get('OUT_PATH', 'data/behavior_log.json')
    cust_path = cust_path.replace('behavior_log.json', 'customers.json')
    if os.path.exists(cust_path):
        with open(cust_path, encoding='utf-8') as f:
            rows = json.load(f)
        return {r['customer_id'] for r in rows if r.get('risk_level') in ('C4', 'C5')}
    # Fallback: 与 gen_customers.py 一致的计算逻辑
    risky = set()
    for i in range(1, 21):
        cid = f'CUST-{i:05d}'
        if i <= len(PRESET_RISK):
            rl = PRESET_RISK[cid]
        else:
            rl = RISK_LEVELS[i % 5]
        if rl in ('C4', 'C5'):
            risky.add(cid)
    return risky


def _build_product_pools(product_ids: list) -> tuple:
    """按品类划分产品池（与 gen_products.py 生成顺序一致）：
    存款类5: idx 0-4 | 固收理财10: 5-14 | 固收+8: 15-22 | 混合基金8: 23-30
    权益基金10: 31-40 | 保险类8: 41-48 | 信托/私募6: 49-54 | 结构化产品5: 55-59
    返回 (权益/私募池, 固收/保守池)。
    """
    def pick(*ranges):
        out = []
        for lo, hi in ranges:
            out.extend(product_ids[lo:hi])
        return out
    equity = pick((23, 31), (31, 41), (49, 55), (55, 60))   # 混合基金+权益基金+信托/私募+结构化产品
    fixed = pick((0, 5), (5, 15), (15, 23), (41, 49))        # 存款类+固收理财+固收++保险类
    return equity, fixed


def main():
    customer_ids = [f'CUST-{i:05d}' for i in range(1, 21)]
    product_ids = [f'PROD-{i:05d}' for i in range(1, 61)]
    base = datetime.datetime(2026, 9, 14)
    risky_customers = _get_risky_customers()
    equity_pool, fixed_pool = _build_product_pools(product_ids)

    logs = []
    for cid in customer_ids:
        n = random.randint(20, 50)
        # C4/C5 客户 70% 浏览权益/私募类，C1/C2/C3 客户 70% 浏览固收/保守类
        equity_weight = 0.7 if cid in risky_customers else 0.3
        for _ in range(n):
            ts = base - datetime.timedelta(days=random.randint(0, 90), hours=random.randint(0, 23))
            if random.random() < equity_weight:
                pid = random.choice(equity_pool)
            else:
                pid = random.choice(fixed_pool)
            logs.append({
                'customer_id': cid, 'product_id': pid,
                'action_type': random.choice(['view', 'view', 'click', 'adopt']),
                'timestamp': ts.strftime('%Y-%m-%d %H:%M:%S'),
                'duration_seconds': random.randint(5, 120),
                'source': random.choice(['recommend', 'browse', 'browse', 'search']),
            })
    out = os.environ.get('OUT_PATH', 'data/behavior_log.json')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'w', encoding='utf-8') as f:
        json.dump(logs, f, ensure_ascii=False, indent=2)
    logger.info(f'[OK] {len(logs)} behaviors -> {out}')


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    main()
