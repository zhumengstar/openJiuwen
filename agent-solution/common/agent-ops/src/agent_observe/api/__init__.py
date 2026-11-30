"""HTTP API 层：请求上下文中间件、统一错误处理、依赖注入与路由。"""

from .errors import install_error_handlers
from .middleware import RequestContextMiddleware
from .routes import api_router

__all__ = ["RequestContextMiddleware", "api_router", "install_error_handlers"]
