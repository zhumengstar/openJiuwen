"""
@Time: 2025/11/24 10:02
@Author: [REDACTED]
@File: query改写.py
@Desc:
"""

import logging

logger = logging.getLogger(__name__)

from datetime import datetime, timezone

from modelscope.pipelines import pipeline
from modelscope.utils.constant import Tasks

pipeline_ins = pipeline(
    task=Tasks.text2text_generation,
    model="iic/nlp_mt5_dialogue-rewriting_chinese-base",
    device="gpu",
    model_revision="master",
)
start = datetime.now(tz=timezone.utc)
result = pipeline_ins(input="顾问甲胖吗[SEP]我一个同学叫顾问甲[SEP]他多少斤")
logger.info(f"{datetime.now(tz=timezone.utc)},耗时{datetime.now(tz=timezone.utc) - start}{result}")
for i in range(10):
    start = datetime.now(tz=timezone.utc)
    result = pipeline_ins(
        input=(
            "因为它有加了这一条进去的话是有没有。责任都是可以申请得到的。[SEP]"
            "系还有玻璃贴膜玻璃贴膜的话呢就是我们车损不是有包装那个玻璃破碎吗对不对。"
            "你单独破碎假如说玻璃破碎的情况下的话呢导致到玻璃玻璃更换更换完之后我们玻璃也要贴膜的嘛一个。"
            "支付那贴膜的情况下的话呢。拿到发票之后也可以找某保险公司申请理赔以前是理赔不了的"
            "以前的话是需要自己花那花钱去贴的但是今年年它是从。前年开始。有更新了去年年去年的保单里面就已经有体现的了去年。"
            "第十四条玻璃贴膜然后行驶物凭显就是车里面的物品是里面的物品的情况下的话呢因为意外就。"
            "隧道致到那个。诶我们的那个就是物品有损坏的情况下的话呢它也是可以可以理赔的到的。ok。[SEP]"
            "行我大概了解了行。[SEP]对。[SEP]那个。"
        )
    )
    logger.info(f"{datetime.now(tz=timezone.utc)},耗时{datetime.now(tz=timezone.utc) - start}{result}")
