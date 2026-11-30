# -*- coding: utf-8 -*-
"""智能陪练测试报告生成器：运行全部测试用例并生成专业 HTML 报告。"""

import io
import json
import logging
import os
import sys
import time
from contextlib import redirect_stdout, redirect_stderr
from datetime import datetime, timezone
from pathlib import Path

import pytest

logger = logging.getLogger(__name__)

# ── 配置 ──
BASE_DIR = Path(__file__).resolve().parent
DRYRUN_DIR = BASE_DIR.parent / "dryrun"
REPORT_DIR = BASE_DIR / "reports"
REPORT_DIR.mkdir(exist_ok=True)

# ── 模块映射表：测试文件 → 模块名、功能描述、源码位置 ──
MODULE_MAP = {
    # UT 模块
    "test_customer_profile": {
        "module": "客户画像",
        "source": "web_app.py L1295-1440",
        "desc": "客户画像 CRUD 校验：对象非空、name 非空、conversation_id 正则安全、存在性检查",
    },
    "test_chat_history": {
        "module": "聊天记录",
        "source": "web_app.py L1020-1044",
        "desc": "聊天记录文件名生成（ongoing/finished）+ 数据格式化（空数据过滤、字段提取）",
    },
    "test_knowledge_file": {
        "module": "知识文件管理",
        "source": "web_app.py L1807-1868, L181-210",
        "desc": "知识文件保存：扩展名移除、特殊字符替换、路径遍历防护、空文件名拒绝",
    },
    "test_config_management": {
        "module": "配置管理",
        "source": "web_app.py L72-180",
        "desc": "NLP/IAM 配置管理：apiKey 提取与存储、IAM 字段提取与键名前缀映射",
    },
    "test_file_upload": {
        "module": "文件上传",
        "source": "web_app.py L473-509",
        "desc": "文件上传校验：文件缺失拒绝、空文件名拒绝、默认值填充、自定义值保留",
    },
    "test_chat_analysis": {
        "module": "聊天分析保存",
        "source": "web_app.py L212-260",
        "desc": "聊天分析结果保存：字段提取、默认 stage、追加保留已有数据、非列表重置",
    },
    "test_flywheel": {
        "module": "飞轮保存",
        "source": "web_app.py L1645-1667",
        "desc": "飞轮数据保存：字段提取、记录构建、goodcase/badcase 校验、记录追加",
    },
    # E2E 模块
    "test_case_002": {
        "module": "客户画像",
        "source": "GET/POST/PUT/DELETE /api/customer_profiles",
        "desc": "客户画像 CRUD 全流程：创建→查询→更新→删除",
    },
    "test_case_003": {
        "module": "聊天记录保存",
        "source": "POST /api/save_chat_history",
        "desc": "全量保存聊天记录，验证 success=true 和保存成功消息",
    },
    "test_case_004": {
        "module": "聊天记录获取",
        "source": "GET /api/get_chat_history",
        "desc": "先保存记录再 GET 查询，验证 chat_data 返回为列表",
    },
    "test_case_005": {
        "module": "AI对话",
        "source": "POST /api/exam_chat (SSE)",
        "desc": "exam_chat 流式对话接口，验证 HTTP 200 状态码（AI 内容动态，宽松断言）",
    },
    "test_case_006": {
        "module": "话术推荐",
        "source": "POST /api/recommend_chat (SSE)",
        "desc": "recommend_chat SSE 流式推荐，验证流式完成或有 chunk 输出",
    },
    "test_case_007": {
        "module": "阶段点评",
        "source": "POST /api/stage_feedback (异步)",
        "desc": "异步阶段点评接口，验证 HTTP 200 + 返回 filename 用于轮询",
    },
    "test_case_008": {
        "module": "配置管理",
        "source": "GET/POST /api/get_nlp_config + /api/save_nlp_config + GET /api/get_iam_config",
        "desc": "NLP 配置保存→回读验证 model 字段一致",
    },
    "test_case_009": {
        "module": "聊天分析保存",
        "source": "POST /api/save_chat_analysis",
        "desc": "聊天分析结果保存到 history_chat，验证 success=true + 消息字段",
    },
    "test_case_010": {
        "module": "知识文件管理",
        "source": "GET /api/get_knowledge_files + POST /api/save_knowledge_file + POST /api/delete_knowledge_file",
        "desc": "知识文件保存→读取内容验证",
    },
}


def _lookup_module_info(test_nodeid: str) -> dict:
    """从 nodeid 提取模块信息。"""
    for key, mod_info in MODULE_MAP.items():
        if key in test_nodeid:
            return mod_info
    return {"module": "", "source": "", "desc": ""}


# ── 运行测试 ──
logger.info("=" * 60)
logger.info("  智能陪练测试报告生成器")
logger.info("=" * 60)
logger.info("")

# 确保服务在运行
logger.info("[1/4] 检查 Flask 服务...")
try:
    import requests
    try:
        r = requests.get("http://127.0.0.1:5000/login.html", timeout=5)
        if r.status_code == 200:
            logger.info("  -> 服务运行中")
        else:
            logger.warning(f"  -> 服务异常，状态码: {r.status_code}")
    except Exception:
        logger.warning("  -> 服务未启动，E2E 测试将跳过")
except ImportError:
    logger.warning("  -> requests 未安装")

# 运行 pytest 并收集 JSON 结果
logger.info("")
logger.info("[2/4] 运行全部测试用例...")

timestamp_str = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
json_report = REPORT_DIR / f"results_{timestamp_str}.json"

# 使用 pytest 库直接调用，避免 subprocess 安全风险
_pytest_args = [
    str(BASE_DIR),
    "-v",
    "--json-report",
    f"--json-report-file={json_report}",
    "--tb=short",
    "--timeout=120",
]

_stdout_buf = io.StringIO()
_stderr_buf = io.StringIO()
with redirect_stdout(_stdout_buf), redirect_stderr(_stderr_buf):
    _exit_code = pytest.main(_pytest_args)


class _Result:
    stdout = _stdout_buf.getvalue()
    stderr = _stderr_buf.getvalue()
    returncode = _exit_code

result = _Result()

logger.info(result.stdout[-2000:] if len(result.stdout) > 2000 else result.stdout)
if result.returncode not in (0, 1):
    logger.error(f"STDERR: {result.stderr[-1000:]}")

# ── 解析结果 ──
logger.info("")
logger.info("[3/4] 解析测试结果...")

with open(json_report, "r", encoding="utf-8") as f:
    report_data = json.load(f)

tests = report_data.get("tests", [])
summary = {
    "total": report_data.get("summary", {}).get("total", len(tests)),
    "passed": report_data.get("summary", {}).get("passed", 0),
    "failed": report_data.get("summary", {}).get("failed", 0),
    "skipped": report_data.get("summary", {}).get("skipped", 0),
    "error": report_data.get("summary", {}).get("error", 0),
    "duration": report_data.get("duration", 0),
    "collected": report_data.get("summary", {}).get("collected", len(tests)),
}

# E2E manifest
case_meta = {}
manifest_path = BASE_DIR / "e2e" / "cases_manifest.json"
if manifest_path.exists():
    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)
        for c in manifest.get("cases", []):
            case_meta[c["case_id"]] = c

# 分类用例 + 补充模块信息
for t in tests:
    nodeid = t.get("nodeid", "")
    info = _lookup_module_info(nodeid)
    t["module_name"] = info.get("module", "")
    t["source_loc"] = info.get("source", "")
    t["func_desc"] = info.get("desc", "")

    # 提取 case_id
    if "test-case-" in nodeid:
        parts = nodeid.split("test-case-")
        if len(parts) > 1:
            case_id_raw = parts[1].split("/")[0].split("-")[0].lstrip("0") or "0"
            t["case_id"] = parts[1].split("/")[0]
            t["case_meta"] = case_meta.get(case_id_raw, {})
        else:
            t["case_id"] = ""
            t["case_meta"] = {}
    else:
        t["case_id"] = ""
        t["case_meta"] = {}

    # 确定 test_type
    if "/e2e/" in nodeid:
        t["test_type"] = "E2E"
    elif "/ut/" in nodeid:
        t["test_type"] = "UT"
    else:
        t["test_type"] = "Other"

    # 提取测试函数名
    t["func_name"] = nodeid.split("::")[-1] if "::" in nodeid else nodeid

# ── 按模块统计 ──
module_stats = {}
for t in tests:
    mod = t.get("module_name", "未分类")
    if mod not in module_stats:
        module_stats[mod] = {"total": 0, "passed": 0, "failed": 0, "skipped": 0}
    module_stats[mod]["total"] += 1
    outcome = t.get("outcome", "")
    if outcome == "passed":
        module_stats[mod]["passed"] += 1
    elif outcome == "failed":
        module_stats[mod]["failed"] += 1
    else:
        module_stats[mod]["skipped"] += 1

# ── 生成 HTML ──
logger.info("")
logger.info("[4/4] 生成 HTML 报告...")

total = summary["total"]
passed = summary["passed"]
failed = summary["failed"]
skipped = summary["skipped"]
errors = summary.get("error", 0)
pass_rate = (passed / total * 100) if total > 0 else 0
duration = summary["duration"]

now_str = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")

env_info = report_data.get("environment", {})
py_version = env_info.get("Python", "3.x")
platform_info = env_info.get("Platform", "Unknown")

e2e_tests = [t for t in tests if t["test_type"] == "E2E"]
ut_tests = [t for t in tests if t["test_type"] == "UT"]

e2e_pass = sum(1 for t in e2e_tests if t.get("outcome") == "passed")
e2e_fail = sum(1 for t in e2e_tests if t.get("outcome") == "failed")
e2e_skip = sum(1 for t in e2e_tests if t.get("outcome") in ("skipped", "xfailed"))
e2e_total = len(e2e_tests)

ut_pass = sum(1 for t in ut_tests if t.get("outcome") == "passed")
ut_fail = sum(1 for t in ut_tests if t.get("outcome") == "failed")
ut_skip = sum(1 for t in ut_tests if t.get("outcome") in ("skipped", "xfailed"))
ut_total = len(ut_tests)


def status_badge(test_outcome):
    colors = {
        "passed": ("#28a745", "PASSED"),
        "failed": ("#dc3545", "FAILED"),
        "skipped": ("#ffc107", "SKIPPED"),
        "xfailed": ("#ffc107", "XFAIL"),
        "error": ("#dc3545", "ERROR"),
    }
    color, label = colors.get(test_outcome, ("#6c757d", test_outcome.upper()))
    return f'<span class="badge" style="background:{color}">{label}</span>'


def escape_html(text):
    if not text:
        return ""
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")


# 生成模块统计行
module_rows_html = ""
for mod_name, stats in sorted(module_stats.items()):
    mod_pass_rate = (stats["passed"] / stats["total"] * 100) if stats["total"] > 0 else 0
    bar_pass = stats["passed"] / max(stats["total"], 1) * 100
    bar_fail = stats["failed"] / max(stats["total"], 1) * 100
    bar_skip = stats["skipped"] / max(stats["total"], 1) * 100
    module_rows_html += f"""
    <tr>
        <td class="col-mod-name">{escape_html(mod_name)}</td>
        <td class="col-mod-total">{stats['total']}</td>
        <td class="col-mod-pass" style="color:#28a745;font-weight:600">{stats['passed']}</td>
        <td class="col-mod-fail" style="color:#dc3545;font-weight:600">{stats['failed']}</td>
        <td class="col-mod-skip" style="color:#ffc107;font-weight:600">{stats['skipped']}</td>
        <td class="col-mod-rate">{mod_pass_rate:.0f}%</td>
        <td class="col-mod-bar">
            <div class="mini-bar">
                <div class="mini-seg mini-pass" style="width:{bar_pass:.0f}%"></div>
                <div class="mini-seg mini-fail" style="width:{bar_fail:.0f}%"></div>
                <div class="mini-seg mini-skip" style="width:{bar_skip:.0f}%"></div>
            </div>
        </td>
    </tr>"""

# 生成用例行
rows_html = ""
for i, t in enumerate(tests, 1):
    outcome = t.get("outcome", "unknown")
    nodeid = t.get("nodeid", "")
    func_name = t.get("func_name", nodeid)
    case_id = t.get("case_id", "")
    test_type = t.get("test_type", "")
    duration_s = t.get("duration", 0)
    call_info = t.get("call", {})
    long_repr = call_info.get("longrepr", "") if call_info else ""

    module_name = t.get("module_name", "")
    source_loc = t.get("source_loc", "")
    func_desc = t.get("func_desc", "")

    # 跳过原因
    skip_reason = ""
    if outcome in ("skipped", "xfailed"):
        skip_info = t.get("call", {}).get("longrepr") or t.get("setup", {}).get("longrepr", "")
        if "skip" in str(skip_info).lower():
            for line in str(skip_info).split("\n"):
                if "Skipped" in line or "skip" in line.lower():
                    skip_reason = line.strip()
                    break
            if not skip_reason:
                skip_reason = "条件不满足，自动跳过"

    row_class = "row-" + ("pass" if outcome == "passed" else "fail" if outcome == "failed" else "skip")

    rows_html += f"""
    <tr class="{row_class}">
        <td class="col-num">{i}</td>
        <td class="col-type"><span class="tag-{test_type.lower()}">{test_type}</span></td>
        <td class="col-case">{escape_html(case_id)}</td>
        <td class="col-module" title="{escape_html(source_loc)}">{escape_html(module_name)}</td>
        <td class="col-source" title="{escape_html(func_desc)}">{escape_html(source_loc)}</td>
        <td class="col-func" title="{escape_html(func_name)}">{escape_html(func_name)}</td>
        <td class="col-desc" title="{escape_html(func_desc)}">{escape_html(func_desc)}</td>
        <td class="col-status">{status_badge(outcome)}</td>
        <td class="col-time">{duration_s:.3f}s</td>
        <td class="col-reason">{escape_html(skip_reason) if skip_reason else (escape_html(long_repr[:200]) if long_repr else "&mdash;")}</td>
    </tr>"""

# 模块列表用于筛选按钮
module_filter_btns = ""
for mod_name in sorted(module_stats.keys()):
    count = module_stats[mod_name]["total"]
    safe = mod_name.replace(" ", "_").replace("/", "_")
    module_filter_btns += (
        f'<button class="filter-btn" onclick="filterRows(\'mod_{safe}\')">'
        f'{escape_html(mod_name)} ({count})</button>\n'
    )

html_content = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>智能陪练测试报告 - {now_str}</title>
    <style>
        * {{ margin: 0; padding: 0; box-sizing: border-box; }}
        body {{ font-family: "Segoe UI", "Microsoft YaHei", sans-serif; background: #f0f2f5; color: #333; line-height: 1.6; }}
        .container {{ max-width: 1400px; margin: 0 auto; padding: 24px; }}

        /* 头部 */
        .header {{ background: linear-gradient(135deg, #667eea 0%, #764ba2 100%); color: #fff; padding: 40px 32px; border-radius: 12px; margin-bottom: 24px; box-shadow: 0 4px 20px rgba(0,0,0,0.15); }}
        .header h1 {{ font-size: 28px; margin-bottom: 8px; }}
        .header .subtitle {{ font-size: 14px; opacity: 0.9; }}
        .header .meta {{ display: flex; gap: 32px; margin-top: 20px; font-size: 13px; opacity: 0.85; flex-wrap: wrap; }}
        .header .meta span {{ display: inline-flex; align-items: center; gap: 6px; }}

        /* 汇总卡片 */
        .summary-cards {{ display: grid; grid-template-columns: repeat(5, 1fr); gap: 16px; margin-bottom: 24px; }}
        .card {{ background: #fff; border-radius: 10px; padding: 20px; text-align: center; box-shadow: 0 2px 8px rgba(0,0,0,0.06); transition: transform 0.2s; }}
        .card:hover {{ transform: translateY(-2px); box-shadow: 0 4px 16px rgba(0,0,0,0.12); }}
        .card .num {{ font-size: 32px; font-weight: 700; margin: 4px 0; }}
        .card .label {{ font-size: 12px; color: #888; text-transform: uppercase; letter-spacing: 0.5px; }}
        .card-total .num {{ color: #333; }}
        .card-pass .num {{ color: #28a745; }}
        .card-fail .num {{ color: #dc3545; }}
        .card-skip .num {{ color: #ffc107; }}
        .card-rate .num {{ color: #667eea; }}

        /* 进度条 */
        .progress-section {{ background: #fff; border-radius: 10px; padding: 24px; margin-bottom: 24px; box-shadow: 0 2px 8px rgba(0,0,0,0.06); }}
        .progress-section h2 {{ font-size: 16px; margin-bottom: 16px; color: #555; }}
        .progress-bar {{ height: 24px; border-radius: 12px; overflow: hidden; display: flex; background: #e9ecef; }}
        .progress-bar .seg {{ height: 100%; display: flex; align-items: center; justify-content: center; font-size: 11px; font-weight: 600; color: #fff; min-width: 30px; transition: width 0.5s; }}
        .seg-pass {{ background: #28a745; }}
        .seg-fail {{ background: #dc3545; }}
        .seg-skip {{ background: #ffc107; color: #333; }}
        .progress-labels {{ display: flex; justify-content: space-between; margin-top: 8px; font-size: 12px; color: #888; }}

        /* 分组统计 */
        .group-stats {{ display: grid; grid-template-columns: 1fr 1fr; gap: 16px; margin-bottom: 24px; }}
        .group-card {{ background: #fff; border-radius: 10px; padding: 20px; box-shadow: 0 2px 8px rgba(0,0,0,0.06); }}
        .group-card h3 {{ font-size: 14px; color: #555; margin-bottom: 12px; padding-bottom: 8px; border-bottom: 1px solid #eee; }}
        .group-card .stat-row {{ display: flex; justify-content: space-between; padding: 6px 0; font-size: 13px; }}
        .group-card .stat-row .val {{ font-weight: 600; }}

        /* 模块统计表 */
        .module-section {{ background: #fff; border-radius: 10px; padding: 24px; margin-bottom: 24px; box-shadow: 0 2px 8px rgba(0,0,0,0.06); overflow-x: auto; }}
        .module-section h2 {{ font-size: 16px; margin-bottom: 16px; color: #555; }}
        .module-table {{ width: 100%; border-collapse: collapse; font-size: 13px; }}
        .module-table thead th {{ background: #f8f9fa; padding: 10px 8px; text-align: left; border-bottom: 2px solid #dee2e6; color: #6c757d; font-weight: 600; white-space: nowrap; }}
        .module-table tbody tr {{ border-bottom: 1px solid #f1f1f1; }}
        .module-table tbody tr:hover {{ background: #f8f9fa; }}
        .module-table td {{ padding: 8px; }}
        .col-mod-name {{ font-weight: 600; }}
        .col-mod-total, .col-mod-pass, .col-mod-fail, .col-mod-skip, .col-mod-rate {{ text-align: center; }}
        .mini-bar {{ height: 8px; border-radius: 4px; overflow: hidden; display: flex; background: #e9ecef; min-width: 100px; }}
        .mini-seg {{ height: 100%; }}
        .mini-pass {{ background: #28a745; }}
        .mini-fail {{ background: #dc3545; }}
        .mini-skip {{ background: #ffc107; }}

        /* 用例表格 */
        .table-section {{ background: #fff; border-radius: 10px; padding: 24px; box-shadow: 0 2px 8px rgba(0,0,0,0.06); overflow-x: auto; }}
        .table-section h2 {{ font-size: 16px; margin-bottom: 16px; color: #555; }}
        table {{ width: 100%; border-collapse: collapse; font-size: 13px; }}
        thead th {{ background: #f8f9fa; padding: 10px 8px; text-align: left; border-bottom: 2px solid #dee2e6; color: #6c757d; font-weight: 600; white-space: nowrap; }}
        tbody tr {{ border-bottom: 1px solid #f1f1f1; transition: background 0.15s; }}
        tbody tr:hover {{ background: #f8f9fa; }}
        td {{ padding: 8px; vertical-align: top; }}
        .col-num {{ width: 36px; text-align: center; color: #aaa; }}
        .col-type {{ width: 50px; }}
        .col-case {{ width: 60px; font-family: monospace; }}
        .col-module {{ width: 90px; font-weight: 600; }}
        .col-source {{ width: 120px; font-family: monospace; font-size: 11px; color: #6c757d; }}
        .col-func {{ max-width: 180px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-family: monospace; font-size: 12px; }}
        .col-desc {{ max-width: 220px; font-size: 12px; color: #555; }}
        .col-status {{ width: 80px; }}
        .col-time {{ width: 65px; text-align: right; font-family: monospace; color: #888; }}
        .col-reason {{ max-width: 180px; font-size: 11px; color: #888; word-break: break-word; }}

        .badge {{ display: inline-block; padding: 2px 8px; border-radius: 4px; font-size: 11px; font-weight: 600; color: #fff; }}
        .tag-e2e {{ display: inline-block; padding: 1px 6px; border-radius: 3px; font-size: 10px; font-weight: 600; background: #e3f2fd; color: #1976d2; }}
        .tag-ut {{ display: inline-block; padding: 1px 6px; border-radius: 3px; font-size: 10px; font-weight: 600; background: #f3e5f5; color: #7b1fa2; }}

        .row-pass .col-status {{ opacity: 0.8; }}
        .row-fail {{ background: #fff5f5; }}
        .row-skip {{ opacity: 0.65; }}

        /* 筛选 */
        .filter-bar {{ display: flex; gap: 8px; margin-bottom: 16px; flex-wrap: wrap; }}
        .filter-btn {{ padding: 4px 12px; border: 1px solid #ddd; border-radius: 6px; background: #fff; cursor: pointer; font-size: 12px; transition: all 0.2s; }}
        .filter-btn:hover {{ border-color: #667eea; }}
        .filter-btn.active {{ background: #667eea; color: #fff; border-color: #667eea; }}

        /* 页脚 */
        .footer {{ text-align: center; padding: 20px; color: #aaa; font-size: 12px; }}
    </style>
</head>
<body>
<div class="container">

    <!-- 头部 -->
    <div class="header">
        <h1>智能陪练测试报告</h1>
        <div class="subtitle">Intelligent Training Assistant - Test Report</div>
        <div class="meta">
            <span>&#128197; {now_str}</span>
            <span>&#9201; 总耗时 {duration:.2f}s</span>
            <span>&#128187; {platform_info}</span>
            <span>&#128013; Python {py_version}</span>
            <span>&#128203; 用例数 {total}</span>
        </div>
    </div>

    <!-- 汇总卡片 -->
    <div class="summary-cards">
        <div class="card card-total"><div class="label">Total</div><div class="num">{total}</div></div>
        <div class="card card-pass"><div class="label">Passed</div><div class="num">{passed}</div></div>
        <div class="card card-fail"><div class="label">Failed</div><div class="num">{failed}</div></div>
        <div class="card card-skip"><div class="label">Skipped</div><div class="num">{skipped}</div></div>
        <div class="card card-rate"><div class="label">Pass Rate</div><div class="num">{pass_rate:.1f}%</div></div>
    </div>

    <!-- 进度条 -->
    <div class="progress-section">
        <h2>通过率可视化</h2>
        <div class="progress-bar">
            <div class="seg seg-pass" style="width: {passed/max(total,1)*100:.1f}%">{passed}</div>
            <div class="seg seg-fail" style="width: {failed/max(total,1)*100:.1f}%">{failed if failed else ''}</div>
            <div class="seg seg-skip" style="width: {skipped/max(total,1)*100:.1f}%">{skipped if skipped else ''}</div>
        </div>
        <div class="progress-labels">
            <span>&#9989; 通过 {passed} ({passed/max(total,1)*100:.1f}%)</span>
            <span>&#10060; 失败 {failed} ({failed/max(total,1)*100:.1f}%)</span>
            <span>&#9888; 跳过 {skipped} ({skipped/max(total,1)*100:.1f}%)</span>
        </div>
    </div>

    <!-- 分组统计 -->
    <div class="group-stats">
        <div class="group-card">
            <h3>E2E 端到端测试</h3>
            <div class="stat-row"><span>总数</span><span class="val">{e2e_total}</span></div>
            <div class="stat-row"><span style="color:#28a745">通过</span><span class="val" style="color:#28a745">{e2e_pass}</span></div>
            <div class="stat-row"><span style="color:#dc3545">失败</span><span class="val" style="color:#dc3545">{e2e_fail}</span></div>
            <div class="stat-row"><span style="color:#ffc107">跳过</span><span class="val" style="color:#ffc107">{e2e_skip}</span></div>
            <div class="stat-row"><span>通过率</span><span class="val">{(e2e_pass/max(e2e_total,1)*100):.1f}%</span></div>
        </div>
        <div class="group-card">
            <h3>UT 单元测试</h3>
            <div class="stat-row"><span>总数</span><span class="val">{ut_total}</span></div>
            <div class="stat-row"><span style="color:#28a745">通过</span><span class="val" style="color:#28a745">{ut_pass}</span></div>
            <div class="stat-row"><span style="color:#dc3545">失败</span><span class="val" style="color:#dc3545">{ut_fail}</span></div>
            <div class="stat-row"><span style="color:#ffc107">跳过</span><span class="val" style="color:#ffc107">{ut_skip}</span></div>
            <div class="stat-row"><span>通过率</span><span class="val">{(ut_pass/max(ut_total,1)*100):.1f}%</span></div>
        </div>
    </div>

    <!-- 模块统计表 -->
    <div class="module-section">
        <h2>模块测试覆盖统计</h2>
        <table class="module-table">
            <thead>
                <tr>
                    <th class="col-mod-name">模块</th>
                    <th class="col-mod-total">总数</th>
                    <th class="col-mod-pass">通过</th>
                    <th class="col-mod-fail">失败</th>
                    <th class="col-mod-skip">跳过</th>
                    <th class="col-mod-rate">通过率</th>
                    <th class="col-mod-bar">可视化</th>
                </tr>
            </thead>
            <tbody>
                {module_rows_html}
            </tbody>
        </table>
    </div>

    <!-- 用例详情表 -->
    <div class="table-section">
        <h2>用例执行详情</h2>
        <div class="filter-bar">
            <button class="filter-btn active" onclick="filterRows('all')">全部 ({total})</button>
            <button class="filter-btn" onclick="filterRows('passed')">通过 ({passed})</button>
            <button class="filter-btn" onclick="filterRows('failed')">失败 ({failed})</button>
            <button class="filter-btn" onclick="filterRows('skipped')">跳过 ({skipped})</button>
            <button class="filter-btn" onclick="filterRows('e2e')">E2E ({e2e_total})</button>
            <button class="filter-btn" onclick="filterRows('ut')">UT ({ut_total})</button>
            {module_filter_btns}
        </div>
        <table id="testTable">
            <thead>
                <tr>
                    <th class="col-num">#</th>
                    <th class="col-type">类型</th>
                    <th class="col-case">用例ID</th>
                    <th class="col-module">测试模块</th>
                    <th class="col-source">源码位置</th>
                    <th class="col-func">测试函数</th>
                    <th class="col-desc">功能描述</th>
                    <th class="col-status">状态</th>
                    <th class="col-time">耗时</th>
                    <th class="col-reason">备注/Skip原因</th>
                </tr>
            </thead>
            <tbody>
                {rows_html}
            </tbody>
        </table>
    </div>

    <div class="footer">
        <p>Generated by 智能陪练测试报告生成器 &middot; {now_str}</p>
    </div>

</div>

<script>
function filterRows(type) {{
    var rows = document.querySelectorAll('#testTable tbody tr');
    rows.forEach(function(row) {{
        var show = false;
        if (type === 'all') {{
            show = true;
        }} else if (type === 'e2e') {{
            show = row.querySelector('.tag-e2e') !== null;
        }} else if (type === 'ut') {{
            show = row.querySelector('.tag-ut') !== null;
        }} else if (type.startsWith('mod_')) {{
            var modName = type.substring(4).replace(/_/g, ' ');
            var cellText = (row.querySelector('.col-module') || {{}}).textContent || '';
            show = cellText.trim() === modName;
        }} else {{
            var badge = row.querySelector('.badge');
            if (badge) {{
                show = badge.textContent.trim().toLowerCase().startsWith(type);
            }}
        }}
        row.style.display = show ? '' : 'none';
    }});
    document.querySelectorAll('.filter-btn').forEach(function(btn) {{
        btn.classList.remove('active');
    }});
    event.target.classList.add('active');
}}
</script>
</body>
</html>"""

# 写入 HTML 文件
html_path = REPORT_DIR / "test_report.html"
with open(html_path, "w", encoding="utf-8") as f:
    f.write(html_content)

html_timestamped = REPORT_DIR / f"test_report_{timestamp_str}.html"
with open(html_timestamped, "w", encoding="utf-8") as f:
    f.write(html_content)

# 清理 JSON 中间文件
json_report.unlink(missing_ok=True)

logger.info("")
logger.info("=" * 60)
logger.info(f"  报告已生成: {html_path}")
logger.info(f"  备份: {html_timestamped}")
logger.info(f"  总计: {total} | 通过: {passed} | 失败: {failed} | 跳过: {skipped}")
logger.info(f"  通过率: {pass_rate:.1f}%")
logger.info(f"  模块数: {len(module_stats)}")
logger.info("=" * 60)
