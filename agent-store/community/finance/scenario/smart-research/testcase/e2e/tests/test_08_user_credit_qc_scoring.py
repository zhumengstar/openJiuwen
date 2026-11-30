"""TC-08 用户侧（demo_user）信贷报告 质检/评分/重写——与 TC-05 同形态。

三栏式页面右侧对话框顺序发送：质检 → 评分 → 重写，全程不切 tab。
发送校验：输入框清空=已发出（flows._workspace_send_js 多策略重试）；
每步等真实响应到达（文本增长≥300）+ 整页截图；评分响应解析得分/评级。
会话关键词默认「示例企业A」，可用 E2E_CREDIT_SESSION_KW 覆盖。
"""
import os
import allure
import pytest

import flows
from flows import check_step, capture_screenshot, do_step

SESSION_KW = os.environ.get("E2E_CREDIT_SESSION_KW", "") or None

QC_WORDS = ("严重度", "修改建议", "质检", "质量", "通过", "问题")
SCORE_WORDS = ("得分", "总分", "评分", "维度", "评级")
REWRITE_WORDS = ("重写", "修改", "重新生成", "章节", "第一章")


def _send_and_verify(pg, tag, keyword, wait=30, extra=120):
    """发送指令 → 等响应到达 → 整页截图。返回 (增长字符数, 响应末尾2000字符)。"""
    base_len = len(pg.inner_text("body"))
    body = flows.send_in_workspace(pg, keyword, wait=wait, extra=extra, interval=5)
    grew = len(body or "") - base_len
    tail = (body or "")[-2000:]
    flows.capture_screenshot(pg, f"TC-08 {tag} 响应整页", full_page=True)
    return grew, tail


@allure.feature("用户侧信贷报告")
@allure.title("TC-08 用户侧信贷报告 质检/评分/重写")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.e2e
def test_user_credit_qc_scoring(logged_in):
    pg = logged_in

    sid = SESSION_KW or flows.last_session_sid("credit")
    opened = do_step(pg, f"步骤1：打开本轮信贷报告会话（sessionId：{sid}）",
                     lambda: flows.find_session_by_id(pg, sid or "", max_probe=12))
    if not (sid and opened):
        pytest.skip("未找到本轮登记的信贷报告会话——请先运行 TC-07 生成信贷报告")

    # ---- 质检 ----
    grew, tail = do_step(pg, "步骤2：右侧对话框发送『质检』",
                         lambda: _send_and_verify(pg, "质检", "质检"))
    qhit = [w for w in QC_WORDS if w in tail]
    check_step(pg, "步骤3：质检响应已到达并留证",
               cond=grew >= 300,
               expected="响应到达（文本增长≥300字符）+ 整页截图",
               actual=f"增长 {grew} 字符；结果词命中 {qhit}；末尾摘录：{tail[-200:]}")

    # ---- 评分 ----
    grew, tail = do_step(pg, "步骤4：右侧对话框发送『评分』",
                         lambda: _send_and_verify(pg, "评分", "评分"))
    shit = [w for w in SCORE_WORDS if w in tail]
    score, rating = flows.parse_score(tail)
    check_step(pg, "步骤5：评分响应已到达并留证（含得分解析）",
               cond=grew >= 300,
               expected="响应到达 + 得分/评级解析",
               actual=f"增长 {grew} 字符；解析得分={score} 评级={rating}；结果词命中 {shit}；末尾摘录：{tail[-200:]}")

    # ---- 重写 ----
    grew, tail = do_step(pg, "步骤6：右侧对话框发送『重写』",
                         lambda: _send_and_verify(pg, "重写", "重写"))
    rhit = [w for w in REWRITE_WORDS if w in tail]
    check_step(pg, "步骤7：重写响应已到达并留证",
               cond=grew >= 300 and len(rhit) >= 1,
               expected="响应到达且含 重写/修改/章节 等语义",
               actual=f"增长 {grew} 字符；命中 {rhit}；末尾摘录：{tail[-200:]}")

    with allure.step("步骤8：质检/评分/重写结果已作为附件与截图输出"):
        allure.attach("✅ 各步响应文本+整页截图见上方对应附件",
                       name="执行结果", attachment_type=allure.attachment_type.TEXT)
