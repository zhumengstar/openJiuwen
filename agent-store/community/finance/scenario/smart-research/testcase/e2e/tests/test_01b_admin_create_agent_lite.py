"""TC-01b 精简版：admin 创建并发布「信贷报告智能体lite」（仅2章节）。

与 TC-01 对比：章节从7章精简为2章，其余配置相同，用于快速验证主链路。
"""
import allure
import pytest

import flows
from flows import do_step, capture_screenshot

AGENT_NAME = flows.CREDIT_AGENT_LITE
AGENT_DESC = "精简版信贷报告智能体，仅含客户基本情况与股东情况两章，用于快速验证"


@allure.feature("信贷报告智能体（精简）")
@allure.title("TC-01b admin 创建信贷报告智能体（精简2章）")
@allure.severity(allure.severity_level.NORMAL)
@pytest.mark.admin
@pytest.mark.e2e
def test_admin_create_agent_lite(admin_logged_in):
    page = admin_logged_in
    with allure.step("步骤1：登录 admin"):
        allure.attach("✅ 已通过 admin_logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    do_step(page, "步骤1b：前置清理——删除历史同名智能体",
            lambda: flows.pre_cleanup_agent(page, AGENT_NAME))

    do_step(page, "步骤2：点击智能体创建（从空白开始→下一步进入编排页）",
            lambda: flows.open_create_page(page))

    do_step(page, "步骤3：新建智能体——填写名称与一句话描述",
            lambda: flows.fill_basic(page, AGENT_NAME, AGENT_DESC))
    capture_screenshot(page, "步骤3：填写名称与描述")

    do_step(page, "步骤4：章节与批次编排——批次1添加2章并绑定尽调技能",
            lambda: flows.add_chapters(page, flows.CREDIT_CHAPTERS_LITE))
    capture_screenshot(page, "步骤4：2章节编排完成")

    do_step(page, "步骤5：高级配置（数据源全勾+智能研调/多源仲裁+标记存疑+时间戳+可信度/可信网站全勾/溯源/质检/思维链/评分/默认模型）",
            lambda: flows.config_advanced(page))
    capture_screenshot(page, "步骤5：高级配置完成")

    do_step(page, "步骤6-7：下一步→发布确认→确认发布",
            lambda: flows.publish_agent(page))
    capture_screenshot(page, "步骤6-7：发布成功")
    # 登记平台唯一键（data-row-key UUID），供 TC-06 按 ID 精确清理
    flows.remember_agent_uuid(page, AGENT_NAME)
