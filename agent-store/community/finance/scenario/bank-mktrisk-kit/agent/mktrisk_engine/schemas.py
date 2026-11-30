"""
市场风险数据契约模块 (Pydantic Data Schemas)
===========================================

定义市场风险计量的核心数据结构，使用 pydantic 对输入数据做**运行时校验**，
确保「交易账户头寸 / 银行账户头寸 / 风险因子数据」在进入计量引擎前满足约束。

【设计说明】
  - pydantic BaseModel 负责「输入契约」：字段类型、取值范围、枚举合法性；
  - 计算结果类（VaR / 资本 / 回测等）使用 dataclass 承载；
  - 本模块只声明「数据长什么样」，不包含任何计量逻辑。

⚠️ 重要声明：本项目全部数据由代码随机合成，仅用于学习、研究、演示，
不可直接用于银行生产合规与监管报送，代码库不含任何真实金融机构敏感数据。
"""

from enum import Enum

from pydantic import BaseModel, Field, field_validator


class AccountType(str, Enum):
    """账户类型（交易账户与银行账户严格隔离）"""

    TRADING = "交易"
    BANKING = "银行"


class RiskCategory(str, Enum):
    """风险类别"""

    INTEREST_RATE = "利率"
    FX = "汇率"
    EQUITY = "股票"
    COMMODITY = "商品"


class TradingProductType(str, Enum):
    """交易账户产品类型"""

    BOND = "债券"
    RATE_DERIVATIVE = "利率衍生品"
    FX_POSITION = "外汇敞口"
    EQUITY = "股票"
    COMMODITY = "商品"


class BankingProductType(str, Enum):
    """银行账户产品类型"""

    LOAN = "贷款"
    DEPOSIT = "存款"
    HTM_BOND = "持有至到期债券"
    FTP = "FTP台账"


class RateType(str, Enum):
    """利率类型"""

    FIXED = "固定"
    FLOATING = "浮动"


class Direction(int, Enum):
    """多空方向"""

    LONG = 1
    SHORT = -1


CURRENCIES = ("CNY", "USD", "EUR", "HKD")

# 利率因子标签（按剩余期限映射）
RATE_FACTOR_BY_DAYS = ((90, "RATE_3M"), (1095, "RATE_1Y"), (None, "RATE_5Y"))


class TradingPosition(BaseModel):
    """交易账户单笔头寸"""

    position_id: str = Field(..., description="头寸唯一标识")
    account_type: AccountType = Field(default=AccountType.TRADING, description="账户类型")
    product_type: TradingProductType = Field(..., description="产品类型")
    risk_category: RiskCategory = Field(..., description="风险类别")
    currency: str = Field(default="CNY", description="币种")
    notional: float = Field(..., gt=0, description="名义本金（原币，元）")
    market_value: float = Field(..., gt=0, description="市值（原币，元）")
    duration: float = Field(default=0.0, ge=0, description="久期（年）")
    convexity: float = Field(default=0.0, ge=0, description="凸性")
    maturity_date: str = Field(default="", description="到期日 YYYY-MM-DD")
    remaining_days: int = Field(default=-1, ge=-1, description="剩余到期天数（-1=无到期）")
    factor: str = Field(..., description="风险因子标签（映射配置）")
    direction: int = Field(..., description="多空方向（1=多头，-1=空头）")
    delta: float = Field(default=1.0, ge=0, description="风险因子敏感度（衍生品 delta 映射）")

    @field_validator("currency")
    @classmethod
    def _check_currency(cls, v: str) -> str:
        if v not in CURRENCIES:
            raise ValueError(f"币种必须为 {CURRENCIES}，当前为 {v}")
        return v

    @field_validator("direction")
    @classmethod
    def _check_direction(cls, v: int) -> int:
        if v not in (1, -1):
            raise ValueError("direction 必须为 1（多头）或 -1（空头）")
        return v


class BankingPosition(BaseModel):
    """银行账户单笔头寸（IRRBB 计量输入）"""

    position_id: str = Field(..., description="头寸唯一标识")
    account_type: AccountType = Field(default=AccountType.BANKING, description="账户类型")
    product_type: BankingProductType = Field(..., description="产品类型")
    balance: float = Field(..., gt=0, description="余额（原币，元）")
    rate_type: RateType = Field(..., description="固定/浮动利率")
    repricing_days: int = Field(..., ge=0, description="距下次重定价天数")
    currency: str = Field(default="CNY", description="币种")
    direction: int = Field(..., description="方向（1=资产收息，-1=负债付息）")
    rate: float = Field(default=0.0, ge=0, description="执行利率（年化）")

    @field_validator("currency")
    @classmethod
    def _check_currency(cls, v: str) -> str:
        if v not in CURRENCIES:
            raise ValueError(f"币种必须为 {CURRENCIES}，当前为 {v}")
        return v

    @field_validator("direction")
    @classmethod
    def _check_direction(cls, v: int) -> int:
        if v not in (1, -1):
            raise ValueError("direction 必须为 1（资产）或 -1（负债）")
        return v


class MarketDataRecord(BaseModel):
    """市场辅助数据记录（汇率等）"""

    item: str = Field(..., description="数据项名称")
    value: float = Field(..., ge=0, description="数值")
    description: str = Field(default="", description="说明")
