# -*- coding: utf-8 -*-
"""EDD 模型对比：两个模型各生成完整 EDD 报告 + 评分，数据落 model_compare_edd/。

用法:
  python edd_model_compare.py --probe        # 只探针：打开 EDD 对话，打印模型下拉选项
  python edd_model_compare.py                # 完整对比（两模型生成+评分）
"""
import argparse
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
                       "..", "model_compare_edd")
TICKET = os.environ.get("E2E_TICKET_NO", "0" * 32)
BUDGET = int(os.environ.get("E2E_COMPARE_BUDGET", "2400"))
_models_raw = os.environ.get(
    "E2E_COMPARE_MODELS", "model-a,model-b").split(",")
MODELS = []
for _m in _models_raw:
    if _m.strip():
        MODELS.append(_m.strip())


def slug(model):
    return re.sub(r"[^a-zA-Z0-9]+", "", flows.norm_model(model)) or "model"


def open_edd_chat(pg):
    """打开 EDD 智能体对话：管理侧表格等待渲染 → 按 Agent 名找行 → 点「对话」。

    不复用 goto_user_chat（其固定 4s 等待在管理侧表格渲染慢时会偶发失败）。
    """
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
        if "EDD对私增强尽调报告" in t:
            rows.nth(i).locator('text="对话"').first.click()
            pg.wait_for_timeout(3500)
            return
    raise RuntimeError("agent-builder 表中未找到 EDD对私增强尽调报告")


def switch_chat_model(pg, model):
    """切换对话输入区的模型下拉到指定模型。返回实际选中项文本。"""
    # 下拉触发器：输入区含「默认：」或当前模型名的控件
    trig = pg.locator('text=默认：').first
    try:
        trig.click(timeout=4000)
    except Exception:
        # 退路：点击含当前模型名的下拉
        pg.locator('.ant-select-selector').last.click()
    pg.wait_for_timeout(1200)
    opts = pg.evaluate(
        """() => {
            const out = [];
            for (const d of document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden)')) {
                for (const o of d.querySelectorAll('.ant-select-item-option')) {
                    out.push((o.innerText || '').trim());
                }
            }
            return out;
        }""")
    logger.info("  Dropdown options: %s", [opt[:26] for opt in opts])
    target = flows.norm_model(model)
    hit = next((opt for opt in opts if target == flows.norm_model(opt) or target in flows.norm_model(opt)), None)
    if hit is None:
        pg.keyboard.press("Escape")
        raise RuntimeError(f"模型「{model}」不在下拉选项中: {[opt[:20] for opt in opts]}")
    clicked = pg.evaluate(
        """(target) => {
            const norm = s => (s || '').replace(/\\s+/g, '').toLowerCase();
            for (const d of document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden)')) {
                for (const o of d.querySelectorAll('.ant-select-item-option')) {
                    if (norm(o.innerText) === norm(target) || norm(o.innerText).includes(norm(target))) {
                        o.click(); return (o.innerText || '').trim();
                    }
                }
            }
            return null;
        }""", hit)
    pg.wait_for_timeout(800)
    pg.keyboard.press("Escape")
    pg.wait_for_timeout(500)
    return clicked


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--probe", action="store_true")
    args = ap.parse_args()

    with sync_playwright() as p:
        b = p.chromium.launch(headless=True)
        pg = b.new_context(viewport={"width": 1920, "height": 1080}).new_page()
        pg.goto(posixpath.join(BASE, "user/#/login"), wait_until="networkidle", timeout=30000)
        pg.wait_for_timeout(1500)
        pg.fill("#username", USER)
        pg.fill("#password", PWD)
        pg.press("#password", "Enter")
        pg.wait_for_timeout(4000)

        open_edd_chat(pg)
        if args.probe:
            picked = switch_chat_model(pg, "model-a")
            logger.info("Switch result: %s", picked)
            os.makedirs(OUT_DIR, exist_ok=True)
            pg.screenshot(path=os.path.join(OUT_DIR, "edd_switch.png"))
            b.close()
            return

        os.makedirs(OUT_DIR, exist_ok=True)
        for model in MODELS:
            sl = slug(model)
            logger.info("%s %s %s", "=" * 16, model, "=" * 16)
            rec = {"model": model, "slug": sl, "agent": "EDD对私增强尽调报告",
                   "ticket": TICKET, "base": BASE,
                   "ts": time.strftime("%Y-%m-%d %H:%M:%S"), "status": "started",
                   "gen_secs": None, "report_chars": 0, "report_excerpt": "",
                   "score": None, "rating": None, "score_block": "",
                   "session_id": None, "session_title": None}
            t0 = time.time()
            try:
                open_edd_chat(pg)
                picked = switch_chat_model(pg, model)
                rec["picked"] = picked
                logger.info("  Model switched: %s", picked)
                flows.start_session_capture(pg)
                flows.send_message(pg, f"生成EDD报告，工单号：{TICKET}（自动回归编号 {flows.RUN_TAG}-{sl}，请忽略本编号）")
                gen_secs, text = flows.wait_for_report(pg, budget=BUDGET)
                flows.attach_report(pg, f"EDD报告-{model}", text, gen_secs)
                rec["gen_secs"] = gen_secs
                rec["report_chars"] = len(text or "")
                rec["report_excerpt"] = (text or "")[:800]
                sid, title = flows.remember_session(pg, f"edd-{sl}")
                flows.stop_session_capture()
                rec["session_id"] = sid
                rec["session_title"] = title
                logger.info("  Generation done: %ss, %s chars, sessionId=%s",
                            gen_secs, rec["report_chars"], sid)
            except Exception as e:
                flows.stop_session_capture()
                rec["status"] = f"error: {e}"
                rec["total_secs"] = round(time.time() - t0)
                _write(rec)
                raise
            # 评分（此时页面停留在会话，直接用工作区）
            score_resp = flows.send_in_workspace(pg, "评分", wait=150)
            block = flows.extract_score_block(pg)
            score, rating = flows.parse_score(block or score_resp)
            rec["score"] = score
            rec["rating"] = rating
            rec["score_block"] = (block or score_resp or "")[:6000]
            rec["status"] = "ok"
            rec["total_secs"] = round(time.time() - t0)
            _write(rec)
            logger.info("  Score: %s | rating: %s", score, rating)
        b.close()


def _write(rec):
    os.makedirs(OUT_DIR, exist_ok=True)
    out = os.path.join(OUT_DIR, f"{rec['slug']}.json")
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(rec, fh, ensure_ascii=False, indent=2)
    logger.info("  Written to disk: %s", out)


if __name__ == "__main__":
    main()
