"""TC-02b 精简版：admin 用「信贷报告智能体lite」生成示例企业A信贷报告。

与 TC-02 对比：验证章节数从7章降为2章，报告生成时间大幅缩短。
"""
import allure
import pytest

import flows
from flows import do_step, check_step, capture_screenshot

AGENT_NAME = flows.CREDIT_AGENT_LITE
REPORT_PROMPT = f"帮我生成{flows.COMPANY}的信贷分析报告{flows.TAG_NOTE}"


@allure.feature("信贷报告智能体（精简）")
@allure.title("TC-02b admin 用精简智能体生成示例企业A信贷报告（2章）")
@allure.severity(allure.severity_level.NORMAL)
@pytest.mark.admin
@pytest.mark.e2e
def test_admin_generate_report_lite(admin_logged_in):
    page = admin_logged_in

    with allure.step("步骤1：登录 admin"):
        allure.attach("✅ 已通过 admin_logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    do_step(page, "步骤8：去对话页选择智能体",
            lambda: flows.goto_user_chat(page, AGENT_NAME))
    capture_screenshot(page, "步骤8：对话页-选中智能体")

    flows.start_session_capture(page)  # 网络监听：捕获本轮 sessionId（唯一键）
    do_step(page, "步骤9：发送报告生成请求——生成示例企业A的信贷报告",
            lambda: flows.send_message(page, REPORT_PROMPT))

    gen_secs, report_text = do_step(
        page, "步骤9：等待信贷报告生成",
        lambda: flows.wait_for_report(page, budget=600))
    flows.attach_report(page, "信贷报告-示例企业A（精简）", report_text, gen_secs)
    capture_screenshot(page, "步骤9：信贷报告生成结果")
    # 登记平台实际会话标题（供 TC-03 定位与 TC-06 精确清理）
    flows.remember_session(page, "credit")
    flows.stop_session_capture()

    found = [f"第{cn}章" for cn in "一二" if f"第{cn}章" in (report_text or "")]
    check_step(page, "步骤10：验证报告章节齐全（预期2章）",
               cond=len(found) == 2, expected="2 章（第一~第二章）",
               actual=f"{len(found)} 章：{found}")
