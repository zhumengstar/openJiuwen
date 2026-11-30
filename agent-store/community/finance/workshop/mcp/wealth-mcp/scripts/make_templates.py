"""生成空白 Excel 数据模板（仅表头骨架，不含任何业务数据）。

本脚本取代旧的样例数据生成脚本：只写出各数据源模式的列头，业务方在表头下
自行填入**已脱敏**的数据（禁止真实客户 PII / 真实机构名称，规范见 README「数据模板」）。

用法：
    python scripts/make_templates.py [输出目录]
默认输出到当前目录 data/（在 wealth-mcp 根目录执行；data/ 已被 .gitignore 排除，不会被提交）。

生成文件与数据源模式对应关系（WEALTH_DATA_SOURCE 切换，见 README）：
    data/wealth.xlsx           excel 模式：客户/产品宽表（10 个 Sheet，列头即契约字段）
    data/wealth_profile.xlsx   excel 模式：画像区块格式（8 个画像 Sheet + 产品侧 4 个 Sheet）
    data/modules/*.xlsx        modules 模式：评测集多文件（8 个客户侧文件 + 3 个基金侧文件）
"""

from __future__ import annotations

import logging
import os
import sys

from openpyxl import Workbook

sys.stdout.reconfigure(encoding="utf-8")

# 显式 handler（basicConfig 被日志配置安全规则标记；仅本脚本的 logger，stderr，输出行不变）
logger = logging.getLogger(__name__)
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(_handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False

# ================= excel 模式：客户/产品宽表 wealth.xlsx =================
# 列头即契约字段名；码值口径见 wealth_mcp/contract.py（CUST_LVL 0-4 / GNDR 1-2-9 /
# CUSTM_RSK 01-05 / MRG_ST 10-20-22-30-40 / HGHST_EDU 11~90），字典外码值无法翻译。
V1_SHEETS: dict[str, list[str]] = {
    "客户": [
        "CUST_NO",
        "CUST_NAME",
        "CUST_PHONE_NO",
        "AGE",
        "GNDR_CD",
        "NTV_PLC",
        "occupation",
        "CUST_LVL_CD",
        "CUSTM_RSK_LVL_CD",
        "OPN_ACC_DT",
        "CUST_MNGR_NO",
        "WRK_UNT_DESC",
        "MRG_ST",
        "HGHST_EDU",
        "INDSY_CHRCC_CD",
        "CUST_RSK_RT_VLD_DT",
    ],
    "客户活动": [
        "CUST_NO",
        "HLD_PRD_CTLG_NUM",
        "MAU_CUST_IND",
        "DAU_CUST_IND",
        "HLD_PRDC_NUM",
        "LST_1_YEAR_CNTCT_CNT",
        "LST_1_YEAR_FACE_CNT",
        "CRNT_M_MBL_BNK_ACMLT_LND_CNT",
        "pin_chrem_28d_cnfrm_amt",
        "chrem_1y_cnfrm_amt",
        "chrem_28d_rsk_lvl_avg",
        "chrem_28d_min_rtrn_rt_avg",
        "chrem_28d_max_rtrn_rt_avg",
    ],
    "资产信息": ["CUST_NO", "DPST_CNY_BAL", "TRM_DPST_CNY_BAL", "FINC_AST_CNY_BAL", "GNR_PIN_CHREM_CNY_BAL"],
    "持仓产品": ["cust_no", "prd_no", "typ", "prd_nm", "BAL", "hld_share", "hld_dt"],
    "到期产品": [
        "CUST_NO",
        "PRD_LRG_CLS_CD",
        "PRD_SUB_CLS_CD",
        "PRD_NO",
        "PRD_NM",
        "LIMT_UNT",
        "LMT",
        "TRM_TYP_CD",
        "DUE_DT",
        "DUE_AMT",
    ],
    "推荐产品": ["cust_no", "prd_no", "score", "priority"],
    "产品目录": [
        "prd_no",
        "prd_nm",
        "prd_admnr_nm",
        "prfrc_cmpr_bss",
        "rsk_lvl_cd",
        "prd_typ_cd",
        "type_name",
        "prchs_strt_amt",
        "unt_net_val",
        "cycl_day",
        "day_anlz_rtrn_rt",
        "lst_svn_dys_anlz_rtrn_rt",
        "rcnty_1_m_anlz_rtrn_rt",
        "lst_1_y_anlz_rtrn_rt",
        "hld_anlz_rtrn_rt",
    ],
    "基金详情": ["fundCode", "fundName", "fundType", "riskLevel", "establishDate", "scale", "managerName"],
    "净值历史": ["prd_no", "nav_dt", "nav"],
    "市场新闻": ["title", "content", "source"],
}

# ================= excel 模式：画像区块格式 wealth_profile.xlsx =================
# 布局：一个 Sheet 内纵向堆叠多个区块——区块标题行（仅 A 列）→ 表头行（A 列固定
# 「客户编号」）→ 数据行 → 空行分隔。表头以画像数据规格为准；客户ID/客户姓名/
# 客户手机号/客户级别代码 为规格外必补列（交付真实数据时同样需要，注意脱敏）。
PROFILE_BLOCK_HEADERS: dict[str, list[str]] = {
    "客户人口特征": [
        "客户ID",
        "客户姓名",
        "客户手机号",
        "客户级别代码",
        "客户性别",
        "客户年龄",
        "客户职业",
        "是否高学历客户",
        "开户时长（年）",
        "风险评估等级",
        "风险评估测评状态",
        "投资经验（年限）",
        "风险适配诊断结果",
        "风险适配诊断测评稳定性",
    ],
    "客户近1年管户关系变化": ["数据日期", "归属支行名称", "归属客户经理名称", "客户归属管户人岗位"],
    "客户近6个月代发明细数据": ["代发日期", "代发企业", "代发金额"],
    "客户近6个月消费汇总数据": ["一级场景分类", "二级场景分类", "对手账户名称", "交易笔数", "交易金额总和"],
    "客户近6个月转账汇总数据": [
        "借贷类型",
        "交易场景业务种类",
        "交易对手名称",
        "交易对手机构名称",
        "交易笔数",
        "交易金额总和",
    ],
    "客户近30天APP功能访问TOP50": ["事件显示名称", "访问总次数"],
    "客户近6个月各渠道联系统计": ["渠道", "联系总次数", "有效联系总次数", "有效联系率"],
    "客户风险评估等级": ["数据日期", "风险评估等级"],
    "客户近3年账户年收益": ["数据日期", "年总收益", "年总收益率", "同类客户年收益率"],
    "客户账户最新累计收益": ["产品分类", "累计总收益", "累计总收益贡献占比"],
    "客户近1年账户月收益率汇总": ["统计周期", "月平均收益率", "正收益月份数", "正收益月份占比"],
    "客户近6个月AUM规模数据": ["数据日期", "AUM"],
    "客户最新资产大类持仓结构": ["资产大类", "持仓金额", "持仓占比"],
    "客户最新持仓结构": ["产品分类", "持仓金额", "持仓占比"],
    "客户近1月行内产品交易汇总数据": [
        "交易类型",
        "产品一级分类",
        "产品二级分类",
        "产品三级分类",
        "产品名称",
        "交易笔数",
        "交易金额总和",
    ],
    "客户近1月行内产品赎回明细数据": [
        "交易日期",
        "交易类型",
        "产品一级分类",
        "产品二级分类",
        "产品三级分类",
        "产品名称",
        "交易笔数",
        "交易金额总和",
    ],
    "客户近1月转账明细数据": [
        "交易日期",
        "借贷类型",
        "交易场景业务种类",
        "交易对手名称",
        "交易对手机构名称",
        "交易笔数",
        "交易金额总和",
    ],
    "客户近1月消费明细数据": ["交易日期", "一级场景分类", "二级场景分类", "对手账户名称", "交易笔数", "交易金额总和"],
    "客户近1月行外投资明细数据": [
        "交易日期",
        "一级场景分类",
        "二级场景分类",
        "对手账户名称",
        "交易笔数",
        "交易金额总和",
    ],
    "客户近6个月行外投资汇总数据": ["一级场景分类", "二级场景分类", "对手机构名称", "交易笔数", "交易金额总和"],
    "客户近6个月转账明细数据": [
        "交易日期",
        "借贷类型",
        "交易场景业务种类",
        "交易对手名称",
        "交易对手机构名称",
        "交易笔数",
        "交易金额总和",
    ],
    "客户近6个月消费汇总数据（含大额）": [
        "一级场景分类",
        "二级场景分类",
        "对手账户名称",
        "交易笔数",
        "交易金额总和",
        "消费金额大于1万的交易笔数",
    ],
    "客户近30天APP访问时段": ["访问时段", "访问总次数"],
    "客户近30天APP功能访问TOP100": ["事件显示名称", "访问总次数"],
    "客户近30天APP产品访问TOP50": ["产品名称", "访问总次数"],
    "客户近6个月沟通记录": [
        "渠道",
        "联系次数",
        "客户回应次数",
        "客户回应率",
        "客户回应后平均对话轮次",
        "客户回应后平均通话时长（秒）",
    ],
    "客户近6个月沟通时段分布": ["聊天时段", "回应次数"],
    "客户近6个月活动达标数据": ["活动名称", "达标次数"],
    "客户近6个月权益领取数据": ["权益名称", "核销次数"],
    "客户近6个月沟通内容": ["数据日期", "通话开始时间", "通话文本"],
    "客户近1年三方交易（月维度）": [
        "交易日期",
        "三方存管余额月增量",
        "当月银转证金额",
        "当月证转银金额",
        "当月净银转证金额",
        "当月流入股市金额",
        "当月股市回流金额",
        "当月净流入股市金额",
        "券商名称",
    ],
    "客户近1月三方交易（日维度）": [
        "交易日期",
        "三方存管余额日增量",
        "银转证金额",
        "证转银金额",
        "净银转证金额",
        "流入股市金额",
        "股市回流金额",
        "净流入股市金额",
        "券商名称",
    ],
    "客户近6个月基金交易明细数据": ["交易日期", "产品编码", "交易类型", "产品净值", "交易笔数", "交易金额"],
    "客户近6个月申购赎回基金产品净值变化数据": [
        "产品编码",
        "产品名称",
        "产品二级贴标",
        "产品三级贴标",
        "日期范围",
        "基金净值",
    ],
    "客户近6个月APP基金页面访问数据": ["事件显示名", "访问时间", "访问次数"],
}

PROFILE_SHEET_BLOCKS: dict[str, list[str]] = {
    "基础画像": [
        "客户人口特征",
        "客户近1年管户关系变化",
        "客户近6个月代发明细数据",
        "客户近6个月消费汇总数据",
        "客户近6个月转账汇总数据",
        "客户近30天APP功能访问TOP50",
        "客户近6个月各渠道联系统计",
    ],
    "持仓分析": [
        "客户风险评估等级",
        "客户近3年账户年收益",
        "客户账户最新累计收益",
        "客户近1年账户月收益率汇总",
        "客户近6个月AUM规模数据",
        "客户最新资产大类持仓结构",
        "客户最新持仓结构",
        "客户近1月行内产品交易汇总数据",
        "客户近1月行内产品赎回明细数据",
        "客户近1月转账明细数据",
        "客户近1月消费明细数据",
        "客户近1月行外投资明细数据",
    ],
    "资金洞察": [
        "客户近6个月代发明细数据",
        "客户近6个月转账汇总数据",
        "客户近6个月行外投资汇总数据",
        "客户近6个月转账明细数据",
    ],
    "消费洞察": ["客户近6个月消费汇总数据（含大额）"],
    "行为洞察": [
        "客户近30天APP访问时段",
        "客户近30天APP功能访问TOP100",
        "客户近30天APP产品访问TOP50",
        "客户近6个月各渠道联系统计",
        "客户近6个月沟通记录",
        "客户近6个月沟通时段分布",
        "客户近6个月活动达标数据",
        "客户近6个月权益领取数据",
    ],
    "通话挖掘": ["客户近6个月沟通内容"],
    "三方存管洞察": ["客户近1年三方交易（月维度）", "客户近1月三方交易（日维度）"],
    "基金投资洞察": [
        "客户近6个月基金交易明细数据",
        "客户近6个月申购赎回基金产品净值变化数据",
        "客户近6个月APP基金页面访问数据",
    ],
}

# 产品侧宽表 Sheet（契约字段名做列头），与 wealth.xlsx 的产品 Sheet 同构
PROFILE_PRODUCT_SHEETS: dict[str, list[str]] = {
    "产品目录": V1_SHEETS["产品目录"],
    "基金详情": V1_SHEETS["基金详情"],
    "净值历史": V1_SHEETS["净值历史"],
    "市场新闻": V1_SHEETS["市场新闻"],
}

# ================= modules 模式：评测集多文件 data/modules/*.xlsx =================
# 每个文件首行即表头（扁平格式，无区块标题行）；客户侧以「客户号」关联各 Sheet。
MODULES_FILES: dict[str, dict[str, list[str]]] = {
    "基础画像评测集.xlsx": {
        "基础画像评测集": [
            "客户号",
            "客户性别",
            "客户年龄",
            "客户职业",
            "是否高学历客户",
            "开户时长（年）",
            "风险评估等级",
            "风险评估测评状态",
            "投资经验（年限）",
            "风险适配诊断结果",
            "风险适配诊断测评稳定性",
        ],
        "客户近30天APP功能访问TOP50": ["客户号", "事件显示名称", "访问总次数"],
    },
    "持仓分析评测集.xlsx": {
        "持仓分析评测集": ["客户号", "当前AUM"],
        "客户近6个月AUM规模数据": ["客户号", "数据日期", "AUM"],
        "客户最新资产大类持仓结构": ["客户号", "资产大类", "持仓金额"],
        "客户最新持仓结构": ["客户号", "产品分类", "持仓金额", "持仓占比"],
        "客户近1月行内产品交易汇总数据": [
            "客户号",
            "交易类型",
            "产品一级分类",
            "产品二级分类",
            "产品三级分类",
            "产品名称",
            "交易笔数",
            "交易金额总和",
        ],
        "客户近1月行内产品赎回明细数据": [
            "客户号",
            "交易日期",
            "交易类型",
            "产品一级分类",
            "产品二级分类",
            "产品三级分类",
            "产品名称",
            "交易笔数",
            "交易金额总和",
        ],
        "客户近3年账户年收益": ["客户号", "数据日期", "年总收益", "年总收益率", "同类客户年收益率"],
        "客户账户最新累计收益": ["客户号", "产品分类", "累计总收益", "累计总收益贡献占比"],
    },
    "资金洞察评测集.xlsx": {
        "客户近6个月代发明细数据": ["客户号", "代发日期", "代发企业", "代发金额"],
        "客户近6个月转账汇总数据": [
            "客户号",
            "借贷类型",
            "交易场景业务种类",
            "交易对手名称",
            "交易对手机构名称",
            "交易笔数",
            "交易金额总和",
        ],
        "客户近6个月行外投资汇总数据": [
            "客户号",
            "一级场景分类",
            "二级场景分类",
            "对手机构名称",
            "交易笔数",
            "交易金额总和",
        ],
    },
    "消费洞察评测集.xlsx": {
        "客户近6个月消费汇总数据": [
            "客户号",
            "一级场景分类",
            "二级场景分类",
            "对手账户名称",
            "交易笔数",
            "交易金额总和",
        ],
    },
    "行为洞察评测集.xlsx": {
        "客户近6个月各渠道联系统计": ["客户号", "渠道", "联系总次数", "有效联系总次数", "有效联系率"],
        "客户近6个月沟通记录": [
            "客户号",
            "渠道",
            "联系次数",
            "客户回应次数",
            "客户回应率",
            "客户回应后平均对话轮次",
            "客户回应后平均通话时长（秒）",
        ],
        "客户近6个月沟通时段分布": ["客户号", "聊天时段", "回应次数"],
    },
    "通话挖掘评测集.xlsx": {
        "客户近6个月沟通内容": ["客户号", "数据日期", "通话开始时间", "通话文本"],
    },
    "三方行管评测集.xlsx": {
        "客户近1年三方交易（月维度）": [
            "客户号",
            "交易日期",
            "三方存管余额月增量",
            "当月银转证金额",
            "当月证转银金额",
            "当月净银转证金额",
            "当月流入股市金额",
            "当月股市回流金额",
            "当月净流入股市金额",
            "券商名称",
        ],
    },
    "基金投资洞察评测集.xlsx": {
        "客户近6个月基金交易明细数据": [
            "客户号",
            "交易日期",
            "产品编码",
            "交易类型",
            "产品净值",
            "交易笔数",
            "交易金额",
        ],
    },
    # 基金产品宽表（124 字段）：key 为字段名，modules 数据源按英文字段名读取
    "基金产品.xlsx": {
        "基金产品": [
            "DATA_DT",
            "FUND_CODE",
            "F_INFO_FULLNAME",
            "F_INFO_NAME",
            "F_INFO_CORP_FUNDMANAGEMENTCOMP",
            "F_INFO_CUSTODIANBANK",
            "NETVALUE_CHANGE_RATE",
            "RETURN_1WEEK",
            "RETURN_1MONTH",
            "RETURN_3MONTH",
            "RETURN_6MONTH",
            "YTD",
            "RETURN_1YEAR",
            "RETURN_2YEAR",
            "RETURN_3YEAR",
            "RETURN_5YEAR",
            "RETURN_10YEAR",
            "RETURN_LIFE",
            "ANNUAL_RETURN_2YEARS",
            "ANNUAL_RETURN_3YEARS",
            "ANNUAL_RETURN_5YEARS",
            "ANNUAL_RETURN_10YEARS",
            "HISTORY_MAX_DRAWDOWN",
            "REGISTER_DATE",
            "DIVI_RATIO",
            "DIVIDIC_DATE",
            "RETURN_3MONTH_RANK",
            "RETURN_6MONTH_RANK",
            "YTD_RANK",
            "RETURN_1YEAR_RANK",
            "ANNUAL_RETURN_2YEARS_RANK",
            "ANNUAL_RETURN_3YEARS_RANK",
            "ANNUAL_RETURN_5YEARS_RANK",
            "HISTORY_YEAR_YIELD_RANK",
            "HISTORY_MAX_DRAWDOWN_RANK",
            "CLOSED_PERIOD",
            "FIXED_OPENING_PERIOD",
            "PRODUCT_STYLE",
            "INVESTMENT_SECTOR",
            "RISK_CONTROL_ABILITY",
            "PROFIT_ABILITY",
            "WINNING_SCORE",
            "PERFORMANCE_COST_SCORE",
            "FINAL_SCORE",
            "RISK_CONTROL_ABILITY_COMMENT",
            "PROFIT_ABILITY_COMMENT",
            "WINNING_SCORE_COMMENT",
            "PERFORMANCE_COST_COMMENT",
            "FINAL_SCORE_COMMENT",
            "RECOMMEND_POOL",
            "RECOMMEND_REASON",
            "VERY_SELECTED",
            "COMBINED_RECOMMEND",
            "HOT_CONCEPT",
            "PENSION_FUND",
            "PENSION_TARGET_DATE",
            "PENSION_T",
            "RISK_PREFER",
            "ADD_OR_SUB_PRODUCT_ANALYSIS",
            "ADD_OR_SUB_POSITION_ANALYSIS",
            "ADD_OR_SUB_MARKET_ANALYSIS",
            "ADD_OR_SUB_CONCLUSION",
            "ADD_OR_SUB_CONCLUSION_LITE",
            "PRODUCT_COMMENT",
            "DESCRIPTION",
            "INCEPTION_DATE",
            "SUBSCRIBER_INTEREST",
            "AD_FEE_RATE",
            "TK_FEE_RATE",
            "SS_FEE_RATE",
            "FUND_TYPE",
            "F_ISSUE_TOTALUNIT",
            "F_ISSUE_OEF_STARTDATEINST",
            "F_ISSUE_OEF_DNDATEINST",
            "F_PCHREDM_PCHSTARTDATE",
            "F_INFO_REDMSTARTDATE",
            "F_INFO_BENCHMARK",
            "MAX_NUM_COLTARGET",
            "F_PCHREDM_PCHMINAMT",
            "F_NAV_DIVACCUMULATED",
            "F_PRT_NETASSET",
            "F_PRT_STOCKVALUE",
            "F_PRT_STOCKTONAV",
            "F_PRT_CASH",
            "F_PRT_CASHTONAV",
            "F_PRT_COVERBOND",
            "F_PRT_COVERBONDTONAV",
            "F_PRT_BONDVALUE",
            "F_PRT_BONDTONAV",
            "F_PRT_FUNDVALUE",
            "F_PRT_FUNDTONAV",
            "F_MMF_AVGPTM",
            "F_PRT_CDS",
            "F_PRT_HKSTOCKVALUE",
            "F_PRT_HKSTOCKTONAV",
            "COMP_SNAME",
            "FOUNDDATE",
            "STOCK_PER",
            "S_INFO_BONDWINDCODE",
            "F_PRT_BDVALUE",
            "F_PRT_BDVALUETONAV",
            "F_INCOME_PER_MILLION",
            "F_INFO_YEARLYROE",
            "S_INFO_CSRCINDUSNAME",
            "PCH_STARTDT",
            "PCH_ENDDT",
            "OPR_STARTDT",
            "OPR_ENDDT",
            "REDM_STARTDT",
            "REDM_ENDDT",
            "S_INFO_NAME",
            "BP_PURCHASE_RATE",
            "BP_RISKLEVEL",
            "RATE",
            "VALUETONAV",
            "ACCM_DIVD_CNT",
            "BP_FUSIT",
            "TA_CODE",
            "PROD_TYP",
            "PENSION_TARGET_RISK",
            "ADVICE",
            "OBLG_FLD_3",
            "OBLG_FLD_4",
            "OBLG_FLD_5",
        ],
    },
    "基金经理.xlsx": {
        "基金经理": [
            "DATA_DT",
            "MANAGER_CODE",
            "NAME",
            "RESUME",
            "CURRENT_COMPANY_NAME",
            "FUND_COUNT",
            "BEST_YIELD_RATE",
            "MAXDRAW_RATE",
            "SUM_FUND_SIZE",
            "SINGLE_MOST_FUND_SIZE",
            "SUM_HOLD_DAYS",
            "PROFIT_ABILITY_COMMENT",
            "RISK_CONTROL_ABILITY_COMMENT",
            "WINNING_SCORE_COMMENT",
            "PERFORMANCE_COST_COMMENT",
            "FINAL_SCORE_COMMENT",
            "MANAGER_COMMENT",
            "DESCRIPTION",
            "MANAGER_VERY_SELECTED",
            "ATLD_URL",
            "OBLG_FLD_1",
            "OBLG_FLD_2",
            "OBLG_FLD_3",
            "OBLG_FLD_4",
            "OBLG_FLD_5",
        ],
    },
    "基金和基金经理关系.xlsx": {
        "基金和基金经理关系": [
            "DATA_DT",
            "PARM_ID",
            "FUND_CODE",
            "MANAGER_CODE",
            "MANAGER_NAME",
            "HOLD_DAYS",
            "RETURN_RATE",
            "YIELD_RATE",
            "AVG_RATE_RANK",
            "OBLG_FLD_1",
            "OBLG_FLD_2",
        ],
    },
}


def _save(wb: Workbook, path: str) -> None:
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    wb.save(path)
    logger.info("template saved: %s (%d sheets)", path, len(wb.sheetnames))


def build_wealth_v1(out_dir: str) -> None:
    """excel 模式：客户/产品宽表（扁平 Sheet，首行表头）。"""
    wb = Workbook()
    wb.remove(wb.active)
    for title, header in V1_SHEETS.items():
        wb.create_sheet(title).append(header)
    _save(wb, os.path.join(out_dir, "wealth.xlsx"))


def build_wealth_profile(out_dir: str) -> None:
    """excel 模式：画像区块格式 + 产品侧宽表。"""
    wb = Workbook()
    wb.remove(wb.active)
    for sheet, titles in PROFILE_SHEET_BLOCKS.items():
        ws = wb.create_sheet(sheet)
        for title in titles:
            ws.append([title])  # 区块标题行
            ws.append(["客户编号"] + PROFILE_BLOCK_HEADERS[title])  # 表头行
            ws.append([])  # 空行分隔
    for title, header in PROFILE_PRODUCT_SHEETS.items():
        wb.create_sheet(title).append(header)
    _save(wb, os.path.join(out_dir, "wealth_profile.xlsx"))


def build_modules(out_dir: str) -> None:
    """modules 模式：评测集多文件（每文件首行表头，扁平格式）。"""
    modules_dir = os.path.join(out_dir, "modules")
    for fname, sheets in MODULES_FILES.items():
        wb = Workbook()
        wb.remove(wb.active)
        for sheet, header in sheets.items():
            wb.create_sheet(sheet).append(header)
        _save(wb, os.path.join(modules_dir, fname))


def main() -> None:
    out_dir = sys.argv[1] if len(sys.argv) > 1 else "data"
    build_wealth_v1(out_dir)
    build_wealth_profile(out_dir)
    build_modules(out_dir)
    logger.info(
        "done. 请在表头下填入已脱敏的数据（禁止真实客户 PII / 真实机构名称），"
        "填好后按 README 配置 WEALTH_DATA_SOURCE / WEALTH_EXCEL_PATH / WEALTH_MODULES_DIR。"
    )


if __name__ == "__main__":
    main()
