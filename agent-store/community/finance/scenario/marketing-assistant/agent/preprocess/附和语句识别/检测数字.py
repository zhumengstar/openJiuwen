import logging

logger = logging.getLogger(__name__)

import re

pattern = re.compile(r"^[〇零一二三四五六七八九十百千万亿0-9]+$", re.UNICODE)

# 测试
tests = ["三千零二十", "3020", "3千零二十", "三百六十五", "365", "三千零二十1", "abc123", "123abc", ""]

for t in tests:
    logger.info(t, "=>", bool(pattern.fullmatch(t)))
