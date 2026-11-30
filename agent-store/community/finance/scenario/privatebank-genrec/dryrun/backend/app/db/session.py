from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker, declarative_base
from app.config import settings

engine = create_engine(
    f'mysql+pymysql://{settings.mysql_user}:{settings.mysql_password}'
    f'@{settings.mysql_host}:{settings.mysql_port}/{settings.mysql_database}?charset=utf8mb4',
    pool_size=5, max_overflow=10, pool_pre_ping=True,
)
SessionLocal = sessionmaker(autocommit=False, autoflush=False, bind=engine)
Base = declarative_base()