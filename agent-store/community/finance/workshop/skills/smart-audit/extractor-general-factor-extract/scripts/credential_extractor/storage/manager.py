"""PromptStorageManager — 工厂+自动回退到文件系统"""

from typing import Any

from loguru import logger

from .base import PromptStorage


class PromptStorageManager:
    """
    Prompt 存储管理器

    - 根据 mode 自动选择后端（sqlite / mysql / auto）
    - load() 优先从 DB 读取激活版本，miss 时回退到文件系统
    """

    def __init__(
        self,
        mode: str = "auto",
        sqlite_path: str | None = None,
        mysql_connection_info: str | None = None,
        config_loader: Any | None = None,
    ):
        """
        Args:
            mode: "sqlite" | "mysql" | "auto"
            sqlite_path: SQLite 数据库路径
            mysql_connection_info: MySQL 连接字符串
            config_loader: 文件系统的 ConfigLoader 实例（用于回退）
        """
        self.mode = mode
        self.config_loader = config_loader
        self._storage: PromptStorage | None = None

        if mode == "auto":
            if mysql_connection_info:
                self._init_mysql(mysql_connection_info)
            else:
                self._init_sqlite(sqlite_path)
        elif mode == "mysql":
            self._init_mysql(mysql_connection_info)
        else:
            self._init_sqlite(sqlite_path)

    def _init_sqlite(self, sqlite_path: str | None) -> None:
        from .sqlite_storage import SQLiteStorage

        path = sqlite_path or "/path/to/project/prompts.db"
        self._storage = SQLiteStorage(path)
        logger.info(f"使用 SQLite 存储: {path}")

    def _init_mysql(self, connection_info: str | None) -> None:
        try:
            from .mysql_storage import MySQLStorage

            if not connection_info:
                raise ValueError("mysql_connection_info 不能为空")
            self._storage = MySQLStorage(connection_info)
            logger.info("使用 MySQL 存储")
        except ImportError as e:
            logger.warning(f"MySQL 存储不可用，回退到 SQLite: {e}")
            self._init_sqlite(None)

    @property
    def storage(self) -> PromptStorage:
        if self._storage is None:
            raise RuntimeError("Storage not initialized")
        return self._storage

    # ---- DB write operations ----

    def save(
        self,
        credential_type: str,
        content: str,
        version: str = "1.0.0",
        source: str = "api",
        activate: bool = False,
    ) -> dict[str, Any]:
        return self.storage.save(credential_type, content, version, source, activate)

    def activate(self, credential_type: str, version: str) -> dict[str, Any]:
        return self.storage.activate(credential_type, version)

    def delete_version(self, credential_type: str, version: str) -> bool:
        return self.storage.delete_version(credential_type, version)

    # ---- DB read with filesystem fallback ----

    def load(self, credential_type: str, version: str | None = None) -> dict[str, Any] | None:
        """优先从 DB 加载（激活版本 > 最新版本），miss 时回退到文件"""
        if version:
            result = self.storage.load(credential_type, version)
        else:
            result = self.storage.get_active(credential_type) or self.storage.get_latest(credential_type)

        if result:
            logger.debug("从数据库加载 Prompt: %s v%s", credential_type, result.get("version"))
            return result

        # DB miss，回退到文件系统
        if self.config_loader:
            try:
                config = self.config_loader.load_prompt_config(credential_type)
                if config:
                    logger.debug("从文件系统回退加载 Prompt: %s", credential_type)
                    return {
                        "credential_type": credential_type,
                        "version": getattr(config, "version", "1.0.0"),
                        "prompt_content": config.prompt,
                        "source": "file",
                    }
            except Exception as e:
                logger.warning(f"文件系统回退失败: {e}")

        return None

    def list_versions(self, credential_type: str) -> list[dict[str, Any]]:
        """列出 DB 中的版本 + 文件系统中的版本（合并去重）"""
        db_versions = self.storage.list_versions(credential_type)
        if self.config_loader:
            config = self.config_loader.load_prompt_config(credential_type)
            if config:
                existing_versions = {v["version"] for v in db_versions}
                file_version = getattr(config, "version", "1.0.0")
                if file_version not in existing_versions:
                    db_versions.append(
                        {
                            "credential_type": credential_type,
                            "version": file_version,
                            "source": "file",
                            "content_length": len(config.prompt),
                        }
                    )
        return db_versions

    def list_all(self) -> list[dict[str, Any]]:
        """列出所有 Prompt 记录（DB + 文件系统合并）"""
        db_records = self.storage.list_all()
        # 合并文件系统中的记录
        if self.config_loader:
            db_keys = {(r["credential_type"], r.get("version", "1.0.0")) for r in db_records}
            for t in self.config_loader.list_available_types():
                try:
                    config = self.config_loader.load_prompt_config(t)
                    if config:
                        file_version = getattr(config, "version", "1.0.0")
                        if (t, file_version) not in db_keys:
                            db_records.append(
                                {
                                    "credential_type": t,
                                    "version": file_version,
                                    "prompt_content": config.prompt,
                                    "source": "file",
                                }
                            )
                except Exception as exc:  # noqa: TRY302
                    logger.debug("跳过文件系统 Prompt 合并: %s", exc)
        return db_records
