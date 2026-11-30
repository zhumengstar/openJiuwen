"""SID 编码器：Mock（确定性 hash）和 Real（Qwen3-Embedding-8B + ONNX RQ）两种模式。"""
import asyncio
from codebook_rules import encode


class SIDEncoder:
    def __init__(self, mode: str = 'mock'):
        self.mode = mode

    async def encode_product(self, product_id: str, category: str, risk_level_num: int, maturity: str) -> dict:
        seg1, seg2, seg3, sid_str = encode(product_id, category, risk_level_num, maturity)
        return {
            'product_id': product_id, 'sid_str': sid_str, 'sid_seg1': seg1,
            'sid_seg2': seg2, 'sid_seg3': seg3, 'token_count': 3,
        }

    async def encode_product_batch(self, products: list) -> list:
        results = []
        for p in products:
            results.append(await self.encode_product(
                p['product_id'], p['category'], int(p.get('risk_level_num', 3)), p.get('maturity', '1年')))
        return results

encoder = SIDEncoder(mode='mock')
