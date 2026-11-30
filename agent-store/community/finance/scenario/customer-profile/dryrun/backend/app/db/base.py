"""SQLAlchemy 声明式基类与会话工厂。"""

from __future__ import annotations

from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

from sqlalchemy import create_engine, event
from sqlalchemy.orm import DeclarativeBase, Session, sessionmaker

from app.config import get_settings


class Base(DeclarativeBase):
    pass


_engine = None
_SessionLocal: sessionmaker[Session] | None = None


def get_engine():
    global _engine
    if _engine is None:
        settings = get_settings()
        url = settings.db_url
        if url.startswith("sqlite"):
            db_path = settings.db_path
            if db_path is not None:
                Path(db_path).parent.mkdir(parents=True, exist_ok=True)
            _engine = create_engine(
                url,
                connect_args={"check_same_thread": False},
                future=True,
            )

            @event.listens_for(_engine, "connect")
            def _set_pragma(dbapi_conn, _record):  # pragma: no cover - 连接参数
                cur = dbapi_conn.cursor()
                cur.execute("PRAGMA journal_mode=WAL")
                cur.execute("PRAGMA foreign_keys=ON")
                cur.close()

        else:
            _engine = create_engine(url, pool_pre_ping=True, future=True)
    return _engine


def get_session_factory() -> sessionmaker[Session]:
    """返回进程内单例会话工厂（首次调用时惰性创建）。"""
    global _SessionLocal
    if _SessionLocal is None:
        factory: sessionmaker[Session] = sessionmaker(
            bind=get_engine(),
            future=True,
            expire_on_commit=False,
        )
        _SessionLocal = factory
    return _SessionLocal


def reset_engine() -> None:
    """测试用：释放并重置引擎/会话。"""
    global _engine, _SessionLocal
    if _engine is not None:
        _engine.dispose()
    _engine = None
    _SessionLocal = None


@contextmanager
def session_scope() -> Iterator[Session]:
    factory = get_session_factory()
    session = factory()
    try:
        yield session
        session.commit()
    except Exception:
        session.rollback()
        raise
    finally:
        session.close()


def init_db() -> None:
    """按 metadata 建表（重建基线）。正式迁移使用 Alembic。"""
    from app.db import models  # noqa: F401  确保模型注册

    Base.metadata.create_all(get_engine())
