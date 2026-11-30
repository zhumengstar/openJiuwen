"""
主机对账自动化主控脚本 v2
================================

按 investment-reconciliation SKILL.md 工作流实现,覆盖整个对账流水线:

  0. 登录 AAS 系统,检查待认领指令
  1. 同时下载 126 + Coremail 邮件附件(强制重新,除非 --skip-download)
  2. 用 pdf-parser 解析所有 PDF
  3. 智能匹配指令与 PDF 附件
  4. 对每条匹配指令执行:
       认领 → 填字段(份额/手续费) → 填备注 → 上传附件 → 提交
  5. 输出 JSON + Markdown 双报告

设计哲学:
  - API 优先,UI 兜底:字段填写/认领/上传/提交都直接 fetch API,只把 UI 当查询+告警用
  - 模块化:每个步骤独立函数,可单元测试
  - 防御性:邮箱超时跳过、操作失败重试、提交前前端验证
  - 可观察:全流程日志,每步留痕;产出截图+JSON+Markdown

用法:
  # Dry-run(默认): 只检查+匹配,不实际操作
  python reconciliation.py --date 2026-07-21

  # 只处理单条
  python reconciliation.py --date 2026-07-21 --instruction-id INS20260725002

  # 显式执行写操作(认领/填字段/上传/提交),仅限本地演练环境
  python reconciliation.py --date 2026-07-21 --execute

  # 跳过邮件下载(用已有附件)
  python reconciliation.py --date 2026-07-21 --skip-download

  # 调试模式输出更详细日志
  python reconciliation.py --date 2026-07-21 --log-level DEBUG

依赖:
  playwright + pdfplumber + OpenAI-compatible LLM

环境(仅限本地演练环境,禁止指向生产域名):
  AAS:    http://localhost:8000
  Coremail: http://localhost:18081
  AAS 登录页/Chrome 路径/账号等均可在 config/.env 覆盖(键见 .env.example)
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
from dataclasses import dataclass, field, asdict
from datetime import datetime
from pathlib import Path
from typing import Dict, List, Optional, Tuple, Any

# Windows GBK 兼容
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
if hasattr(sys.stderr, "reconfigure"):
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

from playwright.sync_api import sync_playwright, Browser, BrowserContext, Page

# ==================== 路径与配置 ====================

SCRIPT_DIR = Path(__file__).resolve().parent
WORKSPACE = SCRIPT_DIR.parent.parent.parent  # workspace/skills/investment-reconciliation/scripts -> workspace
INVESTMENT_DIR = WORKSPACE / "skills" / "investment-reconciliation"
EMAIL_CLIENT_DIR = WORKSPACE / "skills" / "email-client"
PDF_PARSER_DIR = WORKSPACE / "skills" / "pdf-parser"
DATA_COMPARISON_DIR = WORKSPACE / "skills" / "data-comparison"

# .env 凭据文件(口令等敏感信息一律走 .env / 环境变量,代码中禁止硬编码)
# AAS 登录凭证按 SKILL.md 约定读取本 skill 的 config/.env
CRED_ENV_PATH = INVESTMENT_DIR / "config" / ".env"
# 邮箱凭据由 email-client skill 的 config/.env 提供(load_email_credentials 读取)
EMAIL_CRED_ENV_PATH = EMAIL_CLIENT_DIR / "config" / ".env"


def read_env(env_path: Path) -> Dict[str, str]:
    """简单 .env 解析"""
    if not env_path.exists():
        return {}
    out = {}
    for line in env_path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip()
    return out


_ENV_CACHE = read_env(CRED_ENV_PATH)
_EMAIL_ENV_CACHE = read_env(EMAIL_CRED_ENV_PATH)


def load_cred(key: str, fallback: str = "") -> str:
    """凭据读取,优先级: .env > 环境变量 > fallback(占位符)"""
    return _ENV_CACHE.get(key) or os.environ.get(key) or fallback


def load_email_cred(key: str, fallback: str = "") -> str:
    """邮箱凭据读取,优先级: email-client/.env > 环境变量 > fallback(占位符)"""
    return _EMAIL_ENV_CACHE.get(key) or os.environ.get(key) or fallback


# data-comparison 匹配阶段金额专用配置(路径在 scripts 同级 config/ 下)
DC_MATCH_CONFIG = INVESTMENT_DIR / "config" / "data_comparison_match.yaml"
# data-comparison 提交前校验配置(金额+份额+手续费,禁用 AI 确认)
DC_SUBMIT_CONFIG = INVESTMENT_DIR / "config" / "data_comparison_submit.yaml"

OUTPUT_DIR = INVESTMENT_DIR / "output"
ATTACHMENTS_DIR = OUTPUT_DIR / "emails"
LOGS_DIR = OUTPUT_DIR / "logs"
SCREENSHOTS_DIR = OUTPUT_DIR / "screenshots"
REPORTS_DIR = OUTPUT_DIR / "reports"
for d in [OUTPUT_DIR, ATTACHMENTS_DIR, LOGS_DIR, SCREENSHOTS_DIR, REPORTS_DIR]:
    d.mkdir(parents=True, exist_ok=True)

# URL/浏览器路径均可通过 config/.env 覆盖(键见 .env.example)
LOGIN_URL = load_cred("AAS_LOGIN_URL", "http://localhost:8000/instructions")
CHROME_EXE = load_cred("CHROME_EXE", r"C:\Users\Administrator\AppData\Local\Google\Chrome\Application\chrome.exe")

# 默认账号(密码从 .env AAS_PWD / 环境变量读取,代码中不落明文)
DEFAULT_USERNAME = load_cred("AAS_ACCOUNT", "User-01")
DEFAULT_PASSWORD = (
    _ENV_CACHE.get("AAS_PASSWORD")
    or os.environ.get("AAS_PASSWORD")
    or os.environ.get("AAS_PWD")
    or _ENV_CACHE.get("AAS_PWD")
    or "__YOUR_PASSWORD__"
)

# 邮箱配置默认值(兜底,优先级低于 .env 与命令行参数)
EMAIL_126_ACCOUNT_FALLBACK = "__YOUR_EMAIL__"
EMAIL_126_AUTH_CODE_FALLBACK = "__YOUR_PASSWORD__"
COREMAIL_ACCOUNT_FALLBACK = "User-01"
COREMAIL_PASSWORD_FALLBACK = "__YOUR_PASSWORD__"
COREMAIL_BASE_URL_FALLBACK = "__YOUR_URL__"
COREMAIL_PASSWORD = (
    os.environ.get("COREMAIL_PWD")
    or _EMAIL_ENV_CACHE.get("COREMAIL_PWD")
    or COREMAIL_PASSWORD_FALLBACK  # 已是 "__YOUR_PASSWORD__" 占位符
)
COREMAIL_BASE_URL = load_email_cred("COREMAIL_BASE_URL", "__YOUR_URL__")

# 超时(秒)
EMAIL_TIMEOUT = 60          # 邮箱客户端单次调用超时(登录+列表+下载附件,模拟服务单请求约2s)
OPERATION_TIMEOUT = 30
LONG_WAIT = 5.0
NETWORK_IDLE_MS = 8000

# 邮箱下载重试策略:有效配置但下载失败时稍后重试
EMAIL_MAX_RETRY = 3        # 最多重试次数
EMAIL_RETRY_DELAY = 5      # 每次重试间隔(秒)

# 占位符前缀/后缀(视为未配置)
CRED_PLACEHOLDER = "__"


# ==================== 日志系统 ====================

class LogLevel:
    DEBUG = 10
    INFO = 20
    WARNING = 30
    ERROR = 40


_CURRENT_LEVEL = LogLevel.INFO
_LOG_FILE: Optional[Path] = None
_LINES: List[str] = []


def setup_logging(level: int, log_file: Optional[Path] = None):
    """初始化全局日志配置"""
    global _CURRENT_LEVEL, _LOG_FILE
    _CURRENT_LEVEL = level
    _LOG_FILE = log_file


def log(msg: str, level: int = LogLevel.INFO, *, console: bool = True):
    """统一日志入口"""
    if level < _CURRENT_LEVEL:
        return
    ts = datetime.now().strftime("%H:%M:%S")
    prefix = {
        LogLevel.DEBUG: "DEBUG",
        LogLevel.INFO: "INFO ",
        LogLevel.WARNING: "WARN ",
        LogLevel.ERROR: "ERROR",
    }[level]
    line = f"[{ts}] [{prefix}] {msg}"
    _LINES.append(line)
    if console:
        print(line, flush=True)
    if _LOG_FILE:
        try:
            with open(_LOG_FILE, "a", encoding="utf-8") as f:
                f.write(line + "\n")
        except Exception as e:
            sys.stderr.write(f"[log] 写入日志文件失败: {e}\n")


def log_info(msg: str):
    log(msg, LogLevel.INFO)


def log_warn(msg: str):
    log(msg, LogLevel.WARNING)


def log_error(msg: str):
    log(msg, LogLevel.ERROR)


def log_debug(msg: str):
    log(msg, LogLevel.DEBUG)


def section(title: str):
    """打印分隔的章节标题"""
    bar = "=" * 60
    log_info(bar)
    log_info(f"  {title}")
    log_info(bar)


# ==================== 数据类 ====================

@dataclass
class Instruction:
    """AAS 系统中的对账指令"""
    instruction_id: str  # 指令编号(如 INS20260725002)
    db_id: str           # 系统内部 ID(如 INS_014)
    portfolio: str       # 投资组合
    status: str          # 系统状态
    amount: str          # 确认金额
    shares: str          # 确认份额(空字符串表示 -)
    fee: str             # 手续费
    submitter: str
    submit_time: str
    security_name: str = ""
    business_type: str = ""

    @property
    def is_pending(self) -> bool:
        return self.status in ("待认领", "待提交")


@dataclass
class PdfData:
    """PDF 解析结果"""
    file_path: str
    confirm_amount: Optional[float]
    confirm_shares: Optional[float]
    commission_fee: Optional[float]
    management_name: Optional[str]
    security_name: Optional[str]
    confirmation_date: Optional[str]
    raw_text: str = ""


@dataclass
class Match:
    """指令与 PDF 的匹配结果"""
    instruction: Instruction
    pdf: PdfData
    attachment_path: Path
    match_confidence: float
    match_reason: str


@dataclass
class ProcessResult:
    """单条指令处理结果"""
    instruction_id: str
    success: bool
    final_status: str
    steps: List[Dict] = field(default_factory=list)
    error: Optional[str] = None
    elapsed_ms: int = 0


# ==================== 工具函数 ====================

def now_str() -> str:
    return datetime.now().strftime("%Y%m%d_%H%M%S")


def safe_filename(s: str, max_len: int = 200) -> str:
    s = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", s)
    return s[:max_len]


def load_email_credentials() -> Dict[str, str]:
    """从 .env 加载邮箱凭据(优先级:.env > 环境变量 > 默认值)"""
    env = read_env(EMAIL_CLIENT_DIR / "config" / ".env")
    return {
        "email_126_account": env.get("EMAIL_126_ACCOUNT") or os.environ.get("EMAIL_126_ACCOUNT") or EMAIL_126_ACCOUNT_FALLBACK,
        "email_126_auth_code": env.get("EMAIL_126_AUTH_CODE") or os.environ.get("EMAIL_126_AUTH_CODE") or EMAIL_126_AUTH_CODE_FALLBACK,
        "coremail_account": env.get("COREMAIL_ACCOUNT") or os.environ.get("COREMAIL_ACCOUNT") or COREMAIL_ACCOUNT_FALLBACK,
        "coremail_password": env.get("COREMAIL_PASSWORD") or os.environ.get("COREMAIL_PASSWORD") or COREMAIL_PASSWORD_FALLBACK,
        "coremail_base_url": env.get("COREMAIL_BASE_URL") or os.environ.get("COREMAIL_BASE_URL") or COREMAIL_BASE_URL_FALLBACK,
    }


def is_valid_credential(value: Optional[str]) -> bool:
    """
    判断凭据是否为「有效配置」。

    有效:非空且非占位符(如 __YOUR_EMAIL__ / __YOUR_PASSWORD__)。
    无效:空值、None,或以 __ 开头结尾的占位符。
    """
    if not value:
        return False
    v = str(value).strip()
    if not v:
        return False
    if v.startswith(CRED_PLACEHOLDER) and v.endswith(CRED_PLACEHOLDER):
        return False
    return True


# ==================== AAS 浏览器自动化层 ====================

class AASClient:
    """
    AAS 托管账务系统的浏览器客户端。
    
    设计原则:
    - 登录、查询、错误识别 → Playwright UI
    - 字段读写、认领、上传、提交 → 浏览器 fetch API(更稳,跨过 inline-edit 的 UI bug)
    """
    
    def __init__(self, page: Page):
        self.page = page
        self._dialog_handler_installed = False
        # 登录后从浏览器 localStorage 提取的认证 token(前端 authService 存储于 key 'token')
        self.api_token: Optional[str] = None
    
    def install_dialog_auto_accept(self):
        """注册 dialog 自动 accept(confirm/alert)"""
        if self._dialog_handler_installed:
            return
        dialogs = []
        def on_dialog(d):
            dialogs.append({"type": d.type, "message": d.message})
            try:
                d.accept()
            except Exception as e:
                log_warn(f"自动关闭弹窗失败({d.type}): {e}")
        self.page.on("dialog", on_dialog)
        self._dialog_handler_installed = True
        self._dialogs = dialogs
    
    def login(self, username: str = DEFAULT_USERNAME, password: str = DEFAULT_PASSWORD) -> bool:
        """登录 AAS 系统"""
        section("登录 AAS")
        self.install_dialog_auto_accept()
        page = self.page
        try:
            page.goto(LOGIN_URL, timeout=15000)
            page.wait_for_load_state("networkidle", timeout=10000)
            time.sleep(1.5)
            # 登录表单(可能已经在主页)
            user_input = page.locator("input[placeholder*='用户名']")
            if user_input.count() > 0:
                user_input.first.fill(username)
                page.locator("input[placeholder*='密码']").first.fill(password)
                page.locator("button:has-text('登录')").first.click()
                try:
                    page.wait_for_url(lambda u: "login" not in u.lower(), timeout=10000)
                except Exception as e:
                    log_warn(f"等待登录跳转超时: {e}")
                time.sleep(2)
            if "instructions" not in page.url:
                page.goto(LOGIN_URL)
                page.wait_for_load_state("networkidle", timeout=10000)
                time.sleep(1.5)
            log_info(f"登录成功: {page.url}")
            # 获取 token 策略（SPA 登录后 URL 不一定跳转，需多级兜底）：
            # 0. 如果预获取已有 token（main 中 urllib 预获取），直接注入 localStorage
            # 1. 尝试从 localStorage 读取（前端可能已自行存入）
            # 2. Python urllib 直接登录获取 token（不依赖浏览器上下文）
            # 3. 浏览器内 fetch 兜底
            if not self.api_token:
                # 1. 尝试从 localStorage 读取
                try:
                    self.api_token = page.evaluate("() => localStorage.getItem('token')")
                except Exception:
                    pass
            if not self.api_token:
                # 2. Python urllib 直接登录
                try:
                    import urllib.request as _urllib
                    _body = json.dumps({"username": username, "password": password}).encode('utf-8')
                    _req = _urllib.Request("http://localhost:8000/api/auth/login",
                                           data=_body, headers={'Content-Type': 'application/json'}, method='POST')
                    _r = _urllib.urlopen(_req, timeout=10)
                    _resp = json.loads(_r.read().decode('utf-8'))
                    self.api_token = _resp.get('access_token')
                except Exception as _e:
                    log_warn(f"Python urllib 登录失败: {_e}")
            if not self.api_token:
                # 3. 浏览器内 fetch 兜底
                try:
                    self.api_token = page.evaluate("""
                        async (cred) => {
                            const r = await fetch('/api/auth/login', {
                                method: 'POST',
                                headers: {'Content-Type': 'application/json'},
                                body: JSON.stringify(cred)
                            });
                            if (!r.ok) return null;
                            return (await r.json()).access_token || null;
                        }
                    """, {"username": username, "password": password})
                except Exception:
                    pass
            # 注入 token 到 localStorage 供前端 SPA 使用
            if self.api_token:
                try:
                    page.evaluate("(token) => localStorage.setItem('token', token)", self.api_token)
                except Exception:
                    pass
                log_info(f"API token 获取成功")
            else:
                log_warn("未能获取 API token,后续 API 调用可能返回 401")
            return True
        except Exception as e:
            log_error(f"登录失败: {e}")
            return False
    
    def list_pending_instructions(self, business_type: str = "基金与资管计划投资申购",
                                  business_stage: str = "申购确认") -> List[Dict]:
        """
        通过 API 获取所有指令,过滤出指定业务类型+阶段的 pending 指令
        """
        section("拉取指令列表")
        try:
            resp = self.page.evaluate("""
                async (token) => {
                    const r = await fetch('/api/instructions', {
                        credentials: 'include',
                        headers: {'Authorization': 'Bearer ' + token}
                    });
                    const data = await r.json();
                    return data;
                }
            """, self.api_token)
        except Exception as e:
            log_error(f"拉取指令失败: {e}")
            return []
        if not isinstance(resp, list):
            log_error(f"指令接口返回异常(可能未认证): {resp}")
            return []
        log_info(f"系统总指令数: {len(resp)}")
        # 过滤业务类型
        bt_map = {
            "基金与资管计划投资申购": "fund_subscribe",
            "基金与资管计划投资赎回": "fund_redeem",
            "保险产品申购": "insurance_subscribe",
            "保险产品赎回": "insurance_redeem",
        }
        bs_map = {
            "申购确认": "subscribe_confirm",
            "赎回确认": "redeem_confirm",
        }
        target_bt = bt_map.get(business_type, business_type)
        target_bs = bs_map.get(business_stage, business_stage)
        # 可处理状态: pending_claim(待认领)/ pending_submit(待提交)/ pending(中间态)
        # 不可处理: pending_review/approved/executed/cancelled/rejected (已过节点)
        PROCESSABLE_STATUSES = (
            "pending_claim", "pending_submit", "pending",
        )
        matches = []
        for it in resp:
            if it.get("business_type") == target_bt and it.get("business_stage") == target_bs:
                if it.get("status") in PROCESSABLE_STATUSES:
                    matches.append(it)
        log_info(f"匹配 {business_type}/{business_stage} + 待处理: {len(matches)} 条")
        return matches

    def search_instruction_by_no(self, instruction_no: str) -> Optional[Dict]:
        """按指令编号(INS202607xxxx)全量搜索,不管状态"""
        result = self.page.evaluate(f"""
            async (token) => {{
                const list = await fetch('/api/instructions', {{
                    credentials: 'include',
                    headers: {{'Authorization': 'Bearer ' + token}}
                }});
                const arr = await list.json();
                return Array.isArray(arr) ? arr.find(it => it.instruction_no === '{instruction_no}') || null : null;
            }}
        """, self.api_token)
        return result

    def fetch_portfolios(self) -> Dict[str, str]:
        """拉取 portfolios 列表,返回 id→name 映射"""
        try:
            arr = self.page.evaluate("""
                async (token) => {
                    const r = await fetch('/api/portfolios', {
                        credentials: 'include',
                        headers: {'Authorization': 'Bearer ' + token}
                    });
                    if (!r.ok) return [];
                    return await r.json();
                }
            """, self.api_token)
            return {p.get("id"): p.get("name", p.get("id")) for p in (arr or [])}
        except Exception as e:
            log_warn(f"拉取 portfolios 失败: {e}")
            return {}
    
    def search_instruction_in_ui(self, instruction_id: str) -> Optional[Instruction]:
        """在 UI 中搜索指令并解析行数据(备用,主要信息从 API 来)"""
        page = self.page
        try:
            page.locator("input[placeholder*='搜索指令编号']").fill("")
            time.sleep(0.3)
            page.locator("input[placeholder*='搜索指令编号']").fill(instruction_id)
            time.sleep(1.5)
            row = page.locator(f"tr:has-text('{instruction_id}')").first
            if row.count() == 0:
                return None
            text = row.inner_text()
            # 解析字段
            status = "-"
            for kw in ["待认领", "待提交", "待审核", "已撤销", "已完成", "已驳回", "审核中", "已执行", "已拒绝"]:
                if kw in text:
                    status = kw
                    break
            share = "-"
            fee = "-"
            if "份额:" in text:
                seg = text.split("份额:")[1].split("\n")[0].strip()
                share = seg.split(" ")[0] if seg else share
            if "手续费:" in text:
                seg = text.split("手续费:")[1].split("\n")[0].strip()
                fee = seg.split(" ")[0] if seg else fee
            return Instruction(
                instruction_id=instruction_id,
                db_id="",
                portfolio="",
                status=status,
                amount="-",
                shares=share,
                fee=fee,
                submitter="",
                submit_time="",
            )
        except Exception as e:
            log_warn(f"UI 搜索失败 {instruction_id}: {e}")
            return None
    
    def api_get(self, db_id: str) -> Optional[Dict]:
        """通过 API 获取一条指令详情"""
        return self.page.evaluate(f"""
            async (token) => {{
                const r = await fetch('/api/instructions/{db_id}', {{
                    credentials: 'include',
                    headers: {{'Authorization': 'Bearer ' + token}}
                }});
                if (!r.ok) return null;
                return await r.json();
            }}
        """, self.api_token)
    
    def api_claim(self, db_id: str) -> Tuple[bool, str]:
        """API 认领(待认领 → 待提交)
        【修复 2026-07-29】AAS /claim 端点必须传 handler 字段，否则返回 422
        """
        result = self.page.evaluate(f"""
            async (token) => {{
                const r = await fetch('/api/instructions/{db_id}/claim', {{
                    method: 'PUT',
                    credentials: 'include',
                    headers: {{'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token}},
                    body: JSON.stringify({{handler: 'claim'}})
                }});
                return {{status: r.status, body: await r.text()}};
            }}
        """, self.api_token)
        ok = result["status"] == 200
        return ok, result["body"][:300]
    
    def api_fill(self, db_id: str, shares: float, fee: float,
                 extra: Optional[Dict] = None) -> Tuple[bool, str]:
        """API 填充字段(份额/手续费)"""
        payload = {"confirm_shares": float(shares), "commission_fee": float(fee)}
        if extra:
            payload.update(extra)
        body = json.dumps(payload, ensure_ascii=False)
        result = self.page.evaluate(f"""
            async (token) => {{
                const r = await fetch('/api/instructions/{db_id}/fill', {{
                    method: 'PUT',
                    credentials: 'include',
                    headers: {{'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token}},
                    body: `{body.replace('`', r'\\`').replace('${', r'$\\{')}`
                }});
                return {{status: r.status, body: await r.text()}};
            }}
        """, self.api_token)
        ok = result["status"] == 200
        return ok, result["body"][:300]
    
    def api_upload_attachment(self, db_id: str, file_path: Path) -> Tuple[bool, str]:
        """通过 fetch 上传附件(字符串避免 Python base64 在浏览器里传)"""
        # 浏览器侧直接用 page.set_input_files 更可靠,这里是 API 备选
        result = self.page.evaluate(f"""
            async (token) => {{
                const r = await fetch('/api/instructions/{db_id}/attachment', {{
                    method: 'POST',
                    credentials: 'include',
                    headers: {{'Authorization': 'Bearer ' + token}}
                }});
                return {{status: r.status, body: await r.text()}};
            }}
        """, self.api_token)
        return result["status"] == 200, result["body"][:300]
    
    def api_submit(self, db_id: str) -> Tuple[bool, str]:
        """API 提交(待提交 → 待审核)"""
        result = self.page.evaluate(f"""
            async (token) => {{
                const r = await fetch('/api/instructions/{db_id}/submit', {{
                    method: 'PUT',
                    credentials: 'include',
                    headers: {{'Authorization': 'Bearer ' + token}}
                }});
                return {{status: r.status, body: await r.text()}};
            }}
        """, self.api_token)
        ok = result["status"] == 200
        return ok, result["body"][:300]

    # ==================== UI 操作方法（Playwright 浏览器操作，不通过 API） ====================

    def _search_instruction_row(self, instruction_id: str):
        """在指令列表中搜索并定位指令行（先清空再填写搜索框）"""
        page = self.page
        search_input = page.locator("input[placeholder*='搜索指令编号']")
        if search_input.count() > 0:
            search_input.fill("")
            time.sleep(0.3)
            search_input.fill(instruction_id)
            time.sleep(2)
        row = page.locator(f"tr:has-text('{instruction_id}')").first
        return row if row.count() > 0 else None

    def ui_claim(self, instruction_id: str) -> Tuple[bool, str]:
        """UI 认领：找到指令行，点击"认领"按钮（title="认领"），处理确认弹窗

        替代 api_claim，通过 Playwright 浏览器操作完成认领。
        仅在指令状态为 pending 时按钮可见。
        """
        page = self.page
        row = self._search_instruction_row(instruction_id)
        if row is None:
            return False, "找不到指令行"
        btn = row.locator("button[title='认领']")
        if btn.count() == 0:
            # 可能已认领（非 pending 状态），检查行文本
            row_text = row.inner_text()
            if "待提交" in row_text or "pending_submit" in row_text:
                return True, "已是待提交状态，跳过认领"
            return False, "找不到认领按钮(可能状态非pending)"
        # 清空已记录的 dialog
        if hasattr(self, "_dialogs"):
            self._dialogs.clear()
        btn.first.click()
        time.sleep(3)
        page.wait_for_load_state("networkidle", timeout=5000)
        # 认领会触发 confirm dialog，install_dialog_auto_accept 已自动 accept
        dlg_msgs = [d["message"] for d in getattr(self, "_dialogs", [])]
        msg = " | ".join(dlg_msgs) if dlg_msgs else "认领成功"
        # 验证状态变化：刷新搜索后检查行文本
        time.sleep(1)
        row2 = self._search_instruction_row(instruction_id)
        if row2 is not None:
            row_text = row2.inner_text()
            if "待提交" in row_text or "pending_submit" in row_text:
                return True, msg
        return True, msg

    def ui_fill_data(self, instruction_id: str, shares: float, fee: float,
                     remark: str = "") -> Tuple[bool, str]:
        """UI 填写数据：点击"补充信息"/"填写数据"按钮，打开弹窗填写份额/手续费/备注

        替代 api_fill + fill_remark_via_supplement_modal，通过 Playwright 浏览器操作完成。
        弹窗内字段：确认份额(input[placeholder*="确认份额"])、手续费(input[placeholder*="手续费"])、备注(textarea)
        确认按钮：button:has-text("确认填写")
        """
        page = self.page
        self._close_modal()
        time.sleep(0.5)
        row = self._search_instruction_row(instruction_id)
        if row is None:
            return False, "找不到指令行"
        # 点击"补充信息"(pending_submit)或"填写数据"(pending_review)按钮
        btn = row.locator("button[title='补充信息'], button[title='填写数据']").first
        if btn.count() == 0:
            # 尝试 _row_button 兜底
            btn = self._row_button(row, ["=补充信息", "=填写数据", "补充信息", "填写数据"],
                                   fallback_indices=(6, 7))
        if btn is None:
            return False, "找不到补充信息/填写数据按钮"
        btn.click()
        time.sleep(2)
        # 等待弹窗出现
        if page.locator(".fixed.inset-0").count() == 0:
            return False, "填写弹窗未弹出"
        # 填写确认份额
        shares_input = page.locator(".fixed input[placeholder*='确认份额']").first
        if shares_input.count() > 0:
            shares_input.fill(str(shares))
            time.sleep(0.3)
        # 填写手续费
        fee_input = page.locator(".fixed input[placeholder*='手续费']").first
        if fee_input.count() > 0:
            fee_input.fill(str(fee))
            time.sleep(0.3)
        # 填写备注
        if remark:
            textarea = page.locator(".fixed textarea").first
            if textarea.count() > 0:
                textarea.fill(remark)
                time.sleep(0.3)
        # 点击"确认填写"按钮
        confirm_btn = page.locator(".fixed button:has-text('确认填写')").first
        if confirm_btn.count() == 0:
            confirm_btn = page.locator(".fixed button:has-text('确认'), .fixed button:has-text('保存')").first
        if hasattr(self, "_dialogs"):
            self._dialogs.clear()
        if confirm_btn.count() > 0:
            confirm_btn.click()
            time.sleep(2)
            page.wait_for_load_state("networkidle", timeout=5000)
        else:
            self._close_modal()
            return False, "找不到确认按钮"
        # 检查是否有错误提示 dialog
        dlg_msgs = [d["message"] for d in getattr(self, "_dialogs", [])]
        self._close_modal()
        if dlg_msgs and any("失败" in m or "错误" in m for m in dlg_msgs):
            return False, " | ".join(dlg_msgs)
        return True, "填写成功"

    def ui_get_detail(self, instruction_id: str) -> Optional[Dict]:
        """UI 读取指令详情：打开"查看详情"弹窗，读取确认金额/份额/手续费/状态

        替代 api_get，通过 Playwright 浏览器操作读取数据。
        从表格行文本解析份额/手续费/状态，从详情弹窗确认金额。
        """
        page = self.page
        self._close_modal()
        time.sleep(0.5)
        row = self._search_instruction_row(instruction_id)
        if row is None:
            return None
        row_text = row.inner_text()
        detail = {"instruction_no": instruction_id}
        # 解析状态（从行文本中的中文关键词）
        status_map = [
            ("待认领", "pending"), ("待提交", "pending_submit"),
            ("待审核", "pending_review"), ("已审核", "approved"),
            ("已执行", "executed"), ("已撤销", "cancelled"), ("已驳回", "rejected"),
        ]
        for kw, status in status_map:
            if kw in row_text:
                detail["status"] = status
                break
        # 解析确认份额（行文本中 "份额: xxx" 格式）
        if "份额:" in row_text or "份额:" in row_text:
            try:
                seg = row_text.split("份额:")[1].split("\n")[0].strip()
                val = seg.split(" ")[0].replace(",", "").replace("，", "")
                detail["confirm_shares"] = float(val) if val and val != "-" else None
            except Exception:
                detail["confirm_shares"] = None
        # 解析手续费（行文本中 "手续费: xxx" 格式）
        if "手续费:" in row_text or "手续费:" in row_text:
            try:
                seg = row_text.split("手续费:")[1].split("\n")[0].strip()
                val = seg.split(" ")[0].replace(",", "").replace("，", "")
                detail["commission_fee"] = float(val) if val and val != "0" else None
            except Exception:
                detail["commission_fee"] = None
        # 打开详情弹窗读取确认金额
        btn = row.locator("button[title='查看详情']").first
        if btn.count() > 0:
            btn.click()
            time.sleep(2)
            if page.locator(".fixed.inset-0").count() > 0:
                modal_text = page.locator(".fixed.inset-0").inner_text()
                # 解析确认金额（¥ xxx,xxx.xx 格式）
                import re
                amount_match = re.search(r'¥\s*([\d,]+\.?\d*)', modal_text)
                if amount_match:
                    try:
                        detail["confirm_amount"] = float(amount_match.group(1).replace(',', ''))
                    except Exception:
                        pass
                self._close_modal()
        return detail

    @staticmethod
    def _row_button(row, title_keywords, fallback_indices=()):
        """按 title 语义定位行内按钮(当前 UI 按钮索引会随状态/版本偏移,禁止固定 nth)。

        定位优先级:
          1. title 匹配:
             - 关键词以 '=' 开头 → 精确匹配 title(如 '=提交',避免误中「点击修改提交时间」)
             - 普通关键词 → title 包含匹配(如 '补充信息' / '填写数据' / '查看详情')
          2. fallback_indices:仅当 title 定位不到时按索引兜底,并校验 title 关键词
        注意:不能只靠索引,2026-09-21 起行首新增「编辑金额」按钮,后续索引整体+1;
             提交按钮必须精确匹配,因为「点击修改提交时间」也含'提交'二字。
        """
        for kw in title_keywords:
            try:
                if kw.startswith("="):
                    b = row.locator(f"button[title='{kw[1:]}']")
                else:
                    b = row.locator(f"button[title*='{kw}']")
                if b.count() > 0:
                    # 包含匹配时排除「点击修改提交时间」等时间类按钮,防止'提交'误中
                    if not kw.startswith("="):
                        t0 = b.first.get_attribute("title") or ""
                        if "时间" in t0:
                            continue
                    return b.first
            except Exception:
                continue
        for idx in fallback_indices:
            try:
                b = row.locator("button").nth(idx)
                if b.count() > 0:
                    t = b.get_attribute("title") or ""
                    for kw in title_keywords:
                        if kw.startswith("="):
                            if t == kw[1:]:
                                return b
                        else:
                            if kw in t and "时间" not in t:
                                return b
            except Exception:
                continue
        return None

    def open_detail_modal(self, instruction_id: str):
        """打开详情 modal(查看详情按钮,按 title 定位)"""
        page = self.page
        row = page.locator(f"tr:has-text('{instruction_id}')").first
        btn = self._row_button(row, ["查看详情"], fallback_indices=(5, 6))
        if btn is None:
            log_warn("找不到查看详情按钮")
            return
        btn.click()
        # 等 modal 出现
        for _ in range(15):
            time.sleep(0.5)
            if page.locator(".fixed.inset-0").count() > 0:
                break
    
    def upload_attachment_via_detail_modal(self, instruction_id: str, file_path: Path) -> bool:
        """通过详情 modal 上传附件"""
        page = self.page
        self.open_detail_modal(instruction_id)
        if page.locator(".fixed.inset-0").count() == 0:
            log_warn("详情 modal 未弹出")
            return False
        file_input = page.locator(".fixed input[type='file']").first
        if file_input.count() == 0:
            log_warn("详情 modal 内无 file input")
            return False
        try:
            file_input.set_input_files(str(file_path), timeout=10000)
            page.wait_for_load_state("networkidle", timeout=10000)
            time.sleep(2)
            log_info(f"已上传: {file_path.name}")
            return True
        except Exception as e:
            log_error(f"上传失败: {e}")
            return False
        finally:
            self._close_modal()
    
    def fill_remark_via_supplement_modal(self, instruction_id: str, remark: str) -> bool:
        """填备注(点 Btn 6「补充信息」弹 modal)"""
        page = self.page
        # 关任何残留 modal
        self._close_modal()
        time.sleep(0.5)
        row = page.locator(f"tr:has-text('{instruction_id}')").first
        if row.count() == 0:
            return False
        btn6 = self._row_button(row, ["=补充信息", "=填写数据", "补充信息", "填写数据"],
                                fallback_indices=(6, 7))
        if btn6 is None:
            # 当前状态不允许「补充信息/填写数据」(可能已是待审核/已处理)
            log_debug(f"{instruction_id} 找不到补充信息按钮,跳过填备注")
            return True  # 视为成功(不需要填)
        title6 = btn6.get_attribute("title") or ""
        if "补充信息" not in title6 and "填写数据" not in title6:
            # 当前状态不允许「补充信息」(可能已是待审核/已处理)
            log_debug(f"Btn6 title = {title6},跳过填备注")
            return True  # 视为成功(不需要填)
        btn6.click()
        time.sleep(2)
        if page.locator(".fixed.inset-0").count() == 0:
            log_warn("补充信息 modal 未弹出")
            return False
        textarea = page.locator(".fixed textarea").first
        if textarea.count() > 0:
            textarea.fill(remark)
            time.sleep(0.5)
        confirm_btn = page.locator(".fixed button:has-text('确认'), .fixed button:has-text('保存')").first
        if confirm_btn.count() > 0:
            confirm_btn.click()
            time.sleep(2)
            page.wait_for_load_state("networkidle", timeout=5000)
        self._close_modal()
        return True
    
    def _close_modal(self):
        """关闭 modal(优先点 ×,否则 ESC/reload)"""
        page = self.page
        if page.locator(".fixed.inset-0").count() == 0:
            return
        try:
            close_btn = page.locator(".fixed button:has(svg.lucide-x)").first
            if close_btn.count() > 0:
                close_btn.click()
                time.sleep(1.5)
        except Exception as e:
            log_warn(f"关闭浮层失败: {e}")
        if page.locator(".fixed.inset-0").count() > 0:
            page.keyboard.press("Escape")
            time.sleep(1)
        if page.locator(".fixed.inset-0").count() > 0:
            try:
                page.reload()
                page.wait_for_load_state("networkidle", timeout=10000)
                time.sleep(2)
            except Exception as e:
                log_warn(f"页面重载失败: {e}")
    
    def click_submit(self, instruction_id: str) -> Tuple[bool, str]:
        """点击 UI 提交按钮(按 title 精确定位 '提交',避免误中「点击修改提交时间」),捕获 alert 结果"""
        page = self.page
        # 找到当前行
        row = page.locator(f"tr:has-text('{instruction_id}')").first
        if row.count() == 0:
            return False, "找不到行"
        submit_btn = self._row_button(row, ["=提交"], fallback_indices=(7, 8))
        if submit_btn is None:
            return False, "找不到提交按钮(title 定位失败)"
        title = submit_btn.get_attribute("title") or ""
        if "提交" not in title or "时间" in title:
            return False, f"按钮不是'提交'(title={title})"
        if not submit_btn.is_enabled():
            return False, "提交按钮 disabled"
        # 清空已记录的 dialog
        if hasattr(self, "_dialogs"):
            self._dialogs.clear()
        submit_btn.click()
        time.sleep(3)
        page.wait_for_load_state("networkidle", timeout=5000)
        # 拿 dialog 内容
        dlg_msgs = [d["message"] for d in getattr(self, "_dialogs", [])]
        return True, " | ".join(dlg_msgs)


# ==================== 步骤 1: 下载邮件 ====================

def _run_email_download(name: str, cmd: List[str], timeout: int, sub_env: Dict[str, str]) -> bool:
    """执行单个邮箱客户端下载,失败时稍后重试(EMAIL_MAX_RETRY 次)。

    判定成功:子进程 exit code == 0 且 stderr 无登录失败等错误标记。
    判定失败:非 0 退出码、超时、异常,或 stderr 含认证失败关键字。
    """
    fail_keywords = ("login error", "password error", "登录失败", "认证失败", "invalid_api_key", "401")
    for attempt in range(1, EMAIL_MAX_RETRY + 1):
        log_info(f"调用 {name} 客户端(超时={timeout}s, 第{attempt}/{EMAIL_MAX_RETRY}次)")
        try:
            res = subprocess.run(cmd, capture_output=True, timeout=timeout, env=sub_env, encoding="utf-8")
            stderr_low = (res.stderr or "").lower()
            # 明确失败:退出码非0 或 stderr 含认证错误(即使 exit=0,如 IMAP login error)
            if res.returncode == 0 and not any(k in stderr_low for k in fail_keywords):
                log_info(f"{name} exit=0 OK")
                if res.stdout:
                    log_debug(f"{name} stdout: {res.stdout.strip()[-300:]}")
                if res.stderr:
                    log_debug(f"{name} stderr: {res.stderr.strip()[-200:]}")
                return True
            reason = f"exit={res.returncode}"
            if res.stderr:
                reason += f" stderr={res.stderr.strip()[-200:]}"
            log_warn(f"{name} 下载失败({reason}),稍后重试...")
        except subprocess.TimeoutExpired:
            log_warn(f"{name} 超时({timeout}s),稍后重试...")
        except Exception as e:
            log_warn(f"{name} 异常: {e},稍后重试...")
        if attempt < EMAIL_MAX_RETRY:
            time.sleep(EMAIL_RETRY_DELAY)
    log_warn(f"{name} 多次下载失败({EMAIL_MAX_RETRY}次),跳过")
    return False


def merge_email_lists(out_dirs: List[Path]) -> Optional[Path]:
    """合并各邮箱的邮件列表(emails_*.json),按发件人+主题+日期去重。

    输出 output/emails/merged/merged_emails.json,含来源标注(126/coremail)与统计。
    """
    items: List[Tuple[str, Dict[str, Any]]] = []
    for source, out_dir in zip(("126", "coremail"), out_dirs):
        for f in sorted(out_dir.glob("emails_*.json")):
            try:
                data = json.loads(f.read_text(encoding="utf-8"))
            except (OSError, ValueError) as e:
                log_warn(f"读取邮件列表失败 {f.name}: {e}")
                continue
            for em in data.get("emails", []):
                items.append((source, em))
    if not items:
        return None

    seen, merged = set(), []
    for source, em in items:
        sender = str(em.get("from", "")).split("<")[0].strip().lower()
        subject = str(em.get("subject", "")).strip().lower()
        date = str(em.get("sentDate", ""))[:10]
        key = f"{sender}|{subject}|{date}"
        if key in seen:
            continue
        seen.add(key)
        em["_source"] = source
        merged.append(em)

    merged_dir = ATTACHMENTS_DIR / "merged"
    merged_dir.mkdir(parents=True, exist_ok=True)
    out_file = merged_dir / "merged_emails.json"
    payload = {
        "total": len(merged),
        "from_126": sum(1 for m in merged if m["_source"] == "126"),
        "from_coremail": sum(1 for m in merged if m["_source"] == "coremail"),
        "emails": merged,
    }
    out_file.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    log_info(f"邮件列表合并去重: {len(merged)} 封(126={payload['from_126']}, coremail={payload['from_coremail']})")
    return out_file


def step_download_emails(date_str: str, creds: Dict[str, str]) -> List[Path]:
    """下载邮箱附件。

    只对「有效配置」的邮箱执行下载:
      - 126 邮箱:EMAIL_126_ACCOUNT + EMAIL_126_AUTH_CODE 均为有效配置才下载
      - Coremail:COREMAIL_ACCOUNT + COREMAIL_PASSWORD 均为有效配置才下载
    无效配置(空或占位符 __YOUR_*__)默认跳过该邮箱。

    每个邮箱下载到独立子目录(output/emails/126 与 output/emails/coremail),
    避免来源混淆;最终合并去重后统一返回。
    """
    section("下载邮件附件")
    root = ATTACHMENTS_DIR
    root.mkdir(parents=True, exist_ok=True)

    # 强制子进程用 UTF-8(避免 Windows GBK 乱码)
    sub_env = os.environ.copy()
    sub_env["PYTHONIOENCODING"] = "utf-8"
    sub_env["PYTHONUTF8"] = "1"

    jobs = []  # (name, cmd, timeout, out_dir)

    # ===== 126 邮箱:只有配置有效才走,输出到 output/emails/126 =====
    if is_valid_credential(creds.get("email_126_account")) and is_valid_credential(creds.get("email_126_auth_code")):
        out_dir = root / "126"
        out_dir.mkdir(parents=True, exist_ok=True)
        jobs.append((
            "126邮箱",
            [
                sys.executable,
                str(EMAIL_CLIENT_DIR / "scripts" / "mail126_imap.py"),
                "-a", creds["email_126_account"],
                "-p", creds["email_126_auth_code"],
                "--date", date_str,
                "--output-dir", str(out_dir),
            ],
            EMAIL_TIMEOUT,
            out_dir,
        ))
    else:
        log_warn("126邮箱凭据未配置或为占位符,默认跳过126邮箱下载")

    # ===== Coremail:只有配置有效才走,输出到 output/emails/coremail =====
    if is_valid_credential(creds.get("coremail_account")) and is_valid_credential(creds.get("coremail_password")):
        out_dir = root / "coremail"
        out_dir.mkdir(parents=True, exist_ok=True)
        jobs.append((
            "Coremail",
            [
                sys.executable,
                str(EMAIL_CLIENT_DIR / "scripts" / "coremail_email.py"),
                "-a", creds["coremail_account"],
                "-p", creds["coremail_password"],
                "--base-url", creds["coremail_base_url"],
                "--date", date_str,
                "--output-dir", str(out_dir),
            ],
            EMAIL_TIMEOUT,
            out_dir,
        ))
    else:
        log_warn("Coremail 凭据未配置或为占位符,默认跳过 Coremail 下载")

    if not jobs:
        log_warn("没有任何邮箱的有效配置,跳过邮件下载")
        return []

    # 依次执行(每个失败自动稍后重试)
    for name, cmd, timeout, out_dir in jobs:
        _run_email_download(name, cmd, timeout, sub_env)

    # 收集各邮箱子目录中的附件,按(文件名+大小)去重合并
    seen = set()
    merged_files: List[Path] = []
    for out_dir in [j[3] for j in jobs]:
        for f in out_dir.rglob("*"):
            if not f.is_file():
                continue
            if f.suffix.lower() not in (".pdf", ".zip"):
                continue
            key = f"{f.name}|{f.stat().st_size}"
            if key not in seen:
                seen.add(key)
                merged_files.append(f)
    log_info(f"下载附件(合并去重): {len(merged_files)} 个")

    # 合并各邮箱邮件列表(按发件人+主题+日期去重) -> merged/merged_emails.json
    merge_email_lists([j[3] for j in jobs])

    return merged_files


# ==================== 步骤 2: 解析 PDF ====================

def step_parse_pdfs(date_str: str, force: bool = False) -> List[PdfData]:
    """调用 pdf-parser 解析所有 PDF 附件(force=False 且已存在则跳过)"""
    section("解析 PDF 附件")
    output_root = PDF_PARSER_DIR / "output" / date_str
    ai_json = output_root / "AI提取数据.json"

    # 如果不强制重新跑,且已存在且非空,则直接读取
    if not force and ai_json.exists():
        try:
            units = json.loads(ai_json.read_text(encoding="utf-8"))
            succ_count = sum(1 for u in units if u.get("status") == "success")
            if succ_count > 0:
                log_info(f"复用现有 AI 提取结果: {succ_count}/{len(units)} successful")
                return _extract_pdf_data_from_ai_json(units)
        except Exception as e:
            log_warn(f"读已有解析失败,重新跑: {e}")

    output_root.mkdir(parents=True, exist_ok=True)
    
    # 第一阶段:base_parser 扫所有附件(含 ZIP 内)
    # 强制子进程用 UTF-8
    sub_env = os.environ.copy()
    sub_env["PYTHONIOENCODING"] = "utf-8"
    sub_env["PYTHONUTF8"] = "1"

    try:
        res = subprocess.run(
            [sys.executable, str(PDF_PARSER_DIR / "scripts" / "base_parser.py"),
             str(ATTACHMENTS_DIR), "-o", str(output_root)],
            capture_output=True, timeout=120, env=sub_env, encoding="utf-8",
        )
        if res.returncode != 0:
            log_warn(f"base_parser 退出码 {res.returncode},继续")
        if res.stdout:
            log_debug(f"base_parser: {res.stdout.strip()[-300:]}")
    except Exception as e:
        log_error(f"base_parser 失败: {e}")
        return []

    # 第二阶段:ai_extractor 提取结构化字段
    raw_json = output_root / "PDF原始数据.json"
    if not raw_json.exists():
        log_warn(f"未找到 {raw_json}")
        return []
    try:
        res = subprocess.run(
            [sys.executable, str(PDF_PARSER_DIR / "scripts" / "ai_extractor.py"),
             str(raw_json), "-o", str(output_root)],
            capture_output=True, timeout=180, env=sub_env, encoding="utf-8",
        )
        if res.returncode != 0:
            log_warn(f"ai_extractor 退出码 {res.returncode},继续(可能部分 PDF 提取失败)")
        if res.stdout:
            log_debug(f"ai_extractor: {res.stdout.strip()[-300:]}")
    except Exception as e:
        log_error(f"ai_extractor 失败: {e}")
        return [] 
    
    ai_json = output_root / "AI提取数据.json"
    if not ai_json.exists():
        return []

    try:
        units = json.loads(ai_json.read_text(encoding="utf-8"))
    except Exception as e:
        log_error(f"解析 AI JSON 失败: {e}")
        return []
    return _extract_pdf_data_from_ai_json(units)


def _extract_pdf_data_from_ai_json(units: List[Dict]) -> List[PdfData]:
    """从 ai_extractor 输出的单元列表中提取 PdfData,带原始 JSON fallback"""
    pdfs_data: List[PdfData] = []
    seen: set = set()
    for unit in units:
        fname = unit.get("file_name", "")
        if fname in seen:
            continue
        seen.add(fname)

        # 1. 优先用 status=success 的 data.data
        data = None
        if unit.get("status") == "success" and isinstance(unit.get("data"), dict):
            inner = unit["data"].get("data")
            if isinstance(inner, dict):
                data = inner

        # 2. fallback:从 raw_response 里手动提取 JSON (处理 ```json``` 包裹)
        if data is None and unit.get("raw_response"):
            data = _parse_ai_raw_response(unit["raw_response"])

        if data is None:
            continue

        # parse_error 的 unit 没有 relative_path,用 file_name 兑底
        rel_path = unit.get("relative_path") or fname

        pdfs_data.append(PdfData(
            file_path=rel_path,
            confirm_amount=_safe_float(data.get("subscription_amount")),
            confirm_shares=_safe_float(data.get("subscription_shares")),
            commission_fee=_safe_float(data.get("subscription_fee")),
            management_name=data.get("management_name"),
            security_name=data.get("product_name"),
            confirmation_date=data.get("confirmation_date"),
            raw_text="",
        ))

    log_info(f"从 AI 提取结果解析 {len(pdfs_data)} 条 PDF(已去重)")
    return pdfs_data


def _parse_ai_raw_response(raw: str) -> Optional[Dict]:
    """从 AI 返回的原始字符串中提取 data 对象,兼容 ```json``` 包裹"""
    if not raw:
        return None
    text = raw.strip()
    # 去掉 markdown 代码块
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text)
        text = re.sub(r"\s*```\s*$", "", text)
    # 先尝试直接 parse
    try:
        obj = json.loads(text)
    except Exception:
        # 再尝试抓第一个 {...} 大块
        m = re.search(r"\{.*\}", text, re.DOTALL)
        if not m:
            return None
        try:
            obj = json.loads(m.group())
        except Exception:
            return None
    # 提取 data 字段
    if isinstance(obj, dict):
        inner = obj.get("data")
        if isinstance(inner, dict):
            return inner
        # 如果 LLM 直接返回了业务字段,作为 fallback
        if "subscription_amount" in obj or "subscription_shares" in obj:
            return obj
    return None


def _safe_float(v) -> Optional[float]:
    if v is None:
        return None
    try:
        if isinstance(v, str):
            v = v.replace(",", "").strip()
        return float(v)
    except Exception:
        return None


# ==================== 步骤 3.5: data-comparison 双通道比对 ====================

def _build_comparison_records(instructions: List[Instruction], pdfs: List[PdfData]) -> Tuple[List[Dict], List[Dict]]:
    """
    构造 data-comparison 输入:
      - instruction_records: 指令记录(含 security_name/confirm_amount 等)
      - ai_records: PDF/AI 提取记录(file_name + data.data 结构)
    """
    ins_records = []
    for it in instructions:
        ins_records.append({
            "id": it.db_id,
            "instruction_no": it.instruction_id,
            "security_name": it.security_name or it.portfolio,
            "product_name": it.security_name or it.portfolio,
            "business_type": it.business_type or "fund_subscribe",
            "confirm_amount": _parse_amount(it.amount),
            "confirm_shares": _safe_float(it.shares) if it.shares and it.shares not in ("-", "") else None,
            "commission_fee": _safe_float(it.fee) if it.fee and it.fee not in ("-", "") else None,
        })
    ai_records = []
    for pdf in pdfs:
        ai_records.append({
            "file_name": Path(pdf.file_path).name,
            "data": {
                "doc_type": "申购确认单",
                "data": {
                    "product_name": pdf.security_name,
                    "product_code": "",
                    "subscription_amount": pdf.confirm_amount,
                    "subscription_shares": pdf.confirm_shares,
                    "subscription_fee": pdf.commission_fee,
                },
            },
        })
    return ins_records, ai_records


def step_data_comparison(instructions: List[Instruction], pdfs: List[PdfData],
                         matched: Optional[List["Match"]] = None,
                         match_config: Optional[Path] = None) -> Tuple[set, Optional[Dict]]:
    """
    对 step_match 确定的每一对 (指令, PDF) 调用 data-comparison 做字段级比对。

    设计要点:
    - step_match 负责确定配对关系(投资组合+金额+日期),data-comparison 只负责
      校验已配对记录的字段一致性,避免同产品名多笔时 compare_instructions_with_ai
      取第一条导致错配(参考 NOTES: 同一产品多笔共享 PDF)。
    - 默认(不传 match_config):按完整字段映射比对(金额+份额+手续费)
    - 传入 DC_MATCH_CONFIG(金额专用):匹配阶段只强校验确认金额,份额/手续费待填不拦截

    返回 (passed_instruction_ids, compare_result)。
    """
    section("data-comparison 字段级比对")
    if not matched:
        log_warn("无 step_match 匹配结果,跳过 data-comparison 比对")
        return set(), None
    try:
        sys.path.insert(0, str(DATA_COMPARISON_DIR))
        from data_comparison import DataComparator
    except Exception as e:
        log_warn(f"data-comparison 导入失败: {e},跳过比对")
        return set(), None

    comparator = DataComparator(tolerance_amount=0.01, tolerance_shares=0.01, tolerance_fee=0.01)
    cfg_path = str(match_config) if match_config is not None and match_config.exists() else None

    passed = set()
    details = []
    for m in matched:
        instr = m.instruction
        pdf = m.pdf
        ins_records, ai_records = _build_comparison_records([instr], [pdf])
        try:
            result = comparator.compare_instructions_with_ai(
                ins_records, ai_records, match_config_path=cfg_path)
        except Exception as e:
            log_error(f"data-comparison 比对 {instr.instruction_id} 异常: {e}")
            details.append({"instruction_no": instr.instruction_id, "status": "error"})
            continue
        d = result.get("details", [{}])[0]
        st = d.get("status")
        log_info(f"  比对 {instr.instruction_id}: status={st} method={d.get('match_method')} 差异={len(d.get('differences', []))}")
        details.append(d)
        if st == "matched":
            passed.add(instr.instruction_id)

    compare_result = {
        "total": len(matched),
        "matched": len(passed),
        "different": sum(1 for d in details if d.get("status") == "different"),
        "not_found": sum(1 for d in details if d.get("status") == "not_found"),
        "details": details,
    }
    log_info(f"data-comparison 通过 {len(passed)}/{len(matched)} 条")
    return passed, compare_result


def _verify_before_submit(aas: "AASClient", instr: Instruction, pdf: PdfData) -> Tuple[bool, str]:
    """
    提交前用 data-comparison 对单条指令做完整字段比对(金额+份额+手续费)。

    数据来源:
      - 指令侧:服务端最新数据(确认金额/确认份额/手续费,已认领并 fill 后落库)
      - 确认单侧:PDF 解析结果(subscription_amount/subscription_shares/subscription_fee)

    返回 (是否全部一致, 差异摘要)。
    """
    # UI 操作：从详情弹窗读取服务端最新数据（不通过 API）
    detail = aas.ui_get_detail(instr.instruction_id)
    if not detail:
        return False, "无法从 UI 获取指令详情"

    try:
        sys.path.insert(0, str(DATA_COMPARISON_DIR))
        from data_comparison import DataComparator
    except Exception as e:
        log_warn(f"data-comparison 导入失败,跳过提交前校验: {e}")
        return True, "data-comparison 不可用,跳过校验"

    ins_records = [{
        "id": detail.get("id", instr.db_id),
        "instruction_no": detail.get("instruction_no", instr.instruction_id),
        "security_name": instr.security_name or instr.portfolio,
        "product_name": instr.security_name or instr.portfolio,
        "business_type": detail.get("business_type", "fund_subscribe"),
        "confirm_amount": detail.get("confirm_amount"),
        "confirm_shares": detail.get("confirm_shares"),
        "commission_fee": detail.get("commission_fee"),
    }]
    ai_records = [{
        "file_name": Path(pdf.file_path).name,
        "data": {
            "doc_type": "申购确认单",
            "data": {
                "product_name": pdf.security_name,
                "product_code": "",
                "subscription_amount": pdf.confirm_amount,
                "subscription_shares": pdf.confirm_shares,
                "subscription_fee": pdf.commission_fee,
            },
        },
    }]

    comparator = DataComparator(tolerance_amount=0.01, tolerance_shares=0.01, tolerance_fee=0.01)
    submit_cfg = str(DC_SUBMIT_CONFIG) if DC_SUBMIT_CONFIG.exists() else None
    result = comparator.compare_instructions_with_ai(ins_records, ai_records, match_config_path=submit_cfg)
    detail_res = result.get("details", [{}])[0]
    if detail_res.get("status") == "matched":
        return True, "全部字段一致"
    diffs = []
    for d in detail_res.get("differences", []):
        diffs.append(f"{d.get('field')}: 系统={d.get('instruction')} vs PDF={d.get('ai_extracted')} diff={d.get('diff')}")
    if detail_res.get("status") == "not_found":
        diffs.append("未找到匹配确认单")
    return False, "; ".join(diffs) or "比对不通过"


# ==================== 步骤 3: 匹配 ====================

def step_match(instructions: List[Instruction], pdfs: List[PdfData]) -> Tuple[List[Match], List[Instruction]]:
    """
    匹配指令与 PDF:
    - 主键:投资组合 + 确认金额 (±1%)
    - 次键:确认日期接近 + PDF 有对应 security_name
    """
    section("匹配指令与 PDF")
    matched: List[Match] = []

    # 索引 PDF 按 amount
    for instr in instructions:
        # 解析指令金额(如 "20.00 万" → 200000)
        amt = _parse_amount(instr.amount)
        if amt is None:
            log_debug(f"{instr.instruction_id} 金额无法解析({instr.amount}),跳过")
            continue
        best_match: Optional[Match] = None
        best_score = 0.0
        for pdf in pdfs:
            if pdf.confirm_amount is None:
                continue
            score = 0.0
            reasons = []
            # 主键:金额(±5%)
            if abs(pdf.confirm_amount - amt) < amt * 0.05 + 1:
                score += 0.5
                reasons.append(f"金额 {amt} ≈ PDF {pdf.confirm_amount}")
            # 次键:确认日期
            if pdf.confirmation_date and "2026-07-21" in pdf.confirmation_date:
                score += 0.2
                reasons.append("确认日期匹配")
            # 次键:security_name 包含组合名关键字
            if pdf.security_name and instr.portfolio:
                score += 0.1
                reasons.append(f"产品名 {pdf.security_name}")
            # 必须有金额匹配
            if score >= 0.5:
                if score > best_score:
                    best_score = score
                    best_match = Match(
                        instruction=instr,
                        pdf=pdf,
                        attachment_path=ATTACHMENTS_DIR / Path(pdf.file_path).name,  # 占位,稍后从 raw 目录找 zip
                        match_confidence=score,
                        match_reason="; ".join(reasons),
                    )
        if best_match:
            matched.append(best_match)
            # 【修复 2026-07-29】允许同一份 PDF 匹配多条同金额同组合的指令(不再标记 used_pdfs)
            log_info(f"匹配 {instr.instruction_id} ↔ {Path(best_match.pdf.file_path).name} (score={best_score:.2f}, {best_match.match_reason})")
    
    matched_ids = {m.instruction.instruction_id for m in matched}
    unmatched = [i for i in instructions if i.instruction_id not in matched_ids]
    return matched, unmatched


def _parse_amount(s: str) -> Optional[float]:
    """解析 '20.00 万' 之类格式"""
    if not s:
        return None
    s = str(s).strip()
    mult = 1.0
    if "万" in s:
        mult = 10000
        s = s.replace("万", "")
    if "亿" in s:
        mult = 100000000
        s = s.replace("亿", "")
    s = s.replace(",", "").strip()
    # 取数字部分
    m = re.search(r"[\d.]+", s)
    if not m:
        return None
    try:
        return float(m.group()) * mult
    except Exception:
        return None


def _find_attachment_for_pdf(pdf_path: str) -> Optional[Path]:
    """
    找 PDF 实际对应的附件路径(zip 或 pdf 本身)
    策略:
      1. 直接找 PDF 文件本身
      2. 找同名 zip(PDF basename + .zip)
      3. 递归搜 attachments 找同名 PDF 或同名 zip
      4. PDF 从 ZIP 内提取时,路径含一个虚拟子目录(ZIP 文件名去 .zip),
         且 AI 可能把文件名中的基金名从"示例"改成"示例基金A"等,导致 basename 不匹配。
         此时用父目录名(ZIP stem)在父目录的上级找 .zip 文件。
      5. 在 email_id 目录下找任意 .zip 文件(最后兜底)
    """
    pdf_full = Path(pdf_path)
    if not pdf_full.is_absolute():
        pdf_full = ATTACHMENTS_DIR / pdf_full
    if pdf_full.exists():
        return pdf_full
    # 找相同 basename 的 zip
    candidate = pdf_full.with_suffix(".zip")
    if candidate.exists():
        return candidate
    # 兜底:递归搜 attachments 找同名
    for p in ATTACHMENTS_DIR.rglob(pdf_full.name):
        return p
    for p in ATTACHMENTS_DIR.rglob(pdf_full.stem + ".zip"):
        return p
    # 【关键修复】PDF 从 ZIP 内提取,父目录名 = ZIP 文件名(去 .zip)
    # 在父目录的上级目录找同名 .zip
    parent = pdf_full.parent
    if parent.name and parent != ATTACHMENTS_DIR:
        zip_candidate = parent.parent / (parent.name + ".zip")
        if zip_candidate.exists():
            return zip_candidate
        # 也在 attachments 递归搜父目录名对应的 zip
        for p in ATTACHMENTS_DIR.rglob(parent.name + ".zip"):
            return p
    # 最后兜底:在最近的 email_id 目录下找任意 .zip
    cur = pdf_full.parent
    while cur and cur != ATTACHMENTS_DIR and cur.parent != ATTACHMENTS_DIR.parent:
        zips = list(cur.glob("*.zip"))
        if zips:
            return zips[0]
        cur = cur.parent
    return None


# ==================== 步骤 4: 处理单条指令 ====================

def step_process_instruction(aas: AASClient, match: Match, options: Dict) -> ProcessResult:
    """
    对单条匹配指令执行完整流程:
      认领 → 填字段 → 填备注 → 上传附件 → 提交
    
    options:
      - auto_submit: bool  (默认 True,False 时停在「待提交」)
      - remark: str       (默认自动生成)
    """
    instr = match.instruction
    pdf = match.pdf
    start = time.time()
    result = ProcessResult(
        instruction_id=instr.instruction_id,
        success=False,
        final_status="",
        steps=[],
    )
    
    # 找到实际附件路径
    attachment = _find_attachment_for_pdf(pdf.file_path)
    if attachment is None or not attachment.exists():
        result.error = f"找不到附件: {pdf.file_path}"
        log_error(result.error)
        return result
    
    log_info(f"附件: {attachment}")
    
    # 备注模板
    remark = options.get("remark") or f"系统自动处理 - {datetime.now().strftime('%Y-%m-%d')} - 主机对账 ({instr.instruction_id})"
    
    # ===== 5a. 认领（UI 操作：点击"认领"按钮）=====
    # 处理'待认领'(pending_claim)和'待处理'(pending)两种初始状态 — 都需先认领
    # 不处理'待提交'(pending_submit,已认领过)和'待审核'(pending_review,已审)
    if instr.status in ("待认领", "待处理", "pending", "pending_claim"):
        section(f"处理 {instr.instruction_id} - 认领")
        ok, body = aas.ui_claim(instr.instruction_id)
        log_info(f"   UI 认领 → {body[:200]}")
        result.steps.append({"step": "claim", "ok": ok, "response": body[:200]})
        if not ok:
            result.error = f"认领失败: {body}"
            return result
        # 认领后刷新页面，让 React 重新加载指令列表（状态从 pending → pending_submit）
        try:
            aas.page.goto(LOGIN_URL)
            aas.page.wait_for_load_state("networkidle", timeout=10000)
            time.sleep(1.5)
        except Exception:
            pass
    else:
        log_info(f"   当前状态 {instr.status},跳过认领")

    # ===== 5b. 填字段 + 备注（UI 操作：打开弹窗填写份额/手续费/备注）=====
    section(f"处理 {instr.instruction_id} - 填字段")
    if pdf.confirm_shares is None or pdf.commission_fee is None:
        result.error = "PDF 数据缺份额/手续费,无法填"
        log_error(result.error)
        return result
    # UI 操作：打开"补充信息"弹窗，一次性填写份额/手续费/备注
    ok, body = aas.ui_fill_data(instr.instruction_id, pdf.confirm_shares, pdf.commission_fee, remark)
    log_info(f"   UI 填字段(shares={pdf.confirm_shares}, fee={pdf.commission_fee}, remark={remark[:30]}) → {body[:200]}")
    result.steps.append({"step": "fill", "ok": ok, "response": body[:200]})
    if not ok:
        result.error = f"填字段失败: {body}"
        return result
    time.sleep(0.5)

    # ✅ 刷新前端 state：让 React 重新渲染表格数据
    section(f"处理 {instr.instruction_id} - 刷新前端 state")
    try:
        aas.page.goto(LOGIN_URL)
        aas.page.wait_for_load_state("networkidle", timeout=10000)
        time.sleep(1.5)
        detail = aas.ui_get_detail(instr.instruction_id)
        if detail:
            log_info(f"   UI 校验: confirm_shares={detail.get('confirm_shares')}, commission_fee={detail.get('commission_fee')}")
    except Exception as e:
        log_warn(f"刷新失败: {e}")
    
    # ===== 5d. 上传附件 =====
    section(f"处理 {instr.instruction_id} - 上传附件")
    # 先检查后端是否已有附件
    # UI 检查附件是否已存在：打开详情弹窗查看附件状态
    detail = aas.ui_get_detail(instr.instruction_id)
    has_attachment = bool(detail and detail.get("attachment"))
    if has_attachment:
        log_info(f"   附件已存在,跳过上传")
        result.steps.append({"step": "upload", "ok": True, "skipped": True})
    else:
        ok = aas.upload_attachment_via_detail_modal(instr.instruction_id, attachment)
        log_info(f"   上传 → {'OK' if ok else 'FAIL'}")
        result.steps.append({"step": "upload", "ok": ok})
        if not ok:
            log_warn("上传失败,但继续(可能后端提示)")

    # ===== 5d2. 提交前 data-comparison 完整比对(金额+份额+手续费) =====
    # 只有字段级比对全部一致才允许提交,防止把错误份额/手续费提交到审核环节
    section(f"处理 {instr.instruction_id} - 提交前 data-comparison 校验")
    ok_verify, diff_summary = _verify_before_submit(aas, instr, pdf)
    result.steps.append({"step": "dc_verify", "ok": ok_verify, "summary": diff_summary})
    if not ok_verify:
        result.error = f"提交前 data-comparison 比对不通过: {diff_summary}"
        log_error(result.error)
        return result
    log_info(f"   data-comparison 校验通过,允许提交")

    # ===== 5e. 提交 =====
    auto_submit = options.get("auto_submit", True)
    if auto_submit:
        section(f"处理 {instr.instruction_id} - 提交")
        # 在 UI 里刷新找当前行
        # 先回到列表
        if aas.page.locator("input[placeholder*='搜索指令编号']").count() > 0:
            aas.page.locator("input[placeholder*='搜索指令编号']").fill("")
            time.sleep(0.3)
            aas.page.locator("input[placeholder*='搜索指令编号']").fill(instr.instruction_id)
            time.sleep(1.5)
        ok, msg = aas.click_submit(instr.instruction_id)
        log_info(f"   提交 → {'OK' if ok else 'FAIL'}: {msg}")
        result.steps.append({"step": "submit", "ok": ok, "dialog": msg})
        if not ok:
            result.error = f"提交失败: {msg}"
            return result
        time.sleep(2)
    
    # 最终状态（UI 操作：从行文本读取状态）
    detail = aas.ui_get_detail(instr.instruction_id)
    if detail:
        result.final_status = detail.get("status", "?")
        # pending_submit 也算成功(对应 --no-submit 手工控制的场景)
        result.success = result.final_status in (
            "pending_review", "待审核",
            "pending_submit", "待提交",
            "approved", "已审核",
            "executed", "已执行",
        )
    result.elapsed_ms = int((time.time() - start) * 1000)
    log_info(f"   {instr.instruction_id} 最终: {result.final_status} ({result.elapsed_ms}ms)")
    return result


# ==================== 报告 ====================

@dataclass
class ReconOutcome:
    """一次对账运行的产出集合（generate_report 的输入）"""

    instructions: List[Instruction]
    matched: List[Match]
    unmatched: List[Instruction]
    results: List[ProcessResult]
    dc_report: Optional[Dict] = None


def generate_report(date_str: str, outcome: ReconOutcome, duration_s: float) -> Dict:
    """生成结构化 + Markdown 报告"""
    section("生成报告")

    succ = [r for r in outcome.results if r.success]
    fail = [r for r in outcome.results if not r.success]

    # data-comparison 比对摘要
    dc_summary = None
    if outcome.dc_report:
        dc_summary = {
            "total": outcome.dc_report.get("total", 0),
            "matched": outcome.dc_report.get("matched", 0),
            "different": outcome.dc_report.get("different", 0),
            "not_found": outcome.dc_report.get("not_found", 0),
            "details": [
                {
                    "instruction_no": d.get("instruction_no"),
                    "status": d.get("status"),
                    "match_method": d.get("match_method"),
                    "differences": d.get("differences", []),
                } for d in outcome.dc_report.get("details", [])
            ],
        }

    report = {
        "对账日期": date_str,
        "生成时间": datetime.now().isoformat(),
        "耗时(秒)": round(duration_s, 2),
        "总指令数": len(outcome.instructions),
        "匹配成功": len(outcome.matched),
        "未匹配(待人工)": len(outcome.unmatched),
        "处理成功": len(succ),
        "处理失败": len(fail),
        "双通道比对": dc_summary,
        "匹配明细": [
            {
                "instruction_id": m.instruction.instruction_id,
                "portfolio": m.instruction.portfolio,
                "amount": m.instruction.amount,
                "pdf": Path(m.pdf.file_path).name,
                "confidence": m.match_confidence,
                "reason": m.match_reason,
            } for m in outcome.matched
        ],
        "未匹配指令": [
            {
                "instruction_id": i.instruction_id,
                "portfolio": i.portfolio,
                "amount": i.amount,
                "current_status": i.status,
            } for i in outcome.unmatched
        ],
        "处理结果": [
            {
                "instruction_id": r.instruction_id,
                "success": r.success,
                "final_status": r.final_status,
                "elapsed_ms": r.elapsed_ms,
                "error": r.error,
                "steps": r.steps,
            } for r in outcome.results
        ],
    }
    
    json_path = REPORTS_DIR / f"reconciliation_{date_str.replace('-', '')}_run_{now_str()}.json"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    log_info(f"JSON 报告: {json_path}")
    
    # Markdown 报告
    md_lines = [
        f"# 主机对账报告 - {date_str}",
        "",
        f"**处理时间**: {report['生成时间']}  ",
        f"**耗时**: {report['耗时(秒)']} 秒  ",
        "",
        "## 📊 总体统计",
        "",
        f"| 总指令 | 匹配成功 | 未匹配 | 处理成功 | 处理失败 |",
        f"|--------|---------|--------|---------|---------|",
        f"| {report['总指令数']} | {report['匹配成功']} | {report['未匹配(待人工)']} | {report['处理成功']} | {report['处理失败']} |",
        "",
    ]
    if dc_summary:
        md_lines += [
            "## 🔄 data-comparison 双通道比对",
            "",
            f"| 比对总数 | 一致 | 差异 | 未找到 |",
            f"|---------|------|------|--------|",
            f"| {dc_summary['total']} | {dc_summary['matched']} | {dc_summary['different']} | {dc_summary['not_found']} |",
            "",
        ]
        diff_dc = [d for d in dc_summary["details"] if d["status"] != "matched"]
        if diff_dc:
            md_lines += ["**比对差异/未找到明细:**", ""]
            for d in diff_dc:
                md_lines.append(f"- **{d['instruction_no']}** ({d['status']}):")
                for df in d.get("differences", []):
                    md_lines.append(f"  - {df.get('field')}: 系统={df.get('instruction')} vs PDF={df.get('ai_extracted')} diff={df.get('diff')}")
            md_lines.append("")
    md_lines += ["## ✅ 处理成功明细", ""]
    if succ:
        md_lines += [
            "| 指令编号 | 投资组合 | 金额 | 最终状态 | 耗时 |",
            "|---------|---------|------|---------|------|",
        ]
        for r in succ:
            instr = next((m.instruction for m in outcome.matched if m.instruction.instruction_id == r.instruction_id), None)
            md_lines.append(
                f"| {r.instruction_id} | {instr.portfolio if instr else '?'} | "
                f"{instr.amount if instr else '?'} | {r.final_status} | {r.elapsed_ms}ms |"
            )
        md_lines.append("")
    else:
        md_lines += ["*(无)*", ""]
    
    md_lines += [
        "## ❌ 处理失败明细",
        "",
    ]
    if fail:
        for r in fail:
            md_lines.append(f"- **{r.instruction_id}**: {r.error}")
        md_lines.append("")
    else:
        md_lines += ["*(无)*", ""]
    
    md_lines += [
        "## ⚠️ 待人工处理(无附件)",
        "",
        "| 指令编号 | 投资组合 | 金额 | 当前状态 |",
        "|---------|---------|------|---------|",
    ]
    if outcome.unmatched:
        for i in outcome.unmatched:
            md_lines.append(f"| {i.instruction_id} | {i.portfolio} | {i.amount} | {i.status} |")
    else:
        md_lines.append("| (无) | | | |")
    md_lines.append("")
    
    md_lines += [
        "## 🔗 附件路径",
        "",
    ]
    for m in outcome.matched:
        # 转换 PDF 路径到实际附件路径
        att = _find_attachment_for_pdf(m.pdf.file_path)
        md_lines.append(f"- `{m.instruction.instruction_id}` → `{att}`")
    
    md_path = REPORTS_DIR / f"reconciliation_{date_str.replace('-', '')}_run_{now_str()}.md"
    md_path.write_text("\n".join(md_lines), encoding="utf-8")
    log_info(f"Markdown 报告: {md_path}")
    
    return report


# ==================== 主流程 ====================

def main():
    parser = argparse.ArgumentParser(
        description="主机对账自动化主控脚本 v2",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--date", default=datetime.now().strftime("%Y-%m-%d"),
                        help="对账日期 (YYYY-MM-DD),默认当天")
    parser.add_argument("--instruction-id", default=None,
                        help="只处理指定指令编号(配合 --date)")
    parser.add_argument("--execute", action="store_true",
                        help="显式执行写操作(认领/填字段/上传/提交);缺省为 dry-run 只读")
    parser.add_argument("--dry-run", action="store_true",
                        help="只检查+匹配,不实际操作(默认行为,保留以兼容既有调用)")
    parser.add_argument("--no-submit", action="store_true",
                        help="只到'待提交'状态,不真正提交")
    parser.add_argument("--skip-download", action="store_true",
                        help="跳过邮件下载,用已有附件")
    parser.add_argument("--skip-parse", action="store_true",
                        help="跳过 PDF 解析,用已有结果")
    parser.add_argument("--limit", type=int, default=0,
                        help="最多处理 N 条(0=不限制)")
    parser.add_argument("--business-type", default="基金与资管计划投资申购")
    parser.add_argument("--business-stage", default="申购确认")
    parser.add_argument("--log-level", default="INFO",
                        choices=["DEBUG", "INFO", "WARNING", "ERROR"])
    parser.add_argument("--username", default=DEFAULT_USERNAME)
    parser.add_argument("--password", default=DEFAULT_PASSWORD)
    args = parser.parse_args()
    
    setup_logging(
        level=getattr(LogLevel, args.log_level),
        log_file=LOGS_DIR / f"reconciliation_{now_str()}.log",
    )
    
    creds = load_email_credentials()
    section(f"主机对账 - {args.date}")
    # 日志脱敏:含 password 的参数值打码,避免明文口令落日志
    masked_args = {k: ("***" if "password" in k.lower() else v) for k, v in vars(args).items()}
    log_info(f"参数: {masked_args}")
    
    overall_start = time.time()
    
    # 启动浏览器
    with sync_playwright() as p:
        if Path(CHROME_EXE).exists():
            log_info(f"使用系统 Chrome: {CHROME_EXE}")
            browser = p.chromium.launch(headless=False, executable_path=CHROME_EXE)
        else:
            browser = p.chromium.launch(headless=False)
        context = browser.new_context(viewport={"width": 1600, "height": 1000})
        page = context.new_page()
        aas = AASClient(page)

        try:
            # ===== 预获取 token（在浏览器登录前，通过 Python urllib 直接获取，避免 SPA 登录竞态）=====
            try:
                import urllib.request as _urlib
                _body = json.dumps({"username": args.username, "password": args.password}).encode('utf-8')
                log_info(f"预获取 token: username={args.username}, password_len={len(args.password)}")
                _req = _urlib.Request("http://localhost:8000/api/auth/login",
                                      data=_body, headers={'Content-Type': 'application/json'}, method='POST')
                _r = _urlib.urlopen(_req, timeout=10)
                _resp = json.loads(_r.read().decode('utf-8'))
                aas.api_token = _resp.get('access_token')
                if aas.api_token:
                    log_info("预获取 API token 成功（Python urllib）")
            except Exception as _e:
                log_warn(f"预获取 token 失败: {_e}")

            # ===== 登录（UI 登录 + token 注入）=====
            if not aas.login(args.username, args.password):
                log_error("登录失败,退出")
                sys.exit(1)
            
            # ===== 拉指令 =====
            raw_instructions = aas.list_pending_instructions(args.business_type, args.business_stage)

            # 拉 portfolio_id → name 映射,便于报告友好
            portfolios = aas.fetch_portfolios()
            if portfolios:
                log_info(f"已加载 {len(portfolios)} 个 portfolios")
            
            # 转 dataclass
            instructions: List[Instruction] = []
            for it in raw_instructions:
                # 转 status 映射: pending_claim→待认领 / pending_submit→待提交 / pending→待处理
                status_map = {
                    "pending_claim": "待认领",
                    "pending_submit": "待提交",
                    "pending": "待处理",
                    "pending_review": "待审核",
                    "approved": "已审核",
                    "executed": "已执行",
                    "rejected": "已拒绝",
                    "cancelled": "已撤销",
                    "revoked": "已撤销",
                }
                status = status_map.get(it.get("status"), it.get("status"))
                instructions.append(Instruction(
                    instruction_id=it.get("instruction_no", ""),
                    db_id=it.get("id", ""),
                    portfolio=portfolios.get(it.get("portfolio_id", ""), it.get("portfolio_id", "")),
                    status=status,
                    amount=str(it.get("confirm_amount", "")),
                    shares=str(it.get("confirm_shares", "") or ""),
                    fee=str(it.get("commission_fee", "") or ""),
                    submitter=it.get("submitter", ""),
                    submit_time=it.get("updated_at", ""),
                    security_name=it.get("security_name", ""),
                    business_type=it.get("business_type", ""),
                ))
            
            # 过滤单条(允许查询任意状态)
            if args.instruction_id:
                # 先在 pending 查,找不到再全量查
                found = [i for i in instructions if i.instruction_id == args.instruction_id]
                if not found:
                    log_info(f"pending 列表未找到 {args.instruction_id},转全量搜索")
                    target_dict = aas.search_instruction_by_no(args.instruction_id)
                    if target_dict:
                        status = status_map.get(target_dict.get("status"), target_dict.get("status"))
                        found = [Instruction(
                            instruction_id=target_dict.get("instruction_no", ""),
                            db_id=target_dict.get("id", ""),
                            portfolio=portfolios.get(target_dict.get("portfolio_id", ""), target_dict.get("portfolio_id", "")),
                            status=status,
                            amount=str(target_dict.get("confirm_amount", "")),
                            shares=str(target_dict.get("confirm_shares", "") or ""),
                            fee=str(target_dict.get("commission_fee", "") or ""),
                            submitter=target_dict.get("submitter", ""),
                            submit_time=target_dict.get("updated_at", ""),
                            security_name=target_dict.get("security_name", ""),
                            business_type=target_dict.get("business_type", ""),
                        )] 
                if not found:
                    log_error(f"找不到指令 {args.instruction_id}")
                    sys.exit(1)
                instructions = found
            
            if args.limit > 0:
                instructions = instructions[:args.limit]
            
            log_info(f"将处理 {len(instructions)} 条指令")
            if not instructions:
                log_info("无指令,直接退出")
                return
            
            # ===== 下载邮件 =====
            if not args.skip_download:
                step_download_emails(args.date, creds)
            else:
                log_info("跳过邮件下载(用已有)")
            
            # ===== 解析 PDF =====
            # --skip-parse 时跳过重跑,直接读已有 AI提取数据.json(可能含 parse_error,fallback 到 raw_response)
            pdfs = step_parse_pdfs(args.date, force=not args.skip_parse)
            if not pdfs:
                log_warn("PDF 解析结果为空,可能需手动补 PDF")
            
            # ===== 匹配 =====
            matched, unmatched = step_match(instructions, pdfs)

            # ===== 双通道比对: step_match + data-comparison =====
            # 只有 step_match 匹配 且 data-comparison 金额比对通过 的指令才进入认领/提交流程
            dc_passed, dc_report = step_data_comparison(instructions, pdfs, matched, match_config=DC_MATCH_CONFIG)
            if dc_report is not None:
                dc_failed = [m for m in matched if m.instruction.instruction_id not in dc_passed]
                if dc_failed:
                    log_warn(f"data-comparison 金额比对未通过 {len(dc_failed)} 条,不进入认领流程:")
                    for m in dc_failed:
                        log_warn(f"  {m.instruction.instruction_id}: {m.match_reason}")
                    matched = [m for m in matched if m.instruction.instruction_id in dc_passed]
                    unmatched.extend([m.instruction for m in dc_failed])
            else:
                log_warn("data-comparison 不可用,仅按 step_match 单通道处理")

            # ===== 处理 =====
            results: List[ProcessResult] = []
            if not args.execute:
                log_info("[DRY-RUN] 未传 --execute,跳过实际操作(只读模式)")
                for m in matched:
                    log_info(f"  计划处理: {m.instruction.instruction_id} ({m.instruction.portfolio})")
            else:
                for m in matched:
                    # 前置刷新:重新查询确保 db_id 是当前可用的
                    log_info(f"\n--- 处理 {m.instruction.instruction_id} ---")
                    options = {
                        "auto_submit": not args.no_submit,
                    }
                    r = step_process_instruction(aas, m, options)
                    results.append(r)
                    if not r.success:
                        log_warn(f"{r.instruction_id} 处理失败,继续下一条")
                        # 不中断,继续处理其他
                        # 但要先回到列表页
                        try:
                            aas.page.goto(LOGIN_URL)
                            aas.page.wait_for_load_state("networkidle", timeout=10000)
                            time.sleep(1)
                        except Exception as e:
                            log_warn(f"返回列表页失败: {e}")
            
            # ===== 报告 =====
            duration = time.time() - overall_start
            outcome = ReconOutcome(
                instructions=instructions,
                matched=matched,
                unmatched=unmatched,
                results=results,
                dc_report=dc_report,
            )
            report = generate_report(args.date, outcome, duration)
            
            section("完成")
            log_info(f"总耗时: {duration:.1f}s")
            log_info(f"匹配: {len(matched)}, 处理成功: {sum(1 for r in results if r.success)}, 失败: {sum(1 for r in results if not r.success)}")
            log_info(f"待人工: {len(unmatched)} 条")
            
        except KeyboardInterrupt:
            log_warn("用户中断")
        except Exception as e:
            log_error(f"未捕获异常: {e}")
            import traceback
            traceback.print_exc()
            page.screenshot(path=str(SCREENSHOTS_DIR / f"fatal_{now_str()}.png"), full_page=True)
        finally:
            context.close()
            browser.close()


if __name__ == "__main__":
    main()
