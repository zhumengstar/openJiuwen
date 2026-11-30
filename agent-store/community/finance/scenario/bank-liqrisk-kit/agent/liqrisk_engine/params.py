"""
监管参数配置加载模块 (Regulatory Parameters)
==========================================

将监管折算系数从外部 YAML 配置（``config.yaml``）加载为结构化对象，
**不与代码硬编码**，便于监管规则更新；记录参数版本，保证计算可复现、可审计。

提供两个入口：
    - load_params(path=None): 加载 YAML → ParamSet
    - bucket_of(days, params): 剩余到期天数 → 时间桶名称

⚠️ 重要声明：配置中的系数为教学示意值，非监管正式阈值；
正式计量请以国家金融监督管理总局正式文件为准。
"""

import os
from dataclasses import dataclass

import yaml

# 引擎默认配置文件（与本模块同目录）
DEFAULT_CONFIG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "config.yaml")

# 引擎版本（记录于计算结果，便于审计复现）
ENGINE_VERSION = "0.1.0"


@dataclass
class BucketDef:
    """时间桶定义"""

    name: str
    """桶名称（隔夜 / 1d-7d / ... / >1Y）"""
    max_days: int | None
    """桶上限天数（None=无上限）"""


@dataclass
class StressParams:
    """单组压力情景参数"""

    retail_outflow_rate: float = 0.0
    """零售存款额外流失率"""
    corporate_outflow_rate: float = 0.0
    """对公存款额外流失率"""
    wholesale_cutoff_rate: float = 0.0
    """批发融资（同业负债）断裂比例"""
    drawdown_rate: float = 0.0
    """表外承诺额外支取率"""
    hqla_discount: float = 0.0
    """HQLA 市场折价率"""
    inflow_reduction: float = 0.0
    """现金流入减少比例"""


@dataclass
class ParamSet:
    """监管折算系数参数集（对应 config.yaml）"""

    param_version: str
    """参数版本（审计复现用）"""
    regulation_ref: str
    """监管依据说明"""
    buckets: list[BucketDef]
    """时间桶定义（按上限升序，最后一桶无上限）"""
    hqla_haircut: dict[str, float]
    """HQLA 扣减系数 {level1/level2a/level2b: haircut}"""
    level2_cap: float
    """二级资产合计上限"""
    level2b_cap: float
    """2B 资产上限"""
    exclude_pledged: bool
    """是否剔除已抵质押资产"""
    lcr: dict
    """LCR 参数（inflow_cap / outflow_rates / inflow_rates / off_balance_outflow_rates）"""
    behavior: dict
    """不定到期行为模型参数（沉淀率 / 周转率 / 支取率）"""
    nsfr: dict
    """NSFR 参数（asf_rates / rsf_rates）"""
    liquidity_ratio: dict
    """流动性比例参数"""
    hqla_adequacy: dict
    """优质流动性资产充足率参数"""
    liquidity_match_ratio: dict
    """流动性匹配率参数"""
    thresholds: dict[str, float]
    """监管阈值汇总 {lcr, nsfr, liquidity_ratio, liquidity_match_ratio, hqla_adequacy}"""
    stress_scenarios: dict[str, dict[str, StressParams]]
    """压力情景参数 {轻/中/重: {机构特有/市场系统性/混合: StressParams}}"""

    @property
    def bucket_names(self) -> list[str]:
        """时间桶名称列表。"""
        return [b.name for b in self.buckets]


def load_params(path: str = None) -> ParamSet:
    """加载监管折算系数配置。

    参数:
        path: YAML 配置文件路径，缺省使用引擎内置 ``config.yaml``。

    返回:
        ParamSet: 结构化参数集。

    异常:
        ValueError: 关键配置缺失时抛出。
    """
    path = path or DEFAULT_CONFIG_PATH
    with open(path, encoding="utf-8") as f:
        raw = yaml.safe_load(f)

    meta = raw.get("meta") or {}
    if not meta.get("param_version"):
        raise ValueError("config.yaml 缺少 meta.param_version（参数版本，审计必需）")

    buckets_raw = raw.get("buckets") or []
    if not buckets_raw:
        raise ValueError("config.yaml 缺少 buckets（时间桶定义）")
    buckets = [BucketDef(name=b["name"], max_days=b.get("max_days")) for b in buckets_raw]

    stress_raw = raw.get("stress_scenarios") or {}
    stress = {
        severity: {stype: StressParams(**sparams) for stype, sparams in scenarios.items()}
        for severity, scenarios in stress_raw.items()
    }

    return ParamSet(
        param_version=str(meta["param_version"]),
        regulation_ref=str(meta.get("regulation_ref", "")),
        buckets=buckets,
        hqla_haircut=raw["hqla"]["haircut"],
        level2_cap=float(raw["hqla"]["level2_cap"]),
        level2b_cap=float(raw["hqla"]["level2b_cap"]),
        exclude_pledged=bool(raw["hqla"].get("exclude_pledged", True)),
        lcr=raw["lcr"],
        behavior=raw["behavior"],
        nsfr=raw["nsfr"],
        liquidity_ratio=raw["liquidity_ratio"],
        hqla_adequacy=raw["hqla_adequacy"],
        liquidity_match_ratio=raw["liquidity_match_ratio"],
        thresholds=raw["thresholds"],
        stress_scenarios=stress,
    )


def bucket_of(remaining_days: int, params: ParamSet, no_maturity_bucket: str = None) -> str:
    """剩余到期天数 → 时间桶名称。

    参数:
        remaining_days: 剩余到期天数；-1 表示无确定到期。
        params: 参数集（提供桶定义）。
        no_maturity_bucket: 无确定到期业务默认落入的桶（缺省为最后一个桶）。

    返回:
        桶名称。
    """
    if remaining_days < 0:
        return no_maturity_bucket or params.buckets[-1].name
    for b in params.buckets:
        if b.max_days is None or remaining_days <= b.max_days:
            return b.name
    return params.buckets[-1].name


def bucket_upper_days(bucket_name: str, params: ParamSet) -> int | None:
    """桶上限天数（无上限桶返回 None），用于生存周期测算。"""
    for b in params.buckets:
        if b.name == bucket_name:
            return b.max_days
    return None
