# -*- coding: utf-8 -*-
"""
邮件客户端技能包
支持多种邮箱类型：公司、126邮箱等
"""

from .coremail_email import CoremailEmailClient
from .mail126_imap import Mail126Client
from .mail126_pop3 import Mail126POP3Client
from .config_loader import ConfigLoader, get_config

__all__ = [
    'CoremailEmailClient',
    'Mail126Client',
    'Mail126POP3Client',
    'ConfigLoader',
    'get_config',
]

__version__ = '1.0.0'
