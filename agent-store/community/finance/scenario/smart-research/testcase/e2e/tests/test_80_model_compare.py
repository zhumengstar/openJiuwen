"""TC-80 模型对比：不同模型各生成一份尽调报告 + 评分智能体打分，产出对比数据。

默认对比 E2E_COMPARE_MODELS（缺省 model-a,model-b，为编排页
「写作模型」下拉的显示名）。每模型：
  admin 创建尽调报告智能体（2章精简编排，模型配置选对应模型，名称带回归编号）
  → 生成示例企业尽调报告（网络监听捕获 sessionId）
  → 工作区调用评分 → 解析得分/评级 → 结果写 model_compare/<slug>.json
  → 清理对比智能体
生成对比 HTML：python gen_compare_report.py（产出 模型对比报告.html）

会话定位用登记标题机制（平台会按主题重命名标题，slug 编号留不住——与 TC-03/05/08 同源）。
每参数真实消耗 LLM token。
"""
import json
import os
import re
import time

import allure
import pytest

import flows
from flows import check_step, do_step, capture_screenshot, _attach_failure

_models_raw = os.environ.get(
    "E2E_COMPARE_MODELS", "model-a,model-b").split(",")
MODELS = []
for _m in _models_raw:
    if _m.strip():
        MODELS.append(_m.strip())
COMPARE_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                           "model_compare")
GEN_BUDGET = int(os.environ.get("E2E_COMPARE_BUDGET", "1800"))


def _slug(model):
    return re.sub(r"[^a-zA-Z0-9]+", "", flows.norm_model(model)) or "model"


def _agent_name(model):
    return f"尽调对比-{_slug(model)}-{flows.RUN_TAG}"


def _write_record(record):
    """对比数据无论如何（成功/部分失败）都落盘，供对比报告呈现真实状态。"""
    os.makedirs(COMPARE_DIR, exist_ok=True)
    out = os.path.join(COMPARE_DIR, f"{record['slug']}.json")
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(record, fh, ensure_ascii=False, indent=2)
    allure.attach(json.dumps(record, ensure_ascii=False, indent=2),
                  name=f"对比数据-{record['model']}", attachment_type=allure.attachment_type.TEXT)
    allure.attach(f"结果已写入 {out}", name="落盘路径", attachment_type=allure.attachment_type.TEXT)


@pytest.mark.parametrize("model", MODELS)
@allure.feature("模型对比")
@allure.title("TC-80 模型对比生成+评分：{model}")
@pytest.mark.admin
@pytest.mark.e2e
def test_model_compare(admin_logged_in, model):
    pg = admin_logged_in
    slug = _slug(model)
    agent_name = _agent_name(model)
    prompt = f"帮我生成{flows.COMPANY}的尽调报告{flows.TAG_NOTE}"
    t0 = time.time()
    record = {
        "model": model, "slug": slug, "agent_name": agent_name, "prompt": prompt,
        "picked": None, "gen_secs": None, "report_chars": 0, "report_excerpt": "",
        "score": None, "rating": None, "score_excerpt": "",
        "total_secs": None, "base": flows.BASE,
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"), "status": "started",
    }

    try:
        with allure.step("步骤1：创建尽调报告智能体（选定模型）"):
            do_step(pg, "前置清理——删除历史同名智能体",
                    lambda: flows.pre_cleanup_agent(pg, agent_name))
            do_step(pg, "进入智能体创建编排页", lambda: flows.open_create_page(pg))
            do_step(pg, "填写名称与描述",
                    lambda: flows.fill_basic(pg, agent_name,
                                             f"模型对比用尽调报告智能体（{model}）"))
            do_step(pg, "章节编排（精简2章+尽调技能）",
                    lambda: flows.add_chapters(pg, flows.CREDIT_CHAPTERS_LITE))
            do_step(pg, "高级配置", lambda: flows.config_advanced(pg))
            picked = do_step(pg, f"模型配置选择：{model}",
                             lambda: flows.select_model(pg, model))
            record["picked"] = picked
            capture_screenshot(pg, f"TC-80 {slug} 模型已选 {picked}")
            do_step(pg, "发布确认", lambda: flows.publish_agent(pg))

        flows.start_session_capture(pg)
        do_step(pg, "步骤2：打开对话并发送生成指令",
                lambda: (flows.goto_user_chat(pg, agent_name, keyword=agent_name),
                         flows.send_message(pg, prompt)))
        capture_screenshot(pg, f"TC-80 {slug} 指令已发送")

        gen_secs, report_text = do_step(
            pg, f"步骤3：等待尽调报告生成（上限 {GEN_BUDGET}s）",
            lambda: flows.wait_for_report(pg, budget=GEN_BUDGET))
        flows.attach_report(pg, f"尽调报告-{model}", report_text, gen_secs)
        capture_screenshot(pg, f"TC-80 {slug} 生成结果")
        record["gen_secs"] = gen_secs
        record["report_chars"] = len(report_text or "")
        record["report_excerpt"] = (report_text or "")[:800]

        check_step(pg, "步骤4：报告生成有效性",
                   cond=bool(report_text) and len(report_text) > 2000
                   and any(m in report_text for m in ("第一章", "第1章", "客户基本情况")),
                   expected="正文>2000字符且含章节标记",
                   actual=f"长度 {len(report_text or '')} 字符")

        # 登记平台实际会话标题 + sessionId（平台会按主题重命名标题，slug 留不住）
        sid, session_title = flows.remember_session(pg, f"model-{slug}")
        flows.stop_session_capture()
        record["session_title"] = session_title
        record["session_id"] = sid

        located = do_step(pg, "步骤5：按 sessionId 精确定位本报告会话",
                          lambda: flows.find_session_by_id(pg, sid or "", max_probe=12))
        if not (sid and located):
            record["status"] = "session-not-found"
            record["total_secs"] = round(time.time() - t0)
            _write_record(record)
            _attach_failure(pg, "打开会话")
            raise RuntimeError(f"未能按 sessionId 定位会话：{sid}")

        score_resp = do_step(pg, "步骤6：工作区调用评分",
                             lambda: flows.send_in_workspace(pg, "评分", wait=120))
        score_block = flows.extract_score_block(pg)
        score, rating = flows.parse_score(score_block or score_resp)
        record["score"] = score
        record["rating"] = rating
        record["score_excerpt"] = (score_block or score_resp or "")[:6000]
        capture_screenshot(pg, f"TC-80 {slug} 评分结果")
        check_step(pg, "步骤7：评分响应可解析（得分或评级）",
                   cond=score is not None or rating is not None,
                   expected="响应含 0-100 得分或 优/良/中/差 评级",
                   actual=f"得分={score} 评级={rating}；评分块长度 {len(score_block or '')} 字符")
        record["status"] = "ok"
    except Exception as e:
        record["status"] = f"error: {e}"
        raise
    finally:
        record["total_secs"] = round(time.time() - t0)
        _write_record(record)

    # 不在此处删除智能体——删除会导致其会话丢失三栏式工作区视图。
    # 智能体已登记 UUID，由套件末尾的 TC-06（此时评分已完成）统一按 ID 清理。
