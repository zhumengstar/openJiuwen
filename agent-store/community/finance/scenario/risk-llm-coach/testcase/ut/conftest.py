"""risk-llm-coach 单元测试共享夹具。"""

import pytest
from coach.llm import LLMConfig
from coach.registry import load_registry


@pytest.fixture(scope="session")
def registry():
    """引擎注册表。"""
    return load_registry()


@pytest.fixture
def llm_off():
    """禁用大模型（测试确定性走规则/回退）。"""
    return LLMConfig(enabled=False)
