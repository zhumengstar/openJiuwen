"""
行内数据 MCP 服务
==================
职责：获取贷后评估所需的行内数据，覆盖贷款账户、还款历史、内部评级、现金流、
      同业融资、个人征信、短期债务、建筑物资产、本行融资。

当前实现状态：
  - 标准工具签名 fetch_internal_data(credit_code)。
  - 默认返回内置 mock 默认值，保证本地无需银行接口即可跑通 demo。
  - 若 .env 中配置了 BANK_DATA_HOST，则 _call_bank_api() 会尝试调用真实行内接口；
    否则回退到 mock 数据或 None。

可移植性：
  - 真实部署时，将 BANK_DATA_HOST 等环境变量配置为行内数据中台/ESB/数据湖地址。
  - 如接口认证、字段格式与默认假设不同，可扩展 _call_bank_api() 的解析逻辑。
  - 工具签名与返回字段名保持不变，Agent 调用方式不变。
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

# 行内数据 mock 仓库：credit_code -> 行内数据。
# 真实场景由 _call_bank_api(credit_code) 查询行内系统，此处仅用于测试/演示。
_MOCK_STORE: dict[str, dict] = {}


# 模块名 -> .env 中可覆盖的接口路径（相对于 BANK_DATA_HOST）
_API_PATHS: dict[str, str] = {
    "loan_account": os.environ.get("BANK_API_LOAN_ACCOUNT", "/api/loan/account"),
    "repayment": os.environ.get("BANK_API_REPAYMENT", "/api/repayment"),
    "rating": os.environ.get("BANK_API_RATING", "/api/rating"),
    "cashflow": os.environ.get("BANK_API_CASHFLOW", "/api/cashflow"),
    "interbank": os.environ.get("BANK_API_INTERBANK", "/api/interbank"),
    "personal": os.environ.get("BANK_API_PERSONAL", "/api/personal"),
    "short_debt": os.environ.get("BANK_API_SHORT_DEBT", "/api/short_debt"),
    "building": os.environ.get("BANK_API_BUILDING", "/api/building"),
    "bank_financing": os.environ.get("BANK_API_BANK_FINANCING", "/api/bank_financing"),
}

# 可配置常量（通过环境变量覆盖）
_BANK_API_TIMEOUT = float(os.environ.get("BANK_API_TIMEOUT", "10.0"))
_USER_AGENT = os.environ.get("HTTP_USER_AGENT", "post-loan-risk-eval-agent/1.0")


def _call_bank_api(credit_code: str, api: str) -> dict | None:
    """行内数据接口抽象。
    若 .env 中配置了 BANK_DATA_HOST，则通过 urllib 调用真实接口；
    否则返回 mock 仓库中的数据，保证开箱可跑。
    """
    # 优先返回已注册的 mock 数据（测试场景）
    mock_data = _MOCK_STORE.get(credit_code, {}).get(api)
    if mock_data is not None:
        return mock_data

    host = os.environ.get("BANK_DATA_HOST")
    if not host:
        return None

    api_key = os.environ.get("BANK_API_KEY")
    path = _API_PATHS.get(api, f"/api/{api}")
    url = f"{host.rstrip('/')}/{path.lstrip('/')}"
    params = urllib.parse.urlencode({"credit_code": credit_code})

    try:
        req = urllib.request.Request(
            f"{url}?{params}",
            headers={"User-Agent": _USER_AGENT},
        )
        if api_key:
            req.add_header("Authorization", f"Bearer {api_key}")
        with urllib.request.urlopen(req, timeout=_BANK_API_TIMEOUT) as resp:
            return json.loads(resp.read().decode("utf-8", errors="ignore"))
    except Exception as exc:
        logger.debug("行内接口请求失败 [%s/%s]: %s", credit_code, api, exc)
        return None


def register_mock(credit_code: str, data: dict) -> None:
    """注册行内 mock 数据（测试用）。真实部署无需调用。"""
    _MOCK_STORE[credit_code] = data


def fetch_internal_data(credit_code: str) -> dict:
    """主工具：按统一社会信用代码获取企业全量行内数据。

    返回字段与“数据字段”定义中的“银行内部数据”一致，并补充评估所需派生项。
    """
    loan_account = _call_bank_api(credit_code, "loan_account") or {
        "five_level_class": None,
        "loan_balance": None,
        "credit_limit": None,
        "credit_utilization_ratio": None,
    }
    repayment = _call_bank_api(credit_code, "repayment") or {
        "overdue_count_6m": None,
        "max_overdue_days": None,
        "consecutive_normal_months": None,
    }
    rating = _call_bank_api(credit_code, "rating") or {
        "current_rating": None,
        "rating_history": [],
        "rating_downgrade": None,
        "rating_consecutive_downgrade": None,
    }
    cashflow = _call_bank_api(credit_code, "cashflow") or {
        "deposit_decline_rate": None,
        "monthly_revenue_decline": None,
        "tax_payment_decline": None,
        "financial_asset_balance": None,
        "financial_asset_declining": None,
    }
    interbank = _call_bank_api(credit_code, "interbank") or {
        "interbank_total_amount": None,
        "interbank_institution_count": None,
        "interbank_new_institutions": None,
        "legal_rep_related_financing": None,
    }
    personal = _call_bank_api(credit_code, "personal") or {
        "personal_overdue_5y": None,
        "current_principal_overdue": None,
        "current_interest_overdue": None,
        "credit_card_cashout": None,
        "credit_card_utilization": None,
    }
    short_debt = _call_bank_api(credit_code, "short_debt") or {
        "short_term_debt_amount": None,
        "short_term_debt_ratio": None,
        "working_capital": None,
        "working_capital_ratio": None,
    }
    building = _call_bank_api(credit_code, "building") or {
        "building_asset_newness": None,
        "is_construction_industry": None,
    }
    bank_fin = _call_bank_api(credit_code, "bank_financing") or {
        "bank_total_financing": None,
        "bank_credit_used": None,
        "bank_credit_total": None,
    }

    return {
        **loan_account,
        **repayment,
        **rating,
        **cashflow,
        **interbank,
        **personal,
        **short_debt,
        **building,
        **bank_fin,
    }


def _demo_json() -> str:
    """模块独立运行时的示例输出。"""
    return json.dumps(
        fetch_internal_data("000000********0000"),
        ensure_ascii=False,
        indent=2,
    )


# ----------------------------------------------------------------------
# FastMCP 服务封装
# ----------------------------------------------------------------------
def _build_server():
    try:
        from mcp.server.fastmcp import FastMCP
    except ImportError:
        logger.info("未安装 mcp SDK，以普通模块方式导入使用")
        return None

    mcp = FastMCP("post-loan-internal-data")

    @mcp.tool()
    def fetch_internal_data_tool(credit_code: str) -> str:
        """获取企业行内贷后数据（贷款账户/还款/评级/现金流/同业/征信/短债/建筑/本行融资）。
        credit_code: 统一社会信用代码。
        返回: JSON 字符串的行内数据。
        """
        return json.dumps(fetch_internal_data(credit_code), ensure_ascii=False)

    return mcp


if __name__ == "__main__":
    server = _build_server()
    if server is None:
        logger.info("未安装 mcp SDK，以模块方式运行示例：\n%s", _demo_json())
    else:
        server.run()
