"""共享依赖：FastAPI Depends 注入 DB session。"""
from sqlalchemy.orm import Session
from app.db.session import SessionLocal


def get_db():
    db = SessionLocal()
    try:
        yield db
    finally:
        db.close()