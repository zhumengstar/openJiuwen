"""
操作风险数据契约模块 (Pydantic Data Schemas)
===========================================

定义操作风险计量的核心数据结构，使用 pydantic 对输入数据做**运行时校验**，
确保「损失事件 / 自评估 / 指标 / 情景 / 损益表」在进入计量引擎前满足约束。

【设计说明】
  - pydantic BaseModel 负责「输入契约」：字段类型、取值范围、枚举合法性；
  - 计算结果类（LDC / RCSA / KRI / 资本等）使用 dataclass 承载（含 DataFrame 与聚合指标），
    与工程内其它模块风格一致；
  - 本模块只声明「数据长什么样」，不包含任何计量逻辑。

⚠️ 重要声明：本项目全部数据由代码随机合成，仅用于教学演示与方法论科普，
不可直接用于银行生产合规，代码库不含任何真实金融机构敏感数据。
"""

from enum import Enum
from typing import Literal

from pydantic import BaseModel, Field


class EventType(str, Enum):
    """操作风险损失事件类型（巴塞尔 7 类，与国内监管口径一致）"""

    INTERNAL_FRAUD = "内部欺诈"
    EXTERNAL_FRAUD = "外部欺诈"
    EMPLOYMENT_PRACTICES = "就业制度和工作场所安全"
    CLIENTS_PRODUCTS = "客户、产品和业务活动"
    DAMAGE_PHYSICAL_ASSETS = "实物资产损坏"
    BUSINESS_DISRUPTION = "业务中断和系统故障"
    EXECUTION_DELIVERY = "执行、交割和流程管理"


class BusinessLine(str, Enum):
    """银行业务条线（新标准法 8 类）"""

    CORPORATE_FINANCE = "公司金融"
    TRADING_SALES = "交易和销售"
    RETAIL_BANKING = "零售银行"
    COMMERCIAL_BANKING = "商业银行"
    PAYMENT_SETTLEMENT = "支付和结算"
    AGENCY_SERVICES = "代理服务"
    ASSET_MANAGEMENT = "资产管理"
    RETAIL_BROKERAGE = "零售经纪"


class LossEventRecord(BaseModel):
    """单笔操作风险损失事件记录"""

    event_id: str = Field(..., description="损失事件唯一标识")
    biz_line: BusinessLine = Field(..., description="所属业务条线")
    event_type: EventType = Field(..., description="损失事件类型（7 类之一）")
    loss_amount: float = Field(..., ge=0, description="损失金额（元）")
    recovery_amount: float = Field(default=0.0, ge=0, description="追回金额（元）")
    occurrence_date: str = Field(..., description="发生日期 YYYY-MM-DD")
    discovery_date: str = Field(..., description="发现日期 YYYY-MM-DD")
    description: str = Field(default="", description="事件简要描述")

    @property
    def net_loss(self) -> float:
        """净损失 = 损失金额 − 追回金额。"""
        return self.loss_amount - self.recovery_amount


class RcsaRecord(BaseModel):
    """风险与控制自评估（RCSA）单条评估记录"""

    unit_id: str = Field(..., description="评估单元标识")
    biz_line: BusinessLine = Field(..., description="所属业务条线")
    risk_category: EventType = Field(..., description="风险类别（7 类事件类型之一）")
    inherent_risk: int = Field(..., ge=1, le=5, description="固有风险等级 1~5")
    control_effectiveness: int = Field(..., ge=1, le=5, description="控制有效性 1~5（5=最强）")


class KriRecord(BaseModel):
    """关键风险指标（KRI）记录"""

    kri_id: str = Field(..., description="指标唯一标识")
    name: str = Field(..., description="指标名称")
    biz_line: BusinessLine = Field(..., description="所属业务条线")
    value: float = Field(..., description="当前观测值")
    threshold_warning: float = Field(..., description="预警阈值")
    threshold_critical: float = Field(..., description="严重阈值")
    direction: Literal["higher", "lower"] = Field(default="higher", description="值越高越危险=higher，越低越危险=lower")


class ScenarioRecord(BaseModel):
    """情景分析中的单条情景定义"""

    scenario_id: str = Field(..., description="情景唯一标识")
    name: str = Field(..., description="情景名称")
    biz_line: BusinessLine = Field(..., description="所属业务条线")
    event_type: EventType = Field(..., description="情景对应的事件类型")
    frequency: float = Field(..., gt=0, description="年度发生频率 λ")
    severity_mu: float = Field(..., description="严重度对数正态 ln(X) 均值")
    severity_sigma: float = Field(..., gt=0, description="严重度对数正态 ln(X) 标准差")


class GrossIncomeRecord(BaseModel):
    """银行损益表单年记录（用于基本指标法 / 新标准法）"""

    year: int = Field(..., description="会计年度")
    interest_income: float = Field(default=0.0, ge=0, description="利息收入")
    interest_expense: float = Field(default=0.0, ge=0, description="利息支出")
    dividend_income: float = Field(default=0.0, ge=0, description="分红收入")
    dividend_expense: float = Field(default=0.0, ge=0, description="分红支出")
    fee_income: float = Field(default=0.0, ge=0, description="手续费及佣金净收入")
    other_income: float = Field(default=0.0, ge=0, description="其他营业收入")
    trading_pnl: float = Field(default=0.0, description="交易账簿净损益")
    banking_pnl: float = Field(default=0.0, description="银行账簿净损益")

    @property
    def gross_income(self) -> float:
        """毛收入（基本指标法口径，教学简化）。

        毛收入 = 利息净收入 + 分红净收入 + 手续费及佣金净收入 + 其他营业收入。
        """
        return (
            self.interest_income
            - self.interest_expense
            + self.dividend_income
            - self.dividend_expense
            + self.fee_income
            + self.other_income
        )
