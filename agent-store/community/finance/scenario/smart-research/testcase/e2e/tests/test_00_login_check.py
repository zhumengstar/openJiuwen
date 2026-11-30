"""用例零：登录检查。验证 demo_user 账号能正常登录且具备管理员能力。

2026-10-13 起：自动化全部使用 demo_user 账号（具备管理员权限），
不再登录 admin / 员工甲，避免触碰他人在用账号。
登录失败时报错+截图，后续用例自动跳过。
"""
import logging
import os

import allure
import pytest
from playwright.sync_api import sync_playwright

import login_state
from flows import BASE, capture_screenshot, _attach_failure

logger = logging.getLogger(__name__)

# 账号走环境变量注入（与 conftest/README 约定一致），demo_user 仅作缺省兜底
USERNAME = os.environ.get("E2E_USERNAME", "demo_user")
PASSWORD = os.environ.get("E2E_PASSWORD", "")


def _try_login(page, username, password, label):
    """尝试登录并验证页面正常。返回是否成功。"""
    try:
        page.goto(f"{BASE}/user/#/login", wait_until="networkidle", timeout=30000)
        page.wait_for_timeout(1500)
        page.fill("#username", username)
        page.fill("#password", password)
        page.press("#password", "Enter")
        page.wait_for_timeout(3000)
        # 处理角色选择弹窗（多角色账号）
        try:
            role_dialog = page.locator('.ant-modal, [class*="role"], [class*="Role"]').first
            if role_dialog.is_visible(timeout=2000):
                first_role = page.locator(
                    '.ant-modal button, [class*="role"] button, [class*="Role"] button').first
                if first_role.is_visible(timeout=2000):
                    first_role.click()
                    page.wait_for_timeout(2000)
        except Exception:
            logger.debug("角色选择弹窗处理失败（忽略，继续验证登录结果）", exc_info=True)
        # 导航到工作台确保页面加载
        page.goto(f"{BASE}/user/#/", wait_until="networkidle", timeout=15000)
        page.wait_for_timeout(3000)
        url = page.url
        if "/login" in url:
            allure.attach(f"[{label}] 登录后仍在登录页：{url}", name=f"{label}-失败",
                           attachment_type=allure.attachment_type.TEXT)
            _attach_failure(page, f"{label}-登录失败")
            return False
        body = page.inner_text("body")
        if len(body) < 50:
            allure.attach(f"[{label}] 登录后页面内容过少（{len(body)}字符）", name=f"{label}-失败",
                           attachment_type=allure.attachment_type.TEXT)
            _attach_failure(page, f"{label}-页面异常")
            return False
        capture_screenshot(page, f"{label}-登录成功")
        allure.attach(f"[{label}] 登录成功，URL={url}，页面内容{len(body)}字符",
                       name=f"{label}-结果", attachment_type=allure.attachment_type.TEXT)
        return True
    except Exception as e:
        allure.attach(f"[{label}] 登录异常：{e}", name=f"{label}-失败",
                       attachment_type=allure.attachment_type.TEXT)
        _attach_failure(page, f"{label}-登录异常")
        return False


@allure.feature("登录检查")
@allure.title("TC-00 登录检查（demo_user + 管理员能力）")
@allure.severity(allure.severity_level.BLOCKER)
@pytest.mark.e2e
def test_login_check(browser):
    """验证 demo_user 能正常登录且管理后台可达（具备管理员权限）。失败则后续用例全部跳过。"""
    pg = browser.new_page()
    login_ok = False
    admin_ok = False
    try:
        login_ok = _try_login(pg, USERNAME, PASSWORD, "demo_user")
        if login_ok:
            # 管理员能力：智能体管理页（/agents 历史编排）可达
            try:
                pg.goto(f"{BASE}/agents", wait_until="domcontentloaded", timeout=20000)
                pg.wait_for_timeout(4000)
                body = pg.inner_text("body")
                admin_ok = ("编排" in body) or ("智能体" in body)
            except Exception:
                admin_ok = False
            if not admin_ok:
                capture_screenshot(pg, "demo_user-管理后台不可达")
                allure.attach("demo_user 未能访问智能体管理页（/agents）",
                               name="管理员能力-失败", attachment_type=allure.attachment_type.TEXT)
    finally:
        pg.close()

    login_state.LOGIN_OK = login_ok and admin_ok

    if not login_state.LOGIN_OK:
        with allure.step("登录检查失败，后续用例将跳过"):
            allure.attach(
                f"登录={'OK' if login_ok else 'FAIL'}, 管理员能力={'OK' if admin_ok else 'FAIL'}",
                name="登录检查结果", attachment_type=allure.attachment_type.TEXT)
        pytest.fail("登录检查失败，后续用例将跳过")
    else:
        allure.attach("demo_user 登录成功且管理后台可达", name="执行结果",
                       attachment_type=allure.attachment_type.TEXT)
