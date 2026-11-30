# -*- coding: utf-8 -*-
"""
端到端测试 - test-case-generate 项目完整流程

覆盖：
- main.py CLI 子进程生成基础测试用例 Excel
- TestCaseGeneratorFromInput 输入分类、对话生成、Excel 写出
- GenerateWithMessage 报文注入与 Excel 写出
- web/index.html 静态前端关键元素
- 主流程串联（基础用例 + 报文用例）

执行方式（Windows）：
    cd /path/to/testcase
    python -m pytest test-case-generate\\e2e\\test_e2e.py -v

说明：LLM SDK 未安装时自动回退 mock，测试关注管道而非 LLM 质量。
"""
import importlib.util
import json
import re
import os
import subprocess
import sys
from pathlib import Path

import openpyxl
import pytest

PROJECT_DIR = os.path.abspath(os.path.join(
    os.path.dirname(__file__), '..', '..', '..', 'tools', 'test-case-generate'))


def _ensure_tcg_imports() -> None:
    # generate_from_input.py 与 src/ 包均位于 PROJECT_DIR
    gen_path = Path(PROJECT_DIR) / "generate_from_input.py"
    if "generate_from_input" not in sys.modules and gen_path.is_file():
        spec = importlib.util.spec_from_file_location("generate_from_input", gen_path)
        if spec is None or spec.loader is None:
            raise ImportError("cannot load generate_from_input")
        mod = importlib.util.module_from_spec(spec)
        sys.modules["generate_from_input"] = mod
        spec.loader.exec_module(mod)
    src_pkg = Path(PROJECT_DIR) / "src"
    if "src" not in sys.modules and src_pkg.is_dir():
        init = src_pkg / "__init__.py"
        spec = importlib.util.spec_from_file_location(
            "src",
            init if init.is_file() else None,
            submodule_search_locations=[str(src_pkg)],
        )
        mod = importlib.util.module_from_spec(spec)
        sys.modules["src"] = mod
        if spec.loader is not None and init.is_file():
            spec.loader.exec_module(mod)


_ensure_tcg_imports()

from generate_from_input import TestCaseGeneratorFromInput


def run_main(args, cwd=PROJECT_DIR):
    """以子进程方式运行 main.py"""
    return subprocess.run(
        [sys.executable, 'main.py'] + args,
        cwd=cwd, capture_output=True, text=True,
        encoding='utf-8', errors='replace', timeout=120,
    )


def make_payee_payer_json(tmp_path: Path) -> str:
    """生成收付款列表 JSON 并返回路径"""
    from src.payee_generator import PayeePayerGenerator
    gen = PayeePayerGenerator()
    data = gen.generate(15, 5)
    json_path = str(tmp_path / "payee_payer.json")
    with open(json_path, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    return json_path


# ============= 1. main.py 子进程生成基础 Excel =============

def test_main_generates_basic_excel(tmp_path):
    out_xlsx = str(tmp_path / "basic.xlsx")
    result = run_main([
        '-n', '20',
        '-r', 'docs/transfer-remittance-flow-details.md',
        '-s', 'docs/scenario-classification.md',
        '-o', out_xlsx,
        '--save-payee-payer',
    ])
    assert result.returncode == 0, f"main.py 失败:\n{result.stdout}\n{result.stderr}"
    assert os.path.exists(out_xlsx), "basic.xlsx 未生成"

    wb = openpyxl.load_workbook(out_xlsx)
    assert "测试用例" in wb.sheetnames, "缺少 测试用例 sheet"
    ws = wb["测试用例"]
    headers = [c.value for c in ws[1]]
    assert "用例编号" in headers, f"表头缺少 用例编号: {headers}"
    assert "场景分类" in headers, f"表头缺少 场景分类: {headers}"

    data_rows = [row for row in ws.iter_rows(min_row=2, values_only=True) if row[0] is not None]
    assert len(data_rows) >= 20, f"期望至少 20 行数据，实际 {len(data_rows)}"

    pp_files = list(Path(PROJECT_DIR, "output").glob("payee_payer_*.json"))
    assert pp_files, "payee_payer JSON 未保存"

    wb.close()


# ============= 2. classify_input 分类 =============

def test_generate_from_input_classifies_transfer(tmp_path):
    pp_json = make_payee_payer_json(tmp_path)
    gen = TestCaseGeneratorFromInput(pp_json)

    transfer_input = "用储蓄卡给客户A转500元"
    res = gen.classify_input(transfer_input)
    assert res["type"] == "transfer", f"transfer 分类错误: {res}"
    assert res["payee"] is not None, f"payee 未提取: {res}"
    assert res["amount"] == "500", f"金额错误: {res}"
    assert res["payer"] is not None, f"payer 未提取: {res}"

    res2 = gen.classify_input("理财产品怎么样")
    assert res2["type"] == "wealth_management", f"理财分类错误: {res2}"

    res3 = gen.classify_input("储蓄卡余额")
    assert res3["type"] == "balance_query", f"余额查询分类错误: {res3}"


# ============= 3. generate_dialogue 生成对话 =============

def test_generate_from_input_produces_dialogue(tmp_path):
    pp_json = make_payee_payer_json(tmp_path)
    gen = TestCaseGeneratorFromInput(pp_json)

    user_input = "用储蓄卡给客户A转500元"
    classification = gen.classify_input(user_input)
    dialogue = gen.generate_dialogue(user_input, classification)

    assert isinstance(dialogue, list), "dialogue 应为列表"
    assert len(dialogue) >= 2, f"对话轮次不足: {len(dialogue)}"
    last_system = dialogue[-1].get("system", "")
    assert "转账成功" in last_system or "取消" in last_system, \
        f"末轮系统回复未含转账成功/取消: {last_system}"


# ============= 4. generate_all 写出 Excel =============

def test_generate_from_input_writes_excel(tmp_path):
    pp_json = make_payee_payer_json(tmp_path)
    input_xlsx = str(tmp_path / "input.xlsx")
    output_xlsx = str(tmp_path / "out_from_input.xlsx")

    wb = openpyxl.Workbook()
    ws = wb.active
    ws.append(["用户输入"])
    inputs = [
        "用储蓄卡给客户A转500元",
        "理财产品怎么样",
        "储蓄卡余额",
        "给客户B转1000元",
        "我要转账",
    ]
    for text in inputs:
        ws.append([text])
    wb.save(input_xlsx)
    wb.close()

    gen = TestCaseGeneratorFromInput(pp_json)
    gen.generate_all(input_xlsx, output_xlsx)

    assert os.path.exists(output_xlsx), "输出 Excel 未生成"
    wb = openpyxl.load_workbook(output_xlsx)
    ws = wb["测试用例"]
    rows = [row for row in ws.iter_rows(min_row=2, values_only=True) if row[0] is not None]
    assert len(rows) == 5, f"期望 5 行用例，实际 {len(rows)}"
    wb.close()


# ============= 5. GenerateWithMessage 注入报文 =============

def test_generate_with_message_adds_messages(tmp_path):
    basic_xlsx = str(tmp_path / "basic_for_msg.xlsx")

    result = run_main([
        '-n', '10',
        '-r', 'docs/transfer-remittance-flow-details.md',
        '-s', 'docs/scenario-classification.md',
        '-o', basic_xlsx,
        '--save-payee-payer',
    ])
    assert result.returncode == 0, f"main.py 失败:\n{result.stdout}\n{result.stderr}"
    assert os.path.exists(basic_xlsx), "基础用例 Excel 未生成"

    pp_files = sorted(
        Path(PROJECT_DIR, "output").glob("payee_payer_*.json"),
        key=lambda p: p.stat().st_mtime,
    )
    assert pp_files, "未找到 payee_payer JSON"
    pp_json = str(pp_files[-1])

    gwm_path = Path(PROJECT_DIR) / "generate_with_message.py"
    gwm_spec = importlib.util.spec_from_file_location("generate_with_message", gwm_path)
    if gwm_spec is None or gwm_spec.loader is None:
        raise ImportError("cannot load generate_with_message")
    gwm_mod = importlib.util.module_from_spec(gwm_spec)
    gwm_spec.loader.exec_module(gwm_mod)
    generate_with_message_cls = gwm_mod.GenerateWithMessage
    out_dir = str(tmp_path / "msg_out")
    gen = generate_with_message_cls(basic_xlsx, pp_json, out_dir)
    output_file = gen.generate()

    assert os.path.exists(output_file), f"报文用例文件未生成: {output_file}"
    wb = openpyxl.load_workbook(output_file)
    assert "测试用例" in wb.sheetnames, "缺少 测试用例 sheet"
    ws = wb["测试用例"]

    found_txtype = False
    for row in ws.iter_rows(min_row=2, values_only=True):
        for cell in row:
            if cell and isinstance(cell, str) and "txType" in cell:
                found_txtype = True
                break
        if found_txtype:
            break
    wb.close()
    assert found_txtype, "未找到含 txType 的报文单元格"


# ============= 6. process_dialogue 注入报文 =============

def test_generate_with_message_process_dialogue(tmp_path):
    pp_json = make_payee_payer_json(tmp_path)
    with open(pp_json, 'r', encoding='utf-8') as f:
        pp_data = json.load(f)

    payees = [{
        "name": p.get("payeeName", ""),
        "alias": p.get("aliasName", ""),
        "card_num": p.get("recCardID", ""),
        "bank_name": p.get("recBankName", ""),
        "bank_code": p.get("recBankNo", ""),
        "pinyin": p.get("pinyin", ""),
    } for p in pp_data.get("payeeInfoList", [])]
    payers = [{
        "name": p.get("cardAlias", ""),
        "card_alias": p.get("cardAlias", ""),
        "card_num": p.get("cardNum", ""),
        "bank_code": p.get("bankCode", ""),
    } for p in pp_data.get("payCardInfoList", [])]

    dialogue = [
        {"user": "给客户A转500元", "system": "请问您要使用哪个账户付款？"},
        {"user": "储蓄卡", "system": "请确认您的转账信息"},
        {"user": "确认转账", "system": "转账成功"},
    ]

    gwm_path = Path(PROJECT_DIR) / "generate_with_message.py"
    gwm_spec = importlib.util.spec_from_file_location("generate_with_message", gwm_path)
    if gwm_spec is None or gwm_spec.loader is None:
        raise ImportError("cannot load generate_with_message")
    gwm_mod = importlib.util.module_from_spec(gwm_spec)
    gwm_spec.loader.exec_module(gwm_mod)
    generate_with_message_cls = gwm_mod.GenerateWithMessage
    gen = generate_with_message_cls(pp_json, pp_json, str(tmp_path / "pd_out"))
    new_dialogue = gen.process_dialogue(dialogue, payees, payers)

    assert isinstance(new_dialogue, list), "返回应为列表"
    assert len(new_dialogue) >= len(dialogue), "注入后对话不应变短"

    msg_entries = [t for t in new_dialogue if "message_request" in t or "message_response" in t]
    assert msg_entries, "未注入 message_request/message_response"

    txtypes = set()
    for t in msg_entries:
        for key in ("message_request", "message_response"):
            val = t.get(key, "")
            if isinstance(val, str) and "txType" in val:
                m = re.search(r'"txType"\s*:\s*"(\d+)"', val)
                if m:
                    txtypes.add(m.group(1))
    assert txtypes & {"001", "002", "003"}, \
        f"未找到 txType 001/002/003: {txtypes}"


# ============= 7. web/index.html 静态检查 =============

def test_web_html_exists_and_has_ui():
    html_path = Path(PROJECT_DIR, "web", "index.html")
    assert html_path.exists(), f"web/index.html 不存在: {html_path}"
    text = html_path.read_text(encoding='utf-8')
    assert "测试用例生成工具" in text, "缺少标题 测试用例生成工具"
    assert "mode-btn" in text, "缺少 mode-btn 元素"
    assert "generate-btn" in text, "缺少 generate-btn 元素"
    assert "switchPage" in text, "缺少 switchPage 函数"


# ============= 8. 全流程串联 =============

def test_full_pipeline_basic_then_message(tmp_path):
    basic_xlsx = str(tmp_path / "pipeline_basic.xlsx")

    result = run_main([
        '-n', '10',
        '-r', 'docs/transfer-remittance-flow-details.md',
        '-s', 'docs/scenario-classification.md',
        '-o', basic_xlsx,
        '--save-payee-payer',
    ])
    assert result.returncode == 0, f"main.py 失败:\n{result.stdout}\n{result.stderr}"
    assert os.path.exists(basic_xlsx), "基础用例未生成"

    wb = openpyxl.load_workbook(basic_xlsx)
    ws = wb["测试用例"]
    basic_rows = [r for r in ws.iter_rows(min_row=2, values_only=True) if r[0] is not None]
    assert len(basic_rows) >= 10, f"基础用例期望至少 10 行，实际 {len(basic_rows)}"
    basic_count = len(basic_rows)
    wb.close()

    pp_files = sorted(
        Path(PROJECT_DIR, "output").glob("payee_payer_*.json"),
        key=lambda p: p.stat().st_mtime,
    )
    assert pp_files, "未找到 payee_payer JSON"
    pp_json = str(pp_files[-1])

    gwm_path = Path(PROJECT_DIR) / "generate_with_message.py"
    gwm_spec = importlib.util.spec_from_file_location("generate_with_message", gwm_path)
    if gwm_spec is None or gwm_spec.loader is None:
        raise ImportError("cannot load generate_with_message")
    gwm_mod = importlib.util.module_from_spec(gwm_spec)
    gwm_spec.loader.exec_module(gwm_mod)
    generate_with_message_cls = gwm_mod.GenerateWithMessage
    out_dir = str(tmp_path / "pipeline_msg_out")
    gen = generate_with_message_cls(basic_xlsx, pp_json, out_dir)
    msg_file = gen.generate()

    assert os.path.exists(msg_file), "报文用例未生成"
    wb = openpyxl.load_workbook(msg_file)
    ws = wb["测试用例"]
    msg_rows = [r for r in ws.iter_rows(min_row=2, values_only=True) if r[0] is not None]
    assert len(msg_rows) == basic_count, \
        f"报文用例数 {len(msg_rows)} 应等于基础用例数 {basic_count}"

    case_ids = [r[0] for r in msg_rows]
    assert case_ids == list(range(1, basic_count + 1)), \
        f"用例编号不连续: {case_ids}"
    wb.close()


if __name__ == '__main__':
    pytest.main([__file__, '-v'])
