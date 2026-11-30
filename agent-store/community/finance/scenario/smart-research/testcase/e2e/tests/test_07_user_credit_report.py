"""TC-07 用户侧（demo_user）生成信贷报告——参照 TC-04 模式。

前置：信贷智能体已存在（TC-01b 创建的「信贷报告智能体lite」，平台内共享可见）。
步骤：登录 demo_user → 对话页选信贷智能体 → 发送生成指令 → 等待报告 → 验证2章齐全。
"""
import allure
import pytest

import flows
from flows import check_step, capture_screenshot, do_step

AGENT_NAME = flows.CREDIT_AGENT_LITE
PROMPT = f"帮我生成{flows.COMPANY}的信贷分析报告{flows.TAG_NOTE}"


@allure.feature("用户侧信贷报告")
@allure.title("TC-07 用户侧生成信贷报告（2章）")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.e2e
def test_user_credit_report(logged_in):
    pg = logged_in

    with allure.step("步骤1：登录用户账号（E2E_USERNAME）"):
        allure.attach("✅ 已通过 logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    do_step(pg, "步骤2：对话页选择信贷智能体",
            lambda: flows.goto_user_chat(pg, AGENT_NAME))
    capture_screenshot(pg, "步骤2：对话页-选中信贷智能体")

    flows.start_session_capture(pg)  # 网络监听：捕获本轮 sessionId（唯一键）
    do_step(pg, "步骤3：发送报告生成指令",
            lambda: flows.send_message(pg, PROMPT))

    gen_secs, report_text = do_step(
        pg, "步骤4：等待信贷报告生成",
        lambda: flows.wait_for_report(pg, budget=900))
    flows.attach_report(pg, "用户侧信贷报告-示例企业A", report_text, gen_secs)
    capture_screenshot(pg, "步骤4：信贷报告生成结果")
    # 登记平台实际会话标题（供 TC-08 定位与 TC-06 精确清理）
    flows.remember_session(pg, "credit")
    flows.stop_session_capture()

    found = [f"第{cn}章" for cn in "一二" if f"第{cn}章" in (report_text or "")]
    check_step(pg, "步骤5：验证报告章节齐全（预期2章）",
               cond=len(found) == 2,
               expected="2 章（第一~第二章）",
               actual=f"{len(found)} 章：{found}；正文长度 {len(report_text or '')} 字符")
