"""批量生成全部产品的 SID 编码并写入 product_sid 表。"""
import asyncio
import json
import logging
import os

import pymysql

from encoder import encoder

logger = logging.getLogger(__name__)

PRODUCT_FILE = os.environ.get('PRODUCT_FILE', '/app/scripts/data/products.json')


async def main():
    with open(PRODUCT_FILE, encoding='utf-8') as f:
        products = json.load(f)
    results = await encoder.encode_product_batch(products)
    conn = pymysql.connect(host=os.environ.get('MYSQL_HOST', '__YOUR_DB_HOST__'), port=3306,
                           user=os.environ.get('MYSQL_USER', '__YOUR_DB_USER__'),
                           password=os.environ.get('MYSQL_PASSWORD', '__YOUR_DB_PASSWORD__'),
                           database=os.environ.get('MYSQL_DATABASE', '__YOUR_DB_NAME__'),
                           charset='utf8mb4', autocommit=True)
    with conn.cursor() as cur:
        cur.execute("DELETE FROM product_sid")
        for r in results:
            cur.execute(
                "INSERT INTO product_sid (product_id, sid_str, sid_seg1, sid_seg2, sid_seg3) VALUES (%s,%s,%s,%s,%s)",
                (r['product_id'], r['sid_str'], r['sid_seg1'], r['sid_seg2'], r['sid_seg3']))
    conn.close()
    logger.info(f'[OK] {len(results)} SIDs generated and inserted')

if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    asyncio.run(main())
