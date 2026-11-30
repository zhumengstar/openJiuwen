"""pytest 全局配置与测试数据 fixture。

将真实工程包 ``agent`` 挂到 ``sys.path``，并加载 ``dataset/companies.json``
三家脱敏模拟企业（低/中/高风险各一）作为测试样本，替代文档中虚构的样板企业。
全程阻断真实大模型网络调用，保证测试确定性且不依赖 .env 中的 API Key。
"""

import os
import sys

import pytest

PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PROJECT_ROOT not in sys.path:
    sys.path.append(PROJECT_ROOT)

from agent import llm_env, tools  # noqa: E402
from agent.state import CreditState  # noqa: E402


@pytest.fixture(autouse=True)
def _stub_llm(monkeypatch):
    """阻断真实 LLM 网络调用，测试全程使用确定性占位文本。"""
    monkeypatch.setattr(llm_env, "call_llm", lambda *args, **kwargs: "MOCK_LLM_TEXT")


@pytest.fixture(scope="session")
def companies():
    return tools.load_companies()


@pytest.fixture
def low_company(companies):
    return tools.find_company(companies, "示例精密制造有限公司")


@pytest.fixture
def medium_company(companies):
    return tools.find_company(companies, "示例纺织科技有限公司")


@pytest.fixture
def high_company(companies):
    return tools.find_company(companies, "示例贸易集团有限公司")


@pytest.fixture
def make_state():
    """返回一个可复用的 CreditState 工厂，便于按需构造授信状态。"""

    def _make(company_name="示例精密制造有限公司", loan_amount=1000, loan_purpose="流动资金贷款"):
        return CreditState(company_name, loan_amount, loan_purpose)

    return _make
