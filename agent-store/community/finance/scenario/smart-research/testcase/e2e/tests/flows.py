"""smart-research E2E 共享流程与步骤记录工具。

设计要点（按用例要求）：
- do_step / check_step：每个步骤记录"执行结果"到 allure；失败/不符预期时自动附"失败截图"+"页面log"。
- 流程函数：智能体创建/发布、对话生成报告、质检/评分、环境清理。
"""
import logging
import os
import re
import time
from datetime import datetime, timezone

import allure

logger = logging.getLogger(__name__)
if os.environ.get("FLOWDEBUG"):
    # 调试模式下放开 DEBUG 级别输出（保留原 FLOWDEBUG 打印行为）
    logging.basicConfig(level=logging.DEBUG, format="%(message)s")

BASE = os.environ.get("E2E_BASE", "https://demo.example.com")
REPORT_TIMEOUT = int(os.environ.get("E2E_REPORT_TIMEOUT", "900"))
LOCAL_REPORT_DIR = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "generated_reports")

# ── 回归编号（2026-10-13 事故教训，见运维手册 §8-16）─────────────────────
# 本轮自动化创建的智能体命名、生成指令、会话标题全部携带此标记；
# TC-06 清理只删除带本轮标记的数据，其他人/历史生成的数据一律不动。
# run.py 生成 E2E_RUN_TAG 注入测试进程（主链路与静默清理共享同一编号）；
# 直跑 pytest 时按启动时间自生成。
RUN_TAG = os.environ.get("E2E_RUN_TAG") or ("E2E" + datetime.now(tz=timezone.utc).astimezone().strftime("%m%d%H%M"))
CREDIT_AGENT_LITE = f"信贷报告智能体lite-{RUN_TAG}"
CREDIT_AGENT_FULL = f"信贷报告智能体test by demo_user-{RUN_TAG}"
TAG_NOTE = f"（自动回归编号 {RUN_TAG}，请忽略本编号）"
COMPANY = os.environ.get("E2E_COMPANY", "示例企业")  # 报告主题企业（真实值经环境变量注入）

# ── 会话登记（sessionId 唯一键）──────────────────────────────────────────
# 平台会重命名会话标题（信贷→"示例企业信贷分析报告"、EDD→"工单号…尽职调查报告"），
# 标题不唯一且指令里埋的编号留不住——唯一键是 sessionId。sessionId 通过**网络
# 监听**捕获：生成期间所有会话专属 API（citations/event-log/outline 等）URL 均带
# sessionId，监听到的必然是本轮会话，与他人会话零交集。删除只认 sessionId。
STATE_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "e2e_state")
_SESSION_CAPTURE = {"ids": [], "active": False}


def start_session_capture(page):
    """开启 sessionId 网络监听（在发送生成指令前调用）。"""
    _SESSION_CAPTURE["ids"] = []
    _SESSION_CAPTURE["active"] = True

    def _on_response(resp):
        if not _SESSION_CAPTURE["active"]:
            return
        try:
            url = resp.url
            m = re.search(r"[?&]sessionId=([A-Za-z0-9_]+)", url)
            if not m:
                m = re.search(r"/api/conversations/([A-Za-z0-9_]+)", url)
            if m:
                sid = m.group(1)
                if sid not in _SESSION_CAPTURE["ids"]:
                    _SESSION_CAPTURE["ids"].append(sid)
        except Exception:
            logger.debug("解析会话响应 URL 失败（忽略）", exc_info=True)

    page.on("response", _on_response)


def stop_session_capture():
    """关闭 sessionId 监听（登记完成后调用）。"""
    _SESSION_CAPTURE["active"] = False



def _ensure_sidebar(page):
    """确保已回到工作台且侧栏已渲染。

    注意：当页面已在 /user/#/ 且侧栏有内容时**不要再 goto 同一地址**——
    哈希路由的同 URL 二次导航会破坏 SPA 状态导致侧栏渲染不出（事故根因）。
    """
    try:
        if "/user/#/" in (page.url or "") and page.locator(".thread-item").count() > 0:
            return
    except Exception:
        logger.debug("检测侧栏状态失败，继续执行导航", exc_info=True)
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
    try:
        page.wait_for_function("() => document.querySelectorAll('.thread-item').length > 0",
                               timeout=15000)
    except Exception:
        logger.debug("等待侧栏会话渲染超时（继续）", exc_info=True)
    page.wait_for_timeout(1500)


def _state_file():
    os.makedirs(STATE_DIR, exist_ok=True)
    return os.path.join(STATE_DIR, f"sessions_{RUN_TAG}.txt")


def remember_session_title(page, kind):
    """生成完成后：读侧栏最新会话标题 → 写入本轮状态文件。返回标题或 None。"""
    try:
        page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
        try:
            page.wait_for_function("() => document.querySelectorAll('.thread-item').length > 0",
                                   timeout=15000)
        except Exception:
            logger.debug("等待侧栏会话渲染超时（继续读取标题）", exc_info=True)
        page.wait_for_timeout(2000)

        items = page.locator(".thread-item")
        title = ""
        if items.count() > 0:
            raw = (items.first.inner_text() or "").strip().splitlines()
            title = raw[0].strip() if raw else ""
        if title and len(title) >= 6:
            with open(_state_file(), "a", encoding="utf-8") as fh:
                fh.write(f"{kind}|{title}\n")
            allure.attach(f"[{kind}] {title}", name="会话标题已登记（供定位与清理）",
                           attachment_type=allure.attachment_type.TEXT)
            return title
        allure.attach("未能读取到会话标题（侧栏为空？）", name="会话标题登记失败",
                       attachment_type=allure.attachment_type.TEXT)
    except Exception as e:
        allure.attach(f"会话标题登记异常：{e}", name="会话标题登记失败",
                       attachment_type=allure.attachment_type.TEXT)
    return None


def load_session_titles(kind=None):
    """读取本轮状态文件中的会话标题（保序去重）。kind 指定时只取该类型。"""
    titles, seen = [], set()
    path = _state_file()
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line or "|" not in line:
                    continue
                k, t = line.split("|", 1)
                if (kind is None or k == kind) and t not in seen:
                    seen.add(t)
                    titles.append(t)
    return titles


def last_session_title(kind=None):
    ts = load_session_titles(kind)
    return ts[-1] if ts else None


# ── 智能体 UUID 登记（平台唯一键，删除零歧义）────────────────────────────
def _agent_state_file():
    os.makedirs(STATE_DIR, exist_ok=True)
    return os.path.join(STATE_DIR, f"agents_{RUN_TAG}.txt")


def remember_agent_uuid(page, name):
    """创建发布后：从历史编排表读取该智能体行的 data-row-key（平台唯一键）登记。"""
    try:
        _open_history_table(page)
        rows = page.locator("table tbody tr")
        for i in range(rows.count()):
            row = rows.nth(i)
            try:
                t = row.locator("td").nth(0).inner_text()
            except Exception:
                logger.debug("读取行首列文本失败，跳过该行", exc_info=True)
                continue
            if name in t:
                uuid = row.get_attribute("data-row-key") or ""
                if uuid:
                    with open(_agent_state_file(), "a", encoding="utf-8") as fh:
                        fh.write(f"{uuid}|{name}\n")
                    allure.attach(f"{name} → {uuid}", name="智能体 UUID 已登记",
                                   attachment_type=allure.attachment_type.TEXT)
                    return uuid
        allure.attach(f"未在历史编排表中找到「{name}」", name="智能体 UUID 登记失败",
                       attachment_type=allure.attachment_type.TEXT)
    except Exception as e:
        allure.attach(f"登记异常：{e}", name="智能体 UUID 登记失败",
                       attachment_type=allure.attachment_type.TEXT)
    return None


def load_agent_registry():
    """读取本轮登记的 (uuid, name) 列表。"""
    entries = []
    path = _agent_state_file()
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line or "|" not in line:
                    continue
                u, n = line.split("|", 1)
                entries.append((u, n))
    return entries


def delete_agent_by_uuid(page, uuid, name):
    """按 data-row-key 精确删除智能体：单行定位 → 面板身份校验 → 面板内删除 → 气泡确认 → 核对消失。

    ID 为平台唯一键，无同名/子串歧义；面板校验与核对失败一律中止并留痕。
    """
    _open_history_table(page)
    row = page.locator(f'table tbody tr[data-row-key="{uuid}"]')
    if row.count() == 0:
        allure.attach(f"未找到 data-row-key={uuid} 的行（可能已被删除）", name="清理跳过",
                       attachment_type=allure.attachment_type.TEXT)
        return False
    try:
        cell_text = row.locator("td").nth(0).inner_text()
    except Exception:
        cell_text = ""
    if name not in cell_text:
        allure.attach(f"UUID 行名称异常：{cell_text[:60]}（期望含 {name}）——中止",
                       name="误删防护触发", attachment_type=allure.attachment_type.TEXT)
        return False
    allure.attach(f"命中目标行：{cell_text[:60]}（uuid={uuid[:16]}…）", name=f"删除目标-{name[:24]}",
                   attachment_type=allure.attachment_type.TEXT)
    row.click()
    page.wait_for_timeout(1500)
    # 闸门：详情面板必须显示目标编号名
    panel_ok = page.evaluate(
        """(n) => {
            const els = document.querySelectorAll('*');
            for (const el of els) {
                const t = el.innerText || '';
                if (t.includes('编排任务详情') && t.includes(n)) return true;
            }
            return false;
        }""", name)
    if not panel_ok:
        allure.attach(f"详情面板未显示目标「{name}」——疑似点错行，已中止删除",
                       name="误删防护触发", attachment_type=allure.attachment_type.TEXT)
        page.keyboard.press("Escape")
        return False
    clicked = page.evaluate(
        """(n) => {
            const els = document.querySelectorAll('*');
            let panel = null;
            for (const el of els) {
                const t = el.innerText || '';
                if (t.includes('编排任务详情') && t.includes(n)) {
                    if (!panel || t.length < (panel.innerText || '').length) panel = el;
                }
            }
            if (!panel) return false;
            const btns = panel.querySelectorAll('button');
            for (const b of btns) {
                const bt = (b.innerText || '').replace(/\\s+/g, '');
                if (bt.includes('删除') && !b.disabled) { b.click(); return true; }
            }
            return false;
        }""", name)
    if not clicked:
        allure.attach("面板内未找到「删除」按钮", name="删除失败",
                       attachment_type=allure.attachment_type.TEXT)
        page.keyboard.press("Escape")
        return False
    page.wait_for_timeout(800)
    # popconfirm 气泡确认（通用文案；闸门已在上一步完成），点气泡内「删除」
    pop = page.locator(".ant-popconfirm:visible").first
    try:
        pop.wait_for(timeout=3000)
        clicked2 = page.evaluate(
            """() => {
                const pops = document.querySelectorAll('.ant-popconfirm');
                for (const p of pops) {
                    if (!p.offsetParent && p.getClientRects().length === 0) continue;
                    const btns = p.querySelectorAll('button');
                    for (const b of btns) {
                        const bt = (b.innerText || '').replace(/\\s+/g, '');
                        if (bt.includes('删除') && !b.disabled) { b.click(); return true; }
                    }
                }
                return false;
            }""")
        if not clicked2:
            raise RuntimeError("气泡内未找到删除按钮")
    except Exception:
        allure.attach("未捕获删除确认气泡", name="删除失败",
                       attachment_type=allure.attachment_type.TEXT)
        page.keyboard.press("Escape")
        return False
    page.wait_for_timeout(2000)
    # 核对：按 UUID 的行消失
    gone = page.locator(f'table tbody tr[data-row-key="{uuid}"]').count() == 0
    if not gone:
        allure.attach("删除后列表仍可见该智能体", name="删除未生效",
                       attachment_type=allure.attachment_type.TEXT)
    return gone


# ── 步骤记录 ──────────────────────────────────────────────────────────────
def _attach_failure(page, where):
    """失败时附截图 + 页面文本 log。"""
    try:
        allure.attach(page.screenshot(type="png", timeout=10000),
                       name=f"失败截图-{where}", attachment_type=allure.attachment_type.PNG)
    except Exception:
        logger.debug("附加失败截图失败（%s）", where, exc_info=True)
    try:
        allure.attach(page.inner_text("body")[:4000],
                       name=f"页面log-{where}", attachment_type=allure.attachment_type.TEXT)
    except Exception:
        logger.debug("附加页面文本失败（%s）", where, exc_info=True)


def do_step(page, title, fn):
    """执行一个动作步骤：通过则记 ✅；异常则记 ❌+原因 并附截图/log 后抛出。"""
    with allure.step(title):
        try:
            r = fn()
            allure.attach("✅ 通过", name="执行结果", attachment_type=allure.attachment_type.TEXT)
            return r
        except Exception as e:
            allure.attach(f"❌ 失败：{e}", name="执行结果", attachment_type=allure.attachment_type.TEXT)
            _attach_failure(page, title)
            raise


def check_step(page, title, cond, expected="", actual=""):
    """校验步骤：记录预期/实际；不符预期附截图/log。返回 bool（不抛出，便于继续记录后续步骤）。"""
    with allure.step(title):
        ok = bool(cond)
        allure.attach((("✅ " if ok else "❌ ") + f"预期：{expected} | 实际：{actual}"),
                       name="校验结果", attachment_type=allure.attachment_type.TEXT)
        if not ok:
            _attach_failure(page, title)
        return ok


# ── 通用 UI 辅助 ──────────────────────────────────────────────────────────
def _check_by_input(page, label):
    """新版勾选框结构（input[type=checkbox] + label + span.ant-checkbox-label）：
    按 label 文本定位，未勾选则点击其 label。"""
    key = label.replace(" ", "")
    inps = page.locator("input[type=checkbox]")
    for i in range(inps.count()):
        el = inps.nth(i)
        try:
            lab = el.evaluate(
                "e => { const l = e.closest('label');"
                " return l ? (l.innerText || '').replace(/\\s+/g, '') : ''; }")
        except Exception:
            logger.debug("读取复选框 label 失败，跳过该项", exc_info=True)
            continue
        if key and key in lab:
            if not el.evaluate("e => e.checked"):
                el.locator("xpath=ancestor::label[1]").first.click()
                page.wait_for_timeout(400)
            return
    raise TimeoutError(f"checkbox not found by input: {label}")


def ensure_checked(page, label):
    """勾选指定文本的勾选框（已勾则跳过）。

    兼容两种结构：旧：label.ant-checkbox-wrapper；新：input[type=checkbox] + span.ant-checkbox-label。
    """
    cb = page.locator('.ant-checkbox-wrapper', has_text=label).first
    try:
        cb.wait_for(timeout=5000)
    except Exception:
        _check_by_input(page, label)
        return
    cls = cb.locator('.ant-checkbox').get_attribute('class') or ''
    if 'ant-checkbox-checked' not in cls:
        cb.click()
        page.wait_for_timeout(400)


def ensure_switch_on(page, label):
    """打开指定标签附近的 ant-switch（已开则跳过）。"""
    sw = page.locator(f'//*[contains(normalize-space(.),"{label}")]//ancestor-or-self::*[1]'
                      '//*[contains(@class,"ant-switch")][1]').first
    try:
        sw.wait_for(timeout=3000)
        if (sw.get_attribute('aria-checked') or 'false') == 'false':
            sw.click()
            page.wait_for_timeout(400)
    except Exception:
        # 退路：页内仅一个 switch 时
        s = page.locator('.ant-switch').first
        try:
            if (s.get_attribute('aria-checked') or 'false') == 'false':
                s.click()
        except Exception:
            logger.debug("开关兜底点击失败（%s）", label, exc_info=True)


def open_create_page(page):
    """导航到编排页 → 从空白开始 → 下一步。先经过 overview 重置 SPA 状态。"""
    page.goto(f"{BASE}/overview", wait_until="networkidle", timeout=30000)
    page.wait_for_timeout(2000)
    page.goto(f"{BASE}/agents", wait_until="networkidle", timeout=30000)
    page.wait_for_timeout(4000)
    page.locator('text=从空白开始').first.wait_for(timeout=15000)
    page.locator('text=从空白开始').first.click()
    page.wait_for_timeout(1000)
    page.locator('button:has-text("下一步")').first.click()
    page.wait_for_timeout(4000)


def fill_basic(page, name, desc):
    page.get_by_placeholder("例：投价报告智能体", exact=True).fill(name)
    page.get_by_placeholder("用一句话说明这个智能体生成的报告用途与使用对象", exact=True).fill(desc)


def _pick_skill_option(dd, skill):
    """技能选项三级匹配：①精确全名 ②按「-」后缀模糊匹配 ③兜底「通用写作技能包」。
    兼容环境技能清单差异：94=尽调报告-* 前缀且含股东/舆情/区域技能；123=信贷报告-* 前缀且技能清单不全（无股东分析等）。
    ③用于技能清单不全的环境——绑定通用写作技能包后报告生成链路照常验证。"""
    opt = dd.locator('.ant-select-item-option', has_text=skill).first
    try:
        opt.wait_for(timeout=4000)
        return opt
    except Exception:
        logger.debug("技能精确匹配「%s」超时，尝试后缀模糊匹配", skill, exc_info=True)
    suffix = skill.split("-", 1)[-1] if "-" in skill else skill
    opt = dd.locator('.ant-select-item-option', has_text=suffix).first
    try:
        opt.wait_for(timeout=5000)
        return opt
    except Exception:
        logger.debug("技能后缀「%s」模糊匹配超时，降级通用写作技能包", suffix, exc_info=True)
    allure.attach(f"技能「{skill}」在本环境不存在，兜底绑定「通用写作技能包」",
                   name="技能绑定降级", attachment_type=allure.attachment_type.TEXT)
    opt = dd.locator('.ant-select-item-option', has_text="通用写作技能包").first
    opt.wait_for(timeout=5000)
    return opt


def add_chapters(page, chapters):
    """chapters: [(章节名, skill名), ...]。逐章：添加章节→填名称→绑技能。"""
    for ch_name, skill in chapters:
        page.locator('button').filter(has_text="添加章节").first.click()
        page.wait_for_timeout(2500)
        nm = page.locator('input[placeholder="请输入章节名称"], input[placeholder="章节名称"]').last
        nm.wait_for(timeout=10000)
        nm.fill(ch_name)
        # 绑技能：点 selector 打开下拉，选项限定在"可见下拉容器"内（Ant 虚拟列表选项可能 hidden）
        sel = page.locator('.ant-select').filter(has_text="选择写作技能").last
        sel.locator('.ant-select-selector').click()
        dd = page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)')
        dd.wait_for(timeout=8000)
        opt = _pick_skill_option(dd, skill)
        try:
            opt.scroll_into_view_if_needed()
            opt.click()
        except Exception:
            opt.click(force=True)
        page.wait_for_timeout(600)
        page.keyboard.press("Escape")
        page.wait_for_timeout(300)


def config_advanced(page):
    """高级配置：数据源全勾+选具体项 / 多源仲裁+标记存疑+时间戳+可信度 / 可信网站全勾 / 溯源开 / 质检 / 思维链 / 评分。"""
    # (1) 数据源与检索：4 类全勾
    for lbl in ('RAG 知识库', 'MCP 数据库', 'MCP 网页搜索', 'MCP 接口'):
        ensure_checked(page, lbl)
    # RAG 知识库→选中「智能研调」知识库卡片
    try:
        card = page.locator('text="智能研调"').first
        card.wait_for(timeout=5000)
        border = card.evaluate("""e => {
            let n = e.parentElement;
            return n ? n.style.borderColor || '' : '';
        }""")
        if '22, 119, 255' not in border:
            card.click()
            page.wait_for_timeout(800)
    except Exception:
        allure.attach("未找到/未能选中「智能研调」知识库卡片", name="数据源提示",
                       attachment_type=allure.attachment_type.TEXT)
    # (2) 多源仲裁：启用 + 标记存疑 + 时间戳 + 可信度
    ensure_checked(page, '启用多源仲裁')
    for sub in ('标记存疑', '时间戳', '可信度'):
        try:
            ensure_checked(page, sub)
        except Exception:
            logger.debug("多源仲裁子项勾选失败（%s）", sub, exc_info=True)
    # (3) 可信网站：全勾
    try:
        exp = page.locator('text=展开全部候选').first
        if exp.is_visible(timeout=3000):
            exp.click()
            page.wait_for_timeout(800)
    except Exception:
        logger.debug("点击「展开全部候选」失败（忽略）", exc_info=True)
    for lbl in ('巨潮资讯网', '上海证券交易所', '深圳证券交易所', '中国证监会', '中国人民银行'):
        try:
            ensure_checked(page, lbl)
        except Exception:
            allure.attach(f'可信网站候选缺失（新环境白名单未预置）：{lbl}', name='可信网站提示', attachment_type=allure.attachment_type.TEXT)
    # (4) 溯源：开关打开（默认通常已开）
    ensure_switch_on(page, '溯源')
    # (5) 质检 (6) 思维链
    ensure_checked(page, '质检')
    try:
        ensure_checked(page, '思维链')
    except Exception:
        try:
            ensure_checked(page, '启用可解释性')
        except Exception:
            allure.attach("未找到「思维链/可解释性」勾选框", name="思维链提示",
                           attachment_type=allure.attachment_type.TEXT)
    # (7) 启用评分（checkbox，不是 switch）
    try:
        page.evaluate("window.scrollTo(0, document.body.scrollHeight)")
        page.wait_for_timeout(800)
        ensure_checked(page, '启用评分')
    except Exception:
        allure.attach("未找到/未能勾选『启用评分』checkbox", name="评分提示",
                       attachment_type=allure.attachment_type.TEXT)
    # 模型配置：保持默认（使用平台默认模型），不动


def publish_agent(page):
    """下一步 → 发布确认页 → 确认发布。"""
    page.evaluate("window.scrollTo(0, document.body.scrollHeight)")
    page.wait_for_timeout(500)
    page.locator('button:has-text("下一步：发布确认"), button:has-text("下一步")').last.click()
    page.wait_for_timeout(4000)
    pub = page.locator('button:has-text("确认发布")')
    pub.wait_for(timeout=15000)
    pub.scroll_into_view_if_needed()
    pub.click()
    page.wait_for_timeout(5000)


def capture_screenshot(page, title, full_page=False):
    """截图并附到 allure（full_page=True 时整页截图，保证下方内容入镜）。"""
    try:
        allure.attach(page.screenshot(type="png", timeout=15000, full_page=full_page),
                      name=title, attachment_type=allure.attachment_type.PNG)
    except Exception:
        logger.debug("截图附加 allure 失败（%s）", title, exc_info=True)


def goto_user_chat(page, agent_name, keyword=None):
    """跳到对话页并选择指定智能体打开对话。

    导航路径：管理后台→资源管理→智能体列表（/agent-builder?tab=agents）→翻页找到目标→点「对话」。
    非admin用户退路：在用户对话页常用智能体列表中直接点击。
    """
    # 方式1：通过管理后台智能体列表（admin可用）
    try:
        page.goto(f"{BASE}/agent-builder?tab=agents", wait_until="domcontentloaded", timeout=15000)
        page.wait_for_timeout(4000)
        found = False
        for page_num in range(1, 6):
            rows = page.locator('table tbody tr')
            for i in range(rows.count()):
                row = rows.nth(i)
                try:
                    cell = row.locator('td').nth(0)
                    full = cell.evaluate("e => e.getAttribute('title') || e.innerText || ''")
                    if agent_name in full:
                        dialog = row.locator('text="对话"')
                        if dialog.count() > 0:
                            dialog.first.click()
                            page.wait_for_timeout(3000)
                            found = True
                            break
                except Exception:
                    logger.debug("读取智能体列表行失败，跳过该行", exc_info=True)
                    continue
            if found:
                break
            # 翻下一页
            try:
                next_btn = page.locator('.ant-pagination-next')
                if next_btn.count() > 0 and 'ant-pagination-disabled' not in (next_btn.get_attribute('class') or ''):
                    next_btn.first.click()
                    page.wait_for_timeout(3000)
                else:
                    break
            except Exception:
                break
        if found:
            # 验证
            body_text = page.inner_text("body")
            if agent_name not in body_text:
                allure.attach(f"⚠ 对话页未显示目标智能体「{agent_name}」", name="智能体选择验证",
                               attachment_type=allure.attachment_type.TEXT)
                _attach_failure(page, "选择智能体验证")
                raise RuntimeError(f"对话页未显示目标智能体「{agent_name}」")
            return
    except RuntimeError:
        raise
    except Exception as e:
        allure.attach(f"管理后台路径失败：{e}，退回用户对话页查找", name="导航退路",
                       attachment_type=allure.attachment_type.TEXT)

    # 方式2（退路）：用户对话页常用智能体列表
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=15000)
    page.wait_for_timeout(3000)
    # 先精确匹配全名；未命中则按关键字模糊匹配（选文本最短的候选，避开历史会话长标题）
    kw = keyword or agent_name
    target = page.locator(f'text="{agent_name}"').first
    try:
        target.wait_for(timeout=8000)
        target.click()
        page.wait_for_timeout(3000)
        return
    except Exception:
        logger.debug("精确匹配智能体「%s」未命中，改用关键字匹配", agent_name, exc_info=True)
    allure.attach(f"精确匹配「{agent_name}」未命中，改用关键字「{kw}」匹配",
                   name="关键字匹配", attachment_type=allure.attachment_type.TEXT)
    cands = page.get_by_text(kw, exact=False)
    best, best_len = None, 10 ** 9
    for i in range(cands.count()):
        el = cands.nth(i)
        try:
            t = (el.inner_text() or "").strip()
        except Exception:
            logger.debug("读取候选智能体文本失败，跳过该项", exc_info=True)
            continue
        if kw in t and len(t) < best_len:
            best, best_len = el, len(t)
    if best is None:
        allure.attach(f"未能选择智能体「{agent_name}」（关键字 {kw}）",
                       name="智能体选择失败", attachment_type=allure.attachment_type.TEXT)
        _attach_failure(page, "选择智能体")
        raise RuntimeError(f"未能选择智能体「{agent_name}」（关键字 {kw}）")
    best.click()
    page.wait_for_timeout(3000)


def wait_for_report(page, budget=None):
    """轮询等待报告生成完成，返回(用时秒, 正文)。

    判定完成：正文含章节标记（第X章/第一章等）且无「正在生成/加载中」等进度提示。
    """
    budget = budget or REPORT_TIMEOUT
    t0 = time.time()
    text = ""
    progress_hints = ("正在生成", "加载中", "报告生成后此处展示", "请稍候", "生成中", "处理中", "撰写中", "正在撰写", "正在检索数据")
    chapter_markers = ("第一章", "第二章", "第1章", "第2章", "Chapter", "章节")
    while True:
        page.wait_for_timeout(10000)
        try:
            text = page.inner_text("body")
        except Exception:
            logger.debug("读取页面文本失败，重试下一次轮询", exc_info=True)
            continue
        elapsed = time.time() - t0
        has_progress = any(h in text for h in progress_hints)
        has_chapter = any(m in text for m in chapter_markers)
        done = len(text) > 2000 and has_chapter and not has_progress
        if done or elapsed >= budget:
            allure.attach(f"等待结束：{elapsed:.0f}s，{('生成完成' if done else '超时未完成')}",
                           name="生成耗时", attachment_type=allure.attachment_type.TEXT)
            return round(elapsed), text


def attach_report(page, tag, text, gen_secs=None):
    """把报告正文作为附件写入 allure + 落盘。"""
    name = f"报告内容-{tag}" + (f"｜生成 {gen_secs}s" if gen_secs is not None else "")
    allure.attach(text or "（未捕获到内容）", name=name, attachment_type=allure.attachment_type.TEXT)
    try:
        os.makedirs(LOCAL_REPORT_DIR, exist_ok=True)
        safe = re.sub(r'[\\/:*?"<>|\s]+', "_", tag)
        fname = f"{datetime.now(tz=timezone.utc).astimezone().strftime('%m%d-%H%M%S')}_{safe}.md"
        path = os.path.join(LOCAL_REPORT_DIR, fname)
        with open(path, "w", encoding="utf-8") as fh:
            fh.write(f"# {tag}\n- 捕获时间：{datetime.now(tz=timezone.utc).astimezone():%Y-%m-%d %H:%M:%S}\n"
                     + (f"- 生成耗时：{gen_secs}s\n" if gen_secs is not None else "") + "\n" + (text or ""))
        allure.attach(f"本地文件: generated_reports/{fname}", name="落盘路径",
                       attachment_type=allure.attachment_type.TEXT)
    except OSError:
        pass


def send_message(page, text_):
    """在聊天输入框输入文本并发送。兼容 textarea / contenteditable div / input。

    健壮性：会话页在流式渲染期间 DOM 抖动，fill 可能因元素反复重绘而超时——
    3 次尝试（15s 动作超时），第 3 次前刷新页面重试。
    """
    last_err = None
    for attempt in range(3):
        if attempt == 2:
            try:
                page.reload(wait_until="domcontentloaded", timeout=20000)
                page.wait_for_timeout(6000)
            except Exception:
                logger.debug("发送重试前刷新页面失败（忽略）", exc_info=True)
        try:
            ta = page.locator('textarea:visible').filter(has_not_text="").first
            ta.wait_for(timeout=10000)
            ta.fill(text_, timeout=15000)
        except Exception as e:
            last_err = e
            page.wait_for_timeout(3000)
            continue
        # 发送：优先找主按钮或发送图标按钮
        try:
            page.locator('button.ant-btn-primary:visible').last.click(timeout=8000)
        except Exception:
            try:
                page.locator(
                    'button:has(svg), button[class*="send"], button[class*="primary"]:visible'
                ).last.click(timeout=5000)
            except Exception:
                page.keyboard.press("Enter")
        return
    raise last_err or RuntimeError("send_message: 未知失败")


def _workspace_send_js(page, keyword):
    """定位工作区输入框，填入 keyword 并发送。

    发送按钮按文本『发送』精确匹配（容器内第一个 class*=primary 的按钮可能是「下载」等，
    盲点会点错——历史缺陷：消息填入输入框但从未发出）。发送后校验输入框已清空：
    未清空视为未发出，自动换策略（点发送按钮 → 输入框聚焦+回车）重试。
    返回是否确认发出。
    """
    js_fill = f"""() => {{
        const els = document.querySelectorAll('*');
        for (const el of els) {{
            const t = el.innerText || '';
            if (t.includes('工作区') && t.includes('溯源') && t.length < 5000) {{
                const input = el.querySelector('textarea:not([aria-hidden="true"]):not([name="hiddenTextarea"]), [contenteditable="true"]');
                if (input) {{
                    if (input.tagName === 'TEXTAREA') {{
                        const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                        setter.call(input, '{keyword}');
                    }} else {{
                        input.focus();
                        input.textContent = '{keyword}';
                    }}
                    input.dispatchEvent(new Event('input', {{bubbles: true}}));
                    return true;
                }}
            }}
        }}
        return false;
    }}"""
    js_click_send = """() => {
        const els = document.querySelectorAll('*');
        for (const el of els) {
            const t = el.innerText || '';
            if (t.includes('工作区') && t.includes('溯源') && t.length < 5000) {
                const btns = el.querySelectorAll('button');
                for (const b of btns) {
                    const bt = (b.innerText || '').replace(/\\s+/g, '');
                    if (bt.includes('发送') && !b.disabled) { b.click(); return 'clicked'; }
                }
                const input = el.querySelector('textarea:not([aria-hidden="true"]), [contenteditable="true"]');
                if (input) { input.focus(); return 'focused'; }
            }
        }
        return 'none';
    }"""
    js_input_empty = """() => {
        const els = document.querySelectorAll('*');
        for (const el of els) {
            const t = el.innerText || '';
            if (t.includes('工作区') && t.includes('溯源') && t.length < 5000) {
                const input = el.querySelector('textarea:not([aria-hidden="true"]):not([name="hiddenTextarea"]), [contenteditable="true"]');
                if (input) return !(input.value || input.textContent || '').trim();
            }
        }
        return null;
    }"""

    if not page.evaluate(js_fill):
        allure.attach("未找到工作区输入框，退回主页对话框发送", name="工作区定位",
                       attachment_type=allure.attachment_type.TEXT)
        send_message(page, keyword)
        return True
    page.wait_for_timeout(400)

    for strategy in ("button", "enter", "button"):
        r = page.evaluate(js_click_send)
        if strategy == "enter" or r == "focused":
            page.keyboard.press("Enter")
        page.wait_for_timeout(1500)
        cleared = page.evaluate(js_input_empty)
        if cleared is True:
            return True
        # 未清空 → 重新填入再试下一策略
        page.evaluate(js_fill)
        page.wait_for_timeout(400)

    cleared = page.evaluate(js_input_empty)
    allure.attach(f"发送校验：输入框清空={cleared}（False=消息可能滞留在输入框未发出）",
                   name=f"{keyword}-发送校验", attachment_type=allure.attachment_type.TEXT)
    if cleared is not True:
        _attach_failure(page, f"发送{keyword}")
        raise RuntimeError(f"『{keyword}』未能发出（输入框未清空）——请检查工作区发送按钮定位")
    return True


def send_in_workspace(page, keyword, wait=90, extra=None, interval=10):
    """在三栏式页面的右侧工作区对话框中输入 keyword 并发送，等待真实响应到达。

    发送校验：输入框清空=已发出（flows._workspace_send_js 多策略重试）。
    响应到达判定：页面文本长度较发送前基线增长 ≥300 字符（interval 秒轮询，
    总上限 wait + extra(默认E2E_WS_EXTRA=180)s）。到达后整页截图。
    全程不切换 tab，始终停留在右侧对话框（切 tab 会导致输入框丢失、后续发送落空）。
    返回最终页面文本。
    """
    extra = int(extra if extra is not None else os.environ.get("E2E_WS_EXTRA", "180"))
    try:
        baseline = page.inner_text("body")
    except Exception:
        baseline = ""
    baseline_len = len(baseline)

    _workspace_send_js(page, keyword)
    page.wait_for_timeout(wait * 1000)

    # 轮询等真实响应（文本增长即认为有新内容流入）
    deadline = time.time() + extra
    arrived = False
    body = baseline
    while time.time() < deadline:
        try:
            body = page.inner_text("body")
        except Exception:
            body = ""
        if len(body) >= baseline_len + 300:
            arrived = True
            break
        page.wait_for_timeout(interval * 1000)
    allure.attach(f"发送『{keyword}』后响应{'已到达' if arrived else '未检测到明显增长（可能超时/格式不同）'}，"
                  f"基线 {baseline_len} → 当前 {len(body)} 字符",
                  name=f"{keyword}-响应到达", attachment_type=allure.attachment_type.TEXT)

    page.wait_for_timeout(2000)
    try:
        body = page.inner_text("body")
    except Exception:
        body = ""
    allure.attach(body or "（无响应）", name=f"{keyword}-响应",
                  attachment_type=allure.attachment_type.TEXT)
    capture_screenshot(page, f"{keyword}-结果截图", full_page=True)
    return body


def open_latest_session(page, keyword=None):
    """打开最新对话会话（点侧栏「今天」下第一个会话），用于继续已有对话。

    keyword: 可选，会话标题需包含此关键词（如"示例企业"匹配信贷报告会话，"EDD"匹配EDD会话）。
    """
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=15000)
    page.wait_for_timeout(3000)

    # 找侧栏会话项
    sessions = page.locator('.thread-item')
    count = sessions.count()

    # 有关键词时：遍历找匹配的会话
    if keyword:
        for i in range(count):
            try:
                text = sessions.nth(i).inner_text()
                if keyword in text:
                    sessions.nth(i).click()
                    page.wait_for_timeout(3000)
                    return
            except Exception:
                logger.debug("读取会话项文本失败，跳过该会话", exc_info=True)
                continue
        # 关键词没匹配到，退回第一个
        allure.attach(f"未找到含「{keyword}」的会话，使用第一个会话", name="打开会话",
                       attachment_type=allure.attachment_type.TEXT)

    # 无关键词或退路：点第一个
    if count > 0 and sessions.first.is_visible(timeout=3000):
        sessions.first.click()
        page.wait_for_timeout(3000)
        return

    # 退路：找"今天"文本后方的可点击元素
    try:
        today = page.locator('text="今天"').first
        sibling = today.locator('xpath=following::*[1]')
        if sibling.is_visible(timeout=3000):
            sibling.click()
            page.wait_for_timeout(3000)
            return
    except Exception:
        logger.debug("按「今天」定位可继续会话失败", exc_info=True)
    allure.attach("未找到可继续的对话会话", name="打开会话",
                   attachment_type=allure.attachment_type.TEXT)
    _attach_failure(page, "打开最新会话")


def delete_session(page):
    """删除当前对话会话，恢复环境：回到对话页→hover最新会话→更多→删除→确认。"""
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=15000)
    page.wait_for_timeout(3000)
    try:
        # 找侧栏会话项（thread-item 或含会话标题的可hover元素）
        thread = page.locator('.thread-item').first
        if not thread.is_visible(timeout=3000):
            # 退路：找"今天"下方的第一个会话文本
            today = page.locator('text="今天"').first
            thread = today.locator('xpath=following-sibling::*[1] | ../*[2]').first
            if not thread.is_visible(timeout=3000):
                allure.attach("未找到可删除的会话项", name="环境清理",
                               attachment_type=allure.attachment_type.TEXT)
                return
        thread.hover()
        page.wait_for_timeout(1500)
        # 点「更多」按钮
        more = page.locator('.thread-more, [class*="more"]:visible').first
        if more.is_visible(timeout=2000):
            more.click()
            page.wait_for_timeout(1500)
            # 点「删除」
            del_item = page.locator(
                '.ant-dropdown-menu-item:has-text("删除"), button:has-text("删除")').first
            del_item.click()
            page.wait_for_timeout(2000)
            # 确认
            confirm = page.locator(
                '.ant-modal .ant-btn-dangerous:visible, .ant-popconfirm .ant-btn-dangerous:visible,'
                '.ant-modal button:has-text("确定"):visible, .ant-popconfirm button:has-text("确定"):visible').first
            if confirm.is_visible(timeout=3000):
                confirm.click()
                page.wait_for_timeout(2000)
            allure.attach("已删除测试创建的对话会话", name="环境清理",
                           attachment_type=allure.attachment_type.TEXT)
        else:
            allure.attach("未找到会话「更多」按钮，可能已无会话", name="环境清理",
                           attachment_type=allure.attachment_type.TEXT)
    except Exception as e:
        allure.attach(f"删除会话失败：{e}", name="环境清理",
                       attachment_type=allure.attachment_type.TEXT)
        _attach_failure(page, "删除会话")


def delete_session_by_keyword(page, keyword):
    """按关键词删除指定会话：侧栏找到标题含 keyword 的会话 → hover → 更多 → 删除 → 确认。

    返回删除的个数（遍历当前可见匹配项，删一个后列表刷新，可多次调用）。
    """
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
    page.wait_for_timeout(3000)
    deleted = 0
    sessions = page.locator(".thread-item")
    for i in range(sessions.count()):
        try:
            item = sessions.nth(i)
            if keyword not in item.inner_text():
                continue
            item.hover()
            page.wait_for_timeout(1200)
            more = page.locator('.thread-more, [class*="more"]:visible').first
            if not more.is_visible(timeout=2000):
                continue
            more.click()
            page.wait_for_timeout(1200)
            del_item = page.locator(
                '.ant-dropdown-menu-item:has-text("删除"), button:has-text("删除")').first
            del_item.click()
            page.wait_for_timeout(1500)
            confirm = page.locator(
                '.ant-modal .ant-btn-dangerous:visible, .ant-popconfirm .ant-btn-dangerous:visible,'
                '.ant-modal button:has-text("确定"):visible, .ant-popconfirm button:has-text("确定"):visible').first
            if confirm.is_visible(timeout=3000):
                confirm.click()
                page.wait_for_timeout(2000)
                deleted += 1
        except Exception:
            logger.debug("删除关键词会话失败，跳过该会话", exc_info=True)
            continue
    allure.attach(f"按关键词「{keyword}」删除会话：{deleted} 个", name="环境清理",
                   attachment_type=allure.attachment_type.TEXT)
    return deleted


def _open_history_table(page):
    """导航到 /agents 并展开历史编排表。"""
    page.goto(f"{BASE}/agents", wait_until="domcontentloaded", timeout=15000)
    page.wait_for_timeout(4000)
    try:
        page.locator('text=历史编排').first.click()
        page.wait_for_timeout(2000)
    except Exception:
        logger.debug("展开历史编排表失败（忽略）", exc_info=True)


def _delete_one_history(page, name):
    """在历史编排表中删除第一个名称匹配 name 的智能体。返回是否删除成功。

    UI 结构（2026-10-14 现场确认）：历史编排任务列表本身是 ant-modal；点行后右侧
    滑出「编排任务详情」面板（含 报告名/Agent ID/删除按钮）；点面板「删除」后弹
    ant-popconfirm 气泡（通用文案"删除该智能体…不可恢复"，**不含智能体名**）。

    安全机制（投价智能体误删事故修复）：
    1. 行定位：仅点击首列包含 name 的行（name 携带回归编号，唯一）；
    2. **面板身份校验（关键闸门）**：点行后校验「编排任务详情」面板文本包含目标
       编号名——面板与行绑定，点错行时面板显示的是别人的名字，一律中止；
    3. 删除按钮在**面板内部**点击（不再用全局 .last）；
    4. popconfirm 为通用文案，闸门在前一步已完成，此处仅点气泡内「删除」；
    5. 删除后核对列表中该行消失。
    """
    rows = page.locator("table tbody tr")
    for i in range(rows.count()):
        row = rows.nth(i)
        try:
            cell_text = row.locator("td").nth(0).inner_text()
        except Exception:
            logger.debug("读取历史编排行文本失败，跳过该行", exc_info=True)
            continue
        if name not in cell_text:
            continue
        allure.attach(f"命中目标行：{cell_text[:60]}", name=f"删除目标-{name[:24]}",
                       attachment_type=allure.attachment_type.TEXT)
        row.click()
        page.wait_for_timeout(1500)
        # 闸门：详情面板必须显示目标编号名（面板与行绑定，点错行即中止）
        panel_ok = page.evaluate(
            """(n) => {
                const els = document.querySelectorAll('*');
                for (const el of els) {
                    const t = el.innerText || '';
                    if (t.includes('编排任务详情') && t.includes(n)) return true;
                }
                return false;
            }""", name)
        if not panel_ok:
            allure.attach(f"详情面板未显示目标「{name}」——疑似点错行，已中止删除",
                           name="误删防护触发", attachment_type=allure.attachment_type.TEXT)
            page.keyboard.press("Escape")
            return False
        # 在面板（最小容器）内点击「删除」按钮（antd 两字按钮 innerText 为"删 除"，需空白归一化）
        clicked = page.evaluate(
            """(n) => {
                const els = document.querySelectorAll('*');
                let panel = null;
                for (const el of els) {
                    const t = el.innerText || '';
                    if (t.includes('编排任务详情') && t.includes(n)) {
                        if (!panel || t.length < (panel.innerText || '').length) panel = el;
                    }
                }
                if (!panel) return false;
                const btns = panel.querySelectorAll('button');
                for (const b of btns) {
                    const bt = (b.innerText || '').replace(/\\s+/g, '');
                    if (bt.includes('删除') && !b.disabled) { b.click(); return true; }
                }
                return false;
            }""", name)
        if not clicked:
            allure.attach("面板内未找到「删除」按钮", name="删除失败",
                           attachment_type=allure.attachment_type.TEXT)
            page.keyboard.press("Escape")
            return False
        page.wait_for_timeout(800)
        # popconfirm 气泡确认（通用文案；闸门已在上一步完成），点气泡内「删除」
        pop = page.locator(".ant-popconfirm:visible").first
        try:
            pop.wait_for(timeout=3000)
            clicked2 = page.evaluate(
                """() => {
                    const pops = document.querySelectorAll('.ant-popconfirm');
                    for (const p of pops) {
                        if (!p.offsetParent && p.getClientRects().length === 0) continue;
                        const btns = p.querySelectorAll('button');
                        for (const b of btns) {
                            const bt = (b.innerText || '').replace(/\\s+/g, '');
                            if (bt.includes('删除') && !b.disabled) { b.click(); return true; }
                        }
                    }
                    return false;
                }""")
            if not clicked2:
                raise RuntimeError("气泡内未找到删除按钮")
        except Exception:
            allure.attach("未捕获删除确认气泡", name="删除失败",
                           attachment_type=allure.attachment_type.TEXT)
            page.keyboard.press("Escape")
            return False
        page.wait_for_timeout(2000)
        # 核对：列表中该行消失
        try:
            rows2 = page.locator("table tbody tr")
            for i2 in range(rows2.count()):
                try:
                    if name in rows2.nth(i2).locator("td").nth(0).inner_text():
                        allure.attach("删除后列表仍可见该智能体", name="删除未生效",
                                       attachment_type=allure.attachment_type.TEXT)
                        return False
                except Exception:
                    logger.debug("删除后核对行文本失败，忽略该行", exc_info=True)
                    continue
        except Exception:
            logger.debug("删除后列表核对异常（忽略）", exc_info=True)
        return True
    return False


def pre_cleanup_agent(page, name):
    """发布前清理：删除历史编排表中所有同名智能体，避免重名阻断发布。"""
    deleted = 0
    for _ in range(20):
        _open_history_table(page)
        if _delete_one_history(page, name):
            deleted += 1
        else:
            break
    allure.attach(f"前置清理：删除 {deleted} 个同名「{name}」", name="环境清理",
                   attachment_type=allure.attachment_type.TEXT)
    return deleted


def delete_agent(page, name):
    """回到管理台→历史编排表→按名称找到智能体并删除（恢复环境）。"""
    try:
        deleted = 0
        for _ in range(10):
            _open_history_table(page)
            if _delete_one_history(page, name):
                deleted += 1
            else:
                break
        allure.attach(f"已删除 {deleted} 个「{name}」", name="环境清理",
                       attachment_type=allure.attachment_type.TEXT)
    except Exception as e:
        allure.attach(f"删除智能体失败/未找到：{name}，{e}", name="环境清理",
                       attachment_type=allure.attachment_type.TEXT)
        _attach_failure(page, "删除智能体")


# TC-01：信贷报告智能体 7 章节（尽调技能 1-7）
CREDIT_CHAPTERS = [
    ("第一章 客户基本情况", "尽调报告-工商信息分析章节技能包"),
    ("第二章 股东情况", "尽调报告-股东分析章节技能包"),
    ("第三章 客户舆情", "尽调报告-舆情分析章节技能包"),
    ("第四章 区域情况", "尽调报告-区域分析章节技能包"),
    ("第五章 综合信用风险", "尽调报告-综合信用风险分析章节技能包"),
    ("第六章 金融需求", "尽调报告-客户金融需求识别章节技能包"),
    ("第七章 金融解决方案", "尽调报告-全面金融解决方案章节技能包"),
]

# 精简版：仅 2 章节（用于快速验证主链路，减少报告生成时间）
CREDIT_CHAPTERS_LITE = [
    ("第一章 客户基本情况", "尽调报告-工商信息分析章节技能包"),
    ("第二章 股东情况", "尽调报告-股东分析章节技能包"),
]


# ── 全类型报告遍历（TC-70~74）与模型对比（TC-80）共享 ─────────────────────
def list_user_agents(page):
    """收集用户侧可见智能体名：用户工作台（常用智能体区）+「全部智能体」视图。返回 (names, body)。"""
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
    page.wait_for_timeout(3000)
    names = set()
    body = ""
    for _ in range(2):
        try:
            body = page.inner_text("body")
        except Exception:
            body = ""
        # 侧栏「智能体」入口 /「全部智能体」链接都点一遍，扩大可见集
        for trigger in ("全部智能体", "智能体"):
            try:
                loc = page.locator(f'text="{trigger}"').first
                if loc.is_visible(timeout=2000):
                    loc.click()
                    page.wait_for_timeout(2500)
            except Exception:
                logger.debug("点击智能体入口「%s」失败，跳过", trigger, exc_info=True)
                continue
        try:
            body = page.inner_text("body")
        except Exception:
            logger.debug("读取用户工作台页面文本失败，重试", exc_info=True)
            continue
    return names, body


def find_session(page, keyword):
    """严格查找会话：侧栏存在标题含 keyword 的会话才点击。返回 bool，不做退路匹配。"""
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
    page.wait_for_timeout(3000)
    sessions = page.locator(".thread-item")
    for i in range(sessions.count()):
        try:
            if keyword in sessions.nth(i).inner_text():
                sessions.nth(i).click()
                page.wait_for_timeout(3000)
                return True
        except Exception:
            logger.debug("读取会话项文本失败，跳过该会话", exc_info=True)
            continue
    return False


def _api_token(page):
    """从 localStorage 的 fin-user-session 提取 JWT（/api/* 请求需 Authorization: Bearer）。"""
    try:
        return page.evaluate(
            """() => { try {
                const s = JSON.parse(localStorage.getItem('fin-user-session') || '{}');
                for (const k of Object.keys(s)) {
                    if (typeof s[k] === 'string' && s[k].startsWith('eyJ')) return s[k];
                }
                return ''; } catch(e) { return ''; } }""")
    except Exception:
        return ""


def extract_score_block(page):
    """提取评分响应块：含「总分：」+ 六维表（向上爬到含最后一个维度行）。"""
    try:
        return page.evaluate(
            """() => {
                const els = document.querySelectorAll('*');
                let el = null;
                for (const e of els) {
                    const t = e.innerText || '';
                    if ((t.includes('总分：') || t.includes('总分:')) &&
                        t.includes('合规遵从') && t.length < 8000) {
                        if (!el || t.length < (el.innerText || '').length) el = e;
                    }
                }
                if (!el) return '';
                let t = el.innerText || '';
                for (let up = 0; up < 2 && !t.includes('观点独立'); up++) {
                    if (el.parentElement) { el = el.parentElement; t = el.innerText || ''; }
                    if (t.length > 8000) break;
                }
                return t;
            }""")
    except Exception:
        return ""


def remember_session(page, kind):
    """登记本轮会话：sessionId 来自**发送指令后的网络监听**（生成期间所有会话专属
    API 调用 URL 均携带 sessionId），标题仅作记录。

    2026-10-14 事故教训：统计接口有延迟且平台按主题重命名标题（与手动会话同名），
    按"登记标题"删除曾误删他人/手动会话——故删除只认 sessionId，标题不参与匹配。
    返回 (sessionId 或 None, 标题 或 None)。
    """
    title = None
    try:
        page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
        try:
            page.wait_for_function("() => document.querySelectorAll('.thread-item').length > 0",
                                   timeout=15000)
        except Exception:
            logger.debug("等待侧栏会话渲染超时（继续登记会话）", exc_info=True)
        page.wait_for_timeout(2000)

        items = page.locator(".thread-item")
        if items.count() > 0:
            raw = (items.first.inner_text() or "").strip().splitlines()
            title = raw[0].strip() if raw else ""
    except Exception:
        title = None
    ids = _SESSION_CAPTURE.get("ids") or []
    sid = ids[-1] if ids else None
    if not sid:
        allure.attach("未捕获到 sessionId（网络监听无会话专属调用）——本轮会话将不做自动清理",
                       name="会话登记警告", attachment_type=allure.attachment_type.TEXT)
    try:
        os.makedirs(STATE_DIR, exist_ok=True)
        with open(_state_file(), "a", encoding="utf-8") as fh:
            fh.write(f"{kind}|{sid or ''}|{title or ''}\n")
        allure.attach(f"[{kind}] sessionId={sid} 标题={title}", name="会话已登记",
                       attachment_type=allure.attachment_type.TEXT)
    except OSError as e:
        allure.attach(f"登记写入失败：{e}", name="会话登记失败",
                       attachment_type=allure.attachment_type.TEXT)
    return sid, title


def load_session_registry():
    """读取本轮登记的 (kind, sessionId, title) 列表（兼容旧两段格式）。"""
    entries = []
    path = _state_file()
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line or "|" not in line:
                    continue
                parts = line.split("|")
                if len(parts) >= 3:
                    entries.append((parts[0], parts[1] or None, parts[2]))
                else:
                    entries.append((parts[0], None, parts[1]))
    return entries


def delete_session_by_id(page, session_id, title):
    """按 sessionId 精确删除会话：API 校验标题归属 → DELETE /api/conversations/{id} → 核对消失。

    /api/* 需 Authorization: Bearer（token 在 localStorage fin-user-session 内，
    由 _api_token 提取——应用自己的请求即带此头）。
    """
    if not session_id:
        return False
    token = _api_token(page)
    info = page.evaluate(
        """async ({sid, auth}) => {
            const r = await fetch('/api/report-writing-stats/sessions?range=7d',
                                  {credentials: 'include',
                                   headers: auth ? {Authorization: 'Bearer ' + auth} : {}});
            if (!r.ok) return null;
            const list = await r.json();
            return list.find(s => s.sessionId === sid) || null;
        }""", {"sid": session_id, "auth": token})
    if info is None:
        allure.attach(f"sessionId={session_id} 不在会话列表中（已删除或超出查询窗口）",
                       name="清理跳过", attachment_type=allure.attachment_type.TEXT)
        return False
    api_title = info.get("title") or ""
    if title and not _title_match(api_title, title):
        allure.attach(f"API 标题「{api_title}」与登记「{title}」不一致——中止删除",
                       name="误删防护触发", attachment_type=allure.attachment_type.TEXT)
        return False
    ok = page.evaluate(
        """async ({sid, auth}) => {
            const r = await fetch('/api/conversations/' + sid,
                                  {method: 'DELETE', credentials: 'include',
                                   headers: auth ? {Authorization: 'Bearer ' + auth} : {}});
            return r.ok || r.status === 204 || r.status === 200;
        }""", {"sid": session_id, "auth": token})
    page.wait_for_timeout(1000)
    gone = page.evaluate(
        """async ({sid, auth}) => {
            const r = await fetch('/api/report-writing-stats/sessions?range=7d',
                                  {credentials: 'include',
                                   headers: auth ? {Authorization: 'Bearer ' + auth} : {}});
            if (!r.ok) return true;
            const list = await r.json();
            return !list.some(s => s.sessionId === sid);
        }""", {"sid": session_id, "auth": token})
    allure.attach(f"sessionId={session_id} 标题={api_title[:40]} 删除接口={'成功' if ok else '失败'} "
                  f"核对消失={gone}", name="会话清理结果",
                  attachment_type=allure.attachment_type.TEXT)
    return bool(ok) and bool(gone)


def delete_sessions_by_registry(page):
    """按本轮登记清理会话：**只按 sessionId API 删除**。

    2026-10-14 事故教训：按登记标题删除在"平台按主题重命名标题"前提下必然混淆
    自动化会话与手动会话（同名）——标题兜底路径已彻底移除。未捕获到 sessionId 的
    登记条目一律跳过（宁可残留，交人工按 ID 清单处理）。
    """
    entries = load_session_registry()
    n = 0
    missed = []
    for (kind, sid, title) in entries:
        if not sid:
            missed.append(f"[{kind}] {title}（无 sessionId）")
            continue
        try:
            if delete_session_by_id(page, sid, title):
                n += 1
        except Exception as e:
            allure.attach(f"API 删除异常：{e}", name="会话清理异常",
                           attachment_type=allure.attachment_type.TEXT)
    if missed:
        allure.attach("以下登记会话无 sessionId，未做自动清理（宁残留不误删）：\n" + "\n".join(missed),
                       name="清理跳过清单", attachment_type=allure.attachment_type.TEXT)
    allure.attach(f"会话清理完成：按 sessionId 删除 {n} 个", name="环境清理",
                  attachment_type=allure.attachment_type.TEXT)
    return n


def _title_match(item_text, title):
    """双向包含匹配，兼容侧栏截断/平台改写。"""
    t = (item_text or "").strip()
    return bool(title) and len(title) >= 6 and (title in t or (t and t in title))


def last_session_sid(kind=None):
    """取本轮登记的最后一个 sessionId（指定 kind 时按类型过滤）。"""
    for (k, sid, t) in reversed(load_session_registry()):
        if sid and (kind is None or k == kind):
            return sid
    return None


def _mk_session_probe_handler(session_id, cap):
    """构造 response 监听回调：命中 session_id 的响应 URL 收进 cap。

    工厂函数按调用绑定 cap/session_id（回调生命周期不跨外层循环迭代），
    等价于原「默认参数绑定」写法，同时规避可变默认参数告警（G.FNM.01）。
    """
    def _h(resp):
        try:
            if session_id in resp.url:
                cap.append(resp.url)
        except Exception:
            logger.debug("列网络响应 URL 失败（忽略）", exc_info=True)
    return _h


def find_session_by_id(page, session_id, max_probe=12):
    """按 sessionId 精确定位会话：逐个点击同名候选，监听加载 URL 中的 sessionId。

    平台按主题重命名标题 → 同名会话多条时标题匹配必拿错（投价/尽调误评事故根因）。
    sessionId 是唯一键：点击候选 → 该会话加载时 API URL 携带其 sessionId → 匹配即停。
    返回 bool（成功时页面停在目标会话上）。
    """
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
    page.wait_for_timeout(3000)
    items = page.locator(".thread-item")
    n = min(items.count(), max_probe)
    for i in range(n):
        cap = []
        _h = _mk_session_probe_handler(session_id, cap)

        page.on("response", _h)
        try:
            items.nth(i).click()
            page.wait_for_timeout(3500)
        except Exception:
            page.remove_listener("response", _h)
            continue
        page.remove_listener("response", _h)
        if cap:
            return True
    return False


def find_session_by_id(page, session_id, max_probe=12):
    """按 sessionId 精确定位会话（v2：API 同名组序号映射 + 内容指纹可选核对）。

    平台按主题重命名标题 → 同名会话多条，标题匹配必拿错。sessionId 是唯一键：
    ①调会话列表 API（带认证）确定目标在同名组中的序号 k（API 与侧栏同为最新在前）；
    ②点击侧栏同名候选中的第 k 个；
    ③点击后若网络捕获到 sessionId 则强确认；缓存会话无请求时信任序号映射。
    返回 bool（成功时页面停在目标会话上）。
    """
    token = _api_token(page)
    info_list = page.evaluate(
        """async (auth) => {
            const r = await fetch('/api/report-writing-stats/sessions?range=7d',
                                  {credentials: 'include',
                                   headers: auth ? {Authorization: 'Bearer ' + auth} : {}});
            if (!r.ok) return null;
            return await r.json();
        }""", token)
    if not isinstance(info_list, list) or not info_list:
        import os as _os
        if _os.environ.get("FLOWDEBUG"):
            logger.debug("[dbg] API unavailable: %s", str(info_list)[:120])
        allure.attach("会话列表 API 不可用", name="定位失败",
                       attachment_type=allure.attachment_type.TEXT)
        return False
    mine = next((s for s in info_list if s.get("sessionId") == session_id), None)
    if mine is None:
        import os as _os
        if _os.environ.get("FLOWDEBUG"):
            logger.debug("[dbg] sessionId not in list, total: %s", len(info_list))
        allure.attach(f"sessionId={session_id} 不在会话列表（已删除/超窗）", name="定位失败",
                       attachment_type=allure.attachment_type.TEXT)
        return False
    title = mine.get("title") or ""
    same = [s for s in info_list if (s.get("title") or "") == title]
    k = next((j for j, s in enumerate(same) if s.get("sessionId") == session_id), 0)

    _ensure_sidebar(page)
    items = page.locator(".thread-item")
    cands = []
    for i in range(items.count()):
        try:
            t = items.nth(i).inner_text().strip().splitlines()
            first = t[0].strip() if t else ""
        except Exception:
            logger.debug("读取侧栏会话项文本失败，跳过该项", exc_info=True)
            continue
        if _title_match(first, title) or title in first:
            cands.append(i)
    if not cands:
        import os as _os
        if _os.environ.get("FLOWDEBUG"):
            logger.debug("[dbg] no same-name candidate in sidebar, sidebar total: %s", items.count())
        allure.attach(f"侧栏未找到同名候选（标题：{title[:30]}）", name="定位失败",
                       attachment_type=allure.attachment_type.TEXT)
        return False
    if k >= len(cands):
        k = 0  # 序号超出（侧栏可见范围/过滤），退回第一个同名候选
    cap = []
    _h = _mk_session_probe_handler(session_id, cap)

    page.on("response", _h)
    try:
        items.nth(cands[k]).click()
        page.wait_for_timeout(3500)
    finally:
        page.remove_listener("response", _h)
    allure.attach(f"定位：同名第 {k} 个候选（侧栏候选 {len(cands)} 个，"
                  f"网络确认={'是' if cap else '缓存会话无请求，信任序号映射'}）",
                  name=f"定位详情-{session_id[:16]}", attachment_type=allure.attachment_type.TEXT)
    return True


def find_session_smart(page, title):
    """按登记标题查找会话（双向包含匹配，兼容截断）。返回 bool，不做退路匹配。"""
    page.goto(f"{BASE}/user/#/", wait_until="domcontentloaded", timeout=20000)
    page.wait_for_timeout(3000)
    sessions = page.locator(".thread-item")
    for i in range(sessions.count()):
        try:
            if _title_match(sessions.nth(i).inner_text(), title):
                sessions.nth(i).click()
                page.wait_for_timeout(3000)
                return True
        except Exception:
            logger.debug("按标题读取会话项文本失败，跳过该会话", exc_info=True)
            continue
    return False


def delete_sessions_by_titles(page, titles, max_rounds=6):
    """按登记标题列表删除会话。只删登记过的，其他人/历史数据不动。

    防误伤规则（2026-10-14 加固）：
    - **每个登记标题最多删除一条**（平台按主题重命名标题，可能与他人会话同名——
      同名场景下最多误伤一条的缺口由此收窄为"仅当对方标题与登记标题完全一致"）；
    - 优先全等匹配（侧栏首行 == 登记标题），包含匹配仅作截断兼容。

    返回删除总数。每轮：遍历侧栏 → 命中未删过的登记标题 → hover → 更多 → 删除 → 确认；
    删除后列表刷新，最多 max_rounds 轮。
    """
    total = 0
    if not titles:
        allure.attach("本轮无已登记会话标题，跳过会话清理", name="环境清理",
                       attachment_type=allure.attachment_type.TEXT)
        return 0
    pending = list(dict.fromkeys(titles))  # 去重保序
    deleted_titles = set()
    for _ in range(max_rounds):
        if not pending:
            break
        _ensure_sidebar(page)
        sessions = page.locator(".thread-item")
        hit = False
        for i in range(sessions.count()):
            if not pending:
                break
            try:
                item = sessions.nth(i)
                raw = (item.inner_text() or "").strip().splitlines()
                first_line = raw[0].strip() if raw else ""
                full = (item.inner_text() or "").strip()
                # 匹配：优先首行全等；否则双向包含（截断兼容）
                matched_title = next(
                    (t for t in pending if first_line == t), None)
                if matched_title is None:
                    matched_title = next(
                        (t for t in pending if _title_match(full, t)), None)
                if matched_title is None:
                    continue
                item.hover()
                page.wait_for_timeout(1200)
                more = page.locator('.thread-more, [class*="more"]:visible').first
                if not more.is_visible(timeout=2000):
                    continue
                more.click()
                page.wait_for_timeout(1200)
                del_item = page.locator(
                    '.ant-dropdown-menu-item:has-text("删除"), button:has-text("删除")').first
                del_item.click()
                page.wait_for_timeout(1500)
                confirm = page.locator(
                    '.ant-modal .ant-btn-dangerous:visible, .ant-popconfirm .ant-btn-dangerous:visible,'
                    '.ant-modal button:has-text("确定"):visible, .ant-popconfirm button:has-text("确定"):visible').first
                if confirm.is_visible(timeout=3000):
                    confirm.click()
                    page.wait_for_timeout(2000)
                total += 1
                pending.remove(matched_title)
                deleted_titles.add(matched_title)
                hit = True
                break  # 列表已刷新，重开一轮
            except Exception:
                logger.debug("删除登记标题会话失败，跳过该会话", exc_info=True)
                continue
        if not hit:
            break
    allure.attach(f"按登记标题删除会话：{total} 个；登记 {len(titles)} 条、"
                  f"剩余未匹配 {len(pending)} 条（可能已被删或标题有变）",
                  name="环境清理", attachment_type=allure.attachment_type.TEXT)
    return total


def upload_chat_file(page, file_path):
    """对话输入框上传文件（精要报告招股书链路）。

    策略1：页内隐藏 input[type=file] 直接 set_input_files（最稳）。
    策略2：expect_file_chooser + 点击回形针/上传类按钮。
    """
    import pathlib
    fp = str(pathlib.Path(file_path).resolve())
    try:
        inp = page.locator('input[type="file"]').first
        if inp.count() > 0:
            inp.set_input_files(fp)
            page.wait_for_timeout(3000)
            allure.attach(f"已通过 input[type=file] 上传：{fp}", name="文件上传",
                           attachment_type=allure.attachment_type.TEXT)
            return
    except Exception:
        logger.debug("通过 input[type=file] 上传失败，改用点击上传入口", exc_info=True)
    candidates = ('.ant-upload', '[class*="upload"]:visible', '[class*="clip"]',
                  '[aria-label*="attach" i]', '[title*="上传"]', '[title*="附件"]')
    for sel in candidates:
        try:
            btn = page.locator(sel).first
            if not btn.is_visible(timeout=1500):
                continue
            with page.expect_file_chooser(timeout=6000) as fc_info:
                btn.click()
            fc_info.value.set_files(fp)
            page.wait_for_timeout(3000)
            allure.attach(f"已通过 {sel} 触发文件选择上传：{fp}", name="文件上传",
                           attachment_type=allure.attachment_type.TEXT)
            return
        except Exception:
            logger.debug("上传入口「%s」触发失败，尝试下一个", sel, exc_info=True)
            continue
    _attach_failure(page, "文件上传")
    raise RuntimeError(f"未找到上传入口，无法上传 {fp}")


_PROGRESS_RATIO_RE = re.compile(r"(\d{1,2})\s*/\s*(\d{1,2})")
_PROGRESS_PCT_RE = re.compile(r"[（(](\d{1,3})%[）)]")


def sample_progress(text):
    """从页面文本提取生成进度信号。

    返回 dict：ratio=章节大纲 N/M（仅在大纲卡附近匹配，避免误配日期）；pct=最大百分比；
    writing/waiting=撰写中/等待生成 计数；progress_marks=[progress] 步骤数。
    """
    out = {"ratio": None, "pct": None, "writing": 0, "waiting": 0, "progress_marks": 0}
    idx = text.find("章节大纲")
    if idx >= 0:
        m = _PROGRESS_RATIO_RE.search(text[idx:idx + 200])
        if m:
            out["ratio"] = (int(m.group(1)), int(m.group(2)))
    pcts = [int(x) for x in _PROGRESS_PCT_RE.findall(text)]
    if pcts:
        out["pct"] = max(pcts)
    out["writing"] = text.count("撰写中") + text.count("正在撰写")
    out["waiting"] = text.count("等待生成")
    out["progress_marks"] = text.count("[progress]")
    return out


def wait_for_report_with_progress(page, budget=None, progress_query=True, controls=True):
    """wait_for_report 的增强版：轮询采样进度 + 生成中途执行控制序列并逐步截图。

    控制序列（各一次，均整页截图）：
      - 写到哪了：~25% 预算时发送，验证响应含进度语义；
      - 暂停：~40% 预算时发送，验证出现暂停生效语义（含完成态被正确拒绝的情形）；
      - 继续：暂停验证后立即发送，验证恢复写作语义。
    返回 (secs, text, samples, extras)；extras = {query, pause, resume, pause_ok, resume_ok}。
    """
    budget = budget or REPORT_TIMEOUT
    t0 = time.time()
    samples = []
    extras = {"query": None, "pause": None, "resume": None, "pause_ok": None, "resume_ok": None}
    queried = False
    controlled = False
    progress_hints = ("正在生成", "加载中", "报告生成后此处展示", "请稍候", "生成中",
                      "处理中", "撰写中", "正在撰写", "正在检索数据")
    chapter_markers = ("第一章", "第二章", "第1章", "第2章", "Chapter", "章节")

    def _still_generating(txt):
        return not (len(txt) > 2000 and any(m in txt for m in chapter_markers)
                    and not any(h in txt for h in progress_hints))

    while True:
        page.wait_for_timeout(10000)
        try:
            text = page.inner_text("body")
        except Exception:
            logger.debug("读取页面文本失败，重试下一次轮询", exc_info=True)
            continue
        elapsed = time.time() - t0
        samples.append({"elapsed": round(elapsed), **sample_progress(text)})

        # 写到哪了（~25% 预算，且仍在生成中）
        query_due = progress_query and not queried and elapsed >= budget * 0.25
        if query_due and _still_generating(text):
            queried = True
            allure.attach(f"生成进行至 {elapsed:.0f}s，发送进度查询「写到哪了」",
                           name="进度查询", attachment_type=allure.attachment_type.TEXT)
            try:
                send_message(page, "写到哪了")
                page.wait_for_timeout(25000)
                extras["query"] = page.inner_text("body")
                capture_screenshot(page, "进度控制-写到哪了响应", full_page=True)
            except Exception as e:
                extras["query"] = f"（查询异常：{e}）"
            samples.append({"elapsed": round(time.time() - t0),
                            **sample_progress(extras["query"] or "")})

        # 暂停/继续（~40% 预算，且仍在生成中；产品支持发送 暂停/继续 控制写作）
        control_due = controls and not controlled and elapsed >= budget * 0.4
        if control_due and _still_generating(text):
            controlled = True
            try:
                send_message(page, "暂停")
                page.wait_for_timeout(30000)
                extras["pause"] = page.inner_text("body")
                capture_screenshot(page, "生成控制-暂停响应", full_page=True)
            except Exception as e:
                extras["pause"] = f"（暂停异常：{e}）"
            pause_sig = ("已暂停", "暂停成功", "写作已暂停", "暂停生成", "收到，暂停",
                         "开始暂停", "无需暂停", "已完成，无需暂停")
            extras["pause_ok"] = any(s in (extras["pause"] or "") for s in pause_sig)
            allure.attach((extras["pause"] or "")[-1200:],
                           name="暂停响应文本（校准用）", attachment_type=allure.attachment_type.TEXT)
            allure.attach(f"暂停生效语义命中：{[s for s in pause_sig if s in (extras['pause'] or '')] or '无'}",
                           name="暂停验证", attachment_type=allure.attachment_type.TEXT)
            try:
                send_message(page, "继续")
                page.wait_for_timeout(25000)
                extras["resume"] = page.inner_text("body")
                capture_screenshot(page, "生成控制-继续响应", full_page=True)
            except Exception as e:
                extras["resume"] = f"（继续异常：{e}）"
            resume_sig = ("已恢复写作", "已继续", "继续写作", "继续生成", "恢复写作", "收到，继续",
                          "从暂停点继续", "无需继续", "没有需要继续")
            extras["resume_ok"] = any(s in (extras["resume"] or "") for s in resume_sig)
            allure.attach((extras["resume"] or "")[-1200:],
                           name="继续响应文本（校准用）", attachment_type=allure.attachment_type.TEXT)
            allure.attach(f"继续恢复语义命中：{[s for s in resume_sig if s in (extras['resume'] or '')] or '无'}",
                           name="继续验证", attachment_type=allure.attachment_type.TEXT)
            samples.append({"elapsed": round(time.time() - t0),
                            **sample_progress(extras["resume"] or "")})

        has_progress = any(h in text for h in progress_hints)
        has_chapter = any(m in text for m in chapter_markers)
        done = len(text) > 2000 and has_chapter and not has_progress
        if done or elapsed >= budget:
            allure.attach(f"等待结束：{elapsed:.0f}s，{('生成完成' if done else '超时未完成')}",
                           name="生成耗时", attachment_type=allure.attachment_type.TEXT)
            allure.attach("\n".join(
                f"{s['elapsed']}s ratio={s['ratio']} pct={s['pct']} "
                f"writing={s['writing']} waiting={s['waiting']} marks={s['progress_marks']}"
                for s in samples) or "（无采样）",
                name="进度采样序列", attachment_type=allure.attachment_type.TEXT)
            return round(elapsed), text, samples, extras


def check_progress_monotonic(page, samples):
    """断言进度采样序列单调不减（章节 ratio 与百分比都不允许回退）。"""
    best_ratio, best_pct = (0, 1), 0
    regressions = []
    for s in samples:
        if s.get("ratio"):
            num, den = s["ratio"]
            if den and (num / den < best_ratio[0] / best_ratio[1] - 1e-9):
                regressions.append(f"t={s['elapsed']}s ratio={num}/{den} < 此前最佳 {best_ratio[0]}/{best_ratio[1]}")
            if den and num / den > best_ratio[0] / best_ratio[1]:
                best_ratio = (num, den)
        if s.get("pct") is not None:
            if s["pct"] < best_pct:
                regressions.append(f"t={s['elapsed']}s pct={s['pct']}% < 此前 {best_pct}%")
            best_pct = max(best_pct, s["pct"])
    check_step(page, "进度单调性：章节进度/百分比不回退",
               cond=len(regressions) == 0,
               expected="进度采样单调不减",
               actual="；".join(regressions) if regressions else f"共 {len(samples)} 次采样，无回退")
    return len(regressions) == 0


def poll_workspace_panel(page, tab_name, empty_markers, timeout=300, interval=10):
    """轮询工作区专用结果 tab 面板，直到空态文案消失（面板有真实内容）或超时。

    empty_markers: 面板空态特征（如 质检tab="暂无质检事件" / 评分tab="完成后此处展示"）。
    返回 (populated: bool, panel_body: str)。断言基于 UI 确定性状态，不依赖 LLM 措辞。
    """
    deadline = time.time() + timeout
    body = ""
    try:
        t = page.locator(f'[role="tab"]:has-text("{tab_name}")').first
        if not t.count():
            t = page.locator(f'text="{tab_name}"').first
        if t.is_visible(timeout=3000):
            t.click()
            page.wait_for_timeout(2000)
    except Exception:
        logger.debug("切换工作区面板 tab「%s」失败", tab_name, exc_info=True)
    while time.time() < deadline:
        try:
            body = page.inner_text("body")
        except Exception:
            body = ""
        if body and not any(m in body for m in empty_markers):
            capture_screenshot(page, f"{tab_name}-面板(有内容)", full_page=True)
            allure.attach(body[-1500:], name=f"{tab_name}-面板内容摘录",
                           attachment_type=allure.attachment_type.TEXT)
            return True, body
        page.wait_for_timeout(interval * 1000)
    capture_screenshot(page, f"{tab_name}-面板(超时空态)", full_page=True)
    return False, body


def norm_model(s):
    """模型名归一化：仅保留字母数字并小写，容忍大小写/连字符/空格差异。"""
    return re.sub(r"[^a-z0-9]", "", (s or "").lower())


def select_model(page, model):
    """编排页「写作模型」下拉选择指定模型（v3）。

    - 若触发器已是目标模型（平台默认可能已是），直接返回不重复操作；
    - 选项匹配用 title 属性（antd 虚拟列表下 innerText 可能为空）；
    - 选后回读验证触发器文本包含所选模型，未生效即抛错。
    返回实际选中项文本。
    """
    target = norm_model(model)
    norm = norm_model
    sels = page.locator(".ant-select")
    candidates = []
    for i in range(sels.count()):
        sel = sels.nth(i)
        try:
            label = sel.evaluate(
                "e => { let n = e.parentElement;"
                " for (let k = 0; k < 5 && n; k++) {"
                "  if ((n.innerText || '').includes('写作模型')) return (n.innerText || '').slice(0, 80);"
                "  n = n.parentElement; } return ''; }")
        except Exception:
            label = ""
        if label and "写作模型" in label:
            candidates.append(sel)
    if not candidates:
        _attach_failure(page, "模型选择")
        raise RuntimeError("编排页未找到「写作模型」下拉框")

    # 闸门 0：触发器已是目标模型（含平台默认即为目标的情况）
    for sel in candidates:
        try:
            t0 = (sel.inner_text() or "").replace("\n", " ")
        except Exception:
            logger.debug("读取模型下拉当前值失败，跳过该项", exc_info=True)
            continue
        if norm(model) in norm(t0):
            allure.attach(f"写作模型已是目标：{t0[:50]}（请求：{model}）", name="模型选择",
                           attachment_type=allure.attachment_type.TEXT)
            return t0.strip()

    tried = []
    for sel in candidates:
        try:
            sel.locator(".ant-select-selector").first.click()
            dd = page.locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)").last
            dd.wait_for(timeout=6000)
            opts = dd.locator(".ant-select-item-option")
            avail = []
            matched = None
            for j in range(opts.count()):
                opt = opts.nth(j)
                txt = (opt.get_attribute("title") or opt.inner_text() or "").strip()
                if not txt:
                    continue
                avail.append(txt)
                if norm(txt) == target or norm(txt).startswith(target) or target in norm(txt):
                    matched = (opt, txt)
                    break
            if matched:
                opt, txt = matched
                try:
                    opt.scroll_into_view_if_needed()
                    opt.click()
                except Exception:
                    opt.click(force=True)
                page.wait_for_timeout(800)
                page.keyboard.press("Escape")
                page.wait_for_timeout(400)
                back = ""
                try:
                    back = (sel.inner_text() or "").replace("\n", " ")
                except Exception:
                    logger.debug("回读模型下拉值失败（忽略）", exc_info=True)
                if norm(model) not in norm(back):
                    _attach_failure(page, f"选择未生效（回读={back[:60]}）")
                    raise RuntimeError(f"模型选择未生效：回读文本不含「{model}」")
                allure.attach(f"模型配置选择：{txt}（请求：{model}）✓回读验证通过",
                               name="模型选择", attachment_type=allure.attachment_type.TEXT)
                return txt
            tried.append(avail)
            page.keyboard.press("Escape")
            page.wait_for_timeout(300)
        except RuntimeError:
            raise
        except Exception:
            logger.debug("模型下拉尝试失败，换下一个下拉", exc_info=True)
            continue
    _attach_failure(page, "模型选择")
    raise RuntimeError(f"模型「{model}」不可选；候选数={len(candidates)}，各下拉可选项：{tried}")


def parse_score(text):
    """从评分响应文本提取（得分, 评级）。得分取 0-100 内最大命中数字。"""
    score = None
    for pat in (r"得分[：:\s]*(\d{1,3})", r"总分[：:\s]*(\d{1,3})", r"评分[：:\s]*(\d{1,3})",
                r"(\d{1,3})\s*分[（(]?[^）)]*[)）]?", r"(\d{1,3})\s*/\s*100"):
        for m in re.findall(pat, text or ""):
            v = int(m)
            if 0 <= v <= 100 and (score is None or v > score):
                score = v
    rating = None
    m = re.search(r"(优秀|良好|中等|合格|不合格|优|良|中|差)", text or "")
    if m:
        rating = m.group(1)
    return score, rating
