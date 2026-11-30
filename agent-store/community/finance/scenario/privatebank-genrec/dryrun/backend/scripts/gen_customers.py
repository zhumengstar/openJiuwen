"""生成 20 个模拟客户，前 5 个固定为演示画像（与架构文档 4.1.1 一致）。"""
import logging
import json
import random
import os
from faker import Faker

logger = logging.getLogger(__name__)

fake = Faker('zh_CN')
ASSET_TIERS = ['私银入门(600万-1000万)', '核心私银(1000万-5000万)', '超高净值(5000万+)']
LIFECYCLE = ['财富积累期', '财富稳定期', '财富传承期']
RISK_LEVELS = ['C1', 'C2', 'C3', 'C4', 'C5']

PRESET_PROFILES = [
    {'customer_id': 'CUST-00001', 'name': '客户甲', 'age': 48, 'gender': '男', 'risk_level': 'C4',
     'asset_tier': '核心私银(1000万-5000万)', 'lifecycle_stage': '财富稳定期',
     'annual_income': 8500000, 'occupation': '企业高管', 'service_grid_id': 'GRID-001'},
    {'customer_id': 'CUST-00002', 'name': '客户乙', 'age': 62, 'gender': '女', 'risk_level': 'C2',
     'asset_tier': '超高净值(5000万+)', 'lifecycle_stage': '财富传承期',
     'annual_income': 12000000, 'occupation': '退休企业家', 'service_grid_id': 'GRID-001'},
    {'customer_id': 'CUST-00003', 'name': '客户丙', 'age': 35, 'gender': '男', 'risk_level': 'C3',
     'asset_tier': '私银入门(600万-1000万)', 'lifecycle_stage': '财富积累期',
     'annual_income': 3500000, 'occupation': '互联网高管', 'service_grid_id': 'GRID-002'},
    {'customer_id': 'CUST-00004', 'name': '客户丁', 'age': 55, 'gender': '女', 'risk_level': 'C5',
     'asset_tier': '核心私银(1000万-5000万)', 'lifecycle_stage': '财富稳定期',
     'annual_income': 20000000, 'occupation': '私募合伙人', 'service_grid_id': 'GRID-002'},
    {'customer_id': 'CUST-00005', 'name': '客户戊', 'age': 42, 'gender': '男', 'risk_level': 'C1',
     'asset_tier': '私银入门(600万-1000万)', 'lifecycle_stage': '财富积累期',
     'annual_income': 2200000, 'occupation': '公立医院主任', 'service_grid_id': 'GRID-003'},
]


def gen_customer(i: int) -> dict:
    if i <= len(PRESET_PROFILES):
        return dict(PRESET_PROFILES[i - 1])
    return {
        'customer_id': f'CUST-{i:05d}',
        'name': f'客户{i:02d}', 'age': fake.random_int(30, 70),
        'gender': random.choice(['男', '女']),
        'asset_tier': ASSET_TIERS[i % 3],
        'risk_level': RISK_LEVELS[i % 5],
        'lifecycle_stage': LIFECYCLE[i % 3],
        'annual_income': float(round(fake.random_number(3) * 10000, -4)),
        'occupation': fake.job(),
        'service_grid_id': f'GRID-{(i % 3) + 1:03d}',
    }

if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    data = [gen_customer(i) for i in range(1, 21)]
    out = os.environ.get('OUT_PATH', 'data/customers.json')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    logger.info(f'[OK] {len(data)} customers -> {out}')
