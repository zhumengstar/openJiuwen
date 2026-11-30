"""MySQL Prompt 存储实现（可选依赖：sqlalchemy + pymysql）"""

from typing import Any

from loguru import logger

from .base import PromptStorage

try:
    from sqlalchemy import create_engine, text
    from sqlalchemy.exc import OperationalError
except ImportError:
    create_engine = None  # type: ignore
    text = None  # type: ignore
    OperationalError = Exception  # type: ignore


class MySQLStorage(PromptStorage):
    """基于 MySQL 的 Prompt 存储实现"""

    CREATE_TABLE_SQL = """
    CREATE TABLE IF NOT EXISTS prompt_config (
        id              BIGINT AUTO_INCREMENT PRIMARY KEY,
        credential_type VARCHAR(128) NOT NULL,
        version         VARCHAR(32)  NOT NULL DEFAULT '1.0.0',
        prompt_content  TEXT         NOT NULL,
        source          VARCHAR(32)  NOT NULL DEFAULT 'api',
        is_active       TINYINT      NOT NULL DEFAULT 0,
        created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
        updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
        UNIQUE KEY uk_credential_type_version (credential_type, version)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
    """

    def __init__(self, connection_info: str):
        if create_engine is None:
            raise ImportError("MySQL 存储需要安装可选依赖: pip install sqlalchemy pymysql")
        # 确保使用 pymysql 驱动
        if connection_info.startswith("mysql://"):
            connection_info = connection_info.replace("mysql://", "mysql+pymysql://", 1)
        elif connection_info.startswith("mysql+"):
            pass  # 已显式指定驱动，不做修改
        else:
            connection_info = "mysql+pymysql://" + connection_info
        self.engine = create_engine(connection_info, pool_size=5, pool_recycle=3600)
        self.init_db()
        self._ensure_is_active_column()
        logger.info("MySQL Prompt 存储已初始化")

    def _ensure_is_active_column(self) -> None:
        """为已存在的数据库添加 is_active 列（迁移）"""
        try:
            with self.engine.connect() as conn:
                result = conn.execute(text("SHOW COLUMNS FROM prompt_config LIKE 'is_active'"))
                if not result.fetchone():
                    conn.execute(
                        text("ALTER TABLE prompt_config ADD COLUMN is_active TINYINT NOT NULL DEFAULT 0 AFTER source")
                    )
                    conn.commit()
                    logger.info("已为数据库添加 is_active 列")
        except Exception as e:
            logger.warning(f"检查 is_active 列失败: {e}")

    def init_db(self) -> None:
        with self.engine.begin() as conn:
            conn.execute(text(self.CREATE_TABLE_SQL))

    def save(
        self,
        credential_type: str,
        content: str,
        version: str = "1.0.0",
        source: str = "api",
        activate: bool = False,
    ) -> dict[str, Any]:
        try:
            with self.engine.begin() as conn:
                # 检查是否已存在
                existing = conn.execute(
                    text("SELECT 1 FROM prompt_config WHERE credential_type=:ct AND version=:v"),
                    {"ct": credential_type, "v": version},
                ).fetchone()

                if existing:
                    conn.execute(
                        text(
                            "UPDATE prompt_config SET prompt_content=:content, source=:source, "
                            "updated_at=NOW() WHERE credential_type=:ct AND version=:v"
                        ),
                        {"content": content, "source": source, "ct": credential_type, "v": version},
                    )
                    msg = f"已更新 Prompt: {credential_type} v{version}"
                else:
                    conn.execute(
                        text(
                            "INSERT INTO prompt_config (credential_type, version, prompt_content, source, is_active) "
                            "VALUES (:ct, :v, :content, :source, :active)"
                        ),
                        {
                            "ct": credential_type,
                            "v": version,
                            "content": content,
                            "source": source,
                            "active": 1 if activate else 0,
                        },
                    )
                    msg = f"已创建 Prompt: {credential_type} v{version}"

                # 如果需要激活
                if activate:
                    conn.execute(
                        text("UPDATE prompt_config SET is_active=0 WHERE credential_type=:ct AND version!=:v"),
                        {"ct": credential_type, "v": version},
                    )
                    conn.execute(
                        text(
                            "UPDATE prompt_config SET is_active=1, updated_at=NOW() "
                            "WHERE credential_type=:ct AND version=:v"
                        ),
                        {"ct": credential_type, "v": version},
                    )
                    msg += " (已激活)"

                logger.info(msg)
                return {"success": True, "message": msg}
        except Exception as e:
            logger.error(f"保存 Prompt 失败: {e}")
            return {"success": False, "message": str(e)}

    def load(self, credential_type: str, version: str | None = None) -> dict[str, Any] | None:
        if version:
            return self._fetch_one(credential_type, version)
        return self.get_active(credential_type) or self.get_latest(credential_type)

    def get_active(self, credential_type: str) -> dict[str, Any] | None:
        """获取激活的 Prompt"""
        try:
            with self.engine.connect() as conn:
                row = (
                    conn.execute(
                        text("SELECT * FROM prompt_config WHERE credential_type=:ct AND is_active=1"),
                        {"ct": credential_type},
                    )
                    .mappings()
                    .fetchone()
                )
                if row:
                    return dict(row)
                return None
        except Exception as e:
            logger.error(f"获取激活 Prompt 失败: {e}")
            return None

    def get_latest(self, credential_type: str) -> dict[str, Any] | None:
        try:
            with self.engine.connect() as conn:
                row = (
                    conn.execute(
                        text("SELECT * FROM prompt_config WHERE credential_type=:ct ORDER BY created_at DESC LIMIT 1"),
                        {"ct": credential_type},
                    )
                    .mappings()
                    .fetchone()
                )
                if row:
                    return dict(row)
                return None
        except Exception as e:
            logger.error(f"获取最新 Prompt 失败: {e}")
            return None

    def _fetch_one(self, credential_type: str, version: str) -> dict[str, Any] | None:
        try:
            with self.engine.connect() as conn:
                row = (
                    conn.execute(
                        text("SELECT * FROM prompt_config WHERE credential_type=:ct AND version=:v"),
                        {"ct": credential_type, "v": version},
                    )
                    .mappings()
                    .fetchone()
                )
                if row:
                    return dict(row)
                return None
        except Exception as e:
            logger.error(f"获取 Prompt 失败: {e}")
            return None

    def activate(self, credential_type: str, version: str) -> dict[str, Any]:
        """激活指定版本"""
        try:
            with self.engine.begin() as conn:
                # 检查版本是否存在
                existing = conn.execute(
                    text("SELECT 1 FROM prompt_config WHERE credential_type=:ct AND version=:v"),
                    {"ct": credential_type, "v": version},
                ).fetchone()
                if not existing:
                    return {"success": False, "message": f"版本 v{version} 不存在"}

                # 取消同类型其他版本
                conn.execute(
                    text("UPDATE prompt_config SET is_active=0 WHERE credential_type=:ct"),
                    {"ct": credential_type},
                )
                # 激活目标版本
                conn.execute(
                    text(
                        "UPDATE prompt_config SET is_active=1, updated_at=NOW() "
                        "WHERE credential_type=:ct AND version=:v"
                    ),
                    {"ct": credential_type, "v": version},
                )
                msg = f"已激活 Prompt: {credential_type} v{version}"
                logger.info(msg)
                return {"success": True, "message": msg}
        except Exception as e:
            logger.error(f"激活 Prompt 失败: {e}")
            return {"success": False, "message": str(e)}

    def list_versions(self, credential_type: str) -> list[dict[str, Any]]:
        try:
            with self.engine.connect() as conn:
                rows = (
                    conn.execute(
                        text(
                            "SELECT credential_type, version, source, is_active, created_at, updated_at, "
                            "LENGTH(prompt_content) as content_length "
                            "FROM prompt_config WHERE credential_type=:ct ORDER BY created_at DESC"
                        ),
                        {"ct": credential_type},
                    )
                    .mappings()
                    .fetchall()
                )
                return [dict(r) for r in rows]
        except Exception as e:
            logger.error(f"列出版本失败: {e}")
            return []

    def list_all(self) -> list[dict[str, Any]]:
        try:
            with self.engine.connect() as conn:
                rows = (
                    conn.execute(
                        text(
                            "SELECT credential_type, version, source, is_active, created_at, updated_at, "
                            "LENGTH(prompt_content) as content_length "
                            "FROM prompt_config ORDER BY credential_type, created_at DESC"
                        )
                    )
                    .mappings()
                    .fetchall()
                )
                return [dict(r) for r in rows]
        except Exception as e:
            logger.error(f"列出所有 Prompt 失败: {e}")
            return []

    def delete_version(self, credential_type: str, version: str) -> bool:
        try:
            with self.engine.begin() as conn:
                result = conn.execute(
                    text("DELETE FROM prompt_config WHERE credential_type=:ct AND version=:v"),
                    {"ct": credential_type, "v": version},
                )
                if result.rowcount > 0:
                    logger.info(f"已删除 Prompt: {credential_type} v{version}")
                    return True
                return False
        except Exception as e:
            logger.error(f"删除 Prompt 失败: {e}")
            return False
