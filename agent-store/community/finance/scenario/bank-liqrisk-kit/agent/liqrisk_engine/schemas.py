"""
流动性风险数据契约模块 (Pydantic Data Schemas)
=============================================

定义流动性风险计量的核心数据结构，使用 pydantic 对输入数据做**运行时校验**，
确保「资产台账 / 负债台账 / 表外业务 / 市场数据」在进入计量引擎前满足约束。

【设计说明】
  - pydantic BaseModel 负责「输入契约」：字段类型、取值范围、枚举合法性；
  - 计算结果类（现金流缺口 / LCR / NSFR / 压力测试等）使用 dataclass 承载；
  - 本模块只声明「数据长什么样」，不包含任何计量逻辑。

⚠️ 重要声明：本项目全部数据由代码随机合成，仅用于学习、研究、演示，
不可直接用于银行生产合规与监管报送，代码库不含任何真实金融机构敏感数据。
"""

from enum import Enum

from pydantic import BaseModel, Field, field_validator


class AssetType(str, Enum):
    """资产产品类型"""

    CASH = "现金"
    CENTRAL_BANK_DEPOSIT = "央行存款"
    BOND = "债券投资"
    LOAN = "贷款"
    INTERBANK = "同业资产"


class HqlaLevel(str, Enum):
    """优质流动性资产（HQLA）分级"""

    NONE = "非HQLA"
    LEVEL1 = "一级"
    LEVEL2A = "2A"
    LEVEL2B = "2B"


class LiabilityType(str, Enum):
    """负债产品类型"""

    RETAIL_DEPOSIT = "零售存款"
    CORPORATE_DEPOSIT = "对公存款"
    INTERBANK = "同业负债"
    ISSUED_BOND = "发行债券"
    EQUITY = "权益"


class OffBalanceType(str, Enum):
    """表外业务类型"""

    LOAN_COMMITMENT = "不可撤销贷款承诺"
    GUARANTEE = "担保"
    UNUSED_CREDIT = "未使用授信额度"


class CounterpartyType(str, Enum):
    """交易对手类型（用于存款稳定分类与流入折算）"""

    RETAIL = "零售"
    CORPORATE = "对公"
    FINANCIAL = "金融机构"
    CENTRAL_BANK = "央行"
    INTERNAL = "内部"


CURRENCIES = ("CNY", "USD", "EUR", "HKD")


class AssetRecord(BaseModel):
    """资产台账单笔记录"""

    asset_id: str = Field(..., description="资产唯一标识")
    product_type: AssetType = Field(..., description="产品类型")
    book_amount: float = Field(..., gt=0, description="账面金额（原币，元）")
    maturity_date: str = Field(default="", description="到期日 YYYY-MM-DD（无到期日为空）")
    remaining_days: int = Field(default=-1, ge=-1, description="剩余到期天数（-1=无确定到期）")
    is_pledged: bool = Field(default=False, description="是否已抵质押")
    hqla_level: HqlaLevel = Field(default=HqlaLevel.NONE, description="HQLA 分级")
    currency: str = Field(default="CNY", description="币种")
    counterparty: CounterpartyType = Field(default=CounterpartyType.CORPORATE, description="交易对手类型")

    @field_validator("currency")
    @classmethod
    def _check_currency(cls, v: str) -> str:
        if v not in CURRENCIES:
            raise ValueError(f"币种必须为 {CURRENCIES}，当前为 {v}")
        return v


class LiabilityRecord(BaseModel):
    """负债台账单笔记录"""

    liab_id: str = Field(..., description="负债唯一标识")
    product_type: LiabilityType = Field(..., description="产品类型")
    balance: float = Field(..., gt=0, description="余额（原币，元）")
    maturity_date: str = Field(default="", description="到期日 YYYY-MM-DD（活期/权益为空）")
    remaining_days: int = Field(default=-1, ge=-1, description="剩余到期天数（-1=无确定到期）")
    is_stable: bool = Field(default=False, description="是否稳定存款（零售）/运营性存款（对公）")
    currency: str = Field(default="CNY", description="币种")
    counterparty: CounterpartyType = Field(default=CounterpartyType.RETAIL, description="交易对手类型")

    @field_validator("currency")
    @classmethod
    def _check_currency(cls, v: str) -> str:
        if v not in CURRENCIES:
            raise ValueError(f"币种必须为 {CURRENCIES}，当前为 {v}")
        return v


class OffBalanceRecord(BaseModel):
    """表外业务单笔记录"""

    ob_id: str = Field(..., description="表外业务唯一标识")
    ob_type: OffBalanceType = Field(..., description="表外业务类型")
    amount: float = Field(..., gt=0, description="名义金额（原币，元）")
    maturity_date: str = Field(default="", description="到期日 YYYY-MM-DD（无到期日为空）")
    remaining_days: int = Field(default=-1, ge=-1, description="剩余到期天数（-1=无确定到期）")
    currency: str = Field(default="CNY", description="币种")
    counterparty: CounterpartyType = Field(default=CounterpartyType.CORPORATE, description="交易对手类型")

    @field_validator("currency")
    @classmethod
    def _check_currency(cls, v: str) -> str:
        if v not in CURRENCIES:
            raise ValueError(f"币种必须为 {CURRENCIES}，当前为 {v}")
        return v


class MarketDataRecord(BaseModel):
    """市场辅助数据记录（汇率 / 债券市场流动性折扣）"""

    item: str = Field(..., description="数据项名称")
    value: float = Field(..., ge=0, description="数值")
    description: str = Field(default="", description="说明")
