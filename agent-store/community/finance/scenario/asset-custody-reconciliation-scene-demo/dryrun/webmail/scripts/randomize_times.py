#!/usr/bin/env python3
"""
为 mailbox.json 中的每封邮件生成随机发送时间
"""

import json
import logging
import random
from datetime import datetime, timedelta
from pathlib import Path

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


def randomize_mailbox_times(mailbox_path: Path):
    """
    为 mailbox.json 中的每封邮件生成随机的 sent_at 时间

    时间范围：每封邮件对应的 biz_date 当天的 8:00-19:30
    """
    # 读取数据
    logger.info(f"Reading {mailbox_path}...")
    with open(mailbox_path, 'r', encoding='utf-8') as f:
        data = json.load(f)

    messages = data.get('messages', [])
    logger.info(f"Found {len(messages)} messages")

    # 为每封邮件生成随机时间
    for msg in messages:
        biz_date = msg.get('biz_date', '')
        if not biz_date or len(biz_date) != 8:
            continue

        # 解析业务日期 (YYYYMMDD)
        try:
            base_date = datetime.strptime(biz_date, '%Y%m%d')
        except ValueError:
            continue

        # 生成随机时间：8:00 - 19:30 (11.5小时)
        hour = random.randint(8, 19)
        minute = random.randint(0, 59)
        second = random.randint(0, 59)

        # 如果小时是19，分钟只能是0-30
        if hour == 19:
            minute = random.randint(0, 30)

        # 创建完整时间戳
        random_time = base_date.replace(hour=hour, minute=minute, second=second)

        # 更新 sent_at
        msg['sent_at'] = random_time.strftime('%Y-%m-%dT%H:%M:%S')

    # 写回文件
    logger.info(f"Writing back to {mailbox_path}...")
    with open(mailbox_path, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)

    logger.info("[OK] Done! All messages now have randomized sent_at times")

    # 显示一些示例
    logger.info("\nSample timestamps:")
    for i in range(min(10, len(messages))):
        msg = messages[i]
        subject = msg.get('subject', '')[:50]
        sent_at = msg.get('sent_at', '')
        logger.info(f"  {i+1}. {sent_at} - {subject}")


if __name__ == '__main__':
    # 确定 mailbox.json 路径
    script_dir = Path(__file__).parent
    mailbox_path = script_dir.parent / 'data' / 'mailbox.json'

    if not mailbox_path.exists():
        logger.error(f"Error: {mailbox_path} not found")
        exit(1)

    randomize_mailbox_times(mailbox_path)
