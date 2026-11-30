"""Token 估算工具 —— 基于字符数的混合估算法"""
import re


def estimate_tokens(text: str) -> int:
    """
    估算文本对应的 Token 数量。

    策略：
    - 中文字符：1 字 ≈ 1 token
    - 英文单词：1 词 ≈ 1.3 token
    - 其他字符（标点、数字等）：1 个 ≈ 0.5 token

    该估算在混合中英文场景下数量级准确，适用于展示消耗趋势。
    """
    if not text:
        return 0

    # 中文字符数
    cn_chars = len(re.findall(r'[\u4e00-\u9fff]', text))
    # 英文单词数（连续字母）
    en_words = len(re.findall(r'[a-zA-Z]+', text))
    # 其他字符（标点、数字、空格、符号等）
    other_chars = len(text) - cn_chars - sum(len(w) for w in re.findall(r'[a-zA-Z]+', text))

    return int(cn_chars * 1.0 + en_words * 1.3 + other_chars * 0.5)


def estimate_messages_tokens(messages: list[dict]) -> int:
    """
    估算消息列表的总 Token 数量。

    Args:
        messages: 每条消息为 dict，至少包含 'content' 字段
    """
    total = 0
    for msg in messages:
        content = msg.get('content', '') if isinstance(msg, dict) else str(msg)
        total += estimate_tokens(content)
    return total
