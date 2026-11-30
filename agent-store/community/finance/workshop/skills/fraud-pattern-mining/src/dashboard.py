"""
涉案模式挖掘 · 看板生成器

基于聚类结果（cluster_result.csv + cluster_signatures.json）生成可视化看板 HTML。
在看板生成时根据特征签名自动推导业务语义（模式名称、描述、场景推测、风控规则）。
"""

import csv
import json
import logging
import os
from dataclasses import dataclass
from datetime import datetime, timezone

logger = logging.getLogger(__name__)


# ============================================================
# 特征中文名映射
# ============================================================
FEATURE_CN = {
    # Part 1: 单笔交易特征 (0-8)
    "delta_t_txn_bin": "交易时间间隔",
    "amount_bin": "交易金额分桶",
    "balance_bin": "交易后余额分桶",
    "drcrf": "出入金方向",
    "delta_balance_sign": "余额变化方向",
    "drain_flag": "贴边余额标记",
    "is_new_counterparty": "新对手方标记",
    "servface_id": "渠道编码",
    "counterparty_hash": "对手ID",
    # Part 2: 24h交易画像 (9-19)
    "w24h_event_count_bin": "24h事件总数",
    "w24h_txn_count_bin": "24h交易笔数",
    "w24h_behavior_count_bin": "24h行为事件数",
    "w24h_txn_amount_sum_bin": "24h交易总额",
    "w24h_outflow_amount_sum_bin": "24h出金总额",
    "w24h_inflow_amount_sum_bin": "24h入金总额",
    "w24h_netflow_sign": "24h净流入方向",
    "w24h_netflow_abs_bin": "24h净流入绝对值",
    "w24h_outflow_ratio_amt_bin": "24h出金金额占比",
    "w24h_outflow_ratio_cnt_bin": "24h出金笔数占比",
    "w24h_unique_cp_count_bin": "24h唯一对手数",
    # Part 3a: 高危行为频次 (20-26)
    "w24h_beh_sec_check_cnt_bin": "安全检测频次",
    "w24h_beh_progress_cnt_bin": "进度查询频次",
    "w24h_beh_screenshot_cnt_bin": "截屏动作频次",
    "w24h_beh_unfreeze_cnt_bin": "解控动作频次",
    "w24h_beh_limit_page_cnt_bin": "查限额频次",
    "w24h_beh_face_rec_cnt_bin": "人脸识别频次",
    "w24h_beh_acct_list_cnt_bin": "查账户列表频次",
    # Part 3b: 时间差 (27-33)
    "gap_sec_check_bin": "距安全检测时间差",
    "gap_progress_bin": "距进度查询时间差",
    "gap_screenshot_bin": "距截屏时间差",
    "gap_unfreeze_bin": "距解控时间差",
    "gap_limit_page_bin": "距查限额时间差",
    "gap_face_rec_bin": "距人脸识别时间差",
    "gap_acct_list_bin": "距查账户列表时间差",
    # 派生特征
    "drain_ratio": "贴边余额占比",
    "unfreeze_then_tx_score": "解控后交易评分",
    "sec_check_then_tx_score": "安全检测后交易评分",
    "fast_in_out_score": "快进快出评分",
    "low_balance_ratio": "低余额占比",
    "night_ratio": "深夜交易占比",
    "morning_ratio": "晨间交易占比",
    "daily_freq": "日均交易频次",
    "behavior_ratio": "行为事件占比",
    "time_span_days": "时间跨度",
    "n_txns": "交易笔数",
    "n_behaviors": "行为事件数",
}


def get_feature_cn(name: str) -> str:
    """获取特征的中文名"""
    for eng, cn in sorted(FEATURE_CN.items(), key=lambda x: -len(x[0])):
        if eng in name:
            if name.endswith("_mean"):
                return cn
            elif name.endswith("_std"):
                return cn + "(标准差)"
            elif name.endswith("_max"):
                return cn + "(最大)"
            elif name.endswith("_min"):
                return cn + "(最小)"
            elif name.endswith("_nonzero_ratio"):
                return cn + "(非零比)"
            else:
                return cn
    return name


# ============================================================
# 业务语义推断
# ============================================================


def _infer_pattern_name(
    cluster_id: int,
    top_feats: list[dict],
    cluster_size: int,
    n_accounts: int,
) -> tuple[str, str, str, list[str]]:
    """
    根据特征签名自动推断：模式名称、描述、场景推测、风控规则。
    直接根据原始特征名（英文）进行判断。
    """
    # 提取 top_features 的特征名和 effect_size
    feat_map = {}
    for f in top_feats:
        feat_map[f["name"]] = f["effect_size"]

    # 统一检查辅助函数：特征名中包含某个关键词且 effect_size 超过阈值
    def _check_feature(keywords: list, es_threshold: float = 0.3, positive: bool = True) -> bool:
        for name, es in feat_map.items():
            if not any(kw in name for kw in keywords):
                continue
            if positive:
                if es > es_threshold:
                    return True
            else:
                if es < -es_threshold:
                    return True
        return False

    # ---- 信号提取（基于原始特征名） ----

    # 信号 A: 余额特征（balance_bin偏低 → 资金不留存）
    low_balance = _check_feature(["balance_bin"], es_threshold=-0.3, positive=False)

    # 信号 B: 唯一对手数（w24h_unique_cp_count_bin）
    cp_many = _check_feature(["unique_cp_count"], es_threshold=0.5, positive=True)
    cp_few = _check_feature(["unique_cp_count"], es_threshold=-0.3, positive=False)

    # 信号 C: 安全检测频次
    sec_high = _check_feature(["beh_sec_check_cnt"], es_threshold=0.3, positive=True)
    sec_zero = _check_feature(["beh_sec_check_cnt"], es_threshold=-0.3, positive=False)

    # 信号 D: 人脸识别频次
    face_zero = _check_feature(["beh_face_rec_cnt"], es_threshold=-0.3, positive=False)

    # 信号 E: 查账户列表频次
    acct_list_zero = _check_feature(["beh_acct_list_cnt"], es_threshold=-0.3, positive=False)

    # 信号 F: 进度查询 gap（查进度查询时间差 → 行为特征）
    progress_zero = _check_feature(["gap_progress"], es_threshold=-0.5, positive=False)

    # 信号 G: 出金特征
    outflow_high = _check_feature(["outflow_amount_sum"], es_threshold=0.3, positive=True)
    outflow_low = _check_feature(["outflow_amount_sum"], es_threshold=-0.3, positive=False)

    # 信号 H: 交易总额
    txn_amt_low = _check_feature(["txn_amount_sum"], es_threshold=-0.3, positive=False)

    # 信号 I: 扩展特征 feat_45/46/48（未定义，但值高 = 有行为数据；值0 = 无行为数据）
    feat45_zero = _check_feature(["feat_45_"], es_threshold=-0.5, positive=False)
    feat46_zero = _check_feature(["feat_46_"], es_threshold=-0.5, positive=False)
    feat48_low = _check_feature(["feat_48_"], es_threshold=-0.5, positive=False)

    # ---- 组合判断 ----
    has_behavior_event = not sec_zero and not face_zero
    has_no_activity = sec_zero and acct_list_zero
    feat_data_missing = feat45_zero or feat46_zero or feat48_low
    has_unfreeze = _check_feature(["beh_unfreeze_cnt"], es_threshold=0.3)
    has_limit_page = _check_feature(["beh_limit_page_cnt"], es_threshold=0.3)

    # 模式: 大额集中交易型 — 余额偏低 + 对手少
    if low_balance and cp_few and has_behavior_event:
        name = "大额集中交易型"
        desc = "该模式表现为余额偏低（资金不在账户中停留），交易对手方集中。资金在少数对手间流转，交易金额相对较高。"
        scenario = "该模式可能为特定商户结算或集中资金归集。需排查是否存在虚假交易或洗钱行为。"
        confidence = "中"
        rules = [
            "IF 单笔交易 > 50000 AND Top1对手占比 > 0.6 THEN 核实交易背景",
            "IF 频繁整数金额交易 AND 交易对手集中在1-3个 THEN 排查循环交易",
        ]

    # 模式: 资金分散型 — 对手多 + 安全检测有
    elif cp_many and sec_high:
        name = "资金分散型"
        desc = "该模式表现为资金从单一来源进入后分散转给多个对手，呈现资金分发特征。账户作为资金分散节点，将集中汇入的资金分发至多个下游账户。"
        scenario = (
            '该模式疑似"资金分发"或"佣金结算"场景。集中资金通过该账户分散到多个下游账户，可能涉及诈骗赃款的分流洗白。'
        )
        confidence = "高"
        rules = [
            "IF 出金对手数 >= 15 AND 出金笔数占比 > 0.6 THEN 标记为可疑资金分发",
            "IF 单一来源入金后分散转给 >= 10个对手 THEN 触发深度核查",
        ]

    # 模式: 无行为事件型 — 安全检测/人脸/进度查询全为零，且有扩展特征值为零
    elif sec_zero and face_zero and progress_zero:
        name = "无行为事件型"
        desc = "该模式表现为行为事件记录极少：安全检测、人脸识别、进度查询等均无触发。账户以纯交易操作为主，行为轨迹高度单一，未触发任何安全验证机制。"
        scenario = "该类账户可能使用固定设备/模拟器操作，未触发安全验证。需关注是否为自动化工具操作或身份冒用场景。"
        confidence = "高"
        rules = [
            "IF 行为事件数/交易笔数 < 0.1 AND 单日交易 >= 5笔 THEN 纳入观察名单",
            "IF 连续7日无安全检测/人脸识别行为 THEN 触发设备指纹核查",
        ]

    # 模式: 低交易活跃型 — 交易总额低 + 出金低 + 行为少
    elif txn_amt_low and outflow_low and has_no_activity:
        name = "低交易活跃型"
        desc = "该模式表现为交易总额和出金均偏低，行为事件稀少。账户整体活跃度显著低于其他账户，资金规模较小。"
        scenario = "该模式可能为早期涉案阶段的试探性账户，或为被标记的低风险个体。需结合开户时间进一步研判。"
        confidence = "低"
        rules = [
            "IF 近30日交易总额 < 50000 AND 行为事件 < 10 THEN 纳入观察名单",
            "IF 账户年龄 < 30天 AND 交易总额偏低 THEN 关注是否为新开涉案账户",
        ]

    # 模式: 深夜活跃型 — 安全检测高 + 深夜占比高（需额外条件）
    elif sec_high and _check_feature(["night_ratio"], es_threshold=0.3):
        name = "深夜活跃型"
        desc = "该模式表现为深夜交易活跃，安全检测频次高，存在明显的非正常时段操作特征。行为事件与交易关联紧密。"
        scenario = '该模式符合黑灰产"深夜作业"的典型特征。深夜时段操作以规避银行实时风控监测，安全检测频次高可能为黑产探针测试。'
        confidence = "高"
        rules = [
            "IF 深夜交易占比 > 0.4 AND 安全检测频次 > 0 THEN 限制夜间交易额度",
            "IF 23:00-05:00 交易笔数 >= 5 AND 单笔金额整齐 THEN 触发人工复核",
        ]

    # 模式: 解控后紧急转移型 — 解控特征 + 安全检测
    elif has_unfreeze or has_limit_page:
        name = "解控后紧急转移型"
        desc = "该模式表现为账户解控操作频繁，且解控后立即发生资金转移。解控动作与交易行为高度关联，间隔极短。"
        scenario = '该模式高度疑似账户被管控后，客户（或黑产）反复申诉解控并立即转移资金的行为模式，需关注是否为涉案账户的"抢救性"资金转移。'
        confidence = "高"
        rules = [
            "IF 解控后30分钟内发生出金 >= 1笔 THEN 标记并限制出金额度至5000",
            "IF 7日内解控次数 >= 3 THEN 冻结非柜面交易并推送人工复核",
        ]

    # 模式: 跑分高频型 — 对手多 + 频次高
    elif cp_many and (outflow_high or _check_feature(["txn_count"], es_threshold=0.3)):
        name = "高频分散交易型"
        desc = "该模式表现为交易频次高、对手方分散、资金涉及面广泛。账户在短时间内与大量不同对手发生交易，呈现批发式交易特征。"
        scenario = '该模式疑似"跑分平台"或"批量结算"场景。高频分散交易符合洗钱通道将资金打散的典型手法。'
        confidence = "高"
        rules = [
            "IF 每日交易对手数 >= 10 AND 单笔金额 < 5000 THEN 标记为跑分嫌疑账户",
            "IF 对手方分布熵 > 0.8 AND 交易频次 > 20笔/日 THEN 限制非柜面交易",
        ]

    # 模式: 安全探针型 — 安全检测高 + 行为间隔小
    elif sec_high and feat_data_missing:
        name = "低行为数据型"
        desc = "该模式表现为部分行为数据缺失，但安全检测仍有触发。可能是特定渠道或渠道限制导致行为记录不完整。"
        scenario = "该模式呈现数据不完整特征，可能为特定渠道客户或数据采集异常，需人工核实具体场景。"
        confidence = "中"
        rules = [
            "IF 行为数据缺失率 > 50% AND 安全检测正常 THEN 排查渠道数据采集问题",
            "IF 多账户共享同一设备/IP THEN 触发团伙排查",
        ]

    # 默认
    else:
        top = top_feats[0] if top_feats else {}
        top_cn = get_feature_cn(top.get("name", ""))
        es = top.get("effect_size", 0)
        direction = "偏高" if es > 0 else "偏低"
        name = f"{top_cn}{direction}型"
        desc = f'该模式在"{top_cn}"指标上显著{direction}于全局均值，偏离幅度为{abs(es) * 100:.0f}%。该模式呈现独特的行为偏离特征，需要进一步人工核查确认具体涉案场景。'
        scenario = "该模式呈现独特的行为偏离特征，需要进一步人工核查确认具体涉案场景。"
        confidence = "中"
        rules = [
            f"IF 关键特征偏离全局均值 > 30% THEN 纳入关注名单",
            f"IF 多个特征同时偏离全局均值 > 20% THEN 触发人工复核",
        ]

    return name, desc, scenario, rules


# ============================================================
# CSS 样式
# ============================================================
DASHBOARD_CSS = """
* { margin: 0; padding: 0; box-sizing: border-box; }
body { font-family: (
    'Segoe UI'
), -apple-system, BlinkMacSystemFont, sans-serif; background: #0b141e; color: #e8edf2; min-height: 100vh; }
.container { max-width: 1200px; margin: 0 auto; padding: 24px 16px; }
.header { text-align: center; margin-bottom: 32px; }
.header h1 { font-size: 28px; color: #2a9d8f; margin-bottom: 8px; }
.header h1 i { margin-right: 8px; }
.header .subtitle { font-size: 13px; color: #8ba5b5; margin-bottom: 16px; line-height: 1.6; }
.mode-list { display: flex; flex-wrap: wrap; justify-content: center; gap: 12px; margin: 16px 0; }
.mode-item { display: flex; align-items: center; gap: 6px; background: #142433; padding: 6px 14px;\
    border-radius: 20px; font-size: 13px; }
.badges { display: flex; justify-content: center; gap: 16px; margin-top: 12px; flex-wrap: wrap; }
.badge { background: #142433; padding: 6px 16px; border-radius: 16px; font-size: 13px; border: 1px solid #1a3448; }
.badge strong { color: #2a9d8f; }
.badge.warn strong { color: #ef476f; }
.stat-row { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 16px;\
    margin-bottom: 24px; }
.stat-card { background: #142433; border-radius: 16px; padding: 20px; border: 1px solid #1a3448; box-shadow: 0\
    4px 12px rgba(0,0,0,0.3); }
.stat-card .label { font-size: 12px; color: #8ba5b5; margin-bottom: 8px; text-transform: uppercase;\
    letter-spacing: 0.5px; }
.stat-card .label i { margin-right: 4px; }
.stat-card .value { font-size: 28px; font-weight: 700; }
.stat-card .sub { font-size: 12px; color: #8ba5b5; margin-top: 4px; }
.stat-card.green .value { color: #2a9d8f; }
.stat-card.blue .value { color: #118ab2; }
.stat-card.red .value { color: #ef476f; }
.stat-card.orange .value { color: #f4a261; }
.cluster-overview { background: #142433; border-radius: 16px; padding: 24px; border: 1px solid #1a3448;\
    margin-bottom: 24px; }
.cluster-overview h2 { font-size: 18px; margin-bottom: 4px; }
.cluster-overview h2 i { margin-right: 6px; }
.cluster-overview .algo-note { font-size: 12px; color: #8ba5b5; margin-bottom: 16px; }
.cluster-bar-item { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; }
.cluster-bar-label { width: 180px; font-size: 13px; flex-shrink: 0; }
.cluster-bar-track { flex: 1; background: #0b141e; border-radius: 8px; overflow: hidden; height: 28px; }
.cluster-bar-fill { height: 100%; border-radius: 8px; display: flex; align-items: center; padding-left: 10px;\
    font-size: 12px; font-weight: 600; min-width: 60px; }
.cluster-bar-pct { width: 50px; text-align: right; font-size: 13px; color: #8ba5b5; }
.mode-detail-card { background: #142433; border-radius: 16px; padding: 24px; border: 1px solid #1a3448;\
    margin-bottom: 20px; }
.mode-detail-header { display: flex; align-items: center; gap: 12px; margin-bottom: 16px; }
.mode-dot { width: 12px; height: 12px; border-radius: 50%; display: inline-block; flex-shrink: 0; }
.mode-detail-header h3 { font-size: 18px; flex: 1; }
.mode-detail-header .badge { font-size: 12px; padding: 4px 10px; }
.mode-desc { font-size: 14px; color: #b0c4d4; line-height: 1.6; margin-bottom: 20px; padding-left: 24px; }
.mode-detail-card h4 { font-size: 15px; margin: 20px 0 12px; color: #2a9d8f; }
.mode-detail-card h4 i { margin-right: 6px; }
.trait-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); gap: 8px; }
.trait-item { background: #0b141e; padding: 10px 14px; border-radius: 10px; display: flex; justify-content:\
    space-between; align-items: center; }
.trait-name { font-size: 12px; color: #8ba5b5; }
.trait-value { font-size: 14px; font-weight: 600; }
.scenario-box { background: #10212f; border: 1px solid #1a3448; border-radius: 12px; padding: 16px; margin-top: 16px; }
.scenario-box p { font-size: 13px; color: #b0c4d4; line-height: 1.6; margin-top: 8px; }
.confidence-badge { font-size: 11px; padding: 2px 10px; border-radius: 10px; color: white; font-weight: 600;\
    margin-left: 8px; }
.rules-box { margin-top: 16px; }
.rule-item { background: #0b141e; padding: 10px 14px; border-radius: 8px; margin-bottom: 6px; border-left: 3px\
    solid #2a9d8f; font-size: 12px; color: #b0c4d4; font-family: (
    'Consolas'
), monospace; }
.rule-item code { font-size: 12px; color: #b0c4d4; font-family: 'Consolas', monospace; }
.noise-section { background: #142433; border-radius: 16px; padding: 24px; border: 1px solid #1a3448;\
    margin-bottom: 24px; }
.noise-section h2 { font-size: 18px; margin-bottom: 8px; color: #f4a261; }
.noise-section h2 i { margin-right: 6px; }
.noise-section p { font-size: 13px; color: #8ba5b5; line-height: 1.6; }
.footer { text-align: center; margin-top: 40px; padding-top: 24px; border-top: 1px solid #1a3448; }
.footer .date { font-size: 12px; color: #8ba5b5; margin-bottom: 12px; }
.footer .tech-tags { display: flex; justify-content: center; gap: 8px; flex-wrap: wrap; }
.footer .tech-tag { background: #142433; padding: 4px 12px; border-radius: 12px; font-size: 11px; color:\
    #2a9d8f; border: 1px solid #1a3448; }
@media (max-width: 768px) {
    .stat-row { grid-template-columns: repeat(2, 1fr); }
    .cluster-bar-label { width: 120px; font-size: 12px; }
    .trait-grid { grid-template-columns: 1fr; }
    .mode-detail-header { flex-wrap: wrap; }
}
"""

CLUSTER_COLORS = [
    ("#2a9d8f", "资金分散型"),
    ("#118ab2", "快进快出型"),
    ("#ef476f", "入出比偏低型"),
    ("#f4a261", "深夜活跃型"),
    ("#9b5de5", "测试交易型"),
    ("#ff6b6b", "大额异常型"),
    ("#00b4d8", "对手集中型"),
    ("#e9c46a", "批量操作型"),
    ("#a3b18a", "睡眠激活型"),
    ("#7b2cbf", "关联团伙型"),
]


@dataclass
class DashboardConfig:
    """看板生成参数配置"""

    cluster_result_csv: str = ""
    cluster_signatures_json: str = ""
    output_path: str = "fraud_pattern_dashboard.html"
    title: str = "涉案模式挖掘 · 看板"
    data_date_range: str = ""
    feature_dim: int = 0
    algo_note: str = ""
    n_records: int = 0
    n_txns: int = 0
    total_inflow: float = 0.0
    total_outflow: float = 0.0


def generate_dashboard(config: DashboardConfig):
    """
    根据聚类结果生成可视化看板 HTML。
    """

    # ---- 读取聚类结果 ----
    accounts = []
    with open(config.cluster_result_csv, encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            accounts.append(row)

    n_accounts = len(accounts)

    # ---- 按簇分组 ----
    groups = {}
    for row in accounts:
        cid = row.get("cluster", "-1")
        groups.setdefault(cid, []).append(row)

    # ---- 读取特征签名 ----
    signatures = {}
    if os.path.exists(config.cluster_signatures_json):
        with open(config.cluster_signatures_json, encoding="utf-8") as f:
            signatures = json.load(f)

    # ---- 提取噪声 ----
    noise_group = groups.pop("-1", [])
    n_noise = len(noise_group)

    sorted_clusters = sorted(groups.items(), key=lambda x: -len(x[1]))
    n_clusters = len(sorted_clusters)
    netflow = config.total_inflow - config.total_outflow

    # ---- 对每个簇注入业务语义 ----
    for i, (cid, accts) in enumerate(sorted_clusters):
        sig = signatures.get(cid, {})
        top_feats = sig.get("top_features", [])
        size = len(accts)

        pname, desc, scenario, rules = _infer_pattern_name(int(cid), top_feats, size, n_accounts)

        sig["pattern_name"] = pname
        sig["description"] = desc
        sig["scenario"] = scenario
        sig["confidence"] = "高" if "高" in str(scenario) else "中"
        sig["rules"] = rules
        signatures[cid] = sig

    # ---- 构造 HTML ----
    html = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{config.title}</title>
<link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/font-awesome/6.5.0/css/all.min.css">
<style>{DASHBOARD_CSS}</style>
</head>
<body>
<div class="container">
"""

    # === HEADER ===
    html += f"""  <div class="header">
    <h1><i class="fas fa-shield-halved"></i> {config.title}</h1>
    <div class=(
        "subtitle"
    )>{config.data_date_range} | 涉案账户数: {n_accounts} | 行为记录数: {config.n_records:,}{
        (" | 特征维度: " + str(config.feature_dim) if config.feature_dim else "")
    }</div>
    <div class="mode-list">
"""
    for i, (cid, accts) in enumerate(sorted_clusters):
        color = CLUSTER_COLORS[i % len(CLUSTER_COLORS)][0]
        name = signatures.get(cid, {}).get("pattern_name", f"模式 {cid}")
        html += f'      <div class="mode-item"><span class="mode-dot" style="background:{color}"></span> {name}</div>\n'
    html += "    </div>\n"

    # Badges
    html += f"""    <div class="badges">
      <div class="badge">入金总额: <strong>¥{config.total_inflow:,.0f}</strong></div>
      <div class="badge">净流入: <strong>¥{netflow:,.0f}</strong></div>
      <div class="badge warn">涉案模式数: <strong>{n_clusters}</strong></div>
    </div>
  </div>
"""

    # === STAT ROW ===
    html += f"""  <div class="stat-row">
    <div class="stat-card red">
      <div class="label"><i class="fas fa-user-xmark"></i> 涉案账户数</div>
      <div class="value">{n_accounts}</div>
      <div class="sub">全部为黑样本标记账户</div>
    </div>
    <div class="stat-card blue">
      <div class="label"><i class="fas fa-list-check"></i> 行为记录数</div>
      <div class="value">{config.n_records:,}</div>
      <div class="sub">其中交易 {config.n_txns:,} 笔</div>
    </div>
    <div class="stat-card green">
      <div class="label"><i class="fas fa-money-bill-transfer"></i> 入金总额</div>
      <div class="value">¥{config.total_inflow:,.0f}</div>
      <div class="sub">净流入 ¥{netflow:,.0f}</div>
    </div>
    <div class="stat-card orange">
      <div class="label"><i class="fas fa-diagram-project"></i> 涉案模式数</div>
      <div class="value">{n_clusters}</div>
      <div class="sub">{config.algo_note or "聚类算法: UMAP + HDBSCAN"}</div>
    </div>
  </div>
"""

    # === CLUSTER OVERVIEW ===
    html += """  <div class="cluster-overview">
    <h2><i class="fas fa-layer-group"></i> 聚类结果概览</h2>
"""
    if config.algo_note:
        html += f'    <div class="algo-note">{config.algo_note}</div>\n'

    for i, (cid, accts) in enumerate(sorted_clusters):
        color = CLUSTER_COLORS[i % len(CLUSTER_COLORS)][0]
        name = signatures.get(cid, {}).get("pattern_name", f"模式 {cid}")
        pct = len(accts) / max(n_accounts, 1) * 100
        width = max(pct, 5)
        html += (
            f'    <div class="cluster-bar-item">'
            f'<div class="cluster-bar-label">{name}</div>'
            f'<div class="cluster-bar-track">'
            f'<div class="cluster-bar-fill" style="width:{width:.0f}%;background:{color}">'
            f"{len(accts)} 户</div></div>"
            f'<div class="cluster-bar-pct">{pct:.1f}%</div></div>\n'
        )
    html += "  </div>\n"

    # === NOISE SECTION ===
    if n_noise > 0:
        noise_pct = n_noise / max(n_accounts, 1) * 100
        html += f"""  <div class="noise-section">
    <h2><i class="fas fa-circle-exclamation"></i> 噪声点分析</h2>
    <p>共发现 <strong style=(
        "color:#f4a261">{n_noise}</strong> 个噪声点（占比 {noise_pct:.1f}%）。噪声点不代表"好账户"
    )，而是行为模式独特、尚未形成群体的账户。这些账户可能代表：新型作案手法的早期样本、孤立作案个体、或需要持续观察的新模式候选。</p>
  </div>
"""

    # === MODE DETAIL CARDS ===
    for i, (cid, accts) in enumerate(sorted_clusters):
        color = CLUSTER_COLORS[i % len(CLUSTER_COLORS)][0]
        sig = signatures.get(cid, {})
        name = sig.get("pattern_name", f"模式 {cid}")
        desc = sig.get("description", "该模式呈现独特的行为特征组合，需进一步分析。")
        scenario = sig.get("scenario", "")
        confidence = sig.get("confidence", "中")
        confidence_color = {"高": "#ef476f", "中": "#f4a261", "低": "#8ba5b5"}.get(confidence, "#f4a261")
        rules = sig.get("rules", [])
        top_feats = sig.get("top_features", [])

        acct_pct = len(accts) / max(n_accounts, 1) * 100
        html += (
            f'  <div class="mode-detail-card">'
            f'<div class="mode-detail-header" style="border-left:4px solid {color}">'
            f'<span class="mode-dot" style="background:{color}"></span>'
            f"<h3>{name}</h3>"
            f'<span class="badge">{len(accts)} 户 · {acct_pct:.1f}%</span>'
            f'</div><div class="mode-desc">{desc}</div>\n'
        )

        # 关键特征（中文名）
        if top_feats:
            html += '    <h4><i class="fas fa-chart-bar"></i> 关键特征</h4>\n    <div class="trait-grid">\n'
            for feat in top_feats[:8]:
                fname_cn = get_feature_cn(feat.get("name", ""))
                effect = feat.get("effect_size", 0)
                is_up = effect > 0
                direction = "↑" if is_up else "↓"
                color_fn = "#ef476f" if is_up else "#52b9d0"
                pct = abs(effect) * 100
                html += (
                    f'      <div class="trait-item">'
                    f'<div class="trait-name">{fname_cn}</div>'
                    f'<div class="trait-value" style="color:{color_fn}">'
                    f"{pct:.0f}%{direction}</div></div>\n"
                )
            html += "    </div>\n"

        # 涉案场景推测
        if scenario:
            scenario_html = (
                f'    <div class="scenario-box">'
                f'<h4><i class="fas fa-shield-halved"></i> 涉案场景推测 '
                f'<span class="confidence-badge" style="background:{confidence_color}">'
                f"{confidence}置信</span></h4>"
                f"<p>{scenario}</p></div>\n"
            )
            html += scenario_html

        # 风控规则建议
        if rules:
            html += '    <div class="rules-box"><h4><i class="fas fa-gavel"></i> 风控规则建议</h4>\n'
            for rule in rules:
                html += f'      <div class="rule-item"><code>{rule}</code></div>\n'
            html += "    </div>\n"

        html += "  </div>\n"

    # === FOOTER ===
    now = datetime.now(timezone.utc).astimezone().strftime("%Y年%m月%d日 %H:%M")
    tech_tags = [
        f'<i class="fas fa-gears"></i> 特征工程 {config.feature_dim}维' if config.feature_dim else "",
        '<i class="fas fa-compress"></i> UMAP 降维',
        f'<i class="fas fa-object-group"></i> HDBSCAN 聚类 K={n_clusters}',
        '<i class="fas fa-brain"></i> LLM 语义总结',
    ]
    tech_tags = [t for t in tech_tags if t]
    tech_tags_html = "\n      ".join(f'<span class="tech-tag">{tag}</span>' for tag in tech_tags)

    html += f"""  <div class="footer">
    <div class="date">生成日期: {now}</div>
    <div class="tech-tags">
      {tech_tags_html}
    </div>
  </div>
</div>
</body>
</html>"""

    # ---- 写入 ----
    os.makedirs(os.path.dirname(config.output_path) or ".", exist_ok=True)
    with open(config.output_path, "w", encoding="utf-8") as f:
        f.write(html)

    logger.info(f"[看板] 已生成: {config.output_path}")
    return config.output_path
