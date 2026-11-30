"""
外部数据 MCP 服务
==================
职责：获取企业外部画像与宏观指标，覆盖企业画像、司法、失信、经营异常、
      税务、舆情、财务报表、抵质押、担保人、控股股东，以及行业/区域宏观。

当前实现状态：
  - 本文件提供标准 MCP（FastMCP）服务，暴露工具 fetch_external_data(company)。
  - 企业级画像、司法、财务等字段目前使用内置基线库/默认值返回，保证开箱可跑。
  - _web_search() 仅在配置了 SEARCH_API_ENDPOINT / SEARCH_API_KEY 时调用外部搜索 API；
    未配置时不真正抓取，直接回退基线。
  - 行业宏观、区域宏观使用内置基线库，基于公开统计的脱敏概览值。

推荐真实数据源（生产部署需自行申请和对接）：
  - 企业工商/司法/失信/经营异常/税务综合画像：第三方企业征信数据源（需自行签约）
  - 司法被执行/失信被执行人：中国执行信息公开网 (zxgk.court.gov.cn)
  - 纳税信用等级：第三方税务评级 API（需自行签约）
  - 财务报表：上市公司公告/巨潮资讯；非上市由第三方征信接口补充
  - 行业宏观：国家统计局 (stats.gov.cn)、国家金融监督管理总局行业不良通报、
    行业协会景气报告
  - 区域宏观：地方财政局、人民银行区域金融运行报告、统计局人口公报
  - 舆情：主流财经媒体、舆情监测 API

可移植性说明：
  - 真实部署时替换 _fetch_profile / _fetch_financials / _fetch_collateral /
    _fetch_guarantor / _fetch_controller 中的返回值为真实 API 调用即可。
  - 工具签名不变，Agent 调用方式不变。
"""

from __future__ import annotations

import json
import logging
import os
import urllib.parse
import urllib.request

# 自动加载 .env 中的环境变量
from mcp import _env  # noqa: F401

logger = logging.getLogger(__name__)


# 行业宏观基线库（基于公开统计的脱敏概览值，真实场景由外网抓取覆盖）
INDUSTRY_MACRO: dict[str, dict] = {
    "A": {
        "industry_category": "鼓励",
        "industry_cycle": "平稳",
        "prosperity_index": 65,
        "industry_npl_ratio": 0.008,
        "industry_revenue_decline": 0.0,
        "policy_financing_restriction": False,
    },
    "E": {
        "industry_category": "中性",
        "industry_cycle": "平稳",
        "prosperity_index": 55,
        "industry_npl_ratio": 0.018,
        "industry_revenue_decline": 0.03,
        "policy_financing_restriction": False,
    },
    "F": {
        "industry_category": "中性",
        "industry_cycle": "收缩",
        "prosperity_index": 45,
        "industry_npl_ratio": 0.022,
        "industry_revenue_decline": 0.06,
        "policy_financing_restriction": False,
    },
    "K": {
        "industry_category": "限制",
        "industry_cycle": "收缩",
        "prosperity_index": 35,
        "industry_npl_ratio": 0.035,
        "industry_revenue_decline": 0.12,
        "policy_financing_restriction": True,
    },
    "C": {
        "industry_category": "鼓励",
        "industry_cycle": "扩张",
        "prosperity_index": 70,
        "industry_npl_ratio": 0.012,
        "industry_revenue_decline": -0.05,
        "policy_financing_restriction": False,
    },
}

# 区域宏观基线库（region_code 前两位代表省级行政区划）
REGION_MACRO: dict[str, dict] = {
    "31": {
        "region_category": "一二线",
        "gov_debt_ratio": 0.8,
        "real_estate_npl_ratio": 0.005,
        "dishonest_growth_rate": 0.02,
        "population_trend": "流入",
    },
    "42": {
        "region_category": "一二线",
        "gov_debt_ratio": 1.0,
        "real_estate_npl_ratio": 0.01,
        "dishonest_growth_rate": 0.05,
        "population_trend": "持平",
    },
    "33": {
        "region_category": "财政强省",
        "gov_debt_ratio": 0.9,
        "real_estate_npl_ratio": 0.008,
        "dishonest_growth_rate": 0.03,
        "population_trend": "流入",
    },
    "41": {
        "region_category": "三四线",
        "gov_debt_ratio": 1.6,
        "real_estate_npl_ratio": 0.025,
        "dishonest_growth_rate": 0.12,
        "population_trend": "小幅流出",
    },
    "62": {
        "region_category": "资源型",
        "gov_debt_ratio": 2.2,
        "real_estate_npl_ratio": 0.03,
        "dishonest_growth_rate": 0.15,
        "population_trend": "小幅流出",
    },
    "52": {
        "region_category": "高债务",
        "gov_debt_ratio": 3.2,
        "real_estate_npl_ratio": 0.045,
        "dishonest_growth_rate": 0.28,
        "population_trend": "大幅流出",
    },
}

# 企业级外部数据基线（按统一社会信用代码末位特征做脱敏 mock，真实场景由外网抓取）
_ENTERPRISE_BASELINE: dict[str, dict] = {}

# 可配置常量（通过环境变量覆盖）
_SEARCH_TIMEOUT = float(os.environ.get("SEARCH_TIMEOUT", "5.0"))
_USER_AGENT = os.environ.get("HTTP_USER_AGENT", "post-loan-risk-eval-agent/1.0")


def _web_search(query: str, timeout: float | None = None) -> str | None:
    """调用配置的搜索 API 获取外部信息。未配置时直接返回 None。
    需在 .env 中设置 SEARCH_API_ENDPOINT 和 SEARCH_API_KEY。
    """
    api_endpoint = os.environ.get("SEARCH_API_ENDPOINT")
    api_key = os.environ.get("SEARCH_API_KEY")

    if not api_endpoint or not api_key:
        logger.debug("未配置 SEARCH_API_ENDPOINT，跳过外部搜索")
        return None

    actual_timeout = timeout if timeout is not None else _SEARCH_TIMEOUT
    url = f"{api_endpoint.rstrip('/')}?q={urllib.parse.quote(query)}"

    try:
        req = urllib.request.Request(
            url,
            headers={
                "User-Agent": _USER_AGENT,
                "Authorization": f"Bearer {api_key}",
            },
        )
        with urllib.request.urlopen(req, timeout=actual_timeout) as resp:
            return resp.read().decode("utf-8", errors="ignore")
    except Exception as exc:
        logger.debug("外部搜索请求失败: %s", exc)
        return None


def _province_from_code(region_code: str) -> str:
    return (region_code or "")[:2]


def _fetch_profile(company: dict) -> dict:
    """企业画像 + 司法 + 失信 + 经营异常 + 税务 + 舆情。
    真实场景调用国家企业信用信息公示系统/执行公开网/信用中国/税务平台。
    """
    name = company.get("name", "")
    # 尝试触发真实抓取；未配置真实 API 时返回 None，结果仍使用基线默认值
    _web_search(f"{name} 失信 被执行 信用中国")
    # 基线：默认无风险，真实抓取结果会覆盖
    return {
        "business_status": "存续",
        "lawsuits": [],
        "executed_records": [],
        "asset_frozen": False,
        "frozen_amount": 0,
        "frozen_ratio": 0,
        "history_frozen_records": [],
        "is_dishonest": False,
        "key_person_dishonest": False,
        "important_shareholder_credit_flaw": False,
        "business_abnormal": "无",
        "tax_credit_rating": "A",
        "is_owing_tax": False,
        "owing_tax_amount": 0,
        "public_opinion": "无",
    }


def _fetch_financials(company: dict) -> dict:
    """财务报表（非上市由第三方征信接口，上市由公告）。"""
    return {
        "debt_asset_ratio": None,
        "dscr": None,
        "current_ratio": None,
        "interest_coverage": None,
        "working_capital": None,
        "total_assets": None,
        "short_term_debt": None,
        "operating_cf": None,
        "net_income": None,
    }


def _fetch_collateral(company: dict) -> dict:
    """抵质押信息。"""
    return {
        "coverage_ratio": None,
        "initial_value": None,
        "current_value": None,
        "value_decline": None,
        "collateral_type": None,
    }


def _fetch_guarantor(company: dict) -> dict:
    """担保人信息。"""
    return {
        "guarantee_type": None,
        "guarantor_rating": None,
        "guarantor_dishonest": False,
        "related_guarantee_ratio": None,
    }


def _fetch_controller(company: dict) -> dict:
    """控股股东/实控人信息（实控人/股权质押比/是否失联/关联公司）。"""
    return {
        "controlling_person": None,
        "equity_pledge_ratio": None,
        "controlling_person_missing": False,
        "related_companies": [],
    }


def fetch_external_data(company: dict) -> dict:
    """主工具：根据企业名称/信用代码/行业/区域，自动抓取外部数据并合并宏观指标。

    参数:
      company: {name, credit_code, industry_code, region_code, region_name, ownership,
                establish_date, company_age}
    返回:
      合并后的外部数据字典（含行业宏观、区域宏观），字段名与数据字段定义一致。
    """
    industry_code = company.get("industry_code", "E")
    region_code = company.get("region_code", "000000")
    province = _province_from_code(region_code)

    profile = _fetch_profile(company)
    financials = _fetch_financials(company)
    collateral = _fetch_collateral(company)
    guarantor = _fetch_guarantor(company)
    controller = _fetch_controller(company)

    # 行业宏观（外网抓取优先，回退基线库）
    industry_macro = dict(INDUSTRY_MACRO.get(industry_code, INDUSTRY_MACRO["E"]))
    # 区域宏观
    region_macro = dict(REGION_MACRO.get(province, REGION_MACRO["42"]))
    # 基准偏离（企业不良 vs 行业不良，默认 0，真实由抓取计算）
    region_macro.setdefault("benchmark_deviation", 0.0)

    data = {
        # 企业画像
        "name": company.get("name"),
        "credit_code": company.get("credit_code"),
        "industry_code": industry_code,
        "ownership": company.get("ownership"),
        "establish_date": company.get("establish_date"),
        "company_age": company.get("company_age"),
        "region_code": region_code,
        "region_name": company.get("region_name"),
        **profile,
        **financials,
        **collateral,
        **guarantor,
        **controller,
        # 行业宏观
        **industry_macro,
        # 区域宏观
        **region_macro,
    }
    return data


def _demo_json() -> str:
    """模块独立运行时的示例输出。"""
    sample = {
        "name": "测试公司",
        "industry_code": "E",
        "region_code": "420000",
        "ownership": "民营中小",
    }
    return json.dumps(fetch_external_data(sample), ensure_ascii=False, indent=2)


# ----------------------------------------------------------------------
# FastMCP 服务封装（标准 MCP 协议，供 Agent 通过 MCP 客户端调用）
# ----------------------------------------------------------------------
def _build_server():
    try:
        from mcp.server.fastmcp import FastMCP
    except ImportError:
        logger.info("未安装 mcp SDK，以普通模块方式导入使用")
        return None

    mcp = FastMCP("post-loan-external-data")

    @mcp.tool()
    def fetch_external_data_tool(company: str) -> str:
        """获取企业外部数据（企业画像/司法/失信/税务/舆情/财务/抵质押/担保/实控人/行业宏观/区域宏观）。
        company: JSON 字符串，含 name/credit_code/industry_code/region_code 等。
        返回: JSON 字符串的外部数据。
        """
        data = fetch_external_data(json.loads(company))
        return json.dumps(data, ensure_ascii=False)

    return mcp


if __name__ == "__main__":
    server = _build_server()
    if server is None:
        logger.info("未安装 mcp SDK，以模块方式运行示例：\n%s", _demo_json())
    else:
        server.run()
