"""SID 段1-2 人工码本规则。段1(XYY): X=品类大类(1-8), YY=细分类目(00-FF)；段2(ZWW): Z=风险档(1-5), WW=期限档位；段3(KKK): 确定性指纹(000-FFF)。"""
CATEGORY_MAP = {
    '存款类': 0x1, '固收理财': 0x2, '固收+': 0x3, '混合基金': 0x4,
    '权益基金': 0x5, '保险类': 0x6, '信托/私募': 0x7, '结构化产品': 0x8,
}
MATURITY_BUCKET = {
    '活期': 0, '3个月': 1, '6个月': 2, '1年': 3, '2年': 4, '3年': 5, '5年': 6,
}


def encode_seg1(category: str, sub_idx: int = 0) -> str:
    """段1 (XYY): X=品类大类(1-8), YY=细分类目(00-FF)。"""
    x = CATEGORY_MAP.get(category, 0)
    return f'{x:X}{sub_idx & 0xFF:02X}'


def encode_seg2(risk_level_num: int, maturity: str = '1年') -> str:
    """段2 (ZWW): Z=风险档(1-5), WW=期限/流动性档位(00-FF)。"""
    z = max(1, min(5, risk_level_num))
    w = MATURITY_BUCKET.get(maturity, 0)
    return f'{z:X}{w & 0xFF:02X}'


def fingerprint_hash_str(s: str) -> str:
    h = 0
    for c in s:
        h = (h * 31 + ord(c)) & 0xFFFFFFFF
    return f'{(h & 0xFFF):03X}'


def encode(product_id: str, category: str, risk_level_num: int, maturity: str) -> tuple:
    seg1 = encode_seg1(category, int(product_id.split('-')[1]) % 16)
    seg2 = encode_seg2(risk_level_num, maturity)
    seg3 = fingerprint_hash_str(product_id)
    return seg1, seg2, seg3, f'{seg1}-{seg2}-{seg3}'
