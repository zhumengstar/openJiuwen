"""用例三：admin 对已生成的信贷报告进行质检、评分、重写。

对应步骤（每步结果记入报告，不符预期附截图+页面log）：
 1 登录admin  2 打开已有对话会话  3 工作区输入质检  4 工作区输入评分
 5 工作区输入重写  6 结果入报告

注：质检/评分/重写在报告页「工作区」对话框中输入执行，非主页对话框。
环境清理（会话+智能体）由TC-06统一负责，本用例不清理。
前置依赖：用例三（test_02_admin_generate_report 或 test_02b_admin_generate_report_lite）已生成报告会话。
"""
import allure
import pytest

import flows
from flows import do_step, check_step


@allure.feature("信贷报告智能体")
@allure.title("TC-03 admin 信贷报告质检评分重写")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.admin
@pytest.mark.e2e
def test_admin_qc_scoring(admin_logged_in):
    page = admin_logged_in

    with allure.step("步骤1：登录（demo_user）"):
        allure.attach("✅ 已通过 admin_logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    sid = flows.last_session_sid("credit")
    opened = do_step(page, "步骤2：打开本轮回归的信贷报告会话（按 sessionId 精确定位）",
                     lambda: flows.find_session_by_id(page, sid or "", max_probe=12))
    if not (sid and opened):
        pytest.skip("未找到本轮登记的信贷报告会话——请先运行 TC-02/02b 生成报告")

    qc = do_step(page, "步骤3：工作区对话框输入『质检』并捕获结果",
                 lambda: flows.send_in_workspace(page, "质检", wait=90))
    check_step(page, "步骤3验证：质检响应包含质检结果",
               cond=any(kw in (qc or "") for kw in ("质检", "质量", "严重度", "修改建议", "通过", "问题")),
               expected="响应含 质检/质量/严重度/修改建议 等关键词",
               actual=f"响应长度 {len(qc or '')} 字符")

    sc = do_step(page, "步骤4：工作区对话框输入『评分』并捕获结果",
                 lambda: flows.send_in_workspace(page, "评分", wait=90))
    check_step(page, "步骤4验证：评分响应包含评分结果",
               cond=any(kw in (sc or "") for kw in ("评分", "维度", "分数", "得分", "评级", "质量")),
               expected="响应含 评分/维度/分数/得分 等关键词",
               actual=f"响应长度 {len(sc or '')} 字符")

    rw = do_step(page, "步骤5：工作区对话框输入『重写』并捕获结果",
                 lambda: flows.send_in_workspace(page, "重写", wait=120))
    check_step(page, "步骤5验证：重写响应包含重写结果",
               cond=any(kw in (rw or "") for kw in ("重写", "修改", "已重写", "重新生成", "第一章", "章节")),
               expected="响应含 重写/修改/已重写/第一章 等关键词",
               actual=f"响应长度 {len(rw or '')} 字符")

    with allure.step("步骤6：质检/评分/重写结果已作为附件输出到本用例结果中"):
        allure.attach("✅ 质检、评分、重写响应见上方对应附件，含完整文本+截图",
                       name="执行结果", attachment_type=allure.attachment_type.TEXT)
