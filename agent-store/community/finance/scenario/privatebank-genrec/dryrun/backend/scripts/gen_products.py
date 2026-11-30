"""生成 60 只金融产品，覆盖八大类，R1-R5 风险档（字段参照 docs/KYC/privatebank_fields.md 精简）。"""
import logging
import json
import os
import random

logger = logging.getLogger(__name__)

CATEGORY_SPECS = [
    ('存款类', 5, ['R1']),
    ('固收理财', 10, ['R1', 'R2']),
    ('固收+', 8, ['R2', 'R3']),
    ('混合基金', 8, ['R3', 'R4']),
    ('权益基金', 10, ['R4', 'R5']),
    ('保险类', 8, ['R1', 'R2', 'R3']),
    ('信托/私募', 6, ['R3', 'R4', 'R5']),
    ('结构化产品', 5, ['R2', 'R3', 'R4']),
]
RISK_LABEL = {'R1': '保守', 'R2': '稳健', 'R3': '平衡', 'R4': '成长', 'R5': '进取'}
MATURITY_POOL = ['活期', '3个月', '6个月', '1年', '2年', '3年', '5年']
NAMES = {
    '存款类': ['私银专属大额存单', '结构性存款-稳盈', '协定存款', '通知存款', '私行定存'],
    '固收理财': ['稳健纯债1号', '安鑫固收90天', '稳利固收半年期', '丰润债券精选', '恒盈固收一年期'],
    '固收+': ['固收+均衡策略', '稳进增强混合', '股债平衡优选', '睿选固收增强'],
    '混合基金': ['示例混合基金A', '示例混合基金B', '示例混合基金C', '示例混合基金D'],
    '权益基金': ['沪深300指数增强', '中证500指增', '消费行业优选', '科技成长先锋', '医药创新主题'],
    '保险类': ['增额终身寿险', '养老年金保险', '两全保险', '重疾保障计划'],
    '信托/私募': ['稳健标债信托', '宏观对冲私募', '量化中性私募', '指数增强私募'],
    '结构化产品': ['鲨鱼鳍结构产品', '雪球结构产品', '看涨自动赎回', '挂钩黄金结构'],
}

# 品类 → 资产类别 / 策略 / 发行机构（名称/类型）/ 保本 / 复杂度 / 费用
CATEGORY_META = {
    '存款类': {'asset_class': '现金管理', 'strategy': '保本增值', 'issuer': ('本行自营', '银行'),
              'capital_protection': '是', 'complexity': '低', 'fees': ('0', '0', '0')},
    '固收理财': {'asset_class': '固定收益', 'strategy': '稳健固收', 'issuer': ('本行理财子公司', '理财子公司'),
               'capital_protection': '否', 'complexity': '低', 'fees': ('0.3%', '0.5%', '0.1%')},
    '固收+': {'asset_class': '固定收益', 'strategy': '固收增强', 'issuer': ('示例基金管理有限公司', '公募基金'),
             'capital_protection': '否', 'complexity': '中', 'fees': ('0.5%', '0.8%', '0.3%')},
    '混合基金': {'asset_class': '混合资产', 'strategy': '股债平衡', 'issuer': ('示例基金管理有限公司', '公募基金'),
               'capital_protection': '否', 'complexity': '中', 'fees': ('1.0%', '1.2%', '0.5%')},
    '权益基金': {'asset_class': '权益资产', 'strategy': '成长优选', 'issuer': ('示例基金管理有限公司', '公募基金'),
               'capital_protection': '否', 'complexity': '中', 'fees': ('1.2%', '1.5%', '0.5%')},
    '保险类': {'asset_class': '保险保障', 'strategy': '长期保障', 'issuer': ('示例人寿保险', '保险公司'),
              'capital_protection': '否', 'complexity': '低', 'fees': ('0', '0', '0')},
    '信托/私募': {'asset_class': '另类投资', 'strategy': '绝对收益', 'issuer': ('示例信托', '信托/私募'),
                'capital_protection': '否', 'complexity': '高', 'fees': ('1.0%', '1.5%', '0.3%')},
    '结构化产品': {'asset_class': '结构化产品', 'strategy': '挂钩结构性', 'issuer': ('示例证券', '券商'),
                 'capital_protection': '否', 'complexity': '高', 'fees': ('0.5%', '0.8%', '0')},
}


def _liquidity(maturity: str) -> str:
    return '高' if maturity == '活期' else ('中' if maturity in ('3个月', '6个月') else '低')


def _horizon(maturity: str) -> str:
    return '随取随用' if maturity == '活期' else maturity


def build_attrs(p: dict) -> str:
    return (f"产品名称：{p['name']}；类别：{p['category']}；资产类别：{p['asset_class']}；"
            f"发行机构：{p['issuer_name']}；风险等级：{p['risk_level']}；适配客户风险等级：{p['min_risk_level']}及以上；"
            f"期限：{p['maturity']}；流动性：{p['liquidity']}；预期收益率：{p['expected_return']}；"
            f"保本：{p['capital_protection']}；复杂度：{p['complexity']}；"
            f"费用：认购{p['subscription_fee']}/管理{p['management_fee']}/赎回{p['redemption_fee']}；"
            f"生命周期标签：{p['life_stage_tags']}；起购金额：{p['min_amount']}；特点：{p['features']}")


def gen_products() -> list:
    products, idx = [], 1
    for cat, count, risk_levels in CATEGORY_SPECS:
        names = NAMES.get(cat, [f'{cat}{i}' for i in range(count)])
        meta = CATEGORY_META[cat]
        for j in range(count):
            rl = random.choice(risk_levels)
            sub_fee, mgmt_fee, red_fee = meta['fees']
            p = {
                'product_id': f'PROD-{idx:05d}',
                'name': names[j % len(names)],
                'category': cat,
                'risk_level': rl,
                'risk_level_num': int(rl[1]),
                'maturity': random.choice(MATURITY_POOL),
                'expected_return': (
                    f'{random.uniform(1.5, 8.0):.1f}-{random.uniform(8.0, 15.0):.1f}%'
                    if rl in ('R4', 'R5')
                    else f'{random.uniform(1.5, 5.5):.1f}-{random.uniform(5.0, 7.0):.1f}%'
                ),
                'min_amount': random.choice([10000, 50000, 100000, 300000, 1000000]),
                'features': f'{RISK_LABEL[rl]}型{cat}产品，{cat}主题配置',
                'life_stage_tags': '财富积累期;财富稳定期;财富传承期' if cat in ('存款类', '保险类') else '财富积累期;财富稳定期',
                'image_url': '/assets/demo_product_cover.png',
                # 基本信息
                'currency': 'CNY',
                'asset_class': meta['asset_class'],
                'strategy': meta['strategy'],
                'geography': '中国',
                # 发行机构
                'issuer_name': meta['issuer'][0],
                'issuer_type': meta['issuer'][1],
                # 风险与收益
                 'capital_protection': meta['capital_protection'],
                 'complexity': meta['complexity'],
                 'liquidity': '',  # 下方根据 maturity 补齐
                 # 费用
                'subscription_fee': sub_fee,
                'management_fee': mgmt_fee,
                'redemption_fee': red_fee,
                # 适当性
                'target_client_type': '私银客户',
                'min_risk_level': f"C{int(rl[1])}",
                'min_investment_horizon': '',
            }
            # 期限相关字段依赖 maturity，单独补齐
            p['liquidity'] = _liquidity(p['maturity'])
            p['min_investment_horizon'] = _horizon(p['maturity'])
            p['attributes_text'] = build_attrs(p)
            products.append(p)
            idx += 1
    return products

if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    data = gen_products()
    out = os.environ.get('OUT_PATH', 'data/products.json')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    logger.info(f'[OK] {len(data)} products -> {out}')
