"""Prompt 存储抽象基类"""

from abc import ABC, abstractmethod
from typing import Any


class PromptStorage(ABC):
    """Prompt 存储抽象基类"""

    @abstractmethod
    def init_db(self) -> None:
        """初始化数据库（建表）"""
        ...

    @abstractmethod
    def save(
        self,
        credential_type: str,
        content: str,
        version: str = "1.0.0",
        source: str = "api",
    ) -> dict[str, Any]:
        """
        保存 Prompt 配置

        Returns:
            {"success": bool, "message": str}
        """
        ...

    @abstractmethod
    def load(self, credential_type: str, version: str | None = None) -> dict[str, Any] | None:
        """
        加载 Prompt 配置

        Args:
            credential_type: 凭证类型
            version: 版本号，None 表示最新版本

        Returns:
            {credential_type, version, prompt_content, source, created_at, updated_at} 或 None
        """
        ...

    @abstractmethod
    def get_latest(self, credential_type: str) -> dict[str, Any] | None:
        """
        获取指定凭证类型的最新版本 Prompt

        Returns:
            最新版本记录或 None
        """
        ...

    @abstractmethod
    def list_versions(self, credential_type: str) -> list[dict[str, Any]]:
        """
        列出指定凭证类型的所有版本

        Returns:
            版本记录列表（按版本倒序）
        """
        ...

    @abstractmethod
    def list_all(self) -> list[dict[str, Any]]:
        """
        列出所有 Prompt 记录

        Returns:
            所有记录列表
        """
        ...

    @abstractmethod
    def get_active(self, credential_type: str) -> dict[str, Any] | None:
        """
        获取指定凭证类型的激活版本 Prompt

        Returns:
            激活版本记录或 None
        """
        ...

    @abstractmethod
    def activate(self, credential_type: str, version: str) -> dict[str, Any]:
        """
        激活指定版本，同时取消同类型其他版本的激活状态

        Returns:
            {"success": bool, "message": str}
        """
        ...

    @abstractmethod
    def delete_version(self, credential_type: str, version: str) -> bool:
        """
        删除指定版本

        Returns:
            是否成功删除
        """
        ...
