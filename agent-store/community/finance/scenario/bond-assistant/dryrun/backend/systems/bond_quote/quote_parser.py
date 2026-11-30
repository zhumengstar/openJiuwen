"""
智能交易助手 - 债券群内报价文本解析（规则/正则）。
将 raw_content 解析为 bond_chat_parse_result 所需字段。
"""

import re


def parse_quote_message(raw_content, speaker_wxid="", institution_name=None):
    """
    解析一条聊天消息是否为报价，并提取结构化字段。
    :param raw_content: 原始消息文本
    :param speaker_wxid: 发言人 wxid（用于关联）
    :param institution_name: 机构名称（若已知，如从 bond_member 查得）
    :return: (success, list_of_results). success=False 时 list_of_results 为 []，调用方记解析失败。
              success=True 时 list_of_results 为 [{'institution_name','tranche_name','bid_rate','bid_quantity',...}, ...]
    """
    if not raw_content or not isinstance(raw_content, str):
        return False, []
    text = (raw_content or "").strip()
    if not text:
        return False, []

    # 发行信息、感谢等非报价：首条长文本或明显非报价用语，直接判失败（不写 parse_result）
    if _is_likely_issuance_or_thanks(text):
        return False, []

    # 提取利率：2.5%、2.65、2.6 等
    rate_match = re.search(r"(\d+\.?\d*)\s*%", text)
    bid_rate = None
    if rate_match:
        try:
            bid_rate = float(rate_match.group(1))
        except (ValueError, TypeError):
            pass

    # 提取金额：5kw、3k、3000、1e、1亿、1000万 等
    bid_quantity = None
    volume_raw = None
    q_m = re.search(r"(\d+(?:\.\d+)?)\s*(?:kw|kw万?|千万)", text, re.I)  # 5kw = 5000万
    if q_m:
        try:
            v = float(q_m.group(1))
            if "千" in (q_m.group(0) or ""):
                bid_quantity = v * 1000  # 千万 -> 万
            else:
                bid_quantity = v * 10000  # 5kw 常表示 5000万 -> 5000
            volume_raw = q_m.group(0).strip()
        except (ValueError, TypeError):
            pass
    if bid_quantity is None:
        q_k = re.search(r"(\d+)\s*k(?!w)", text, re.I)  # 3k = 3000万?
        if q_k:
            try:
                bid_quantity = float(q_k.group(1)) * 1000  # 3k -> 3000 万
                volume_raw = q_k.group(0).strip()
            except (ValueError, TypeError):
                pass
    if bid_quantity is None:
        q_e = re.search(r"(\d+(?:\.\d+)?)\s*e\b", text, re.I)  # 1e = 1亿
        if q_e:
            try:
                bid_quantity = float(q_e.group(1)) * 10000  # 1亿=10000万
                volume_raw = q_e.group(0).strip()
            except (ValueError, TypeError):
                pass
    if bid_quantity is None:
        q_wan = re.search(r"(\d+(?:\.\d+)?)\s*[万w]", text, re.I)
        if q_wan:
            try:
                bid_quantity = float(q_wan.group(1))
                if "w" in (q_wan.group(0) or "").lower() and "万" not in (q_wan.group(0) or ""):
                    bid_quantity = bid_quantity * 10000  # 1w = 1万
                volume_raw = q_wan.group(0).strip()
            except (ValueError, TypeError):
                pass
    if bid_quantity is None:
        q_num = re.search(r"\b(\d{2,})\b", text)  # 纯数字 3000、5000
        if q_num:
            try:
                n = int(q_num.group(1))
                if n >= 100:
                    bid_quantity = float(n)
                    volume_raw = str(n)
            except (ValueError, TypeError):
                pass

    # 限比：不超10%、10%、<10%
    limit_ratio = None
    lr = re.search(r"(不?超?\s*<?\s*(\d+\.?\d*)\s*%?|限[比额]\s*(\d+\.?\d*)\s*%?)", text)
    if lr:
        g = lr.group(0)
        if "不超" in g or "不 超" in g:
            limit_ratio = "不超" + (lr.group(2) or lr.group(3) or "") + "%"
        else:
            limit_ratio = (lr.group(2) or lr.group(3) or "") + "%"
    if not limit_ratio and re.search(r"<\s*(\d+)\s*%", text):
        limit_ratio = "<" + re.search(r"<\s*(\d+)\s*%", text).group(1) + "%"

    # 持有类型
    holding_type = None
    if "上市" in text:
        holding_type = "上市"
    elif "代持" in text:
        holding_type = "代持"

    # 品种：24示例K1、25示例K1 等（可选）
    tranche_name = None
    tn = re.search(r"(\d{2}(?:JC|JT|YT|HN|SD|ZQ|CT|LG|DJ|RF|YJ|HL)[\dA-Za-z]*)", text)
    if tn:
        tranche_name = tn.group(1)

    # 至少要有利率或数量之一才视为报价成功
    if bid_rate is None and bid_quantity is None:
        return False, []

    one = {
        "institution_name": (institution_name or "").strip() or None,
        "tranche_name": tranche_name,
        "bid_rate": bid_rate,
        "bid_quantity": bid_quantity,
        "volume_raw": volume_raw,
        "limit_ratio": limit_ratio,
        "avoid_institution": None,
        "custom_remark": _extract_remark(text),
        "holding_type": holding_type,
        "status": None,
        "original_text": text[:2000],
    }
    return True, [one]


def _is_likely_issuance_or_thanks(text):
    """简单启发：像发行说明或感谢语则视为非报价."""
    if len(text) > 200:
        return True
    if re.search(r"【.*牵头|募集说明书|合规提示|风险提示】", text):
        return True
    if re.search(r"感谢|谢谢.*支持|辛苦.*代投", text) and not re.search(r"\d+\.?\d*\s*%", text):
        return True
    return False


def _extract_remark(text):
    """从原文截取一段作为备注（去掉已解析的利率、金额等）. 简短即可."""
    # 去掉常见模式后取前 100 字
    t = re.sub(r"\d+\.?\d*\s*%", "", text)
    t = re.sub(r"\d+\s*[kwe万kw千万]+", "", t, flags=re.I)
    t = re.sub(r"\s+", " ", t).strip()
    return (t[:200] or None) if t else None
