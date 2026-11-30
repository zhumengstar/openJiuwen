"""检测范围规则共享模块测试。

验证 scope_rules.py 中的 is_target_field / filter_target_fields / compute_target_stats
能正确剔除广告/赞助商/温馨提示等非关键篡改字段，避免 AIDE mean/max 误报。
"""
import os
import sys

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server"))

from scope_rules import (
    NON_TARGET_PATTERNS,
    is_target_field,
    filter_target_fields,
    compute_target_stats,
)


def test_is_target_field_basic():
    # 关键篡改字段 → True
    assert is_target_field("姓名") is True
    assert is_target_field("座位号") is True
    assert is_target_field("比赛时间") is True
    assert is_target_field("球票编码") is True
    assert is_target_field("发票代码") is True


def test_is_target_field_filters_ads():
    # 广告/赞助商字段 → False
    assert is_target_field("DEMO_BRAND_001DEMO_BRAND_002·ODEMO_BRAND_003") is False
    assert is_target_field("DEMO_BRAND_002") is False
    assert is_target_field("赞助商") is False
    assert is_target_field("温馨提示") is False
    assert is_target_field("温馨提示：请勿携带") is False
    assert is_target_field("DEMO_PLATFORM_002网") is False
    assert is_target_field("LOGO") is False
    assert is_target_field("票详情") is False
    assert is_target_field("票根") is False


def test_is_target_field_empty():
    assert is_target_field("") is False
    assert is_target_field(None) is False
    assert is_target_field("   ") is False


def test_filter_target_fields_strips_non_target():
    field_details = [
        {"text": "姓名", "prob": 0.6},
        {"text": "座位号", "prob": 0.5},
        {"text": "DEMO_BRAND_001DEMO_BRAND_002·ODEMO_BRAND_003", "prob": 0.87},
        {"text": "温馨提示", "prob": 0.95},
    ]
    targets = filter_target_fields(field_details)
    assert len(targets) == 2
    assert targets[0]["text"] == "姓名"
    assert targets[1]["text"] == "座位号"


def test_filter_target_fields_empty():
    assert filter_target_fields([]) == []
    assert filter_target_fields(None) == []


def test_compute_target_stats_filters_non_target():
    """复现 DEMO_LEAGUE_N2.png 误报场景：广告字段 prob=0.87 不应进入 mean/max。"""
    field_details = [
        {"text": "姓名", "prob": 0.15},
        {"text": "座位号", "prob": 0.20},
        {"text": "比赛时间", "prob": 0.18},
        {"text": "DEMO_BRAND_001DEMO_BRAND_002·ODEMO_BRAND_003", "prob": 0.87},  # 广告字段，应剔除
        {"text": "温馨提示", "prob": 0.95},  # 非关键，应剔除
    ]
    mean, maxv, t_count, total = compute_target_stats(field_details)
    assert t_count == 3
    assert total == 5
    # 三个目标字段 mean ≈ (0.15+0.20+0.18)/3 ≈ 0.1767
    assert abs(mean - 0.1767) < 0.01
    assert abs(maxv - 0.20) < 0.01
    # 0.87 / 0.95 不应影响 max
    assert maxv < 0.5


def test_compute_target_stats_no_targets():
    """所有字段都是非关键 → 返回 0.0, 0.0, 0, total。"""
    field_details = [
        {"text": "DEMO_BRAND_001", "prob": 0.87},
        {"text": "温馨提示", "prob": 0.95},
    ]
    mean, maxv, t_count, total = compute_target_stats(field_details)
    assert mean == 0.0
    assert maxv == 0.0
    assert t_count == 0
    assert total == 2


def test_compute_target_stats_empty():
    mean, maxv, t_count, total = compute_target_stats([])
    assert (mean, maxv, t_count, total) == (0.0, 0.0, 0, 0)
    mean, maxv, t_count, total = compute_target_stats(None)
    assert (mean, maxv, t_count, total) == (0.0, 0.0, 0, 0)


def test_compute_target_stats_no_prob_field():
    """字段是目标但缺 prob → 不参与 mean/max 计算，但仍计入 t_count。"""
    field_details = [
        {"text": "姓名"},  # 缺 prob
        {"text": "座位号", "prob": 0.5},
    ]
    mean, maxv, t_count, total = compute_target_stats(field_details)
    assert t_count == 2
    assert total == 2
    assert mean == 0.5
    assert maxv == 0.5


def test_non_target_patterns_contains_known_ads():
    """确保 NON_TARGET_PATTERNS 包含历史误报的关键词。"""
    patterns_str = " ".join(NON_TARGET_PATTERNS)
    # 0724 DEMO_LEAGUE_N2.png 误报的关键词
    assert "DEMO_BRAND_001" in patterns_str
    assert "DEMO_BRAND_002" in patterns_str
    assert "DEMO_BRAND_003" in patterns_str
    assert "温馨提示" in patterns_str
