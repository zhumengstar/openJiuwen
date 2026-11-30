"""基本功能冒烟测试（对任意 E2E_BASE 环境自包含可跑）。

覆盖：站点可达与登录页展示、错误密码拒绝、用户登录+用户工作台、管理侧登录+管理后台。
不动业务数据、不跑报告生成重链路。
"""
import logging
import os

import allure
import pytest

from flows import BASE, do_step, check_step, capture_screenshot, _attach_failure

logger = logging.getLogger(__name__)

# 账号走环境变量注入（与 conftest/README 约定一致），demo_user 仅作缺省兜底
USERNAME = os.environ.get("E2E_USERNAME", "demo_user")
PASSWORD = os.environ.get("E2E_PASSWORD", "")
ADMIN_USERNAME = os.environ.get("E2E_ADMIN_USERNAME", "demo_user")
ADMIN_PASSWORD = os.environ.get("E2E_ADMIN_PASSWORD", "")

LOGIN_URL = f"{BASE}/user/#/login"
WORK_URL = f"{BASE}/user/#/"

USER_KEYWORDS = ["聊天", "对话", "智能体", "报告", "资源", "知识库", "质检", "评分", "溯源", "历史"]
ADMIN_KEYWORDS = ["概览", "智能体", "资源", "系统设置", "知识库", "模型", "Skill", "MCP"]


def _open_login(pg):
    resp = pg.goto(LOGIN_URL, wait_until="networkidle", timeout=30000)
    pg.wait_for_timeout(1500)
    return resp


def _submit_login(pg, username, password):
    do_step(pg, f"输入账号 {username} 并提交", lambda: (
        pg.fill("#username", username),
        pg.fill("#password", password),
        pg.press("#password", "Enter"),
        pg.wait_for_timeout(3000),
    ))
    # 多角色弹窗：选第一个角色
    do_step(pg, "处理角色选择弹窗（如有）", lambda: (
        (lambda d: (
            d.click() if d.is_visible(timeout=2000) else None,
            pg.wait_for_timeout(2000),
        ))(pg.locator('.ant-modal button, [class*="role"] button, [class*="Role"] button').first),
    )) if True else None


def _pick_role(pg):
    try:
        btn = pg.locator('.ant-modal button, [class*="role"] button, [class*="Role"] button').first
        if btn.is_visible(timeout=2000):
            btn.click()
            pg.wait_for_timeout(2000)
    except Exception:
        logger.debug("角色选择弹窗处理失败（忽略，继续流程）", exc_info=True)


def _goto_work(pg):
    pg.goto(WORK_URL, wait_until="networkidle", timeout=20000)
    pg.wait_for_timeout(3000)


def _body(pg):
    return pg.inner_text("body")


def _found_keywords(pg, kws):
    body = _body(pg)
    return [k for k in kws if k in body]


@allure.feature("基本功能冒烟")
@allure.title("TC-90 站点可达与登录页展示")
@allure.severity(allure.severity_level.BLOCKER)
@pytest.mark.e2e
def test_90_login_page(browser):
    pg = browser.new_page()
    try:
        resp = do_step(pg, "打开登录页 /user/#/login", lambda: _open_login(pg))
        status = getattr(resp, "status", None) if resp is not None else None
        check_step(pg, "站点可达（HTTP 2xx/3xx）",
                   status is None or status < 400,
                   expected="HTTP < 400", actual=f"HTTP {status}")
        check_step(pg, "登录表单可见（#username）",
                   pg.locator("#username").is_visible(timeout=5000),
                   expected="#username 输入框可见", actual=str(pg.locator("#username").is_visible()))
        check_step(pg, "密码框可见（#password）",
                   pg.locator("#password").is_visible(timeout=5000),
                   expected="#password 输入框可见", actual=str(pg.locator("#password").is_visible()))
        btn = pg.locator('button:has-text("登"), button[type="submit"], input[type="submit"]').first
        check_step(pg, "登录按钮可见",
                   btn.is_visible(timeout=5000),
                   expected="登录按钮可见", actual=str(btn.is_visible()))
        capture_screenshot(pg, "TC-90 登录页")
        allure.attach(f"标题：{pg.title()}\nURL：{pg.url}\n首屏文本前500字：\n{_body(pg)[:500]}",
                      name="登录页信息", attachment_type=allure.attachment_type.TEXT)
    except Exception:
        _attach_failure(pg, "TC-90")
        raise
    finally:
        pg.close()


@allure.feature("基本功能冒烟")
@allure.title("TC-91 错误密码登录被拒绝")
@allure.severity(allure.severity_level.CRITICAL)
@pytest.mark.e2e
def test_91_wrong_password_rejected(browser):
    pg = browser.new_page()
    try:
        do_step(pg, "打开登录页", lambda: _open_login(pg))
        do_step(pg, "输入 demo_user / 错误密码 并提交", lambda: (
            pg.fill("#username", USERNAME),
            pg.fill("#password", "WrongPass@123!"),
            pg.press("#password", "Enter"),
            pg.wait_for_timeout(3500),
        ))
        _pick_role(pg)
        url = pg.url
        body = _body(pg)
        err_visible = False
        for sel in ('.ant-message-error', '[class*="error"]', '[class*="Error"]',
                    'text=失败', 'text=错误', 'text= incorrect', 'text=无效'):
            try:
                if pg.locator(sel).first.is_visible(timeout=800):
                    err_visible = True
                    break
            except Exception:
                logger.debug("探测错误提示选择器「%s」失败，尝试下一个", sel, exc_info=True)
                continue
        check_step(pg, "错误密码被拒绝（仍在登录页或出现错误提示）",
                   ("/login" in url) or err_visible,
                   expected="停留在登录页或出现错误提示",
                   actual=f"URL={url}；错误提示可见={err_visible}")
        capture_screenshot(pg, "TC-91 错误密码被拒绝")
        allure.attach(f"URL：{url}\n错误提示可见：{err_visible}\n页面文本前300字：\n{body[:300]}",
                      name="TC-91 结果", attachment_type=allure.attachment_type.TEXT)
    except Exception:
        _attach_failure(pg, "TC-91")
        raise
    finally:
        pg.close()


@allure.feature("基本功能冒烟")
@allure.title("TC-92 用户登录成功，用户工作台可用")
@allure.severity(allure.severity_level.BLOCKER)
@pytest.mark.e2e
def test_92_user_login_workbench(browser):
    pg = browser.new_page()
    try:
        do_step(pg, "打开登录页", lambda: _open_login(pg))
        do_step(pg, f"输入账号 {USERNAME} 正确密码并提交", lambda: (
            pg.fill("#username", USERNAME),
            pg.fill("#password", PASSWORD),
            pg.press("#password", "Enter"),
            pg.wait_for_timeout(3500),
        ))
        _pick_role(pg)
        _goto_work(pg)
        url = pg.url
        body = _body(pg)
        check_step(pg, "登录成功离开登录页", "/login" not in url,
                   expected="URL 不含 /login", actual=f"URL={url}")
        check_step(pg, "工作台有正常内容（正文≥50字）", len(body) >= 50,
                   expected="正文 ≥ 50 字符", actual=f"{len(body)} 字符")
        found = _found_keywords(pg, USER_KEYWORDS)
        check_step(pg, "工作台识别到核心模块入口（≥1个）", len(found) >= 1,
                   expected="识别到 ≥1 个关键词", actual=f"识别到：{found}")
        capture_screenshot(pg, "TC-92 用户工作台")
        allure.attach(f"URL：{url}\n识别到的模块关键词：{found}\n正文前600字：\n{body[:600]}",
                      name="TC-92 结果", attachment_type=allure.attachment_type.TEXT)
    except Exception:
        _attach_failure(pg, "TC-92")
        raise
    finally:
        pg.close()


@allure.feature("基本功能冒烟")
@allure.title("TC-93 admin登录成功，管理后台可用")
@allure.severity(allure.severity_level.BLOCKER)
@pytest.mark.e2e
def test_93_admin_login_workbench(browser):
    pg = browser.new_page()
    try:
        do_step(pg, "打开登录页", lambda: _open_login(pg))
        do_step(pg, f"输入账号 {ADMIN_USERNAME} 正确密码并提交", lambda: (
            pg.fill("#username", ADMIN_USERNAME),
            pg.fill("#password", ADMIN_PASSWORD),
            pg.press("#password", "Enter"),
            pg.wait_for_timeout(3500),
        ))
        _pick_role(pg)
        _goto_work(pg)
        url = pg.url
        body = _body(pg)
        check_step(pg, "登录成功离开登录页", "/login" not in url,
                   expected="URL 不含 /login", actual=f"URL={url}")
        check_step(pg, "管理后台有正常内容（正文≥50字）", len(body) >= 50,
                   expected="正文 ≥ 50 字符", actual=f"{len(body)} 字符")
        found = _found_keywords(pg, ADMIN_KEYWORDS)
        check_step(pg, "管理后台识别到核心模块入口（≥1个）", len(found) >= 1,
                   expected="识别到 ≥1 个关键词", actual=f"识别到：{found}")
        capture_screenshot(pg, "TC-93 管理后台")
        allure.attach(f"URL：{url}\n识别到的模块关键词：{found}\n正文前600字：\n{body[:600]}",
                      name="TC-93 结果", attachment_type=allure.attachment_type.TEXT)
    except Exception:
        _attach_failure(pg, "TC-93")
        raise
    finally:
        pg.close()
