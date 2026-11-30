"""用例四：用户侧（demo_user）使用 EDD 智能体生成 EDD 报告。

对应步骤（每步结果记入报告，不符预期附截图+页面log）：
 1 登录（demo_user）  2 选EDD智能体+用工单号生成EDD报告  3 验证报告已生成

注：本用例不删除会话（供用例五质检评分重写使用）。
本用例依赖平台已部署 EDD 智能体 + 示例企业A云工作流(IAM)数据。
"""
import os

import allure
import pytest

import flows
from flows import do_step, check_step, capture_screenshot

# 按关键字匹配 EDD 智能体（环境中实际名为「EDD对私增强尽调报告」）
EDD_AGENT = "EDD"
TICKET_NO = os.environ.get("E2E_TICKET_NO", "0" * 32)
# 生成指令携带回归编号 → 会话标题含编号，TC-06 清理只删带编号的会话
PROMPT = f"生成EDD报告，工单号：{TICKET_NO}{flows.TAG_NOTE}"


@allure.feature("EDD增强尽调报告")
@allure.title("TC-04 生成EDD报告")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.user_side
@pytest.mark.e2e
def test_demo_user_edd_report(logged_in):
    page = logged_in

    with allure.step("步骤1：登录（demo_user）"):
        allure.attach("✅ 已通过 logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    do_step(page, "步骤2a：在对话页选择 EDD 增强尽调报告智能体",
            lambda: flows.goto_user_chat(page, EDD_AGENT))
    capture_screenshot(page, "步骤2a：对话页-选中EDD智能体")

    flows.start_session_capture(page)  # 网络监听：捕获本轮 sessionId（唯一键）
    do_step(page, "步骤2b：发送工单号生成 EDD 报告",
            lambda: flows.send_message(page, PROMPT))

    gen_secs, report_text = do_step(
        page, "步骤2c：等待 EDD 报告生成",
        lambda: flows.wait_for_report(page, budget=900))
    flows.attach_report(page, "EDD报告", report_text, gen_secs)
    capture_screenshot(page, "步骤2c：EDD报告生成结果")
    # 登记平台实际会话标题（EDD 会话被平台重命名，编号不保留——以实际标题为准）
    flows.remember_session(page, "edd")
    flows.stop_session_capture()

    ok = bool(report_text) and (
        TICKET_NO in report_text or "EDD" in report_text or "尽调" in report_text)
    check_step(page, "步骤2d：验证 EDD 报告已生成",
               cond=ok, expected="正文含 工单号/EDD/尽调",
               actual=f"正文长度 {len(report_text or '')} 字符")
