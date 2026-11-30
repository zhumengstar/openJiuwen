"""检测范围规则共享模块。

将"哪些字段是篡改判定的目标字段"从离线评测脚本抽到生产代码，
让 _analyze_serial 在算 AIDE mean/max 时与离线脚本保持一致地过滤掉
广告/赞助商/温馨提示等非关键篡改字段，避免误报。

历史背景：0724 离线 batch 脚本（server/eval/方案5_端到端重测.py）一直
用 NON_TARGET_PATTERNS 过滤；服务端 _analyze_serial 没用，导致DEMO_LEAGUE_N2.png
因 "DEMO_BRAND_001DEMO_BRAND_002·ODEMO_BRAND_003" 广告字段 prob=0.87 触发灰区 + VLM high + 后置不 kill
→ 误报。本模块修复这一差异。
"""
import re

NON_TARGET_PATTERNS = [
    r'票价', r'￥', r'¥', r'元', r'RMB',
    r'DEMO_BRAND_001', r'DEMO_BRAND_002', r'DEMO_BRAND_003', r'赞助', r'合作', r'伙伴',
    r'温馨提示', r'入场须知', r'注意', r'请勿', r'温慧提示',
    r'DEMO_PLATFORM_002', r'DEMO_PLATFORM_002网', r'DEMO_PLATFORM_002电子', r'DEMO_PLATFORM_004', r'DEMO_PLATFORM_005',
    r'^\d+/\d+$', r'^\d+张$',
    r'电量', r'网速', r'信号', r'KB/s',
    r'LOGO', r'logo',
    r'票详情', r'票根', r'领票', r'领.*票', r'取票',
    r'导航', r'目航', r'DEMO_BRAND_SUB_03',
    r'纪念', r'纪念册', r'纪念票',
    r'会员', r'专享', r'转赠', r'剩.*次',
    r'扫码', r'购票',
    r'DEMO_TELCO_001', r'DEMO_TELCO_002', r'DEMO_TELCO_003',
    r'VIP', r'专属', r'限量',
    r'第一轮', r'第二轮', r'第三轮', r'第四轮', r'第五轮',
    r'第.*轮',
    r'主队', r'客队',
    r'DEMO_BRAND_SUB_01', r'DEMO_BRAND_SUB_02',
    r'@',
]

_NON_TARGET_REGEX = [re.compile(p) for p in NON_TARGET_PATTERNS]


def is_target_field(text: str) -> bool:
    """判断一个 OCR 字段文本是否是篡改判定的目标字段。

    返回 False 表示该字段是广告/赞助商/温馨提示等非关键篡改字段，
    应在 AIDE mean/max 计算时剔除。
    """
    if not text:
        return False
    text = text.strip()
    if not text:
        return False
    for rgx in _NON_TARGET_REGEX:
        if rgx.search(text):
            return False
    return True


def filter_target_fields(field_details):
    """从 AIDE field_details 列表中筛选出目标字段。

    输入: [{"text": "...", "prob": 0.5, ...}, ...]
    输出: 仅保留 is_target_field(text)=True 的子列表
    """
    if not field_details:
        return []
    return [fd for fd in field_details if is_target_field(fd.get('text', ''))]


def compute_target_stats(field_details):
    """从 field_details 计算目标字段的 mean/max。

    返回 (mean, max, target_count, total_count)。
    若没有目标字段，返回 (0.0, 0.0, 0, len(field_details))。
    """
    targets = filter_target_fields(field_details)
    if not targets:
        return 0.0, 0.0, 0, len(field_details or [])
    probs = [float(fd.get('prob', 0.0)) for fd in targets if 'prob' in fd]
    if not probs:
        return 0.0, 0.0, len(targets), len(field_details or [])
    mean = sum(probs) / len(probs)
    maxv = max(probs)
    return round(mean, 4), round(maxv, 4), len(targets), len(field_details or [])
