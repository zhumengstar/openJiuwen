"""TC-05b 独立质检评分重写：可单独执行，默认对**本轮回归编号**的报告会话操作。

默认行为：登录（demo_user）→按回归编号打开本轮报告会话→工作区输入质检/评分/重写→验证响应。
自定义：通过 E2E_SESSION_KEYWORD 指定其他关键词（精确匹配，找不到即跳过、不回退）。

用法:
  # 默认：对本轮回归编号的会话执行
  python -m pytest tests/test_05b_qc_standalone.py -v

  # 指定其他会话关键词
  $env:E2E_SESSION_KEYWORD="自定义关键词"; python -m pytest tests/test_05b_qc_standalone.py -v

  # 通过run.py交互式选择
  python run.py   → 选 TC-05b
"""
import os
import allure
import pytest

import flows
from flows import do_step, check_step


@allure.feature("质检评分重写（独立）")
@allure.title("TC-05b 独立质检评分重写")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.user_side
@pytest.mark.e2e
def test_qc_scoring_standalone(logged_in):
    page = logged_in
    # 默认定位本轮回归登记的最新会话（只动自动化自己创建的数据）；
    # 可用 E2E_SESSION_KEYWORD 覆盖为其他关键词（精确匹配，不回退）
    keyword = os.environ.get("E2E_SESSION_KEYWORD") or flows.last_session_title() or flows.RUN_TAG

    allure.dynamic.title(f"TC-05b 独立质检评分重写（关键词：{keyword}）")

    with allure.step(f"步骤1：登录（demo_user）"):
        allure.attach(f"✅ 已通过 logged_in fixture 登录", name="执行结果",
                      attachment_type=allure.attachment_type.TEXT)

    opened = do_step(page, f"步骤2：打开对话会话（关键词：{keyword}，精确匹配不回退）",
                     lambda: flows.find_session(page, keyword))
    if not opened:
        pytest.skip(f"未找到关键词「{keyword}」的会话——本轮回归编号会话需先由 TC-04/07 生成")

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
        allure.attach("✅ 质检、评分、重写响应+截图见上方对应附件",
                       name="执行结果", attachment_type=allure.attachment_type.TEXT)
