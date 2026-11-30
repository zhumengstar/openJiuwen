"""统一数据初始化入口：生成模拟数据并写入 MySQL。默认仅在 customer/product 为空时导入，--force 强制重建。"""
import argparse
import logging
import json
import os
import subprocess
import sys
import pymysql

logger = logging.getLogger(__name__)

BASE = os.path.dirname(os.path.abspath(__file__))
DATA_DIR = os.path.join(BASE, 'data')
os.makedirs(DATA_DIR, exist_ok=True)

# product 表字段（与 gen_products.py 输出、db/models.py 的 Product 一一对应）
PRODUCT_FIELDS = (
    'product_id', 'name', 'category', 'risk_level', 'risk_level_num', 'maturity', 'expected_return',
    'min_amount', 'features', 'life_stage_tags', 'attributes_text', 'image_url',
    'currency', 'asset_class', 'strategy', 'geography', 'issuer_name', 'issuer_type',
    'capital_protection', 'complexity', 'liquidity', 'subscription_fee', 'management_fee',
    'redemption_fee', 'target_client_type', 'min_risk_level', 'min_investment_horizon',
)


def run_script(name: str):
    env = dict(os.environ, OUT_PATH=os.path.join(DATA_DIR, name.replace('gen_', '').replace('.py', '.json')))
    subprocess.run([sys.executable, os.path.join(BASE, name)], env=env, check=True)


def load(name: str) -> list:
    with open(os.path.join(DATA_DIR, name), encoding='utf-8') as f:
        return json.load(f)


def connect():
    return pymysql.connect(
        host=os.environ.get('MYSQL_HOST', '__YOUR_DB_HOST__'),
        port=int(os.environ.get('MYSQL_PORT', '3306')),
        user=os.environ.get('MYSQL_USER', '__YOUR_DB_USER__'),
        password=os.environ.get('MYSQL_PASSWORD', '__YOUR_DB_PASSWORD__'),
        database=os.environ.get('MYSQL_DATABASE', '__YOUR_DB_NAME__'),
        charset='utf8mb4', autocommit=True)


def parse_args(argv=None):
    """解析命令行参数：默认 if_empty（库中已有数据则跳过），--force 强制重建。"""
    parser = argparse.ArgumentParser(
        description='生成模拟数据并写入 MySQL。依赖环境变量 '
                    'MYSQL_HOST / MYSQL_PORT / MYSQL_USER / MYSQL_PASSWORD / MYSQL_DATABASE。')
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--if-empty', dest='mode', action='store_const', const='if_empty',
                       help='（默认）仅当 customer 与 product 均为空时才导入')
    group.add_argument('--force', dest='mode', action='store_const', const='force',
                       help='库中已有数据时也重新导入（会清空重建 holding / behavior_log / risk_profile）')
    parser.set_defaults(mode='if_empty')
    return parser.parse_args(argv)


def table_counts(conn) -> dict:
    """返回 customer / product 的当前行数，供 if_empty 判断使用。"""
    with conn.cursor() as cur:
        cur.execute('SELECT (SELECT COUNT(*) FROM customer), (SELECT COUNT(*) FROM product)')
        customers, products = cur.fetchone()
    return {'customer': customers, 'product': products}


def insert_customers(conn, rows):
    with conn.cursor() as cur:
        for r in rows:
            cur.execute(
                "INSERT INTO customer (customer_id, name, age, gender, asset_tier, "
                "risk_level, lifecycle_stage, annual_income, occupation, service_grid_id) "
                "VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s) "
                "ON DUPLICATE KEY UPDATE name=VALUES(name), age=VALUES(age), gender=VALUES(gender), "
                "asset_tier=VALUES(asset_tier), risk_level=VALUES(risk_level), "
                "lifecycle_stage=VALUES(lifecycle_stage), "
                "annual_income=VALUES(annual_income), occupation=VALUES(occupation), "
                "service_grid_id=VALUES(service_grid_id)",
                (r['customer_id'], r['name'], r['age'], r.get('gender', ''), r['asset_tier'],
                 r['risk_level'], r['lifecycle_stage'], r['annual_income'], r['occupation'], r.get('service_grid_id')))


def insert_products(conn, rows):
    columns = ', '.join(PRODUCT_FIELDS)
    placeholders = ', '.join(['%s'] * len(PRODUCT_FIELDS))
    # 全字段回写（主键除外）：否则重跑后库里产品的风险/收益/起购等仍是旧值，
    # 与 products.json 里新生成的随机值分叉
    updates = ', '.join(f'{f}=VALUES({f})' for f in PRODUCT_FIELDS if f != 'product_id')
    sql = (f"INSERT INTO product ({columns}) VALUES ({placeholders}) "
           f"ON DUPLICATE KEY UPDATE {updates}")
    with conn.cursor() as cur:
        for r in rows:
            cur.execute(sql, tuple(r.get(field, '') for field in PRODUCT_FIELDS))


def insert_holdings(conn, rows):
    with conn.cursor() as cur:
        cur.execute("DELETE FROM holding")
        for r in rows:
            cur.execute(
                "INSERT INTO holding (customer_id, product_id, amount, open_date, status) VALUES (%s,%s,%s,%s,%s)",
                (r['customer_id'], r['product_id'], r['amount'], r['open_date'], r['status']))


def insert_behavior(conn, rows):
    with conn.cursor() as cur:
        cur.execute("DELETE FROM behavior_log")
        for r in rows:
            cur.execute(
                "INSERT INTO behavior_log (customer_id, product_id, action_type, timestamp, duration_seconds, source) "
                "VALUES (%s,%s,%s,%s,%s,%s)",
                (r['customer_id'], r['product_id'], r['action_type'], r['timestamp'],
                 r['duration_seconds'], r['source']))


def insert_profiles(conn, rows):
    with conn.cursor() as cur:
        cur.execute("DELETE FROM risk_profile")
        for r in rows:
            cur.execute(
                "INSERT INTO risk_profile (customer_id, risk_level, risk_label, age_group, "
                "total_assets, experience_level, assess_date, expire_date) "
                "VALUES (%s,%s,%s,%s,%s,%s,%s,%s)",
                (r['customer_id'], r['risk_level'], r['risk_label'], r['age_group'],
                 r['total_assets'], r['experience_level'], r['assess_date'], r['expire_date']))

if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO, format='%(message)s')
    args = parse_args()
    conn = connect()
    if args.mode == 'force':
        logger.info('[FORCE] 将 upsert customer / product，并清空重建 holding / behavior_log / risk_profile')
    else:
        counts = table_counts(conn)
        if counts['customer'] or counts['product']:
            logger.info(f"[SKIP] 库中已有数据（customer={counts['customer']} / "
                        f"product={counts['product']}），跳过导入；需要强制重建请加 --force")
            conn.close()
            sys.exit(0)
    for s in ['gen_customers.py', 'gen_products.py', 'gen_holdings.py', 'gen_behavior_log.py', 'gen_profiles.py']:
        run_script(s)
    insert_customers(conn, load('customers.json'))
    insert_products(conn, load('products.json'))
    insert_holdings(conn, load('holdings.json'))
    insert_behavior(conn, load('behavior_log.json'))
    insert_profiles(conn, load('profiles.json'))
    conn.close()
    logger.info('[OK] seed_data 完成：customer 20 / product 60 / holdings / behavior / profiles 已入库')
