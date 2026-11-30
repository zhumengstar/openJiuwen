"""Alembic 环境：使用应用 Base.metadata 与配置中的数据库 URL。

重建基线：单一 migration，不伪造历史 25 次迁移。
"""

from __future__ import annotations

from logging.config import fileConfig

from sqlalchemy import create_engine, pool

from alembic import context
from app.config import get_settings
from app.db import models  # noqa: F401  注册模型
from app.db.base import Base

config = context.config

if config.config_file_name is not None:
    fileConfig(config.config_file_name)

# 迁移目标：应用声明式基类元数据（重建基线，不引入历史 revision 链）。
_METADATA = Base.metadata


def _database_url() -> str:
    # 显式注入的 sqlalchemy.url（命令行/Config.set_main_option）优先，
    # 未显式设置时回退应用 Settings（生产 alembic upgrade 不传 URL 的行为不变）。
    injected = (config.get_section(config.config_ini_section) or {}).get("sqlalchemy.url")
    return injected or get_settings().db_url


def _apply(connection=None) -> None:
    """按 offline / online 两种模式配置上下文并执行迁移。"""
    if connection is None:
        context.configure(
            url=_database_url(),
            target_metadata=_METADATA,
            literal_binds=True,
            dialect_opts={"paramstyle": "named"},
            render_as_batch=True,
        )
    else:
        context.configure(
            connection=connection,
            target_metadata=_METADATA,
            render_as_batch=True,
        )
    with context.begin_transaction():
        context.run_migrations()


def run_migrations_online() -> None:
    engine = create_engine(_database_url(), poolclass=pool.NullPool, future=True)
    with engine.connect() as connection:
        _apply(connection)


if context.is_offline_mode():
    _apply()
else:
    run_migrations_online()
