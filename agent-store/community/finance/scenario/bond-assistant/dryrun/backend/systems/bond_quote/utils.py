#!/usr/bin/env python3
"""
通用工具函数模块
提供债券品种名称处理等通用功能
"""


def clean_tranche_name(tranche_name):
    """清理债券品种名称，去除所有空格

    双保险机制的核心函数，确保债券品种名称格式统一。
    该函数会：
    1. 去除字符串前后的空白字符
    2. 去除字符串内部的所有空格

    Args:
        tranche_name: 原始债券品种名称，如 "24 JT 01"、"25示例Y3"

    Returns:
        str: 清理后的债券品种名称，如 "24示例K1"、"25示例Y3"

    Examples:
        >>> clean_tranche_name("24 JT 01")
        '24示例K1'
        >>> clean_tranche_name("  25示例Y3  ")
        '25示例Y3'
        >>> clean_tranche_name("25 示例 03")
        '25示例Y3'
        >>> clean_tranche_name("")
        ''
        >>> clean_tranche_name(None)
        ''
    """
    if tranche_name is None:
        return ""

    if not isinstance(tranche_name, str):
        return str(tranche_name)

    return tranche_name.strip().replace(" ", "")


def clean_account_name(account):
    """清理账户名称，去除所有空格

    与 clean_tranche_name 逻辑一致，确保账户名称格式统一。
    例如："账户 1" → "账户1"，"账户  1" → "账户1"

    Args:
        account: 原始账户名称

    Returns:
        str: 清理后的账户名称
    """
    if account is None:
        return ""
    if not isinstance(account, str):
        return str(account)
    return account.strip().replace(" ", "")


def clean_tranche_names_in_bids(bids):
    """批量清理bids列表中的债券品种名称

    遍历bids列表，对每个bid的tranche_name字段应用clean_tranche_name函数

    Args:
        bids: bids列表，每个元素是包含tranche_name字段的字典

    Returns:
        list: 处理后的bids列表

    Examples:
        >>> bids = [{'tranche_name': '24 JT 01'}, {'tranche_name': '25示例Y3'}]
        >>> clean_tranche_names_in_bids(bids)
        [{'tranche_name': '24示例K1'}, {'tranche_name': '25示例Y3'}]
    """
    if not bids:
        return bids

    for bid in bids:
        if isinstance(bid, dict) and "tranche_name" in bid:
            bid["tranche_name"] = clean_tranche_name(bid.get("tranche_name", ""))

    return bids


def clean_tranche_names_in_list(tranche_names):
    """批量清理债券品种名称列表

    Args:
        tranche_names: 债券品种名称列表

    Returns:
        list: 清理后的债券品种名称列表

    Examples:
        >>> clean_tranche_names_in_list(['24 JT 01', '25示例Y3', '  26示例J1  '])
        ['24示例K1', '25示例Y3', '26示例J1']
    """
    if not tranche_names:
        return tranche_names

    return [clean_tranche_name(name) for name in tranche_names]


def extract_json_str(content):
    """从大模型返回内容中提取JSON字符串

    处理常见的LLM输出格式：```json ... ```、``` ... ```、纯JSON文本。
    同时清理无效的控制字符。

    Args:
        content: 大模型返回的原始内容

    Returns:
        str: 提取的JSON字符串，提取失败返回空字符串
    """
    import re

    if not content:
        return ""

    json_str = content
    if "```json" in content:
        parts = content.split("```json")
        for part in parts[1:]:
            if "```" in part:
                json_str = part.split("```")[0].strip()
                break
    elif "```" in content:
        parts = content.split("```")
        for part in parts[1:]:
            if "```" in part:
                json_str = part.split("```")[0].strip()
                break

    json_str = re.sub(r"[\x00-\x09\x0b\x0c\x0e-\x1f]", "", json_str)
    return json_str


def parse_json_from_llm(content):
    """从大模型返回内容中解析JSON对象

    Args:
        content: 大模型返回的原始内容

    Returns:
        dict: 解析后的字典，解析失败返回 {}
    """
    import json
    import re

    json_str = extract_json_str(content)
    if not json_str:
        return {}

    try:
        return json.loads(json_str)
    except json.JSONDecodeError:
        json_match = re.search(r"\{[^{}]*\}", content, re.DOTALL)
        if json_match:
            try:
                return json.loads(json_match.group(0))
            except json.JSONDecodeError:
                pass
    return {}
