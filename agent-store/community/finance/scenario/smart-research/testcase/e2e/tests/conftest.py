"""smart-research E2E 测试共享 fixture。

环境变量：
  E2E_BASE      默认 https://demo.example.com（真实地址经环境变量注入）
  E2E_USERNAME  / E2E_PASSWORD   登录账号
"""
import logging
import os
from datetime import datetime, timezone

import allure
import pytest
from playwright.sync_api import sync_playwright

logger = logging.getLogger(__name__)

BASE = os.environ.get("E2E_BASE", "https://demo.example.com")
# 账号统一收敛到 demo_user（具备管理员权限）：admin / 员工甲 不再被自动化触碰
USERNAME = os.environ.get("E2E_USERNAME", "demo_user")
PASSWORD = os.environ.get("E2E_PASSWORD", "")
ADMIN_USERNAME = os.environ.get("E2E_ADMIN_USERNAME", "demo_user")
ADMIN_PASSWORD = os.environ.get("E2E_ADMIN_PASSWORD", "")
SHOT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "screenshots")


def pytest_configure(config):
    config.addinivalue_line("markers", "e2e: 真实在线生成，慢，需凭证")
    config.addinivalue_line("markers", "cleanup: 用例会创建会话/消息/报告，结束后自动清理环境")
    config.addinivalue_line("markers", "admin: admin账号用例")
    config.addinivalue_line("markers", "demo_user: 统一测试账号用例")


@pytest.fixture(scope="session")
def browser():
    with sync_playwright() as p:
        b = p.chromium.launch(headless=True)
        yield b
        b.close()


@pytest.fixture
def logged_in(browser):
    """已登录会话：goto 登录页 -> 填账密 -> 回车提交 -> 选角色 -> 跳转用户工作台。"""
    # 检查登录状态：test_00 已验证则继续，失败则跳过
    from login_state import LOGIN_OK
    if LOGIN_OK is False:
        pytest.skip("登录检查失败，跳过本用例")
    pg = browser.new_page()
    pg.goto(f"{BASE}/user/#/login", wait_until="networkidle", timeout=30000)
    pg.wait_for_timeout(1500)
    pg.fill("#username", USERNAME)
    pg.fill("#password", PASSWORD)
    pg.press("#password", "Enter")
    # 等待登录响应
    pg.wait_for_timeout(3000)
    
    # 检查是否有角色选择弹窗（多角色账号需要选角色）
    try:
        role_dialog = pg.locator('.ant-modal, [class*="role"], [class*="Role"]').first
        if role_dialog.is_visible(timeout=2000):
            # 选择第一个角色
            first_role = pg.locator('.ant-modal button, [class*="role"] button, [class*="Role"] button').first
            if first_role.is_visible(timeout=2000):
                first_role.click()
                pg.wait_for_timeout(2000)
    except Exception:
        logger.debug("角色选择弹窗处理失败（忽略，继续等待登录完成）", exc_info=True)
    
    # 等待登录完成
    pg.wait_for_timeout(3000)
    
    # 强制跳转到工作台
    pg.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=15000)
    pg.wait_for_timeout(3000)
    yield pg
    pg.close()


@pytest.fixture
def admin_logged_in(browser):
    """admin 登录会话：admin 账号登录，用于智能体管理等后台功能。"""
    # 检查登录状态：test_00 已验证则继续，失败则跳过
    from login_state import LOGIN_OK
    if LOGIN_OK is False:
        pytest.skip("登录检查失败，跳过本用例")
    pg = browser.new_page()
    pg.goto(f"{BASE}/user/#/login", wait_until="networkidle", timeout=30000)
    pg.wait_for_timeout(1500)
    pg.fill("#username", ADMIN_USERNAME)
    pg.fill("#password", ADMIN_PASSWORD)
    pg.press("#password", "Enter")
    pg.wait_for_timeout(3000)
    try:
        role_dialog = pg.locator('.ant-modal, [class*="role"], [class*="Role"]').first
        if role_dialog.is_visible(timeout=2000):
            first_role = pg.locator('.ant-modal button, [class*="role"] button, [class*="Role"] button').first
            if first_role.is_visible(timeout=2000):
                first_role.click()
                pg.wait_for_timeout(2000)
    except Exception:
        logger.debug("admin 角色选择弹窗处理失败（忽略，继续等待登录完成）", exc_info=True)
    pg.wait_for_timeout(3000)
    pg.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=15000)
    pg.wait_for_timeout(3000)
    yield pg
    pg.close()


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_call(item):
    """每个用例执行结束后：截图留证。

    注意：这里不再自动删除会话（历史版本会删侧栏第一条会话，曾误删团队手动
    生成的报告，2026-10-13 事故）。清理统一由 TC-06 按回归编号精确执行。
    """
    outcome = yield
    try:
        outcome.get_result()
        passed = True
    except BaseException:
        passed = False
    _capture_page_screenshot(item, passed)


def _capture_page_screenshot(item, passed):
    for arg_name in ("logged_in", "admin_logged_in"):
        pg = getattr(item, "funcargs", {}).get(arg_name)
        if pg is None:
            continue
        try:
            if pg.is_closed():
                continue
            data = pg.screenshot(type="png", timeout=10000)
        except Exception:
            logger.debug("截图失败，跳过该页面（用例：%s）", item.name, exc_info=True)
            continue
        status = "通过" if passed else "失败"
        allure.attach(data, name=f"用例截图（{status}）",
                      attachment_type=allure.attachment_type.PNG)
        try:
            os.makedirs(SHOT_DIR, exist_ok=True)
            # 时间戳前缀：截图不互相覆盖（此前固定名每轮覆盖，失败轮的截图会丢）
            stamp = datetime.now(tz=timezone.utc).astimezone().strftime("%m%d-%H%M%S")
            with open(os.path.join(SHOT_DIR, f"{stamp}_{item.name}.png"), "wb") as fh:
                fh.write(data)
        except OSError:
            pass
        break
