"""用例二：admin 创建并发布「信贷报告智能体test by demo_user」。

对应步骤（每步结果记入报告，不符预期附截图+页面log）：
 1 登录admin  1b 前置清理同名智能体  2 智能体创建  3 新建(名称+一句话描述)
 4 章节+批次编排(7章+尽调技能)  5 高级配置  6-7 下一步→发布确认→确认发布

注：本用例仅创建+发布，不删除智能体（供用例三对话使用）。
"""
import allure
import pytest

import flows
from flows import do_step, capture_screenshot

AGENT_NAME = flows.CREDIT_AGENT_FULL
AGENT_DESC = ("为信贷分析师与风控审批人员一键生成企业信贷分析报告，"
              "支持授信审批与信用风险评估")


@allure.feature("信贷报告智能体")
@allure.title("TC-01 admin 创建信贷报告智能体")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.admin
@pytest.mark.e2e
def test_admin_create_agent(admin_logged_in):
    page = admin_logged_in
    with allure.step("步骤1：登录 admin"):
        allure.attach("✅ 已通过 admin_logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    do_step(page, "步骤1b：前置清理——删除历史同名智能体，避免重名阻断发布",
            lambda: flows.pre_cleanup_agent(page, AGENT_NAME))

    do_step(page, "步骤2：点击智能体创建（从空白开始→下一步进入编排页）",
            lambda: flows.open_create_page(page))

    do_step(page, "步骤3：新建智能体——填写名称与一句话描述",
            lambda: flows.fill_basic(page, AGENT_NAME, AGENT_DESC))
    capture_screenshot(page, "步骤3：填写名称与描述")

    do_step(page, "步骤4：章节与批次编排——批次1添加7章并绑定尽调技能",
            lambda: flows.add_chapters(page, flows.CREDIT_CHAPTERS))
    capture_screenshot(page, "步骤4：7章节编排完成")

    do_step(page, "步骤5：高级配置（数据源全勾+智能研调/多源仲裁+标记存疑+时间戳+可信度/可信网站全勾/溯源/质检/思维链/评分/默认模型）",
            lambda: flows.config_advanced(page))
    capture_screenshot(page, "步骤5：高级配置完成")

    do_step(page, "步骤6-7：下一步→发布确认→确认发布",
            lambda: flows.publish_agent(page))
    capture_screenshot(page, "步骤6-7：发布成功")
    # 登记平台唯一键（data-row-key UUID），供 TC-06 按 ID 精确清理
    flows.remember_agent_uuid(page, AGENT_NAME)
