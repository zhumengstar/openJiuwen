#!/usr/bin/env python3
"""
从 mailbox.json 重新生成 by_inbox.json 索引文件
"""

import json
import logging
from pathlib import Path

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


def rebuild_inbox_index(mailbox_path: Path, output_path: Path):
    """重新生成 by_inbox.json"""
    logger.info(f"Reading {mailbox_path}...")
    with open(mailbox_path, 'r', encoding='utf-8') as f:
        data = json.load(f)

    messages = data.get('messages', [])
    logger.info(f"Found {len(messages)} messages")

    # 按 inbox 分组
    by_inbox = {}
    for msg in messages:
        inbox = msg.get('inbox', '')
        if inbox not in by_inbox:
            by_inbox[inbox] = []
        by_inbox[inbox].append(msg)

    logger.info(f"Grouped into {len(by_inbox)} inboxes")

    # 写入文件
    logger.info(f"Writing {output_path}...")
    with open(output_path, 'w', encoding='utf-8') as f:
        json.dump(by_inbox, f, ensure_ascii=False, indent=2)

    logger.info("[OK] by_inbox.json rebuilt successfully")

    # 显示统计
    for inbox, msgs in list(by_inbox.items())[:5]:
        logger.info(f"  {inbox}: {len(msgs)} messages")


if __name__ == '__main__':
    script_dir = Path(__file__).parent
    data_dir = script_dir.parent / 'data'
    mailbox_path = data_dir / 'mailbox.json'
    output_path = data_dir / 'by_inbox.json'

    if not mailbox_path.exists():
        logger.error(f"Error: {mailbox_path} not found")
        exit(1)

    rebuild_inbox_index(mailbox_path, output_path)
