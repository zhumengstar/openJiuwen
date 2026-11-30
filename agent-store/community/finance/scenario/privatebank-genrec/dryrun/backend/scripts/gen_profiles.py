# gen_profiles.py — 20 条风险画像，risk_level 与 gen_customers.py 保持一致
import logging
import json
import os
import random

logger = logging.getLogger(__name__)

# 与 gen_customers.py 一致的预设画像映射（前 5 个客户）
PRESET_PROFILES = {
    'CUST-00001': {'risk_level': 'C4', 'risk_label': '成长型'},
    'CUST-00002': {'risk_level': 'C2', 'risk_label': '稳健型'},
    'CUST-00003': {'risk_level': 'C3', 'risk_label': '平衡型'},
    'CUST-00004': {'risk_level': 'C5', 'risk_label': '进取型'},
    'CUST-00005': {'risk_level': 'C1', 'risk_label': '保守型'},
}


def main():
    customer_ids = [f'CUST-{i:05d}' for i in range(1, 21)]
    risk_labels = ['保守型', '稳健型', '平衡型', '成长型', '进取型']
    risk_levels = ['C1', 'C2', 'C3', 'C4', 'C5']

    profiles = []
    for i, cid in enumerate(customer_ids):
        if cid in PRESET_PROFILES:
            risk_level = PRESET_PROFILES[cid]['risk_level']
            risk_label = PRESET_PROFILES[cid]['risk_label']
        else:
            # 与 gen_customers.py 的 gen_customer(i+1) 逻辑一致：i%5
            idx = (i + 1) % 5
            risk_level = risk_levels[idx]
            risk_label = risk_labels[idx]
        profiles.append({
            'customer_id': cid, 'risk_level': risk_level,
            'risk_label': risk_label,
            'age_group': random.choice(['青年', '中年', '老年']),
            'total_assets': round(random.uniform(6000000, 60000000), 2),
            'experience_level': random.choice(['新手', '一般', '丰富']),
            'assess_date': '2026-09-01', 'expire_date': '2027-09-01',
        })
    out = os.environ.get('OUT_PATH', 'data/risk_profile.json')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'w', encoding='utf-8') as f:
        json.dump(profiles, f, ensure_ascii=False, indent=2)
    logger.info(f'[OK] {len(profiles)} profiles -> {out}')


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    main()
