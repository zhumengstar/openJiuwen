import logging

logger = logging.getLogger(__name__)

import os
import re
import time

from ltp import LTP

ltp = LTP(pretrained_model_name_or_path="./base2")
# ltp.to("mps")
logger.info(ltp.device)


def is_trivial_response(text: str) -> bool:
    text = text.strip()
    if len(text) > 8:
        return False

    # 先移除结尾的标点
    core_text = re.sub(r"[！？。…?!.，,]+$", "", text)

    patterns = [
        r"^[嗯哦啊呀哎]+$",
        r"^(嗯|哦|啊|好|对|行|是|可以|明白|了解|清楚|知道|晓得){1,3}$",
        r"^(好的|对的|是的|没错|好吧|行吧|可以的|明白了|知道了)$",
        r"^[嗯哦啊]{2,}$",
        r"^[好对行是]{1,2}[的吧嘛呢呀啊]*$",
    ]

    for p in patterns:
        if re.match(p, core_text):
            return True
    return False


def is_meaningful(text: str) -> bool:
    # LTP 4.x 使用 pipeline 方式
    output = ltp.pipeline([text], tasks=["cws", "pos"])  # cws=分词, pos=词性标注
    seg = output.cws[0]  # 分词结果
    pos = output.pos[0]  # 词性标注结果

    # 定义“有意义”的词性标签（LTP 4.x 词性集）
    meaningful_pos = {
        "v",
        "n",
        "a",
        "i",
        "j",
        "m",
        "r",
        "d",
        "q",
        "t",
        "s",
        "f",
        "b",
        "z",
        # 动词、名词、形容词、成语、简称、数词、代词、副词、量词、时间词、处所词、方位词、区别词、状态词
    }

    # 检查是否有至少一个“有意义”的词性
    for p in pos:
        if p in meaningful_pos:
            return True
    return False


def main():
    # 测试用例
    test_cases = [
        "嗯嗯",  # ✅ 应匹配
        "好的！",  # ✅ 应匹配（改进后）
        "对。",  # ✅ 应匹配
        "哦？",  # ✅ 应匹配（客户反问语气，但仍是附和）
        "行吧...",  # ✅ 应匹配
        "这个多少钱？",  # ❌ 不应匹配
        "我考虑一下。",  # ❌ 不应匹配
        "好，我听你的",  # ❌ 不应匹配（有逗号+后续内容）
    ]

    logger.info("=== 测试结果 ===")
    for t in test_cases:
        result = is_trivial_response(t)
        logger.info(f"{t:10} → {'过滤' if result else '保留'}")
        logger.info(is_meaningful(t))  # False


os.environ["HF_ENDPOINT"] = "https://hf-mirror.com"


def compress_repetition(text):
    # 匹配连续重复的2字词，保留最后一个字（如果它是重复的一部分）
    def replacer(match):
        word = match.group(1)  # 重复的词语，如“东莞”
        rest = match.group(2)  # 剩余部分，如“东”
        return word + rest if rest else word

    # 匹配模式：重复2字词 + 可能的残字
    pattern = r"([\u4e00-\u9fa5]{2})(?:\1)+([\u4e00-\u9fa5]?)"
    return re.sub(pattern, replacer, text)


# 测试
logger.info(compress_repetition("不用不用不用不用"))  # 不用
logger.info(compress_repetition("东莞东莞东莞东"))  # 东莞东
logger.info(compress_repetition("我我我想想想想"))  # 我想想
logger.info(compress_repetition("好好好好好好"))  # 好


def remove_disfluency_simple(text: str) -> str:
    """
    去除口语中的磕巴重复词，如：
    - "那个那个" → "那个"
    - "我我我" → "我"
    - "嗯嗯嗯" → ""
    - "这个这个" → "这个"
    """
    text = text.strip()

    # 定义常见磕巴词（可扩展）
    disfluency_phrases = [
        "那个",
        "这个",
        "嗯",
        "呃",
        "啊",
        "哦",
        "呀",
        "哎",
        "唉",
        "我",
        "你",
        "他",
        "她",
        "它",
        "们",
        "是",
        "的",
        "了",
        "吧",
        "然后",
        "就是",
        "其实",
        "可能",
        "大概",
        "也许",
        "应该",
    ]

    # 1. 去除连续重复词（2次及以上）
    for word in disfluency_phrases:
        if len(word) > 0:
            # 匹配“wordword”或“word word”或“word,word”等
            pattern = rf"({re.escape(word)})[\s,，\.。!！?？]*\1+"
            while re.search(pattern, text):
                text = re.sub(pattern, r"\1", text)

    # 2. 去除开头的单字重复（如“我我我想” → “我想”）
    pattern_start = r"^([\u4e00-\u9fa5])\1+([\u4e00-\u9fa5])"
    while re.match(pattern_start, text):
        text = re.sub(pattern_start, r"\1\2", text)

    # 3. 去除孤立语气词（前后无实词）
    filler_words = ["嗯", "呃", "啊", "哦", "呀", "哎", "唉", "哼", "哈"]
    for fw in filler_words:
        # 前后是标点或边界
        text = re.sub(rf"(^|\s|[,，.。!！?？])({fw})($|\s|[,，.。!！?？])", r"\1\3", text)

    # 清理多余空格和标点
    text = re.sub(r"\s+", " ", text)
    text = re.sub(r"([,，.。!！?？]){2,}", r"\1", text)  # 去除重复标点
    text = re.sub(r"^[,，.。!！?？\s]+|[,，.。!！?？\s]+$", "", text)  # 去除首尾标点/空格

    return text.strip()


# 测试
if __name__ == "__main__":
    test_cases = [
        "那个那个，我我我想买个保险",
        "嗯嗯，好的好的，我知道了",
        "呃呃，这个这个多少钱？",
        "我我我去年出过一次险",
        "啊，哦，那个，就是，我想问一下",
        "行行行，没问题！",
        "你你你听我说完嘛",
        "保险保险怎么买？",
    ]

    logger.info("=== 去除磕巴结果 ===")
    for t in test_cases:
        clean = remove_disfluency_simple(t)
        logger.info(f"原句：{t}")
        logger.info(f"清理：{clean}\n")


def remove_disfluency_advanced(text: str) -> str:
    """
    使用 LTP 词性标注 + 规则去除磕巴
    """
    if not text.strip():
        return text
    text = remove_disfluency_simple(text)
    try:
        # 使用 LTP 分词和词性标注
        output = ltp.pipeline([text], tasks=["cws", "pos"])
        words = output.cws[0]
        poses = output.pos[0]
    except Exception as e:
        logger.info(f"⚠️ LTP 处理失败，回退到规则方法: {e}")
        return text

    cleaned_words = []
    i = 0
    n = len(words)

    # 定义无意义词性（过滤掉）
    meaningless_pos = {"e", "o", "u", "wp"}  # 叹词、拟声词、助词、标点

    # 定义常见磕巴词（即使词性有意义，也可能是重复磕巴）
    disfluency_candidates = {"那个", "这个", "嗯", "呃", "啊", "哦", "呀", "我", "你", "他", "是", "就", "然后", "其实"}

    while i < n:
        word = words[i]
        pos = poses[i]

        # 如果当前词是无意义词性，跳过
        if pos in meaningless_pos:
            i += 1
            continue

        # 如果当前词是磕巴候选词，检查是否连续重复
        if word in disfluency_candidates and i + 1 < n and words[i + 1] == word:
            # 跳过所有连续重复
            while i + 1 < n and words[i + 1] == word:
                i += 1
            # 只保留一个
            cleaned_words.append(word)
        else:
            cleaned_words.append(word)

        i += 1

    # 重新组合
    result = "".join(cleaned_words)

    # 后处理：清理多余标点
    result = re.sub(r"([,，.。!！?？]){2,}", r"\1", result)
    result = re.sub(r"^[,，.。!！?？\s]+|[,，.。!！?？\s]+$", "", result)

    return result


if __name__ == "__main__":
    test_cases = [
        "那个那个，我我我想买个保险",
        "嗯嗯，好的好的，我知道了",
        "呃呃，这个这个多少钱？",
        "我我我去年出过一次险",
        "啊，哦，那个，就是，我想问一下",
        "行行行，没问题！",
        "你你你听我说完嘛",
        "东莞东莞东莞东",
    ]

    logger.info("=== 高级去除磕巴（LTP） ===")
    for t in test_cases:
        start = time.time()
        clean = remove_disfluency_advanced(t)
        end = time.time()
        logger.info(f"原句：{t}")
        logger.info(f"清理：{clean}\n")
        logger.info(f"耗时{(end - start) * 1000}ms\n")
    #
    main()
