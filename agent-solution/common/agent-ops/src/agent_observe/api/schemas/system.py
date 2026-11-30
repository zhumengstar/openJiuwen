"""系统探针响应模型。"""

from __future__ import annotations

from pydantic import BaseModel


class HealthOut(BaseModel):
    """存活探针：只反映进程与配置状态，不访问存储。"""

    status: str = "ok"
    version: str
    env: str
    dialect: str
    pool_size: int = 0
    idle: int = 0


class ReadyOut(BaseModel):
    """就绪探针：确认存储连接可用。"""

    status: str = "ready"
    dialect: str
