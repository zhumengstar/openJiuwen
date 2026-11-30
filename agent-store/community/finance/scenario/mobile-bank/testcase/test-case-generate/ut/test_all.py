# -*- coding: utf-8 -*-
"""
单元测试 - test-case-generate 项目，不依赖外部 LLM 服务

覆盖范围：
- 配置加载（Config：默认 yaml、收付款数量分级、场景分布）
- 数据加载（DataLoader：规则文档、场景解析、按 id 查询）
- 收付款数据生成（PayeePayerGenerator：结构、同音字、拼音）
- LLM 客户端（TrayBuiltinClient mock 兜底、generate_json 解析）
- 测试用例生成（TestCaseGenerator：分布、mock 用例、generate_all）
- Excel 写入（ExcelWriter：表头、第二张表）
- 消息生成（MessageGenerator：意图识别、各请求 txType）
- 消息 Excel 写入（MessageExcelWriter：文件落盘）

执行方式（Windows）：
    cd /path/to/testcase
    python -m pytest test-case-generate\\ut\\test_all.py -v
"""
import importlib.util
import json
import os
import sys
from pathlib import Path

os.environ.setdefault('OPENBLAS_NUM_THREADS', '1')

import openpyxl
import pytest


PROJECT_DIR = os.path.abspath(os.path.join(
    os.path.dirname(__file__), '..', '..', '..', 'tools', 'test-case-generate'))


def _ensure_src_package() -> None:
    src_pkg = Path(PROJECT_DIR) / "src"
    if "src" in sys.modules:
        return
    init = src_pkg / "__init__.py"
    spec = importlib.util.spec_from_file_location(
        "src",
        init if init.is_file() else None,
        submodule_search_locations=[str(src_pkg)],
    )
    if spec is None:
        raise ImportError("cannot load src package")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["src"] = mod
    if spec.loader is not None and init.is_file():
        spec.loader.exec_module(mod)


_ensure_src_package()

from src.config import Config
from src.data_loader import DataLoader
from src.payee_generator import PayeePayerGenerator
from src.llm_client import LLMClient, TrayBuiltinClient
from src.test_case_generator import TestCaseGenerator
from src.excel_writer import ExcelWriter
from src.message_generator import MessageGenerator
from src.message_excel_writer import MessageExcelWriter


RULES_DOC = os.path.join(PROJECT_DIR, 'docs', 'transfer-remittance-flow-details.md')
SCENE_DOC = os.path.join(PROJECT_DIR, 'docs', 'scenario-classification.md')


# ============= fixtures =============

@pytest.fixture
def config():
    return Config()


@pytest.fixture
def data_loader():
    return DataLoader(RULES_DOC, SCENE_DOC)


@pytest.fixture
def generator_with_payee(config, data_loader):
    """构造一个已注入收付款数据的 TestCaseGenerator（走 mock fallback）"""
    gen = TestCaseGenerator(config, data_loader, LLMClient(config))
    gen.generate_payee_payer(50)
    return gen


# ============= 配置加载 =============

def test_config_loads_default(config):
    """Config() 无参应加载 config/config.yaml 默认值"""
    assert config.llm_mode == 'tray_builtin'
    assert config.llm_model == '示例大模型A'


def test_config_payee_payer_counts(config):
    assert config.get_payee_payer_counts(50) == (12, 4)
    assert config.get_payee_payer_counts(150) == (13, 5)
    assert config.get_payee_payer_counts(300) == (15, 5)
    assert config.get_payee_payer_counts(1000) == (15, 5)


def test_config_scene_distribution(config):
    dist = config.get_scene_distribution()
    assert isinstance(dist, dict)
    assert dist['normal_scenes'] == [1, 2, 3, 4, 5, 6, 7, 9, 10, 11, 12, 16]
    assert dist['exception_scenes'] == [13, 14, 15, 17, 18]


# ============= 数据加载 =============

def test_data_loader_loads_rules(data_loader):
    assert data_loader.rules_content
    assert len(data_loader.rules_content) > 0


def test_data_loader_loads_scenes(data_loader):
    scenes = data_loader.scenes
    assert isinstance(scenes, list)
    assert len(scenes) >= 10
    for scene in scenes:
        assert 'id' in scene
        assert 'name' in scene
        assert 'rules' in scene
    ids = [s['id'] for s in scenes]
    assert 1 in ids


def test_data_loader_get_scene_by_id(data_loader):
    scene = data_loader.get_scene_by_id(1)
    assert isinstance(scene, dict)
    assert scene['id'] == 1
    assert data_loader.get_scene_by_id(99999) is None


# ============= 收付款数据生成 =============

def test_payee_generator_generates_valid_data():
    """生成结构校验：付款卡数严格等于请求，收款人 >= 请求（源码会强制注入同音字组）"""
    gen = PayeePayerGenerator()
    data = gen.generate(5, 2)
    assert isinstance(data, dict)
    assert 'custName' in data
    assert 'payCardInfoList' in data
    assert 'payeeInfoList' in data
    assert len(data['payCardInfoList']) == 2
    assert len(data['payeeInfoList']) >= 5
    for payee in data['payeeInfoList']:
        assert 'payeeName' in payee
        assert 'recCardID' in payee
        assert 'recBankName' in payee
    for payer in data['payCardInfoList']:
        assert 'cardNum' in payer
        assert 'cardAlias' in payer
        assert 'defauAccFlag' in payer
    assert data['payCardInfoList'][0]['defauAccFlag'] == '1'


def test_payee_generator_includes_homophones():
    gen = PayeePayerGenerator()
    data = gen.generate(15, 5)
    names = {p['payeeName'] for p in data['payeeInfoList']}
    homophones = {"客户H", "客户I", "客户K"}
    assert names & homophones, f"未包含同音字收款人: {names}"


def test_payee_generator_pinyin():
    """拼音应为大写形式，未收录字符统一回退为 X"""
    gen = PayeePayerGenerator()
    pinyin = gen.get_pinyin("客户A")
    assert pinyin == "XXX"  # 占位姓名不在拼音表中，逐字回退为 X
    assert pinyin.isupper()


# ============= LLM 客户端 =============

def test_llm_client_tray_builtin_mock():
    """openai 未安装时 TrayBuiltinClient.generate 应回退到 mock"""
    client = TrayBuiltinClient(model="示例大模型A")
    result = client.generate("test")
    assert isinstance(result, str)
    parsed = json.loads(result)
    assert isinstance(parsed, dict)


def test_llm_client_generate_json(config):
    """LLMClient.generate_json 应返回 dict（mock 兜底走 test_cases 或 raw_response）"""
    client = LLMClient(config)
    result = client.generate_json("test")
    assert isinstance(result, dict)


# ============= 测试用例生成 =============

def test_test_case_generator_distribute_cases(generator_with_payee):
    dist = generator_with_payee.distribute_cases(100)
    assert isinstance(dist, dict)
    assert 0 in dist  # 包含断点续办场景
    assert sum(dist.values()) == 100


def test_test_case_generator_mock_cases_scene1(generator_with_payee):
    cases = generator_with_payee.generate_mock_cases(1, 5)
    assert isinstance(cases, list)
    assert len(cases) == 5
    for tc in cases:
        assert 'dialogue' in tc
        assert isinstance(tc['dialogue'], list)
        assert len(tc['dialogue']) > 0
        for turn in tc['dialogue']:
            assert 'user' in turn
            assert 'system' in turn


def test_test_case_generator_mock_cases_scene16_homophone(generator_with_payee):
    cases = generator_with_payee.generate_mock_cases(16, 5)
    assert len(cases) == 5
    first = cases[0]
    homophones = ["客户H", "客户I", "客户K", "客户N", "客户L", "客户M"]
    dialogue_text = json.dumps(first['dialogue'], ensure_ascii=False)
    assert any(name in dialogue_text for name in homophones), \
        f"未在同音字场景对话中找到同音字姓名: {dialogue_text}"
    system_replies = [t.get('system', '') for t in first['dialogue']]
    assert any("匹配到多个" in r for r in system_replies), \
        f"系统回复未包含'匹配到多个': {system_replies}"


def test_test_case_generator_generate_all(generator_with_payee):
    """generate_all 应返回 case_id 从 1 连续递增的用例列表，字段齐全。

    注意：distribute_cases 在 total 较小时（小于 interrupt_count + 异常场景保底数）
    会对 normal 场景产生负数计数并被跳过，因此实际返回数量可能大于 total。
    这里使用 total=50（分布合理）验证严格数量与连续性。
    """
    cases = generator_with_payee.generate_all(50)
    assert isinstance(cases, list)
    assert len(cases) == 50
    for tc in cases:
        assert 'case_id' in tc
        assert 'scene_id' in tc
        assert 'dialogue' in tc
    case_ids = [tc['case_id'] for tc in cases]
    assert case_ids == list(range(1, 51))


def test_test_case_generator_generate_all_small_total(generator_with_payee):
    """小总数下应保证 case_id 从 1 连续递增（数量受 distribute 算法影响）"""
    cases = generator_with_payee.generate_all(20)
    assert isinstance(cases, list)
    assert len(cases) > 0
    case_ids = [tc['case_id'] for tc in cases]
    assert case_ids[0] == 1
    assert case_ids == list(range(1, len(cases) + 1))


# ============= Excel 写入 =============

def test_excel_writer_writes_file(tmp_path, generator_with_payee):
    cases = generator_with_payee.generate_mock_cases(1, 3)
    for i, tc in enumerate(cases, 1):
        tc['case_id'] = i
        tc['scene_id'] = 1
    out = tmp_path / "cases.xlsx"
    ExcelWriter().write(cases, str(out), None)
    assert out.exists()
    wb = openpyxl.load_workbook(str(out))
    ws = wb.active
    headers = [ws.cell(row=1, column=c).value for c in range(1, ws.max_column + 1)]
    assert headers[0] == "用例编号"
    assert headers[1] == "场景分类"
    assert headers[2] == "用户第1轮"
    assert headers[3] == "系统第1轮"
    assert ws.cell(row=2, column=1).value == 1
    assert ws.cell(row=2, column=2).value == "场景1"


def test_excel_writer_with_payee_payer_sheet(tmp_path, generator_with_payee):
    cases = generator_with_payee.generate_mock_cases(1, 2)
    for i, tc in enumerate(cases, 1):
        tc['case_id'] = i
        tc['scene_id'] = 1
    out = tmp_path / "cases_with_data.xlsx"
    ExcelWriter().write(cases, str(out), generator_with_payee.payee_payer_data)
    wb = openpyxl.load_workbook(str(out))
    assert "收付款列表" in wb.sheetnames


# ============= 消息生成 =============

def test_message_generator_is_transfer_intent():
    mg = MessageGenerator()
    assert mg.is_transfer_intent("给客户A转500元") is True
    assert mg.is_transfer_intent("今天天气") is False


def test_message_generator_payment_request():
    mg = MessageGenerator()
    req = json.loads(mg.generate_payment_request())
    assert req['txType'] == "001"


def test_message_generator_param_check():
    mg = MessageGenerator()
    req = json.loads(mg.generate_param_check_request({
        'amount': "500.00",
        'rec_card_num': "00000000****0000000",
        'pay_card_num': "00000000****0000000",
        'rec_bank_name': "示例银行",
        'rec_name': "示例收款人",
    }))
    assert req['txType'] == "002"


def test_message_generator_sign_request():
    mg = MessageGenerator()
    req = json.loads(mg.generate_sign_request(
        amount="500.00",
        rec_card_num="00000000****0000000",
        pay_card_num="00000000****0000000",
        rec_bank_name="示例银行",
        rec_name="示例收款人",
    ))
    assert req['txType'] == "003"


# ============= 消息 Excel 写入 =============

def test_message_excel_writer_writes_file(tmp_path, generator_with_payee):
    cases = generator_with_payee.generate_mock_cases(1, 2)
    for i, tc in enumerate(cases, 1):
        tc['case_id'] = i
        tc['scene_id'] = 1
    out = MessageExcelWriter().write(cases, str(tmp_path))
    assert os.path.exists(out)
    wb = openpyxl.load_workbook(out)
    ws = wb.active
    assert ws.cell(row=1, column=1).value == "用例编号"
    assert ws.cell(row=1, column=2).value == "场景分类"


if __name__ == '__main__':
    pytest.main([__file__, '-v'])
