"""TC-06 环境清理：只删除**本轮回归编号**创建的智能体与会话。

2026-10-13 事故教训（详见运维手册 §8-16/17）：旧清理按"侧栏前 N 条会话"和
泛关键词（按报告主题）删除，误删了团队在 123 上手动生成的报告。现行规则：

- 每轮自动化启动时生成回归编号（E2E_RUN_TAG，run.py 注入 / 直跑按启动时间）；
- 智能体：创建后登记平台唯一键（data-row-key UUID），清理按 UUID 精确单行
  定位 + 面板身份校验 + 删除后核对消失（零子串歧义）；
- 会话：生成后登记平台实际会话标题（平台会重命名标题，编号留不住），清理
  按登记标题删除，每标题限删一条、优先全等匹配；
- 其他人、历史生成的数据一律不碰（不匹配一律跳过）。
"""
import allure
import pytest

import flows
from flows import do_step


@allure.feature("环境清理")
@allure.title("TC-06a 按登记 UUID 清理本轮智能体（共 {count} 个）")
@allure.severity(allure.severity_level.NORMAL)
@pytest.mark.e2e
def test_cleanup_agents_by_uuid(admin_logged_in):
    page = admin_logged_in
    entries = flows.load_agent_registry()
    if not entries:
        pytest.skip("本轮无已登记智能体（未运行创建用例）")
    for uuid, name in entries:
        do_step(page, f"按 UUID 删除本轮智能体：{name}（{uuid[:16]}…）",
                lambda u=uuid, n=name: flows.delete_agent_by_uuid(page, u, n))


@allure.feature("环境清理")
@allure.title("TC-06b 按登记 sessionId/标题清理本轮会话")
@allure.severity(allure.severity_level.NORMAL)
@pytest.mark.e2e
def test_cleanup_sessions_by_title(logged_in):
    page = logged_in
    entries = flows.load_session_registry()
    do_step(page, f"按登记（{len(entries)} 条）删除本轮创建的会话：有 ID 走 API 精确删除",
            lambda: flows.delete_sessions_by_registry(page))
