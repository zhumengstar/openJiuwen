"""用例三：admin 用「信贷报告智能体test by demo_user」对话生成示例企业A信贷报告。

对应步骤（每步结果记入报告，不符预期附截图+页面log）：
 1 登录admin  8 去对话页选择智能体  9 发送生成请求+等待报告生成  10 验证章节数

前置依赖：用例二（test_02_admin_create_agent）已创建并发布同名智能体。
注：本用例不删除会话和智能体（供用例四质检评分使用）。
"""
import allure
import pytest

import flows
from flows import do_step, check_step, capture_screenshot

AGENT_NAME = flows.CREDIT_AGENT_FULL
REPORT_PROMPT = f"帮我生成示例企业A的信贷分析报告{flows.TAG_NOTE}"


@allure.feature("信贷报告智能体")
@allure.title("TC-02 admin 用信贷报告智能体生成示例企业A信贷报告")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.admin
@pytest.mark.e2e
def test_admin_generate_report(admin_logged_in):
    page = admin_logged_in

    with allure.step("步骤1：登录 admin"):
        allure.attach("✅ 已通过 admin_logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    do_step(page, "步骤8：去对话页选择智能体",
            lambda: flows.goto_user_chat(page, AGENT_NAME))
    capture_screenshot(page, "步骤8：对话页-选中智能体")

    do_step(page, "步骤9：发送报告生成请求——生成示例企业A的信贷报告",
            lambda: flows.send_message(page, REPORT_PROMPT))

    gen_secs, report_text = do_step(
        page, "步骤9：等待信贷报告生成",
        lambda: flows.wait_for_report(page, budget=1200))
    flows.attach_report(page, "信贷报告-示例企业A", report_text, gen_secs)
    capture_screenshot(page, "步骤9：信贷报告生成结果")

    found = [f"第{cn}章" for cn in "一二三四五六七" if f"第{cn}章" in (report_text or "")]
    check_step(page, "步骤10：验证报告章节齐全（预期7章）",
               cond=len(found) == 7, expected="7 章（第一~第七章）",
               actual=f"{len(found)} 章：{found}")
