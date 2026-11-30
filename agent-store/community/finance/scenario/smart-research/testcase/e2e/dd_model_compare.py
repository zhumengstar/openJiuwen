# -*- coding: utf-8 -*-
"""尽调报告（完整7章）模型对比：model-a vs model-b。

每模型：创建全新带回归编号的7章尽调智能体（编排页选定模型）→
用指令「工单号{TICKET}生成尽调报告」生成完整报告 → 工作区评分 →
JSON 落盘 model_compare_dd/ → 删除自己的智能体（会话保留作证据）。
只动本轮自己创建的资源，环境原有数据零接触。
"""
import io
import json
import logging
import os
import posixpath
import re
import sys
import time

_HERE = os.path.dirname(os.path.abspath(__file__))
_TESTS_DIR = os.path.join(_HERE, "tests")
if _HERE not in sys.path:
    sys.path.append(_HERE)
if _TESTS_DIR not in sys.path:
    sys.path.append(_TESTS_DIR)
sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

import flows  # noqa: E402
from playwright.sync_api import sync_playwright  # noqa: E402

logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)
logger = logging.getLogger(__name__)

BASE = "http://127.0.0.1:8080"
OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(flows.__file__)),
                       "..", "model_compare_dd")
TICKET = os.environ.get("E2E_TICKET_NO", "0" * 32)
BUDGET = int(os.environ.get("E2E_COMPARE_BUDGET", "3600"))
_models_raw = os.environ.get(
    "E2E_COMPARE_MODELS", "model-a,model-b").split(",")
MODELS = []
for _m in _models_raw:
    if _m.strip():
        MODELS.append(_m.strip())
PROMPT = f"帮我生成{flows.COMPANY}的尽调报告"


def slug(model):
    return re.sub(r"[^a-zA-Z0-9]+", "", flows.norm_model(model)) or "model"


def open_agent_chat(pg, name):
    """管理侧表格 → 按名称找行 → 点「对话」（带渲染等待）。"""
    pg.goto(posixpath.join(BASE, "agent-builder?tab=agents"), wait_until="domcontentloaded", timeout=20000)
    pg.wait_for_function("() => document.querySelectorAll('table tbody tr').length > 0",
                         timeout=20000)
    pg.wait_for_timeout(1000)
    rows = pg.locator("table tbody tr")
    for i in range(rows.count()):
        try:
            t = rows.nth(i).locator("td").nth(0).inner_text()
        except Exception:
            logger.debug("读取智能体表格行首列文本失败，跳过该行", exc_info=True)
            continue
        if name in t:
            rows.nth(i).locator('text="对话"').first.click()
            pg.wait_for_timeout(3500)
            return
    raise RuntimeError(f"管理侧表格未找到智能体：{name}")


def _write(rec):
    os.makedirs(OUT_DIR, exist_ok=True)
    out = os.path.join(OUT_DIR, f"{rec['slug']}.json")
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(rec, fh, ensure_ascii=False, indent=2)
    logger.info("  Written to disk: %s", out)


def main():
    with sync_playwright() as p:
        b = p.chromium.launch(headless=True)
        pg = b.new_context(viewport={"width": 1920, "height": 1080}).new_page()
        pg.goto(posixpath.join(BASE, "user/#/login"), wait_until="networkidle", timeout=30000)
        pg.wait_for_timeout(1500)
        pg.fill("#username", USER)
        pg.fill("#password", PWD)
        pg.press("#password", "Enter")
        pg.wait_for_timeout(4000)

        for model in MODELS:
            sl = slug(model)
            agent = f"尽调对比7章-{sl}-{flows.RUN_TAG}"
            logger.info("%s %s %s", "=" * 16, model, "=" * 16)
            rec = {"model": model, "slug": sl, "agent_name": agent,
                   "prompt": PROMPT, "ticket": TICKET, "base": BASE,
                   "ts": time.strftime("%Y-%m-%d %H:%M:%S"), "status": "started",
                   "picked": None, "gen_secs": None, "report_chars": 0,
                   "score": None, "rating": None, "score_block": "",
                   "session_id": None, "session_title": None}
            t0 = time.time()
            try:
                # 1) 创建全新 7 章智能体（选定模型）
                do_steps = [
                    ("前置清理同名", lambda a=agent: flows.pre_cleanup_agent(pg, a)),
                    ("进入编排页", lambda: flows.open_create_page(pg)),
                    ("填名称描述", lambda a=agent: flows.fill_basic(
                        pg, a, f"模型对比用尽调报告智能体（{model}，完整7章）")),
                    ("7章编排", lambda: flows.add_chapters(pg, flows.CREDIT_CHAPTERS)),
                    ("高级配置", lambda: flows.config_advanced(pg)),
                ]
                for title, fn in do_steps:
                    do_step = flows.do_step
                    do_step(pg, title, fn)
                picked = flows.do_step(pg, f"模型配置选择：{model}",
                                       lambda: flows.select_model(pg, model))
                rec["picked"] = picked
                flows.do_step(pg, "发布确认", lambda: flows.publish_agent(pg))
                flows.remember_agent_uuid(pg, agent)
                logger.info("  Agent published: %s (model %s)", agent, picked)

                # 2) 打开对话并生成
                flows.start_session_capture(pg)
                open_agent_chat(pg, agent)
                flows.send_message(pg, PROMPT)
                gen_secs, text = flows.wait_for_report(pg, budget=BUDGET)
                flows.attach_report(pg, f"尽调报告7章-{model}", text, gen_secs)
                sid, title = flows.remember_session(pg, f"dd-{sl}")
                flows.stop_session_capture()
                rec["gen_secs"] = gen_secs
                rec["report_chars"] = len(text or "")
                rec["report_excerpt"] = (text or "")[:800]
                rec["session_id"] = sid
                rec["session_title"] = title
                logger.info("  Generation done: %ss, %s chars, sessionId=%s",
                            gen_secs, rec["report_chars"], sid)

                # 3) 评分
                score_resp = flows.send_in_workspace(pg, "评分", wait=150)
                block = flows.extract_score_block(pg)
                score, rating = flows.parse_score(block or score_resp)
                rec["score"] = score
                rec["rating"] = rating
                rec["score_block"] = (block or score_resp or "")[:6000]
                logger.info("  Score: %s | %s", score, rating)
            except Exception as e:
                flows.stop_session_capture()
                rec["status"] = f"error: {e}"
                rec["total_secs"] = round(time.time() - t0)
                _write(rec)
                logger.info("  Exception: %s", e)
                continue
            rec["status"] = "ok"
            rec["total_secs"] = round(time.time() - t0)
            _write(rec)
            # 注意：不在此处删除智能体——智能体删除会导致其会话丢失三栏式工作区
            # （评分面板不可用）。清理统一放到全部模型完成且评分确认之后。
        b.close()
    # 统一清理：全部模型评分确认后，才删除本轮创建的智能体（按登记 UUID）
    logger.info("== Cleanup agents created in this run ==")
    with sync_playwright() as p:
        b = p.chromium.launch(headless=True)
        pg = b.new_context(viewport={"width": 1920, "height": 1080}).new_page()
        pg.goto(posixpath.join(BASE, "user/#/login"), wait_until="networkidle", timeout=30000)
        pg.wait_for_timeout(1500)
        pg.fill("#username", USER)
        pg.fill("#password", PWD)
        pg.press("#password", "Enter")
        pg.wait_for_timeout(4000)
        for uuid, name in flows.load_agent_registry():
            try:
                flows.delete_agent_by_uuid(pg, uuid, name)
                logger.info("  Deleted: %s", name)
            except Exception as e:
                logger.info("  Delete failed: %s %s", name, e)
        b.close()
    logger.info("ALL DONE")


if __name__ == "__main__":
    main()
