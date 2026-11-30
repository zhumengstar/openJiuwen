"""
债务违约模拟数据集生成器 (Debt Risk Simulator)
基于因果机制生成债务工具特征数据，并模拟违约标签。
确保生成的数据具有可预测性，模型训练后 AUC 具备区分度。
"""

import logging
from dataclasses import dataclass, field

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class DebtSimulatorConfig:
    """债务违约模拟器配置参数

    每个字段控制对应债务特征的分布参数，用于生成符合金融业务逻辑的合成数据集。
    特征分为四类：债务规模、信用风险（LGD/EAD）、结构特征（期限/担保/优先级）、
    偿债能力（利息覆盖率/债务服务覆盖率）。
    """

    n_samples: int = 5000
    """样本数量：生成的债务工具总数"""
    risk_ratio: float = 0.15
    """违约样本比例：目标违约率，默认 15%（银行对公贷款违约率的典型范围）"""
    seed: int = 42
    """随机种子：保证实验结果可复现"""

    # ── 债务规模特征 ──
    # 债务本金额度（万元），模拟不同规模的债务工具
    # 使用对数正态分布，反映现实中债务规模右偏的分布特征
    debt_amount_mean: float = 1000.0
    debt_amount_std: float = 500.0

    # ── 信用风险参数 ──
    # LGD (Loss Given Default)：违约损失率，债务人违约后无法回收的债权比例
    # 典型范围 0.3-0.6，受担保品类型、优先级和回收市场环境影响
    # 例如：lgd=0.45 表示违约后预计损失 45% 的本金
    lgd_mean: float = 0.45
    lgd_std: float = 0.2

    # EAD (Exposure at Default)：违约敞口比率，违约时已使用的信用额度占总授信的比例
    # 典型范围 0.5-0.9，受信用额度的使用模式和还款行为影响
    # 例如：ead=0.7 表示违约时已提取 70% 的授信额度
    ead_mean: float = 0.7
    ead_std: float = 0.25

    # ── 期限与结构特征 ──
    # 债务期限（年）：到期时间，期限越长不确定性越大、风险越高
    maturity_mean: float = 5.0
    maturity_std: float = 3.0

    # 担保覆盖率：担保品价值 / 债务本金
    # 例如 coverage=1.0 表示有足额担保，coverage=0.5 表示担保仅覆盖一半债务
    # 高担保覆盖率意味着违约后回收率高，LGD 低
    collateral_coverage_mean: float = 0.6
    collateral_coverage_std: float = 0.3

    # 优先级分布概率 —— 决定清偿顺序，直接影响违约回收率
    # 0=senior secured (优先有担保): 破产清算时最先获得偿还，风险最低
    # 1=senior unsecured (优先无担保): 次于有担保债权人，风险中等
    # 2=subordinated (次级): 最后获得偿还，风险最高
    seniority_probs: tuple[float, float, float] = (0.45, 0.35, 0.20)

    # ── 外部环境与评级 ──
    # 行业风险指数 (0-1)：发行人所处行业面临的系统性风险
    # 例如：能源行业 0.6（偏高），必需消费品 0.3（偏低）
    industry_risk_mean: float = 0.5
    industry_risk_std: float = 0.2

    # 发行人评级 (1-20)：1 为最优（AAA），20 为最差（D/违约级）
    # 评级越低（数值越大），违约概率越高
    issuer_rating_mean: float = 10.0
    issuer_rating_std: float = 4.0

    # ── 合约保护与偿债能力 ──
    # 合约条款强度 (0-1)：保护债权人的限制性条款质量
    # 例如：covenant_strength=0.8 表示有较强的财务约束、资产处置限制
    # 条款越强，发行人行为越受限，违约概率越低
    covenant_strength_mean: float = 0.5
    covenant_strength_std: float = 0.25

    # 利息覆盖率 (Interest Coverage Ratio = EBIT / 利息费用)
    # 衡量企业用经营利润支付利息的能力，>3 较安全，<1.5 存在债务压力
    interest_coverage_mean: float = 3.0
    interest_coverage_std: float = 2.0

    # 债务服务覆盖率 (Debt Service Coverage Ratio = 可支配现金流 / 本息合计)
    # 衡量企业按期还本付息的能力，>1.2 较安全，<1.0 表示现金流不足以覆盖债务
    debt_service_coverage_mean: float = 1.5
    debt_service_coverage_std: float = 0.8


@dataclass
class DebtSimulationResult:
    """债务违约模拟数据生成结果"""

    data: pd.DataFrame
    feature_names: list
    target_name: str = "is_default"
    debt_ids: list = field(default_factory=list)
    risk_count: int = 0
    normal_count: int = 0
    risk_ratio_actual: float = 0.0
    config: DebtSimulatorConfig | None = None

    def summary(self) -> dict:
        """输出汇总统计"""
        return {
            "total_samples": len(self.data),
            "n_features": len(self.feature_names),
            "risk_count": self.risk_count,
            "normal_count": self.normal_count,
            "risk_ratio": round(self.risk_ratio_actual, 4),
            "feature_names": self.feature_names,
        }


def _safe_zscore(feature_array: np.ndarray) -> np.ndarray:
    """
    安全的 z-score 标准化（忽略 NaN），用于将不同量纲的特征统一到同一尺度。

    【算法说明】
    z-score 标准化公式：z = (x - μ) / σ
    其中 μ 为特征均值，σ 为标准差。
    标准化后，特征的均值为 0、标准差为 1，消除量纲差异对风险评分合成的影响。

    【为什么要标准化？】
    生成标签时，debt_amount（万元，数值大）和 lgd（0-1 概率，数值小）的原始值
    差异过大，如果不标准化，debt_amount 将主导风险评分，导致标签与实际
    金融风险逻辑不符。

    【缺失值处理策略】
    NaN 值在标准化时先参与统计，再统一置 0（即等于均值位置），
    避免偏差放大。这种处理对随机缺失数据是合理的。
    """
    nan_mask = np.isnan(feature_array)
    mean_value = np.nanmean(feature_array)
    std_value = np.nanstd(feature_array)
    if std_value == 0:
        std_value = 1.0  # 防御：如果所有值相同，避免除零
    result = (feature_array - mean_value) / std_value
    result[nan_mask] = 0  # 缺失值置为均值位置（z=0），不偏向任何方向
    return result


def _clip_beta_params(mean_value: float, std_value: float) -> tuple[float, float]:
    """
    根据均值和标准差估算 Beta 分布的 alpha、beta 参数（矩估计法）。

    【Beta 分布特性】
    Beta(α, β) 的定义域为 [0, 1]，天然适合模拟 LGD、EAD、担保覆盖率、行业风险等
    取值范围在 0-1 之间的金融比率指标。

    【矩估计推导】
    给定目标均值 μ 和方差 σ²，Beta 分布的参数满足：
        μ     = α / (α + β)
        σ²    = (α × β) / [(α + β)² × (α + β + 1)]

    反解得到：
        common_factor = μ × (1 - μ) / σ² - 1
        α  = μ × common_factor
        β  = (1 - μ) × common_factor

    【边界保护】
    - 均值钳制到 [0.01, 0.99]，避免退化为 0/1 确定性分布
    - 方差上限为 μ(1-μ)，超过则压缩到 95% 避免参数为负
    - 最终 α、β 不低于 0.1，防止分布过于尖锐
    """
    if mean_value <= 0:
        mean_value = 0.01
    if mean_value >= 1:
        mean_value = 0.99
    variance = std_value**2
    # Beta 分布的方差理论上限为 μ(1-μ)，超出此范围的方差无法实现
    max_variance = mean_value * (1 - mean_value)
    if variance >= max_variance:
        variance = max_variance * 0.95  # 留 5% 余量确保数值稳定
    # 矩估计核心公式
    common_factor = ((mean_value * (1 - mean_value)) / variance) - 1
    if common_factor <= 0:
        common_factor = 0.1
    alpha = mean_value * common_factor
    beta = (1 - mean_value) * common_factor
    return max(alpha, 0.1), max(beta, 0.1)


def generate_debt_data(
    config: DebtSimulatorConfig | None = None,
) -> DebtSimulationResult:
    """
    生成模拟债务违约数据集。

    核心逻辑：
    1. 先生成所有债务特征的独立分布
    2. 通过因果函数将差指标映射为高违约概率
    3. 按概率抽样生成 is_default=1（违约）标签
    4. 保证数据具备可预测性（模型 AUC > 0.7 预期）

    参数:
        config: 模拟器配置，None 则使用默认参数

    返回:
        DebtSimulationResult: 包含完整数据和元信息
    """
    if config is None:
        config = DebtSimulatorConfig()

    if config.seed is not None:
        np.random.seed(config.seed)

    sample_count = config.n_samples
    cfg = config

    # ==================== Step 1: 独立生成各特征的边际分布 ====================
    # 每个特征根据其金融属性选择最合适的概率分布：
    #   - 对数正态分布：右偏非负（债务金额、期限、覆盖率 → 无上限但有下限）
    #   - Beta 分布：有界 [0,1]（LGD、EAD、担保覆盖率 → 天然的比率）
    #   - 正态分布（截断到 [0,1]）：有界中段（行业风险、条款强度）
    #   - 分类分布：离散类别（优先级、评级）

    # --- 债务规模：对数正态分布，模拟右偏特征（少数大额债务 + 大量小额债务）---
    debt_amount = np.random.lognormal(
        mean=np.log(cfg.debt_amount_mean),
        # σ = std/mean 作为变异系数近似，通过 μ = log(mean) 完成参数转换
        sigma=cfg.debt_amount_std / cfg.debt_amount_mean,
        size=sample_count,
    )
    debt_amount = np.clip(debt_amount, 1.0, 10000.0)

    # --- LGD（Loss Given Default, 0-1）使用 Beta 分布 ---
    # Beta 分布天然有界 [0,1]，是建模比率/概率的首选分布族
    lgd_alpha, lgd_beta = _clip_beta_params(cfg.lgd_mean, cfg.lgd_std)
    lgd = np.random.beta(lgd_alpha, lgd_beta, sample_count)
    lgd = np.clip(lgd, 0.01, 0.99)

    # --- EAD（Exposure at Default ratio, 0-1）使用 Beta 分布 ---
    ead_alpha, ead_beta = _clip_beta_params(cfg.ead_mean, cfg.ead_std)
    ead = np.random.beta(ead_alpha, ead_beta, sample_count)
    ead = np.clip(ead, 0.01, 0.99)

    # --- 期限（年）：对数正态分布，右偏 ---
    # 大多数债务 2-5 年，少数长期（10-30年）基础设施/项目融资
    maturity = np.random.lognormal(
        mean=np.log(cfg.maturity_mean),
        sigma=cfg.maturity_std / cfg.maturity_mean,
        size=sample_count,
    )
    maturity = np.clip(maturity, 0.5, 30.0)

    # --- 担保覆盖率 (0-1) 使用 Beta 分布 ---
    # coverage > 1.0 表示超额担保，< 0.5 表示担保不足
    coll_alpha, coll_beta = _clip_beta_params(cfg.collateral_coverage_mean, cfg.collateral_coverage_std)
    collateral_coverage = np.random.beta(coll_alpha, coll_beta, sample_count)
    collateral_coverage = np.clip(collateral_coverage, 0.0, 1.0)

    # --- 优先级（分类变量：0=senior secured / 1=senior unsecured / 2=subordinated）---
    # 按预设概率分布抽样，模拟市场上不同优先级债务工具的自然结构
    seniority_level = np.random.choice(
        [0, 1, 2],
        size=sample_count,
        p=cfg.seniority_probs,
    )

    # --- 行业风险 (0-1)：正态分布截断到 [0,1] ---
    industry_risk = np.random.normal(cfg.industry_risk_mean, cfg.industry_risk_std, sample_count)
    industry_risk = np.clip(industry_risk, 0.0, 1.0)

    # --- 发行人评级 (1-20)：正态分布生成连续值，离散化到 1-20 ---
    # 1 为最优（AAA 级），20 为最差
    issuer_rating = np.random.normal(cfg.issuer_rating_mean, cfg.issuer_rating_std, sample_count)
    issuer_rating = np.clip(issuer_rating, 1.0, 20.0)

    # --- 合约条款强度 (0-1) 使用 Beta 分布 ---
    coven_alpha, coven_beta = _clip_beta_params(cfg.covenant_strength_mean, cfg.covenant_strength_std)
    covenant_strength = np.random.beta(coven_alpha, coven_beta, sample_count)
    covenant_strength = np.clip(covenant_strength, 0.0, 1.0)

    # --- 利息覆盖率：对数正态分布，右偏 ---
    # 少数企业利息覆盖率极高（充裕的现金流），大量集中在 1-5 倍
    interest_coverage = np.random.lognormal(
        mean=np.log(cfg.interest_coverage_mean),
        sigma=cfg.interest_coverage_std / cfg.interest_coverage_mean,
        size=sample_count,
    )
    interest_coverage = np.clip(interest_coverage, 0.01, 20.0)

    # --- 债务服务覆盖率：对数正态分布，右偏 ---
    # 反映企业"可用于还本付息的现金 / 应还本付息的金额"
    debt_service_coverage = np.random.lognormal(
        mean=np.log(cfg.debt_service_coverage_mean),
        sigma=cfg.debt_service_coverage_std / cfg.debt_service_coverage_mean,
        size=sample_count,
    )
    debt_service_coverage = np.clip(debt_service_coverage, 0.01, 10.0)

    # ── 模拟真实数据的随机缺失（Missing Completely At Random = MCAR）──
    # 每个特征独立地以 1% 概率缺失，模拟数据采集中的信息丢失
    # 这为后续的缺失值处理流程（中位数填充/剔除）提供了测试场景
    for feat_array in [
        debt_amount,
        lgd,
        ead,
        maturity,
        collateral_coverage,
        industry_risk,
        issuer_rating,
        covenant_strength,
        interest_coverage,
        debt_service_coverage,
    ]:
        missing_mask = np.random.random(sample_count) < 0.01
        feat_array[missing_mask] = np.nan

    # ==================== Step 2: 因果机制生成标签 ====================
    # 标签生成的核心思路：
    #   1. 将各特征的标准化值按正/负向关系线性组合成"风险评分"
    #   2. 通过 Sigmoid 函数将评分映射为 [0,1] 违约概率
    #   3. 按概率随机抽样生成 0/1 标签
    # 这样生成的数据具有内在因果结构，模型可以学习到真实的区分模式

    # 风险得分（越高越倾向违约）：这是一个潜在的风险线性评分
    risk_score = np.zeros(sample_count)

    # ── 正向（危险）因子：特征值越大，违约风险越高 ──
    # 权重（系数）的绝对值反映该特征对违约风险的"因果重要性"
    # 这些权重参考了信用风险文献中的典型影响大小
    risk_score += _safe_zscore(debt_amount) * 1.2
    # 债务规模：大额债务违约后损失更大，企业偿付压力更高
    risk_score += _safe_zscore(lgd) * 1.4
    # 违约损失率（LGD）：损失率越高，违约后损失越严重（核心风险参数）
    risk_score += _safe_zscore(ead) * 1.3
    # 违约敞口率（EAD）：敞口越大，违约时的风险暴露越多
    risk_score += _safe_zscore(maturity) * 0.8
    # 期限：长期债务面临更多不确定性（利率变化、信用迁移），但权重相对较低
    risk_score += _safe_zscore(seniority_level.astype(float)) * 1.5
    # 优先级：次级（subordinated=2）比优先有担保（senior secured=0）风险高得多
    risk_score += _safe_zscore(industry_risk) * 1.6
    # 行业风险：高风险行业（如能源、房地产）整体违约概率更高
    risk_score += _safe_zscore(issuer_rating) * 1.8
    # 发行人评级：评级是信用风险最综合的指标，权重最大

    # ── 负向（保护）因子：特征值越大，违约风险越低（使用减号实现反转）──
    # 值越大的"好特征"会降低总风险评分
    risk_score -= _safe_zscore(collateral_coverage) * 1.4
    # 高担保覆盖率 → 更多抵押品 → 违约后回收率高 → 风险低
    risk_score -= _safe_zscore(covenant_strength) * 1.2
    # 强合约条款 → 更严格约束 → 企业违规违约成本高 → 风险低
    risk_score -= _safe_zscore(interest_coverage) * 1.5
    # 高利息覆盖率 → 盈利远高于利息支出 → 还息能力强 → 风险低
    risk_score -= _safe_zscore(debt_service_coverage) * 1.7
    # 高偿债覆盖率 → 现金流充足覆盖本息 → 违约概率低（最重要的保护因子）

    # ── Sigmoid 映射：将连续的线性评分转为 [0,1] 概率 ──
    # 先对评分做标准化（除以标准差），保证尺度合理
    risk_score_std = np.nanstd(risk_score)
    if risk_score_std == 0:
        risk_score_std = 1.0
    risk_score_normalized = risk_score / risk_score_std

    # 计算截距，使得平均预测概率接近目标违约率 risk_ratio
    # 推导：log(p/(1-p)) = score + intercept
    #   → intercept = log(target_ratio/(1-target_ratio)) - mean(score)
    target_log_odds = np.log(cfg.risk_ratio / (1 - cfg.risk_ratio))
    intercept = target_log_odds - np.nanmean(risk_score_normalized)

    # 线性预测子 = 标准化评分 + 截距 → 再经 Sigmoid 映射为 [0,1]
    linear_predictor = risk_score_normalized + intercept
    prob_default = 1.0 / (1.0 + np.exp(-linear_predictor))
    # 钳制概率到 [0.001, 0.999]，防止极端值导致 log(0) 等数值问题
    prob_default = np.clip(prob_default, 0.001, 0.999)

    # ── 概率抽样：以 prob_default 为 Bernoulli 参数生成 0/1 标签 ──
    # 这不是确定性映射，而是带随机性的：同一个 10% 概率，10 个样本中约 1 个违约
    # 这种做法模拟了真实世界中相同信用质量但实际结果可能有差异的情况
    random_draws = np.random.random(sample_count)
    target_labels = (random_draws < prob_default).astype(int)

    # ── 偏差校正：如果实际违约比例偏离目标超过 5 个百分点 ──
    # 直接按概率从高到低强制切分，确保训练数据违约率精确匹配预期
    # 这种调整不会破坏数据中的排序关系（违约概率高的仍然优先被标记为 1）
    actual_ratio = target_labels.mean()
    if abs(actual_ratio - cfg.risk_ratio) > 0.05:
        logger.info(
            "正样本比例 %.3f 偏离目标 %.3f，进行微调",
            actual_ratio,
            cfg.risk_ratio,
        )
        # 按违约概率降序排列，取前 n_risk 个样本标记为违约
        sorted_idx = np.argsort(prob_default)[::-1]
        n_risk = int(sample_count * cfg.risk_ratio)
        target_labels = np.zeros(sample_count, dtype=int)
        target_labels[sorted_idx[:n_risk]] = 1

    # ==================== Step 3: 组装最终 DataFrame 并添加元数据 ====================
    # 将所有特征数组 + 标签 + 债务ID + 观测日期组合为一张完整的特征/标签表

    feature_names = [
        "debt_amount",
        "lgd",
        "ead",
        "maturity",
        "collateral_coverage",
        "seniority_level",
        "industry_risk",
        "issuer_rating",
        "covenant_strength",
        "interest_coverage",
        "debt_service_coverage",
    ]

    debt_id_list = [f"DEBT_{idx:06d}" for idx in range(sample_count)]

    data = pd.DataFrame(
        {
            "debt_id": debt_id_list,
            "debt_amount": debt_amount,
            "lgd": lgd,
            "ead": ead,
            "maturity": maturity,
            "collateral_coverage": collateral_coverage,
            "seniority_level": seniority_level,
            "industry_risk": industry_risk,
            "issuer_rating": issuer_rating,
            "covenant_strength": covenant_strength,
            "interest_coverage": interest_coverage,
            "debt_service_coverage": debt_service_coverage,
            "is_default": target_labels,
        }
    )

    # 添加观测日期（模拟）
    data["observation_date"] = pd.date_range(start="2022-01-01", periods=sample_count, freq="D")
    data = data.sample(frac=1, random_state=config.seed).reset_index(drop=True)
    data["observation_date"] = pd.date_range(start="2022-01-01", periods=sample_count, freq="D")

    risk_count = int(target_labels.sum())
    normal_count = int(sample_count - target_labels.sum())

    result = DebtSimulationResult(
        data=data,
        feature_names=feature_names,
        target_name="is_default",
        debt_ids=debt_id_list,
        risk_count=risk_count,
        normal_count=normal_count,
        risk_ratio_actual=float(target_labels.mean()),
        config=config,
    )

    logger.info(
        "模拟债务违约数据生成完成: %d条样本, 违约债务 %d笔 (%.2f%%), 正常债务 %d笔, 特征数 %d",
        sample_count,
        risk_count,
        result.risk_ratio_actual * 100,
        normal_count,
        len(feature_names),
    )
    return result


def generate_custom_debt_data(
    n_samples: int = 5000,
    risk_ratio: float = 0.15,
    seed: int = 42,
    feature_config: dict | None = None,
) -> DebtSimulationResult:
    """
    自定义参数生成债务违约数据的便捷接口。

    相比 generate_debt_data 需要传入完整的 DebtSimulatorConfig 对象，
    本函数只需传入最关键的几个参数 + 可选的特征参数覆盖字典，
    即可快速生成不同配置下的模拟数据。

    【使用场景】
        - 敏感性分析：改变 risk_ratio 观察模型在不同违约率下的表现
        - 压力测试：提高 lgd_mean 和降低 interest_coverage_mean 模拟经济下行
        - A/B 测试：对比不同 random seed 下模型性能的稳定性

    参数:
        n_samples: 样本数量，默认 5000
        risk_ratio: 违约样本比例，默认 15%（典型银行对公贷款违约率）
        seed: 随机种子，控制实验可复现性
        feature_config: 自定义特征分布参数字典，可部分覆盖 DebtSimulatorConfig 中
            的默认值。例如：
                {"lgd_mean": 0.6, "interest_coverage_mean": 2.0}
            将提高违约损失率并降低利息覆盖率，模拟更高风险的债务组合。

    返回:
        DebtSimulationResult: 包含完整数据、特征列表和统计摘要
    """
    cfg = DebtSimulatorConfig(
        n_samples=n_samples,
        risk_ratio=risk_ratio,
        seed=seed,
    )
    if feature_config:
        for config_key, config_value in feature_config.items():
            if hasattr(cfg, config_key):
                setattr(cfg, config_key, config_value)

    return generate_debt_data(config=cfg)


def save_to_csv(result: DebtSimulationResult, filepath: str) -> None:
    """
    将模拟违约数据保存为 CSV 文件。

    参数:
        result: 模拟结果
        filepath: 输出文件路径
    """
    result.data.to_csv(filepath, index=False, encoding="utf-8-sig")
    logger.info("数据已保存至: %s", filepath)
