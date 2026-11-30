"""
市场风险参数配置加载模块 (Model & Regulatory Parameters)
=======================================================

将监管资本系数与模型参数从外部 YAML 配置（``config.yaml``）加载为结构化对象，
**禁止代码硬编码**；记录参数版本，保证计算结果可复现、可审计。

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
    """重定价时间桶定义"""

    name: str
    max_days: int | None


@dataclass
class ParamSet:
    """市场风险计量参数集（对应 config.yaml）"""

    param_version: str
    regulation_ref: str
    risk_factors: list[str]
    factor_simulation: dict
    var: dict
    capital: dict
    backtest: dict
    standard_method: dict
    limits: dict
    stress_scenarios: dict[str, dict]
    irrbb: dict
    repricing_buckets: list[BucketDef]

    @property
    def bucket_names(self) -> list[str]:
        """重定价桶名称列表。"""
        return [b.name for b in self.repricing_buckets]


def load_params(path: str = None) -> ParamSet:
    """加载市场风险计量参数。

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
    if not raw.get("risk_factors"):
        raise ValueError("config.yaml 缺少 risk_factors（风险因子定义）")

    irrbb = raw["irrbb"]
    buckets = [BucketDef(name=b["name"], max_days=b.get("max_days")) for b in irrbb["repricing_buckets"]]
    if len(buckets) != len(irrbb["eve_weights"]):
        raise ValueError("irrbb 重定价桶数量与 eve_weights 数量不一致")

    return ParamSet(
        param_version=str(meta["param_version"]),
        regulation_ref=str(meta.get("regulation_ref", "")),
        risk_factors=list(raw["risk_factors"]),
        factor_simulation=raw["factor_simulation"],
        var=raw["var"],
        capital=raw["capital"],
        backtest=raw["backtest"],
        standard_method=raw["standard_method"],
        limits=raw["limits"],
        stress_scenarios=raw["stress_scenarios"],
        irrbb=irrbb,
        repricing_buckets=buckets,
    )


def repricing_bucket_of(days: int, params: ParamSet) -> str:
    """重定价天数 → 时间桶名称。"""
    for b in params.repricing_buckets:
        if b.max_days is None or days <= b.max_days:
            return b.name
    return params.repricing_buckets[-1].name
