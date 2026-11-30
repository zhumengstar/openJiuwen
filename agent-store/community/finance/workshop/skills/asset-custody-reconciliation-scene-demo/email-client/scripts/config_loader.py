# -*- coding: utf-8 -*-
"""
配置加载模块

加载优先级: 命令行参数 > .env 环境变量 > config.json > 代码默认值
"""
import os
import json
import logging
from pathlib import Path
from typing import Any, Dict, Optional

logger = logging.getLogger(__name__)


class ConfigLoader:
    """配置加载器"""
    
    # 默认配置
    DEFAULT_CONFIG = {
        "imap": {
            "host": "imap.126.com",
            "port": 993,
            "ssl": True,
            "timeout": 30
        },
        "pop3": {
            "host": "pop.126.com",
            "port": 995,
            "ssl": True,
            "timeout": 30
        },
        "coremail": {
            "base_url": "http://localhost:18081",
            "timeout": 30
        },
        "output_dir": "./output",
        "date_format": "%Y-%m-%d",
        "search": {
            "limit": 10000,
            "has_attachment": True
        },
        "attachments": {
            "auto_unzip": True,
            "subdir": "attachments"
        }
    }
    
    def __init__(self, config_dir: Optional[str] = None):
        """
        初始化配置加载器
        
        Args:
            config_dir: 配置目录路径，默认使用 skill 根目录下的 config
        """
        if config_dir:
            self.config_dir = Path(config_dir)
        else:
            # 默认配置目录: email-client/config/
            self.config_dir = Path(__file__).parent.parent / "config"
        
        self._config: Dict[str, Any] = {}
        self._env_vars: Dict[str, str] = {}
        
        # 加载配置
        self._load_env()
        self._load_config_json()
    
    def _load_env(self) -> None:
        """加载 .env 文件中的环境变量"""
        env_file = self.config_dir / ".env"
        
        if not env_file.exists():
            logger.debug(".env 文件不存在: %s", env_file)
            return
        
        try:
            with open(env_file, "r", encoding="utf-8") as f:
                for line in f:
                    line = line.strip()
                    
                    # 跳过空行和注释
                    if not line or line.startswith("#"):
                        continue
                    
                    # 解析 KEY=VALUE
                    if "=" in line:
                        key, value = line.split("=", 1)
                        key = key.strip()
                        value = value.strip()
                        
                        # 去除引号
                        if value and value[0] in ('"', "'") and value[-1] == value[0]:
                            value = value[1:-1]
                        
                        self._env_vars[key] = value
                        # 同时设置到系统环境变量
                        os.environ[key] = value
            
            logger.debug("已加载 %d 个环境变量", len(self._env_vars))
        
        except Exception as e:
            logger.warning(f"加载 .env 文件失败: {e}")
    
    def _load_config_json(self) -> None:
        """加载 config.json 配置文件"""
        config_file = self.config_dir / "config.json"
        
        if not config_file.exists():
            logger.debug("config.json 不存在: %s", config_file)
            self._config = self.DEFAULT_CONFIG.copy()
            return
        
        try:
            with open(config_file, "r", encoding="utf-8") as f:
                self._config = json.load(f)
            
            logger.debug("已加载配置: %s", config_file)
        
        except Exception as e:
            logger.warning(f"加载 config.json 失败: {e}")
            self._config = self.DEFAULT_CONFIG.copy()
    
    def get(self, key: str, default: Any = None) -> Any:
        """
        获取配置值
        
        优先级: 环境变量 > config.json > 默认值
        
        Args:
            key: 配置键名，支持点号分隔的嵌套键（如 "imap.host"）
            default: 默认值
        
        Returns:
            配置值
        """
        # 1. 先检查环境变量（大写形式）
        env_key = key.upper().replace(".", "_")
        if env_key in self._env_vars:
            return self._env_vars[env_key]
        
        if env_key in os.environ:
            return os.environ[env_key]
        
        # 2. 从 config.json 获取（支持嵌套）
        value = self._get_nested(self._config, key)
        if value is not None:
            return value
        
        # 3. 从默认配置获取
        value = self._get_nested(self.DEFAULT_CONFIG, key)
        if value is not None:
            return value
        
        return default
    
    @staticmethod
    def _get_nested(data: Dict[str, Any], key: str) -> Any:
        """获取嵌套字典中的值"""
        keys = key.split(".")
        current = data
        
        for k in keys:
            if isinstance(current, dict) and k in current:
                current = current[k]
            else:
                return None
        
        return current
    
    def get_imap_config(self) -> Dict[str, Any]:
        """获取 IMAP 配置"""
        return {
            "host": self.get("imap.host", "imap.126.com"),
            "port": int(self.get("imap.port", 993)),
            "ssl": self.get("imap.ssl", True),
            "timeout": int(self.get("imap.timeout", 30))
        }
    
    def get_pop3_config(self) -> Dict[str, Any]:
        """获取 POP3 配置"""
        return {
            "host": self.get("pop3.host", "pop.126.com"),
            "port": int(self.get("pop3.port", 995)),
            "ssl": self.get("pop3.ssl", True),
            "timeout": int(self.get("pop3.timeout", 30))
        }
    
    def get_coremail_config(self) -> Dict[str, Any]:
        """获取 Coremail 配置"""
        return {
            "base_url": self.get("COREMAIL_BASE_URL") or self.get("coremail.base_url", "http://localhost:18081"),
            "timeout": int(self.get("coremail.timeout", 30))
        }
    
    def get_credentials(self, provider: str) -> Dict[str, str]:
        """
        获取邮箱账号密码
        
        Args:
            provider: 提供商名称 (126, coremail)
        
        Returns:
            {"account": "...", "password": "..."}
        """
        provider = provider.lower()
        
        if provider == "126":
            return {
                "account": self.get("EMAIL_126_ACCOUNT", ""),
                "password": self.get("EMAIL_126_PASSWORD") or self.get("EMAIL_126_AUTH_CODE", "")
            }
        elif provider == "coremail":
            return {
                "account": self.get("COREMAIL_ACCOUNT", ""),
                "password": self.get("COREMAIL_PASSWORD", "")
            }
        else:
            return {"account": "", "password": ""}
    
    def get_output_dir(self) -> str:
        """获取输出目录"""
        return self.get("OUTPUT_DIR") or self.get("output_dir", "./output")
    
    def get_date_format(self) -> str:
        """获取日期格式"""
        return self.get("date_format", "%Y-%m-%d")
    
    def get_search_config(self) -> Dict[str, Any]:
        """获取搜索配置"""
        return {
            "limit": int(self.get("search.limit", 10000)),
            "has_attachment": self.get("search.has_attachment", True)
        }
    
    def get_attachments_config(self) -> Dict[str, Any]:
        """获取附件配置"""
        return {
            "auto_unzip": self.get("attachments.auto_unzip", True),
            "subdir": self.get("attachments.subdir", "attachments")
        }


# 全局配置实例（懒加载）
_global_config: Optional[ConfigLoader] = None


def get_config() -> ConfigLoader:
    """获取全局配置实例"""
    global _global_config
    if _global_config is None:
        _global_config = ConfigLoader()
    return _global_config


def reload_config(config_dir: Optional[str] = None) -> ConfigLoader:
    """重新加载配置"""
    global _global_config
    _global_config = ConfigLoader(config_dir)
    return _global_config


if __name__ == "__main__":
    # 测试配置加载
    logging.basicConfig(level=logging.DEBUG)

    config = get_config()

    logger.info("=" * 60)
    logger.info("Email Client 配置测试")
    logger.info("=" * 60)

    logger.info("\n[IMAP 配置]")
    imap = config.get_imap_config()
    for k, v in imap.items():
        logger.info(f"  {k}: {v}")

    logger.info("\n[POP3 配置]")
    pop3 = config.get_pop3_config()
    for k, v in pop3.items():
        logger.info(f"  {k}: {v}")

    logger.info("\n[Coremail 配置]")
    coremail = config.get_coremail_config()
    for k, v in coremail.items():
        logger.info(f"  {k}: {v}")

    logger.info("\n[126 邮箱账号]")
    cred_126 = config.get_credentials("126")
    for k, v in cred_126.items():
        # 密码脱敏
        display = v[:4] + "****" if len(v) > 4 else "****"
        logger.info(f"  {k}: {display}")

    logger.info("\n[Coremail 账号]")
    cred_coremail = config.get_credentials("coremail")
    for k, v in cred_coremail.items():
        display = v[:4] + "****" if len(v) > 4 else "****"
        logger.info(f"  {k}: {display}")

    logger.info("\n[搜索配置]")
    search = config.get_search_config()
    for k, v in search.items():
        logger.info(f"  {k}: {v}")

    logger.info("\n[附件配置]")
    attach = config.get_attachments_config()
    for k, v in attach.items():
        logger.info(f"  {k}: {v}")

    logger.info("\n[输出目录]")
    logger.info(f"  {config.get_output_dir()}")

    logger.info("\n" + "=" * 60)
