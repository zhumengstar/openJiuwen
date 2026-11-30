import logging

logger = logging.getLogger(__name__)

import re


def compress_stutter(text: str) -> str:
    """
    把连续重复的 1～4 字串压成 1 份，残字 0~N 自动随原串一起被压掉。
    """
    # 步骤 1：先处理 1～4 字“整段重复”
    # 用反向引用把“相同串连续出现 2 次及以上”一次性提光
    pattern = re.compile(r"([\u4e00-\u9fa5]{1,4})(?:\1)+")
    # 循环直到再也压不动（处理嵌套，如 8 个“好”先压成 4 个，再压成 2 个，再压成 1 个）
    while True:
        new_text, n = pattern.subn(r"\1", text)
        if n == 0:  # 本轮没替换，说明压干净了
            break
        text = new_text
    return text


# -------------- 实测 --------------
for s in [
    "好好好好好好好",  # 7 个
    "啊啊啊啊啊",  # 5 个
    "我我我我我想吃",
    "东莞东莞东啊东啊",
    "一生一世一生一世一一一",
]:
    logger.info(s, "->", compress_stutter(s))
