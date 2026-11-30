import json
import os
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import List, Optional, Dict, Any

import bcrypt
from fastapi import FastAPI, HTTPException, Depends, Header, Request, Query, UploadFile, File
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, RedirectResponse, JSONResponse
from pydantic import BaseModel, Field
from starlette.middleware.base import BaseHTTPMiddleware

app = FastAPI(title="AAS托管账务管理系统", 
              description="资产托管、养老金管理中心核心后端核算系统",
              version="1.0.0")

# 无需认证的公开API路径（登录、健康检查）
PUBLIC_API_PATHS = {
    "/api/auth/login",
    "/api/health",
    "/api/recon/health",
}


class AuthMiddleware(BaseHTTPMiddleware):
    """API统一认证中间件：除公开路径外，所有 /api 请求必须携带有效token"""

    async def dispatch(self, request, call_next):
        # CORS预检请求直接放行（由CORSMiddleware处理）
        if request.method == "OPTIONS":
            return await call_next(request)

        path = request.url.path
        if path.startswith("/api") and path not in PUBLIC_API_PATHS:
            token = _extract_token(request)
            user = get_current_user(token) if token else None
            if not user:
                detail = "未提供认证token" if not token else "无效或已过期的token"
                return JSONResponse(status_code=401, content={"detail": detail})
            # 用户管理接口仅管理员可访问
            if path.startswith("/api/users") and user.role != "admin":
                return JSONResponse(status_code=403, content={"detail": "需要管理员权限"})
            request.state.user = user

        return await call_next(request)


# 注意：AuthMiddleware需在CORSMiddleware之前注册（后注册的在栈外层），
# 确保认证失败的401响应也能携带CORS头
app.add_middleware(AuthMiddleware)

# CORS白名单：通过环境变量 AAS_ALLOWED_ORIGINS 配置（逗号分隔），默认仅允许本地开发来源
ALLOWED_ORIGINS = os.environ.get(
    "AAS_ALLOWED_ORIGINS",
    "http://localhost:5173,http://127.0.0.1:5173,http://localhost:8000,http://127.0.0.1:8000",
).split(",")

app.add_middleware(
    CORSMiddleware,
    allow_origins=ALLOWED_ORIGINS,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

DATA_DIR = os.path.join(os.path.dirname(__file__), "data")
os.makedirs(DATA_DIR, exist_ok=True)

# 附件上传目录
UPLOADS_DIR = os.path.join(os.path.dirname(__file__), "uploads")
os.makedirs(UPLOADS_DIR, exist_ok=True)

# 每日估值年化收益率（可通过环境变量配置）
VALUATION_ANNUAL_RATE = float(os.environ.get("AAS_VALUATION_ANNUAL_RATE", "0.08"))

# 前端静态文件配置
FRONTEND_DIR = os.path.join(os.path.dirname(__file__), "frontend", "dist")

# SPA中间件 - 处理前端路由和静态资源


class SPAMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request, call_next):
        path = request.url.path

        # 如果是API请求，添加 no-cache 头后让路由处理
        if path.startswith("/api"):
            response = await call_next(request)
            response.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
            return response

        # 哈希静态资源文件（JS/CSS有内容哈希，可长期缓存）
        if path.startswith("/assets/"):
            file_path = os.path.join(FRONTEND_DIR, path.lstrip("/"))
            if os.path.exists(file_path):
                return FileResponse(file_path, headers={
                    "Cache-Control": "public, max-age=31536000, immutable"
                })
            from starlette.responses import Response
            return Response(status_code=404)

        # favicon 等无哈希文件，不缓存
        if path.startswith("/favicon"):
            file_path = os.path.join(FRONTEND_DIR, path.lstrip("/"))
            if os.path.exists(file_path):
                return FileResponse(file_path, headers={
                    "Cache-Control": "no-cache, no-store, must-revalidate"
                })
            from starlette.responses import Response
            return Response(status_code=404)

        # 附件文件访问
        if path.startswith("/uploads/"):
            file_path = os.path.join(UPLOADS_DIR, path[len("/uploads/"):])
            if os.path.exists(file_path):
                return FileResponse(file_path, headers={
                    "Cache-Control": "no-cache, no-store, must-revalidate"
                })
            from starlette.responses import Response
            return Response(status_code=404)

        # 其他GET请求（SPA路由），返回index.html，不缓存确保总是获取最新版本
        if request.method == "GET":
            index_path = os.path.join(FRONTEND_DIR, "index.html")
            if os.path.exists(index_path):
                return FileResponse(index_path, headers={
                    "Cache-Control": "no-cache, no-store, must-revalidate"
                })

        return await call_next(request)

app.add_middleware(SPAMiddleware)


@app.get("/")
async def serve_frontend():
    """服务前端页面"""
    index_path = os.path.join(FRONTEND_DIR, "index.html")
    if os.path.exists(index_path):
        return FileResponse(index_path, headers={
            "Cache-Control": "no-cache, no-store, must-revalidate"
        })
    return {"message": "前端文件未找到，请先构建前端"}

# 静态资源由中间件处理，不需要挂载


def load_data(file_name: str):
    path = os.path.join(DATA_DIR, f"{file_name}.json")
    if os.path.exists(path):
        with open(path, 'r', encoding='utf-8') as f:
            return json.load(f)
    return []


def save_data(file_name: str, data: list):
    path = os.path.join(DATA_DIR, f"{file_name}.json")
    with open(path, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2, default=str)


class Portfolio(BaseModel):
    id: str
    name: str
    type: str
    plan_id: str
    trustee: str
    manager: str
    total_assets: float
    currency: str = "CNY"
    status: str = "active"
    created_at: datetime
    updated_at: datetime


class PortfolioCreate(BaseModel):
    name: str
    type: str
    plan_id: str
    trustee: str
    manager: str
    total_assets: float
    currency: str = "CNY"
    status: str = "active"


class Transaction(BaseModel):
    id: str
    portfolio_id: str
    type: str
    asset_type: str
    asset_code: str
    asset_name: str
    quantity: float
    price: float
    amount: float
    transaction_date: datetime
    settle_date: datetime
    counterparty: str
    status: str = "completed"
    created_at: datetime


class Valuation(BaseModel):
    id: str
    portfolio_id: str
    valuation_date: datetime
    nav: float
    total_assets: float
    total_liabilities: float
    unit_value: float
    share_count: float
    created_at: datetime


class Reconciliation(BaseModel):
    id: str
    portfolio_id: str
    reconcile_date: datetime
    type: str
    status: str
    differences: List[Dict]
    manager_data: Dict
    custodian_data: Dict
    created_at: datetime


class PensionPayment(BaseModel):
    id: str
    plan_id: str
    participant_id: str
    participant_name: str
    type: str
    amount: float
    payment_date: datetime
    status: str = "pending"
    created_at: datetime


class Report(BaseModel):
    id: str
    portfolio_id: str
    report_type: str
    period: str
    generated_at: datetime
    status: str = "generated"
    file_path: str

# 指令模型


class Instruction(BaseModel):
    id: str
    instruction_no: str  # 指令编号，如 INS20260717001
    portfolio_id: str
    type: str  # subscribe(申购), redeem(赎回), transfer(调拨), insurance(保险产品)
    direction: str  # in(入账), out(出账)
    business_type: str  # 业务类型：基金与资管计划投资申购、基金与资管计划投资赎回、保险产品申购、保险产品赎回
    business_stage: Optional[str] = None  # 业务阶段：申购确认、赎回确认
    status: str  # pending(待认领), pending_submit(待提交),
    # pending_review(待审核), approved(已审核),
    # rejected(已拒绝), executed(已执行), cancelled(已撤销)
    submitter: str  # 提交人
    
    # 证券/投资信息
    security_name: Optional[str] = None  # 投资基金名称/保险产品名称
    security_code: Optional[str] = None  # 证券代码/保险产品代码
    commission_fee: Optional[float] = 0  # 手续费
    confirm_shares: Optional[float] = None  # 确认份额
    confirm_amount: Optional[float] = None  # 确认金额
    security_date: Optional[str] = None  # 证券结算日
    
    # 账户信息
    account_no: Optional[str] = None  # 银行账号
    account_name: Optional[str] = None  # 户名
    bank_name: Optional[str] = None  # 开户行
    security_account: Optional[str] = None  # 证券账号/基金账号
    
    # 其他信息
    amount: Optional[float] = 0  # 金额（根据业务类型可能有不同含义）
    reviewer: Optional[str] = None  # 审核人
    execute_time: Optional[datetime] = None  # 执行时间
    remarks: Optional[str] = None  # 备注
    attachment: Optional[str] = None  # 附件路径
    
    created_at: datetime
    updated_at: datetime


class InstructionCreate(BaseModel):
    portfolio_id: str
    type: str
    direction: str
    business_type: str
    business_stage: Optional[str] = None
    submitter: Optional[str] = None
    security_name: Optional[str] = None
    security_code: Optional[str] = None
    commission_fee: Optional[float] = 0
    confirm_shares: Optional[float] = None
    confirm_amount: Optional[float] = None
    security_date: Optional[str] = None
    account_no: Optional[str] = None
    account_name: Optional[str] = None
    bank_name: Optional[str] = None
    security_account: Optional[str] = None
    amount: Optional[float] = 0
    remarks: Optional[str] = None


class User(BaseModel):
    """用户模型"""
    id: str
    username: str
    # exclude=True：密码哈希不出现在任何API响应中
    password: str = Field(exclude=True)
    real_name: str
    role: str  # admin, manager, accountant, operator
    email: str
    phone: str
    status: str = "active"  # active, disabled
    created_at: datetime
    last_login: Optional[datetime] = None


class UserLogin(BaseModel):
    """用户登录请求模型"""
    username: str
    password: str


class Token(BaseModel):
    """Token响应模型"""
    access_token: str
    token_type: str
    user: User

# ==================== 三方对账（头寸核对）相关模型 ====================


class PositionRow(BaseModel):
    """头寸核对数据模型"""
    recon_date: str
    portfolio_name: str
    account_no: str
    account_display: str = ""
    currency: str = "RMB"
    accounting_position: float = 0.0
    settlement_position: float = 0.0
    recon_result: str = "不一致"
    diff: float = 0.0
    operator: str = ""
    biz_type: str = "清算-投资组合存款"
    asset_type: str = ""
    domestic_flag: str = "境内"
    merge_annuity: str = "否"
    portfolio_status: str = "正常"
    owner: str = ""
    username: str = ""
    timing: str = ""


class PositionUser(BaseModel):
    """对账用户模型"""
    username: str
    password: str = ""
    display_name: str = ""
    role: str = "会计经办员"
    portfolios: List[str] = []

# 账号分隔符
ACCOUNT_SEP = " --"


def _default_recon_date() -> str:
    """获取默认对账日期"""
    return datetime.now(timezone.utc).strftime("%Y%m%d")


def _load_positions() -> List[Dict]:
    """加载头寸数据"""
    positions_file = os.path.join(DATA_DIR, "positions.json")
    if os.path.exists(positions_file):
        with open(positions_file, 'r', encoding='utf-8') as f:
            return json.load(f)
    return []


def _load_recon_users() -> Dict[str, Dict]:
    """加载对账用户数据"""
    users_file = os.path.join(DATA_DIR, "recon_users.json")
    if os.path.exists(users_file):
        with open(users_file, 'r', encoding='utf-8') as f:
            users = json.load(f)
        return {str(u.get("username", "")).strip(): u for u in users}
    return {}


@dataclass
class PositionQueryFilter:
    """头寸核对筛选条件（对应 GET /api/v1/recon/positions 的查询参数）"""

    recon_date: Optional[str] = None
    account_no: Optional[str] = None
    portfolio_name: Optional[str] = None
    recon_result: Optional[str] = None
    asset_type: Optional[str] = None
    biz_type: Optional[str] = None
    domestic_flag: Optional[str] = None
    merge_annuity: Optional[str] = None


def _filter_positions(
    username: Optional[str] = None,
    flt: Optional[PositionQueryFilter] = None,
) -> List[Dict]:
    """过滤头寸数据"""
    flt = flt or PositionQueryFilter()
    positions = _load_positions()
    users = _load_recon_users()
    
    # 获取用户可访问的组合
    user_portfolios = set()
    if username:
        user = users.get(username, {})
        user_portfolios = set(user.get("portfolios", []))
    
    filtered = []
    for pos in positions:
        # 按用户组合筛选
        if username and user_portfolios:
            if pos.get("portfolio_name") not in user_portfolios:
                continue
        
        # 按对账日期筛选
        if flt.recon_date:
            pos_date = (pos.get("recon_date") or "").replace("-", "")
            if pos_date != flt.recon_date.replace("-", ""):
                continue
        
        # 按账号筛选
        if flt.account_no:
            pos_account = pos.get("account_display") or pos.get("account_no", "")
            if flt.account_no not in pos_account:
                continue
        
        # 按组合名称筛选
        if flt.portfolio_name and flt.portfolio_name not in pos.get("portfolio_name", ""):
            continue

        # 按对账结果筛选
        if flt.recon_result and pos.get("recon_result") != flt.recon_result:
            continue

        # 按资产类型筛选
        if flt.asset_type and pos.get("asset_type") != flt.asset_type:
            continue

        # 按业务类型筛选
        if flt.biz_type and pos.get("biz_type") != flt.biz_type:
            continue

        # 按境内/境外标志筛选
        if flt.domestic_flag and pos.get("domestic_flag") != flt.domestic_flag:
            continue

        # 按是否合并年金筛选
        if flt.merge_annuity and pos.get("merge_annuity") != flt.merge_annuity:
            continue

        filtered.append(pos)
    
    return filtered


def _get_filter_options(username: Optional[str] = None) -> Dict[str, List[str]]:
    """获取筛选选项"""
    all_positions = _load_positions()
    users = _load_recon_users()
    
    # 按用户组合筛选
    if username:
        user_portfolios = set()
        user = users.get(username, {})
        user_portfolios = set(user.get("portfolios", []))
        all_positions = [p for p in all_positions if p.get("portfolio_name") in user_portfolios]
    
    return {
        "asset_type": sorted(set(p.get("asset_type", "") for p in all_positions if p.get("asset_type"))),
        "portfolio_status": sorted(set(
            p.get("portfolio_status", "") for p in all_positions
            if p.get("portfolio_status"))),
        "biz_type": sorted(set(p.get("biz_type", "") for p in all_positions if p.get("biz_type"))),
    }

# 简单的token存储（生产环境应使用Redis或数据库）
# 结构: {token: {"user_id": str, "expires_at": float(epoch秒)}}
active_tokens = {}

# Token有效期（小时），可通过环境变量 AAS_TOKEN_EXPIRE_HOURS 覆盖
TOKEN_EXPIRE_HOURS = float(os.environ.get("AAS_TOKEN_EXPIRE_HOURS", "24"))


def generate_token(user_id: str) -> str:
    """生成带过期时间的token"""
    token = f"{user_id}_{uuid.uuid4().hex}"
    active_tokens[token] = {
        "user_id": user_id,
        "expires_at": time.time() + TOKEN_EXPIRE_HOURS * 3600,
    }
    return token


def verify_token(token: str) -> Optional[str]:
    """验证token并返回用户ID，过期token自动清除"""
    entry = active_tokens.get(token)
    if not entry:
        return None
    if time.time() >= entry["expires_at"]:
        del active_tokens[token]
        return None
    return entry["user_id"]


def get_current_user(token: Optional[str] = None) -> Optional[User]:
    """获取当前登录用户"""
    if not token:
        return None
    
    user_id = verify_token(token)
    if not user_id:
        return None
    
    users = load_data("users")
    for user in users:
        if user["id"] == user_id and user["status"] == "active":
            return User(**user)
    return None


def _extract_token(request: Request) -> Optional[str]:
    """从请求头提取token：兼容 Authorization 头（裸token或 Bearer 前缀）与 token 头"""
    auth = request.headers.get("authorization") or request.headers.get("token")
    if not auth:
        return None
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return auth.strip()


def require_auth(request: Request) -> User:
    """认证依赖项：校验请求头中的token，返回当前登录用户"""
    token = _extract_token(request)
    if not token:
        raise HTTPException(status_code=401, detail="未提供认证token")
    user = get_current_user(token)
    if not user:
        raise HTTPException(status_code=401, detail="无效或已过期的token")
    return user


def require_admin(user: User = Depends(require_auth)) -> User:
    """管理员权限依赖项"""
    if user.role != "admin":
        raise HTTPException(status_code=403, detail="需要管理员权限")
    return user


def hash_password(plain_password: str) -> str:
    """使用bcrypt生成密码哈希"""
    return bcrypt.hashpw(plain_password.encode("utf-8"), bcrypt.gensalt()).decode("utf-8")


def migrate_plaintext_passwords():
    """将users.json中的历史明文密码迁移为bcrypt哈希"""
    users = load_data("users")
    changed = False
    for user in users:
        pwd = user.get("password", "")
        if pwd and not pwd.startswith("$2"):
            user["password"] = hash_password(pwd)
            changed = True
    if changed:
        save_data("users", users)


# 服务启动时执行一次历史明文密码迁移
migrate_plaintext_passwords()


# ============ 认证相关API ============


@app.post("/api/auth/login", response_model=Token)
async def login(credentials: UserLogin):
    """
    用户登录
    验证用户名和密码，返回访问token
    """
    users = load_data("users")
    
    # 查找用户
    user_data = None
    for user in users:
        if user["username"] == credentials.username and user["status"] == "active":
            user_data = user
            break
    
    if not user_data:
        raise HTTPException(status_code=401, detail="用户名或密码错误")
    
    # 验证密码（bcrypt哈希；历史明文密码校验成功后自动升级为哈希存储）
    stored_password = user_data.get("password", "")
    if stored_password.startswith("$2"):
        password_ok = bcrypt.checkpw(
            credentials.password.encode("utf-8"), stored_password.encode("utf-8"))
    else:
        password_ok = stored_password == credentials.password
        if password_ok:
            user_data["password"] = hash_password(credentials.password)
    
    if not password_ok:
        raise HTTPException(status_code=401, detail="用户名或密码错误")
    
    # 生成token
    token = generate_token(user_data["id"])
    
    # 更新最后登录时间
    user_data["last_login"] = datetime.now(timezone.utc).isoformat()
    save_data("users", users)
    
    # 返回用户信息（不包含密码）
    user_obj = User(**user_data)
    return Token(access_token=token, token_type="bearer", user=user_obj)


@app.post("/api/auth/logout")
async def logout(request: Request, current_user: User = Depends(require_auth)):
    """
    用户登出
    使当前token失效
    """
    token = _extract_token(request)
    if token and token in active_tokens:
        del active_tokens[token]
    return {"message": "登出成功"}


@app.get("/api/auth/me", response_model=User)
async def get_current_user_info(current_user: User = Depends(require_auth)):
    """
    获取当前用户信息
    需要有效的认证token
    """
    return current_user

# ============ 用户管理API（管理员专用） ============


@app.get("/api/users", response_model=List[User])
async def get_users(current_user: User = Depends(require_admin)):
    """
    获取用户列表（管理员）
    返回所有用户信息
    """
    users = load_data("users")
    return [User(**u) for u in users]


@app.post("/api/users", response_model=User)
async def create_user(user_data: User, current_user: User = Depends(require_admin)):
    """
    创建新用户（管理员）
    仅管理员可以创建新用户
    """
    # 检查用户名是否已存在
    users = load_data("users")
    for existing_user in users:
        if existing_user["username"] == user_data.username:
            raise HTTPException(status_code=400, detail="用户名已存在")
    
    if not user_data.password:
        raise HTTPException(status_code=400, detail="密码不能为空")
    
    # 添加用户（密码使用bcrypt哈希存储）
    new_user = user_data.dict()
    new_user["password"] = hash_password(user_data.password)
    users.append(new_user)
    save_data("users", users)
    
    return user_data


@app.put("/api/users/{user_id}", response_model=User)
async def update_user(user_id: str, user_data: User, current_user: User = Depends(require_admin)):
    """
    更新用户信息（管理员）
    仅管理员可以更新用户信息
    """
    # 查找并更新用户
    users = load_data("users")
    user_found = False
    
    for i, existing_user in enumerate(users):
        if existing_user["id"] == user_id:
            # 如果更新了用户名，检查是否与其他用户冲突
            if user_data.username != existing_user["username"]:
                for other_user in users:
                    if other_user["username"] == user_data.username and other_user["id"] != user_id:
                        raise HTTPException(status_code=400, detail="用户名已存在")
            
            update_data = user_data.dict()
            # 密码处理：新明文密码→哈希；空→保留原密码；已是哈希→原样保留
            new_password = user_data.password or ""
            if not new_password:
                update_data["password"] = existing_user["password"]
            elif not new_password.startswith("$2"):
                update_data["password"] = hash_password(new_password)
            users[i] = update_data
            user_found = True
            break
    
    if not user_found:
        raise HTTPException(status_code=404, detail="用户不存在")
    
    save_data("users", users)
    return user_data


@app.delete("/api/users/{user_id}")
async def delete_user(user_id: str, current_user: User = Depends(require_admin)):
    """
    删除用户（管理员）
    仅管理员可以删除用户
    """
    # 防止删除自己
    if current_user.id == user_id:
        raise HTTPException(status_code=400, detail="不能删除当前登录的用户")
    
    # 查找并删除用户
    users = load_data("users")
    original_length = len(users)
    users = [u for u in users if u["id"] != user_id]
    
    if len(users) == original_length:
        raise HTTPException(status_code=404, detail="用户不存在")
    
    save_data("users", users)
    return {"message": "用户删除成功"}


@app.get("/api/portfolios", response_model=List[Portfolio])
async def get_portfolios():
    return load_data("portfolios")


@app.post("/api/portfolios", response_model=Portfolio)
async def create_portfolio(portfolio: PortfolioCreate):
    portfolios = load_data("portfolios")
    now = datetime.now(timezone.utc).isoformat()
    # 生成自增ID
    existing_ids = [p["id"] for p in portfolios if isinstance(p.get("id"), str) and p["id"].startswith("PF")]
    next_num = 1
    if existing_ids:
        nums = [int(pid[2:]) for pid in existing_ids if pid[2:].isdigit()]
        if nums:
            next_num = max(nums) + 1
    new_portfolio = Portfolio(
        id=f"PF{next_num:03d}",
        created_at=now,
        updated_at=now,
        **portfolio.dict(),
    )
    portfolios.append(new_portfolio.dict())
    save_data("portfolios", portfolios)
    return new_portfolio


@app.get("/api/portfolios/{portfolio_id}", response_model=Portfolio)
async def get_portfolio(portfolio_id: str):
    portfolios = load_data("portfolios")
    for p in portfolios:
        if p["id"] == portfolio_id:
            return p
    raise HTTPException(status_code=404, detail="投资组合不存在")


@app.delete("/api/portfolios/{portfolio_id}")
async def delete_portfolio(portfolio_id: str):
    portfolios = load_data("portfolios")
    original_length = len(portfolios)
    portfolios = [p for p in portfolios if p["id"] != portfolio_id]

    if len(portfolios) == original_length:
        raise HTTPException(status_code=404, detail="投资组合不存在")

    save_data("portfolios", portfolios)
    return {"message": "投资组合删除成功"}


@app.get("/api/transactions", response_model=List[Transaction])
async def get_transactions(portfolio_id: Optional[str] = None):
    transactions = load_data("transactions")
    if portfolio_id:
        return [t for t in transactions if t["portfolio_id"] == portfolio_id]
    return transactions


@app.post("/api/transactions", response_model=Transaction)
async def create_transaction(transaction: Transaction):
    transactions = load_data("transactions")
    transactions.append(transaction.dict())
    save_data("transactions", transactions)
    return transaction


@app.get("/api/valuations", response_model=List[Valuation])
async def get_valuations(portfolio_id: Optional[str] = None):
    valuations = load_data("valuations")
    if portfolio_id:
        return [v for v in valuations if v["portfolio_id"] == portfolio_id]
    return valuations


@app.post("/api/valuations", response_model=Valuation)
async def create_valuation(valuation: Valuation):
    valuations = load_data("valuations")
    valuations.append(valuation.dict())
    save_data("valuations", valuations)
    return valuation


@app.get("/api/reconciliations", response_model=List[Reconciliation])
async def get_reconciliations(portfolio_id: Optional[str] = None):
    reconciliations = load_data("reconciliations")
    if portfolio_id:
        return [r for r in reconciliations if r["portfolio_id"] == portfolio_id]
    return reconciliations


@app.post("/api/reconciliations", response_model=Reconciliation)
async def create_reconciliation(reconciliation: Reconciliation):
    reconciliations = load_data("reconciliations")
    reconciliations.append(reconciliation.dict())
    save_data("reconciliations", reconciliations)
    return reconciliation


@app.get("/api/pension-payments", response_model=List[PensionPayment])
async def get_pension_payments(plan_id: Optional[str] = None):
    payments = load_data("pension_payments")
    if plan_id:
        return [p for p in payments if p["plan_id"] == plan_id]
    return payments


@app.post("/api/pension-payments", response_model=PensionPayment)
async def create_pension_payment(payment: PensionPayment):
    payments = load_data("pension_payments")
    payments.append(payment.dict())
    save_data("pension_payments", payments)
    return payment


@app.post("/api/run-daily-valuation")
async def run_daily_valuation(date: Optional[str] = None):
    if not date:
        date = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    
    portfolios = load_data("portfolios")
    valuations = load_data("valuations")
    
    for portfolio in portfolios:
        nav = portfolio["total_assets"] * (1 + (VALUATION_ANNUAL_RATE / 365))
        valuation = Valuation(
            id=f"VAL_{date}_{portfolio['id']}",
            portfolio_id=portfolio["id"],
            valuation_date=datetime.strptime(date, "%Y-%m-%d"),
            nav=nav,
            total_assets=nav,
            total_liabilities=0.0,
            unit_value=nav / 1000000 if nav > 0 else 1.0,
            share_count=1000000,
            created_at=datetime.now(timezone.utc)
        )
        valuations.append(valuation.dict())
    
    save_data("valuations", valuations)
    return {"message": f"每日估值完成 - {date}", "count": len(portfolios)}


@app.post("/api/run-reconciliation")
async def run_reconciliation(portfolio_id: str = None):
    date = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    portfolios = load_data("portfolios")
    reconciliations = load_data("reconciliations")
    
    if portfolio_id:
        target_portfolios = [p for p in portfolios if p["id"] == portfolio_id]
    else:
        target_portfolios = portfolios
    
    results = []
    for portfolio in target_portfolios:
        recon = Reconciliation(
            id=f"REC_{date}_{portfolio['id']}",
            portfolio_id=portfolio["id"],
            reconcile_date=datetime.strptime(date, "%Y-%m-%d"),
            type="daily",
            status="matched",
            differences=[],
            manager_data={"total_assets": portfolio["total_assets"]},
            custodian_data={"total_assets": portfolio["total_assets"]},
            created_at=datetime.now(timezone.utc)
        )
        reconciliations.append(recon.dict())
        results.append({"portfolio_id": portfolio["id"], "status": "matched"})
    
    save_data("reconciliations", reconciliations)
    return {"message": f"对账完成 - {date}", "results": results}

# 健康检查端点


@app.get("/api/health")
async def health_check():
    """
    健康检查端点
    返回系统运行状态和基本统计信息
    """
    portfolios = load_data("portfolios")
    transactions = load_data("transactions")
    valuations = load_data("valuations")
    reconciliations = load_data("reconciliations")
    pension_payments = load_data("pension_payments")
    instructions = load_data("instructions")
    
    return {
        "status": "healthy",
        "service": "AAS托管账务管理系统",
        "version": "1.0.0",
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "data_counts": {
            "portfolios": len(portfolios),
            "transactions": len(transactions),
            "valuations": len(valuations),
            "reconciliations": len(reconciliations),
            "pension_payments": len(pension_payments),
            "instructions": len(instructions)
        }
    }

# 仪表盘统计数据端点


@app.get("/api/dashboard/stats")
async def get_dashboard_stats():
    """
    仪表盘统计数据端点
    返回仪表盘展示所需的各类统计数据
    """
    portfolios = load_data("portfolios")
    transactions = load_data("transactions")
    valuations = load_data("valuations")
    reconciliations = load_data("reconciliations")
    pension_payments = load_data("pension_payments")
    instructions = load_data("instructions")
    
    # 计算总资产
    total_assets = sum(p.get("total_assets", 0) for p in portfolios)
    
    # 计算今日交易金额
    today = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    today_transactions = [t for t in transactions if today in t.get("transaction_date", "")]
    today_transaction_amount = sum(t.get("amount", 0) for t in today_transactions)
    
    # 计算待处理支付
    pending_payments = [p for p in pension_payments if p.get("status") == "pending"]
    pending_payment_amount = sum(p.get("amount", 0) for p in pending_payments)
    
    # 计算对账状态
    matched_reconciliations = [r for r in reconciliations if r.get("status") == "matched"]
    unmatched_reconciliations = [r for r in reconciliations if r.get("status") != "matched"]
    
    # 按资产类型分组统计
    asset_type_stats = {}
    for portfolio in portfolios:
        portfolio_type = portfolio.get("type", "unknown")
        if portfolio_type not in asset_type_stats:
            asset_type_stats[portfolio_type] = {"count": 0, "total_assets": 0}
        asset_type_stats[portfolio_type]["count"] += 1
        asset_type_stats[portfolio_type]["total_assets"] += portfolio.get("total_assets", 0)
    
    # 按状态分组的交易统计
    transaction_status_stats = {}
    for transaction in transactions:
        status = transaction.get("status", "unknown")
        if status not in transaction_status_stats:
            transaction_status_stats[status] = {"count": 0, "total_amount": 0}
        transaction_status_stats[status]["count"] += 1
        transaction_status_stats[status]["total_amount"] += transaction.get("amount", 0)
    
    # 指令统计
    pending_instructions = [ins for ins in instructions if ins.get("status") == "pending"]
    pending_instruction_amount = sum(ins.get("amount", 0) for ins in pending_instructions)
    instruction_status_stats = {}
    for ins in instructions:
        status = ins.get("status", "unknown")
        if status not in instruction_status_stats:
            instruction_status_stats[status] = {"count": 0, "total_amount": 0}
        instruction_status_stats[status]["count"] += 1
        instruction_status_stats[status]["total_amount"] += ins.get("amount", 0)
    
    return {
        "total_portfolios": len(portfolios),
        "total_assets": total_assets,
        "portfolio_type_distribution": asset_type_stats,
        "today_transactions": {
            "count": len(today_transactions),
            "amount": today_transaction_amount
        },
        "transaction_status": transaction_status_stats,
        "pending_payments": {
            "count": len(pending_payments),
            "amount": pending_payment_amount
        },
        "reconciliation_status": {
            "matched": len(matched_reconciliations),
            "unmatched": len(unmatched_reconciliations)
        },
        "instructions": {
            "pending": {
                "count": len(pending_instructions),
                "amount": pending_instruction_amount
            },
            "by_status": instruction_status_stats
        },
        "last_update": datetime.now(timezone.utc).isoformat()
    }

# 统计汇总端点


@app.get("/api/statistics/summary")
async def get_statistics_summary(
    start_date: Optional[str] = None,
    end_date: Optional[str] = None
):
    """
    统计汇总端点
    根据日期范围返回业务统计数据汇总
    """
    transactions = load_data("transactions")
    valuations = load_data("valuations")
    reconciliations = load_data("reconciliations")
    pension_payments = load_data("pension_payments")
    
    # 过滤日期范围内的数据
    if start_date:
        start_dt = datetime.strptime(start_date, "%Y-%m-%d")
        transactions = [t for t in transactions
                        if datetime.strptime(t.get("transaction_date", "")[:10], "%Y-%m-%d") >= start_dt]
        valuations = [v for v in valuations
                      if datetime.strptime(v.get("valuation_date", "")[:10], "%Y-%m-%d") >= start_dt]
        reconciliations = [r for r in reconciliations
                           if datetime.strptime(r.get("reconcile_date", "")[:10], "%Y-%m-%d") >= start_dt]
        pension_payments = [p for p in pension_payments
                            if datetime.strptime(p.get("payment_date", "")[:10], "%Y-%m-%d") >= start_dt]
    
    if end_date:
        end_dt = datetime.strptime(end_date, "%Y-%m-%d")
        transactions = [t for t in transactions
                        if datetime.strptime(t.get("transaction_date", "")[:10], "%Y-%m-%d") <= end_dt]
        valuations = [v for v in valuations
                      if datetime.strptime(v.get("valuation_date", "")[:10], "%Y-%m-%d") <= end_dt]
        reconciliations = [r for r in reconciliations
                           if datetime.strptime(r.get("reconcile_date", "")[:10], "%Y-%m-%d") <= end_dt]
        pension_payments = [p for p in pension_payments
                            if datetime.strptime(p.get("payment_date", "")[:10], "%Y-%m-%d") <= end_dt]
    
    # 交易统计
    total_transaction_amount = sum(t.get("amount", 0) for t in transactions)
    buy_transactions = [t for t in transactions if t.get("type") == "buy"]
    sell_transactions = [t for t in transactions if t.get("type") == "sell"]
    buy_amount = sum(t.get("amount", 0) for t in buy_transactions)
    sell_amount = sum(t.get("amount", 0) for t in sell_transactions)
    
    # 按资产类型统计交易
    asset_type_transactions = {}
    for t in transactions:
        asset_type = t.get("asset_type", "unknown")
        if asset_type not in asset_type_transactions:
            asset_type_transactions[asset_type] = {"count": 0, "amount": 0}
        asset_type_transactions[asset_type]["count"] += 1
        asset_type_transactions[asset_type]["amount"] += t.get("amount", 0)
    
    # 估值统计
    latest_valuations = {}
    for v in valuations:
        portfolio_id = v.get("portfolio_id")
        val_date = v.get("valuation_date", "")
        if portfolio_id not in latest_valuations or \
                val_date > latest_valuations[portfolio_id].get("valuation_date", ""):
            latest_valuations[portfolio_id] = v
    
    total_nav = sum(v.get("nav", 0) for v in latest_valuations.values())
    average_nav = total_nav / len(latest_valuations) if latest_valuations else 0
    
    # 对账统计
    reconciliation_stats = {
        "total": len(reconciliations),
        "matched": len([r for r in reconciliations if r.get("status") == "matched"]),
        "unmatched": len([r for r in reconciliations if r.get("status") != "matched"])
    }
    
    # 养老金支付统计
    total_payment_amount = sum(p.get("amount", 0) for p in pension_payments)
    payment_by_type = {}
    for p in pension_payments:
        payment_type = p.get("type", "unknown")
        if payment_type not in payment_by_type:
            payment_by_type[payment_type] = {"count": 0, "amount": 0}
        payment_by_type[payment_type]["count"] += 1
        payment_by_type[payment_type]["amount"] += p.get("amount", 0)
    
    payment_by_status = {}
    for p in pension_payments:
        status = p.get("status", "unknown")
        if status not in payment_by_status:
            payment_by_status[status] = {"count": 0, "amount": 0}
        payment_by_status[status]["count"] += 1
        payment_by_status[status]["amount"] += p.get("amount", 0)
    
    return {
        "period": {
            "start_date": start_date,
            "end_date": end_date
        },
        "transactions_summary": {
            "total_count": len(transactions),
            "total_amount": total_transaction_amount,
            "buy_count": len(buy_transactions),
            "buy_amount": buy_amount,
            "sell_count": len(sell_transactions),
            "sell_amount": sell_amount,
            "by_asset_type": asset_type_transactions
        },
        "valuations_summary": {
            "total_records": len(valuations),
            "portfolios_valued": len(latest_valuations),
            "total_nav": total_nav,
            "average_nav": average_nav
        },
        "reconciliations_summary": reconciliation_stats,
        "pension_payments_summary": {
            "total_count": len(pension_payments),
            "total_amount": total_payment_amount,
            "by_type": payment_by_type,
            "by_status": payment_by_status
        },
        "generated_at": datetime.now(timezone.utc).isoformat()
    }

# ==================== 指令管理 API ====================

# 获取指令列表


@dataclass
class InstructionQueryFilter:
    """指令列表筛选条件（对应 GET /api/instructions 的查询参数）"""

    portfolio_id: Optional[str] = None
    instruction_type: Optional[str] = None
    status: Optional[str] = None
    business_type: Optional[str] = None
    direction: Optional[str] = None
    keyword: Optional[str] = None


@app.get("/api/instructions", response_model=List[Instruction])
async def get_instructions(flt: InstructionQueryFilter = Depends()):
    """
    获取指令列表
    支持按投资组合ID、指令类型、状态、业务类型、资金方向筛选，以及关键词模糊搜索
    """
    instructions = load_data("instructions")

    # 按投资组合筛选
    if flt.portfolio_id:
        instructions = [ins for ins in instructions if ins.get("portfolio_id") == flt.portfolio_id]

    # 按指令类型筛选
    if flt.instruction_type:
        instructions = [ins for ins in instructions if ins.get("type") == flt.instruction_type]

    # 按状态筛选
    if flt.status:
        instructions = [ins for ins in instructions if ins.get("status") == flt.status]

    # 按业务类型筛选
    if flt.business_type:
        instructions = [ins for ins in instructions if ins.get("business_type") == flt.business_type]

    # 按资金方向筛选
    if flt.direction:
        instructions = [ins for ins in instructions if ins.get("direction") == flt.direction]

    # 按关键词模糊搜索（匹配指令编号、证券名称、证券代码、账户名称、备注）
    if flt.keyword:
        kw = flt.keyword.lower()

        def _match_keyword(ins: Dict) -> bool:
            for field in ("instruction_no", "security_name", "security_code", "account_name", "remarks"):
                value = ins.get(field)
                if value and kw in str(value).lower():
                    return True
            return False

        instructions = [ins for ins in instructions if _match_keyword(ins)]

    return instructions

# 获取我的指令


@app.get("/api/instructions/my", response_model=List[Instruction])
async def get_my_instructions(
    username: Optional[str] = None,
    status: Optional[str] = None
):
    """
    获取当前用户的指令（我的指令）
    支持按状态筛选
    """
    instructions = load_data("instructions")
    
    # 如果提供了用户名，则筛选该用户的指令
    if username:
        instructions = [ins for ins in instructions if ins.get("submitter") == username]
    
    # 按状态筛选
    if status:
        instructions = [ins for ins in instructions if ins.get("status") == status]
    
    # 按创建时间倒序排列
    instructions.sort(key=lambda x: x.get("created_at", ""), reverse=True)
    
    return instructions

# 获取待认领指令列表（必须在 /{instruction_id} 之前定义，避免路由冲突）


@app.get("/api/instructions/pending", response_model=List[Instruction])
async def get_pending_instructions(
    business_type: Optional[str] = None,
    direction: Optional[str] = None,
    portfolio_id: Optional[str] = None
):
    """
    获取待认领指令列表
    用于自动化处理流程
    """
    instructions = load_data("instructions")
    
    # 只返回待认领状态的指令
    pending = [ins for ins in instructions if ins.get("status") == "pending"]
    
    # 按条件筛选
    if business_type:
        pending = [ins for ins in pending if ins.get("business_type") == business_type]
    if direction:
        pending = [ins for ins in pending if ins.get("direction") == direction]
    if portfolio_id:
        pending = [ins for ins in pending if ins.get("portfolio_id") == portfolio_id]
    
    return pending

# 获取指令详情


@app.get("/api/instructions/{instruction_id}", response_model=Instruction)
async def get_instruction(instruction_id: str):
    """
    获取指令详情
    """
    instructions = load_data("instructions")
    
    for ins in instructions:
        if ins.get("id") == instruction_id:
            return ins
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 创建指令


@app.post("/api/instructions", response_model=Instruction)
async def create_instruction(instruction: InstructionCreate):
    """
    创建指令
    """
    instructions = load_data("instructions")

    now = datetime.now(timezone.utc)
    date_str = now.strftime("%Y%m%d")
    # 生成自增 instruction_no: INS + 日期 + 三位序号
    prefix = f"INS{date_str}"
    existing_nums = []
    for ins in instructions:
        no = ins.get("instruction_no")
        if isinstance(no, str) and no.startswith(prefix) and no[-3:].isdigit():
            existing_nums.append(int(no[-3:]))
    next_num = (max(existing_nums) + 1) if existing_nums else 1
    instruction_no = f"{prefix}{next_num:03d}"

    # 生成自增 id
    existing_ids = []
    for ins in instructions:
        ins_id = ins.get("id")
        if isinstance(ins_id, str) and ins_id.startswith("INS_") and ins_id[-3:].isdigit():
            existing_ids.append(int(ins_id[-3:]))
    next_id_num = (max(existing_ids) + 1) if existing_ids else 1

    new_instruction = Instruction(
        id=f"INS_{next_id_num:03d}",
        instruction_no=instruction_no,
        status="pending",
        submitter=instruction.submitter or "未知用户",
        created_at=now,
        updated_at=now,
        **instruction.dict(exclude={"submitter"}),
    )
    instructions.append(new_instruction.dict())
    save_data("instructions", instructions)

    return new_instruction

# 更新指令


@app.put("/api/instructions/{instruction_id}", response_model=Instruction)
async def update_instruction(instruction_id: str, instruction: Instruction):
    """
    更新指令信息
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            # 更新指令数据
            instruction_dict = instruction.dict()
            instruction_dict["updated_at"] = datetime.now(timezone.utc).isoformat()
            instructions[i] = instruction_dict
            save_data("instructions", instructions)
            return instruction_dict
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 修改指令状态


class StatusUpdateRequest(BaseModel):
    status: str


@app.patch("/api/instructions/{instruction_id}/status", response_model=Instruction)
async def update_instruction_status(instruction_id: str, request: StatusUpdateRequest):
    """
    修改指令状态（仅更新 status 字段）
    """
    valid_statuses = ["pending", "pending_submit", "pending_review", "approved", "executed", "rejected", "cancelled"]
    if request.status not in valid_statuses:
        raise HTTPException(status_code=400, detail=f"无效状态，可选值：{', '.join(valid_statuses)}")

    instructions = load_data("instructions")

    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            instructions[i]["status"] = request.status
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]

    raise HTTPException(status_code=404, detail="指令不存在")

# 认领指令


class ClaimRequest(BaseModel):
    handler: str


@app.put("/api/instructions/{instruction_id}/claim", response_model=Instruction)
async def claim_instruction(instruction_id: str, request: ClaimRequest):
    """
    认领指令 - 从待认领变为待提交
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") != "pending":
                raise HTTPException(status_code=400, detail="只能认领待认领状态的指令")
            
            instructions[i]["status"] = "pending_submit"
            instructions[i]["submitter"] = request.handler
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 提交指令（从待提交变为待审核）


@app.put("/api/instructions/{instruction_id}/submit", response_model=Instruction)
async def submit_instruction(instruction_id: str):
    """
    提交指令 - 从待提交变为待审核
    认领后补充完信息，提交进入审核环节
    提交前校验：附件和手续费不能为空
    """
    instructions = load_data("instructions")

    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") != "pending_submit":
                raise HTTPException(status_code=400, detail="只能提交待提交状态的指令")

            # 校验必填项
            missing = []
            if not ins.get("attachment"):
                missing.append("附件")
            if ins.get("commission_fee") is None or ins.get("commission_fee") == 0:
                missing.append("手续费")
            if missing:
                raise HTTPException(
                    status_code=400,
                    detail=f"提交失败，以下信息不能为空：{ '、'.join(missing) }"
                )

            instructions[i]["status"] = "pending_review"
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]

    raise HTTPException(status_code=404, detail="指令不存在")

# 审核指令


class ApproveRequest(BaseModel):
    reviewer: str


@app.put("/api/instructions/{instruction_id}/approve", response_model=Instruction)
async def approve_instruction(instruction_id: str, request: ApproveRequest):
    """
    审核指令 - 通过审核
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") != "pending_review":
                raise HTTPException(status_code=400, detail="只能审核待审核状态的指令")
            
            instructions[i]["status"] = "approved"
            instructions[i]["reviewer"] = request.reviewer
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 拒绝指令


class RejectRequest(BaseModel):
    reviewer: str
    reason: Optional[str] = None


@app.put("/api/instructions/{instruction_id}/reject", response_model=Instruction)
async def reject_instruction(instruction_id: str, request: RejectRequest):
    """
    拒绝指令
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") not in ["pending", "pending_submit", "pending_review"]:
                raise HTTPException(status_code=400, detail="只能拒绝待认领、待提交或待审核状态的指令")
            
            instructions[i]["status"] = "rejected"
            instructions[i]["reviewer"] = request.reviewer
            if request.reason:
                instructions[i]["remarks"] = request.reason
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 执行指令


@app.put("/api/instructions/{instruction_id}/execute", response_model=Instruction)
async def execute_instruction(instruction_id: str):
    """
    执行指令
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") != "approved":
                raise HTTPException(status_code=400, detail="只能执行已审核状态的指令")
            
            instructions[i]["status"] = "executed"
            instructions[i]["execute_time"] = datetime.now(timezone.utc).isoformat()
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 撤销指令


@app.put("/api/instructions/{instruction_id}/cancel", response_model=Instruction)
async def cancel_instruction(instruction_id: str):
    """
    撤销指令
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") not in ["pending", "pending_submit", "pending_review", "approved"]:
                raise HTTPException(status_code=400, detail="只能撤销待认领、待提交、待审核或已审核状态的指令")
            
            instructions[i]["status"] = "cancelled"
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 上传指令附件


@app.post("/api/instructions/{instruction_id}/attachment", response_model=Instruction)
async def upload_instruction_attachment(instruction_id: str, file: UploadFile = File(...)):
    """
    上传指令附件
    """
    instructions = load_data("instructions")

    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            # 校验文件类型（允许常见文档和图片格式）
            allowed_suffixes = {".pdf", ".png", ".jpg", ".jpeg", ".xlsx", ".xls", ".doc", ".docx", ".zip"}
            suffix = os.path.splitext(file.filename or "")[1].lower()
            if suffix not in allowed_suffixes:
                raise HTTPException(status_code=400, detail=f"不支持的文件类型: {suffix}")

            # 生成唯一文件名，保留原始扩展名
            saved_name = f"{uuid.uuid4().hex}{suffix}"
            saved_path = os.path.join(UPLOADS_DIR, saved_name)

            # 写入文件
            content = await file.read()
            with open(saved_path, "wb") as f:
                f.write(content)

            # 记录附件信息（路径 + 原始文件名）
            instructions[i]["attachment"] = json.dumps({
                "filename": file.filename,
                "url": f"/uploads/{saved_name}",
            }, ensure_ascii=False)
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            return instructions[i]

    raise HTTPException(status_code=404, detail="指令不存在")

# 下载指令附件


@app.get("/api/instructions/{instruction_id}/attachment")
async def download_instruction_attachment(instruction_id: str):
    """
    下载指令附件
    """
    instructions = load_data("instructions")

    for ins in instructions:
        if ins.get("id") == instruction_id:
            attachment = ins.get("attachment")
            if not attachment:
                raise HTTPException(status_code=404, detail="该指令没有附件")

            try:
                att = json.loads(attachment) if isinstance(attachment, str) else attachment
            except (json.JSONDecodeError, TypeError) as e:
                raise HTTPException(status_code=500, detail="附件信息格式错误") from e

            url = att.get("url", "")
            filename = att.get("filename", "attachment")
            file_path = os.path.join(UPLOADS_DIR, url.replace("/uploads/", ""))

            if not os.path.exists(file_path):
                raise HTTPException(status_code=404, detail="附件文件不存在")

            return FileResponse(file_path, filename=filename)

    raise HTTPException(status_code=404, detail="指令不存在")

# 获取指令统计


@app.get("/api/instructions/stats/summary")
async def get_instruction_stats():
    """
    获取指令统计数据
    """
    instructions = load_data("instructions")
    
    # 按状态统计
    status_stats = {}
    for ins in instructions:
        status = ins.get("status", "unknown")
        if status not in status_stats:
            status_stats[status] = {"count": 0, "total_amount": 0}
        status_stats[status]["count"] += 1
        status_stats[status]["total_amount"] += ins.get("amount", 0)
    
    # 按类型统计
    type_stats = {}
    for ins in instructions:
        ins_type = ins.get("type", "unknown")
        if ins_type not in type_stats:
            type_stats[ins_type] = {"count": 0, "total_amount": 0}
        type_stats[ins_type]["count"] += 1
        type_stats[ins_type]["total_amount"] += ins.get("amount", 0)
    
    # 按提交人统计
    submitter_stats = {}
    for ins in instructions:
        submitter = ins.get("submitter", "unknown")
        if submitter not in submitter_stats:
            submitter_stats[submitter] = {"count": 0, "total_amount": 0}
        submitter_stats[submitter]["count"] += 1
        submitter_stats[submitter]["total_amount"] += ins.get("amount", 0)
    
    # 计算总金额
    total_amount = sum(ins.get("amount", 0) for ins in instructions)
    
    return {
        "total_count": len(instructions),
        "total_amount": total_amount,
        "by_status": status_stats,
        "by_type": type_stats,
        "by_submitter": submitter_stats,
        "generated_at": datetime.now(timezone.utc).isoformat()
    }

# ==================== 自动化处理API ====================


class InstructionFillData(BaseModel):
    """指令填写数据模型"""
    commission_fee: Optional[float] = None  # 手续费
    confirm_shares: Optional[float] = None  # 确认份额
    confirm_amount: Optional[float] = None  # 确认金额
    security_account: Optional[str] = None  # 基金账号
    security_date: Optional[str] = None  # 证券结算日
    remarks: Optional[str] = None  # 备注
    created_at: Optional[str] = None  # 提交时间


class AttachmentUpload(BaseModel):
    """附件上传模型"""
    file_name: str
    file_content: str  # Base64编码的文件内容
    file_type: str = "pdf"

# 填写指令数据（自动化录入）


@app.put("/api/instructions/{instruction_id}/fill", response_model=Instruction)
async def fill_instruction_data(
    instruction_id: str,
    data: InstructionFillData,
    token: Optional[str] = Header(None)
):
    """
    填写指令业务数据
    用于自动化录入确认单中的份额、金额、手续费等信息
    """
    # 验证状态 - 待认领、待提交或待审核状态才能填写
    instructions = load_data("instructions")

    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            if ins.get("status") not in ["pending", "pending_submit", "pending_review"]:
                raise HTTPException(
                    status_code=400,
                    detail="只能填写待认领、待提交或待审核状态的指令"
                )
            
            # 更新数据
            if data.commission_fee is not None:
                instructions[i]["commission_fee"] = data.commission_fee
            if data.confirm_shares is not None:
                instructions[i]["confirm_shares"] = data.confirm_shares
            if data.confirm_amount is not None:
                instructions[i]["confirm_amount"] = data.confirm_amount
            if data.security_account:
                instructions[i]["security_account"] = data.security_account
            if data.security_date:
                instructions[i]["security_date"] = data.security_date
            if data.remarks:
                instructions[i]["remarks"] = data.remarks
            if data.created_at:
                instructions[i]["created_at"] = data.created_at
            
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_data("instructions", instructions)
            
            return instructions[i]
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 上传附件


@app.post("/api/instructions/{instruction_id}/upload")
async def save_attachment_record(
    instruction_id: str,
    file_name: str = "",
    token: Optional[str] = Header(None)
):
    """
    保存指令附件路径记录
    将附件路径保存到指令记录中（不接收文件内容）
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            # 保存附件信息
            attachment_dir = os.path.join(DATA_DIR, "attachments", instruction_id)
            os.makedirs(attachment_dir, exist_ok=True)
            
            attachment_path = os.path.join(attachment_dir, file_name)
            instructions[i]["attachment"] = attachment_path
            instructions[i]["attachment_name"] = file_name
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
            
            save_data("instructions", instructions)
            
            return {
                "message": "附件上传成功",
                "attachment_path": attachment_path
            }
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 一键完成指令处理（自动化流程）


@app.post("/api/instructions/{instruction_id}/auto-complete")
async def auto_complete_instruction(
    instruction_id: str,
    fill_data: InstructionFillData,
    token: Optional[str] = Header(None)
):
    """
    自动完成指令处理
    包括：填写数据 + 上传附件 + 提交审核
    """
    instructions = load_data("instructions")
    
    for i, ins in enumerate(instructions):
        if ins.get("id") == instruction_id:
            # 检查状态
            if ins.get("status") not in ["pending", "pending_submit", "pending_review"]:
                raise HTTPException(
                    status_code=400,
                    detail=f"指令状态为{ins.get('status')}，无法自动完成"
                )
            
            # 1. 如果是待认领状态，先认领为待提交
            if ins.get("status") == "pending":
                instructions[i]["status"] = "pending_submit"
                instructions[i]["submitter"] = "自动化处理"
            
            # 2. 填写数据
            if fill_data.commission_fee is not None:
                instructions[i]["commission_fee"] = fill_data.commission_fee
            if fill_data.confirm_shares is not None:
                instructions[i]["confirm_shares"] = fill_data.confirm_shares
            if fill_data.confirm_amount is not None:
                instructions[i]["confirm_amount"] = fill_data.confirm_amount
            if fill_data.security_account:
                instructions[i]["security_account"] = fill_data.security_account
            if fill_data.security_date:
                instructions[i]["security_date"] = fill_data.security_date
            
            # 3. 提交至待审核状态（不自动审批，需人工/独立接口审核）
            instructions[i]["status"] = "pending_review"
            instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()

            save_data("instructions", instructions)

            return {
                "message": "自动填写并提交成功，等待审核",
                "instruction_id": instruction_id,
                "status": "pending_review"
            }
    
    raise HTTPException(status_code=404, detail="指令不存在")

# 批量处理指令


@app.post("/api/instructions/batch-process")
async def batch_process_instructions(
    instruction_ids: List[str],
    fill_data: InstructionFillData,
    current_user: User = Depends(require_admin),
):
    """
    批量自动处理多条指令
    """
    results = {
        "total": len(instruction_ids),
        "success": 0,
        "failed": 0,
        "details": []
    }
    
    for instr_id in instruction_ids:
        try:
            instructions = load_data("instructions")
            found = False
            
            for i, ins in enumerate(instructions):
                if ins.get("id") == instr_id:
                    found = True
                    
                    # 检查状态
                    if ins.get("status") not in ["pending", "pending_submit", "pending_review"]:
                        results["details"].append({
                            "instruction_id": instr_id,
                            "status": "skipped",
                            "message": f"指令状态为{ins.get('status')}，跳过处理"
                        })
                        continue
                    
                    # 认领
                    if ins.get("status") == "pending":
                        instructions[i]["status"] = "pending_submit"
                        instructions[i]["submitter"] = "批量自动化处理"
                    
                    # 填写数据
                    if fill_data.commission_fee is not None:
                        instructions[i]["commission_fee"] = fill_data.commission_fee
                    if fill_data.confirm_shares is not None:
                        instructions[i]["confirm_shares"] = fill_data.confirm_shares
                    if fill_data.confirm_amount is not None:
                        instructions[i]["confirm_amount"] = fill_data.confirm_amount
                    if fill_data.security_account:
                        instructions[i]["security_account"] = fill_data.security_account
                    if fill_data.security_date:
                        instructions[i]["security_date"] = fill_data.security_date
                    
                    # 提交至待审核状态（不自动审批）
                    instructions[i]["status"] = "pending_review"
                    instructions[i]["updated_at"] = datetime.now(timezone.utc).isoformat()
                    
                    save_data("instructions", instructions)
                    
                    results["success"] += 1
                    results["details"].append({
                        "instruction_id": instr_id,
                        "status": "success"
                    })
                    break
            
            if not found:
                results["failed"] += 1
                results["details"].append({
                    "instruction_id": instr_id,
                    "status": "failed",
                    "message": "指令不存在"
                })
                
        except Exception as e:
            results["failed"] += 1
            results["details"].append({
                "instruction_id": instr_id,
                "status": "error",
                "message": str(e)
            })
    
    return results

# 获取指令可执行的操作列表


@app.get("/api/instructions/{instruction_id}/actions")
async def get_instruction_actions(instruction_id: str):
    """
    获取指令当前状态可执行的操作列表
    """
    instructions = load_data("instructions")
    
    for ins in instructions:
        if ins.get("id") == instruction_id:
            status = ins.get("status")
            actions = []
            
            if status == "pending":
                actions = ["claim"]  # 可认领
            elif status == "pending_submit":
                actions = ["fill", "upload", "submit", "reject", "cancel"]  # 可填写、上传、提交、拒绝、撤销
            elif status == "pending_review":
                actions = ["approve", "reject", "cancel", "fill", "upload"]  # 可审核、拒绝、撤销、填写、上传
            elif status == "approved":
                actions = ["execute", "cancel"]  # 可执行、撤销
            
            return {
                "instruction_id": instruction_id,
                "current_status": status,
                "available_actions": actions
            }
    
    raise HTTPException(status_code=404, detail="指令不存在")

# PDF解析结果模型


class PDFParseResult(BaseModel):
    doc_type: str
    data: Dict[str, Any]
    confidence: float = 1.0

# 解析PDF确认单


@app.post("/api/pdf/parse", response_model=PDFParseResult)
async def parse_pdf_confirmation(file_content: str):
    """
    解析PDF确认单
    提取关键信息：确认份额、确认金额、手续费、确认日期等
    """
    import base64
    import tempfile
    import pdfplumber
    import re
    
    try:
        # 解码文件
        pdf_bytes = base64.b64decode(file_content)
        
        # 创建临时文件
        with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tmp:
            tmp.write(pdf_bytes)
            tmp_path = tmp.name
        
        try:
            with pdfplumber.open(tmp_path) as pdf:
                text = ""
                for page in pdf.pages:
                    text += page.extract_text() or ""
                
                result = {"doc_type": "未知", "data": {}, "confidence": 1.0}
                
                # 识别文档类型
                if "赎回确认" in text:
                    result["doc_type"] = "赎回确认书"
                elif "申购确认" in text or "认购确认" in text:
                    result["doc_type"] = "申购确认书"
                elif "交易确认" in text:
                    result["doc_type"] = "交易确认单"
                
                # 提取数据
                # 确认份额
                patterns = [
                    r"确认份额[：:]\s*([\d,]+\.?\d*)",
                    r"赎回份额[：:]\s*([\d,]+\.?\d*)",
                    r"申购份额[：:]\s*([\d,]+\.?\d*)",
                ]
                for pattern in patterns:
                    match = re.search(pattern, text)
                    if match:
                        result["data"]["confirm_shares"] = match.group(1).replace(",", "")
                        break
                
                # 确认金额
                patterns = [
                    r"确认金额[：:]\s*([\d,]+\.?\d*)",
                    r"赎回金额[：:]\s*([\d,]+\.?\d*)",
                    r"申购金额[：:]\s*([\d,]+\.?\d*)",
                ]
                for pattern in patterns:
                    match = re.search(pattern, text)
                    if match:
                        result["data"]["confirm_amount"] = match.group(1).replace(",", "")
                        break
                
                # 手续费
                patterns = [
                    r"手续费[：:]\s*([\d,]+\.?\d*)",
                    r"赎回费[：:]\s*([\d,]+\.?\d*)",
                    r"申购费[：:]\s*([\d,]+\.?\d*)",
                ]
                for pattern in patterns:
                    match = re.search(pattern, text)
                    if match:
                        result["data"]["commission_fee"] = match.group(1).replace(",", "")
                        break
                
                # 确认日期
                patterns = [
                    r"确认日期[：:]\s*(\d{4}[-年]\d{1,2}[-月]\d{1,2})",
                    r"赎回确认日[：:]\s*(\d{4}[-年]\d{1,2}[-月]\d{1,2})",
                ]
                for pattern in patterns:
                    match = re.search(pattern, text)
                    if match:
                        result["data"]["confirm_date"] = match.group(1)
                        break
                
                return PDFParseResult(**result)
                
        finally:
            os.unlink(tmp_path)
            
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"PDF解析失败: {str(e)}") from e

# ==================== 三方对账（头寸核对）API ====================


@app.get("/api/v1/recon/positions")
async def get_positions(
    current_user: User = Depends(require_auth),
    flt: PositionQueryFilter = Depends(),
) -> List[PositionRow]:
    """
    获取头寸核对列表
    支持按对账日期、账号、组合名称、对账结果、境内境外、合并年金等条件筛选
    """
    username = current_user.username

    positions = _filter_positions(username=username, flt=flt)

    return [PositionRow(**p) for p in positions]


@app.get("/api/v1/recon/positions/by-account")
async def get_position_by_account(
    account_no: str = Query(...),
    recon_date: Optional[str] = Query(None),
) -> Dict[str, Any]:
    """
    按账号获取头寸信息
    用于三方对账时根据券商账号获取核算账头寸
    """
    target_date = recon_date or _default_recon_date()
    
    all_positions = _load_positions()
    for pos in all_positions:
        account_display = pos.get("account_display") or pos.get("account_no", "")
        if account_no in account_display:
            pos_date = (pos.get("recon_date") or "").replace("-", "")
            if pos_date == target_date.replace("-", ""):
                return {
                    "account_no": pos.get("account_no"),
                    "account_display": pos.get("account_display"),
                    "portfolio_name": pos.get("portfolio_name"),
                    "recon_date": pos.get("recon_date"),
                    "accounting_position": pos.get("accounting_position"),
                    "settlement_position": pos.get("settlement_position"),
                    "currency": pos.get("currency", "RMB"),
                    "recon_result": pos.get("recon_result"),
                    "diff": pos.get("diff"),
                    "biz_type": pos.get("biz_type"),
                    "asset_type": pos.get("asset_type"),
                }
    
    raise HTTPException(status_code=404, detail=f"未找到账号 {account_no} 在 {target_date} 的头寸数据")


@app.get("/api/v1/recon/module-info")
async def get_module_info() -> Dict[str, Any]:
    """
    获取头寸核对模块信息
    """
    return {
        "module": "对账管理 > 头寸核对",
        "role": "会计经办员",
        "default_recon_date": _default_recon_date(),
        "account_separator": ACCOUNT_SEP,
        "field": "核算账头寸",
        "field_key": "accounting_position",
    }


@app.get("/api/v1/recon/users")
async def get_recon_users() -> List[Dict[str, Any]]:
    """
    获取对账用户列表
    """
    users = _load_recon_users()
    return [
        {
            "username": u.get("username", ""),
            "password": "",
            "portfolio_count": len(u.get("portfolios", [])),
            "portfolios": u.get("portfolios", []),
        }
        for u in users.values()
    ]


@app.get("/api/v1/recon/filter-options")
async def get_recon_filter_options(
    current_user: User = Depends(require_auth),
) -> Dict[str, List[str]]:
    """
    获取头寸核对的筛选选项
    """
    return _get_filter_options(current_user.username)


@app.get("/api/v1/recon/positions/export")
async def export_positions(
    current_user: User = Depends(require_auth),
    flt: PositionQueryFilter = Depends(),
):
    """
    导出头寸核对数据（JSON格式）
    """
    username = current_user.username

    positions = _filter_positions(username=username, flt=flt)

    return positions


@app.get("/api/recon/health")
async def recon_health():
    """
    头寸核对健康检查
    """
    positions = _load_positions()
    users = _load_recon_users()
    return {
        "status": "ok",
        "service": "aas-position-recon",
        "positions": len(positions),
        "users": len(users),
    }

if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="0.0.0.0", port=8000)