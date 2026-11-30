"""UnitOfWork：单事务内的仓储访问与原子提交。"""

from __future__ import annotations

from types import TracebackType

from sqlalchemy.orm import Session

from app.db import models as m
from app.db.base import get_session_factory


class UnitOfWork:
    def __init__(self, session: Session | None = None) -> None:
        self._external = session is not None
        self.session: Session = session or get_session_factory()()

    def __enter__(self) -> UnitOfWork:
        return self

    def __exit__(
        self,
        exc_type: type[BaseException] | None,
        exc: BaseException | None,
        tb: TracebackType | None,
    ) -> None:
        if exc_type is not None:
            self.session.rollback()
        else:
            self.session.commit()
        if not self._external:
            self.session.close()

    def flush(self) -> None:
        self.session.flush()

    def rollback(self) -> None:
        self.session.rollback()

    def commit(self) -> None:
        self.session.commit()

    # 便捷构造（模型注册引用，便于未来扩展仓储方法）
    @staticmethod
    def model_namespace():
        return m
