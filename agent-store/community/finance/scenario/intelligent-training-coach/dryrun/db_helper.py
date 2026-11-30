"""
加密配置数据库模块（SQLite + AES-256-GCM）
供 web_app.py 和 call_api.py 共用

安全特性：
1. 加密算法：AES-256-GCM（AEAD 认证加密，无需额外 HMAC）
2. 密钥长度：256 位，抵御暴力攻击
3. Nonce：每次加密随机生成 12 字节，不可预测
4. 无填充：GCM 是流模式，不存在填充攻击风险
5. 密钥轮换：支持 MultiAESGCM，旧密钥保留用于解密历史数据
6. 密钥存储：生产环境强制环境变量，开发环境本地文件（权限 0o600）
"""
import base64
import json
import logging
import os
import sqlite3
import time
from typing import Optional, List

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

logger = logging.getLogger(__name__)

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
DB_PATH = os.path.join(BASE_DIR, 'app_config.db')
KEY_FILE = os.path.join(BASE_DIR, '.secret_keys')

# 密钥轮换周期：90 天
KEY_ROTATION_DAYS = 90
KEY_ROTATION_SECONDS = KEY_ROTATION_DAYS * 24 * 60 * 60

# Nonce 长度：GCM 标准 12 字节
NONCE_LENGTH = 12

# 模块级缓存
_CIPHER_CACHE: Optional['MultiAESGCM'] = None


def _create_aesgcm(key: bytes) -> AESGCM:
    """从原始密钥字节创建 AESGCM 实例"""
    return AESGCM(key)


class MultiAESGCM:
    """支持密钥轮换的 AES-GCM 加密器。

    - encrypt：始终使用最新密钥（keys[0]）
    - decrypt：按顺序尝试所有密钥
    """

    def __init__(self, keys: List[bytes]):
        if not keys:
            raise RuntimeError("No AES-GCM keys configured.")
        self._current = _create_aesgcm(keys[0])
        self._all = [_create_aesgcm(k) for k in keys]

    def encrypt(self, plaintext: bytes) -> bytes:
        """加密：返回 nonce + ciphertext + tag"""
        nonce = os.urandom(NONCE_LENGTH)
        ct = self._current.encrypt(nonce, plaintext, None)
        return nonce + ct

    def decrypt(self, data: bytes) -> bytes:
        """解密：分离 nonce 和密文，按顺序尝试所有密钥"""
        nonce = data[:NONCE_LENGTH]
        ct = data[NONCE_LENGTH:]
        last_error = None
        for cipher in self._all:
            try:
                return cipher.decrypt(nonce, ct, None)
            except Exception as exc:
                last_error = exc
                continue
        raise RuntimeError(f"Unable to decrypt data with any key: {last_error}")


def _generate_key() -> str:
    """生成 256 位 AES-GCM 密钥，返回 Base64 编码字符串"""
    return base64.b64encode(AESGCM.generate_key(bit_length=256)).decode('utf-8')


def _save_keys_to_file(keys: List[str]) -> None:
    """持久化保存密钥到本地文件（仅开发/测试环境）

    文件格式：JSON，含 keys 数组和 created_at 时间戳
    """
    data = {
        'keys': [
            {'key': key, 'created_at': int(time.time())}
            for key in keys
        ]
    }

    os.makedirs(os.path.dirname(KEY_FILE), exist_ok=True)

    # 先写临时文件，再原子替换
    temp_file = KEY_FILE + '.tmp'
    with open(temp_file, 'w', encoding='utf-8') as f:
        json.dump(data, f, indent=2)

    # 限制密钥文件权限
    try:
        os.chmod(temp_file, 0o600)
    except OSError:
        pass

    os.replace(temp_file, KEY_FILE)

    try:
        os.chmod(KEY_FILE, 0o600)
    except OSError:
        pass


def _load_keys_from_file() -> List[str]:
    """从本地密钥文件读取密钥"""
    if not os.path.exists(KEY_FILE):
        return []

    try:
        with open(KEY_FILE, 'r', encoding='utf-8') as f:
            data = json.load(f)

        keys = []
        for item in data.get('keys', []):
            key = item.get('key')
            if key:
                # 验证密钥是否合法
                _create_aesgcm(base64.b64decode(key))
                keys.append(key)

        return keys

    except (OSError, ValueError) as exc:
        raise RuntimeError(f"Unable to load AES-GCM keys from {KEY_FILE}") from exc


def _load_keys() -> List[str]:
    """获取当前密钥列表。

    环境变量格式：
        FERNET_SECRET_KEYS=KEY_CURRENT,KEY_OLD_1,KEY_OLD_2
    第一个密钥为主密钥，用于新数据加密；所有密钥均可用于解密。
    """
    env_keys = os.environ.get('FERNET_SECRET_KEYS', '').strip()

    if env_keys:
        keys = [k.strip() for k in env_keys.split(',') if k.strip()]
        if not keys:
            raise RuntimeError("FERNET_SECRET_KEYS must not be empty.")

        # 验证密钥
        for key in keys:
            try:
                _create_aesgcm(base64.b64decode(key))
            except Exception as exc:
                raise RuntimeError("Invalid AES-GCM key in FERNET_SECRET_KEYS.") from exc

        return keys

    # 生产环境禁止自动生成密钥
    if os.environ.get('FLASK_ENV') == 'production':
        raise RuntimeError(
            "FERNET_SECRET_KEYS must be configured in production. "
            "Generate one with: python -c \""
            "import base64; from cryptography.hazmat.primitives.ciphers.aead import AESGCM; "
            "print(base64.b64encode(AESGCM.generate_key(bit_length=256)).decode())\""
        )

    # 读取持久化密钥
    keys = _load_keys_from_file()
    if keys:
        return keys

    # 第一次启动时生成密钥
    new_key = _generate_key()
    _save_keys_to_file([new_key])
    return [new_key]


def _create_cipher(keys: List[str]) -> MultiAESGCM:
    """根据密钥列表创建 MultiAESGCM"""
    if not keys:
        raise RuntimeError("No AES-GCM keys configured.")

    raw_keys = [base64.b64decode(k) for k in keys]
    return MultiAESGCM(raw_keys)


def _get_cipher() -> MultiAESGCM:
    """获取加密器：使用模块级缓存"""
    global _CIPHER_CACHE
    if _CIPHER_CACHE is None:
        keys = _load_keys()
        _CIPHER_CACHE = _create_cipher(keys)
    return _CIPHER_CACHE


def rotate_key() -> str:
    """生成并启用新的 AES-GCM 密钥。

    新密钥成为主密钥，旧密钥保留用于解密历史数据。
    返回新生成的密钥（Base64 编码）。
    """
    global _CIPHER_CACHE

    current_keys = _load_keys()
    new_key = _generate_key()
    new_keys = [new_key] + current_keys

    # 本地环境持久化保存
    if not os.environ.get('FERNET_SECRET_KEYS'):
        _save_keys_to_file(new_keys)

    # 更新当前进程中的加密器
    _CIPHER_CACHE = _create_cipher(new_keys)

    return new_key


def rotate_key_if_needed() -> bool:
    """根据密钥创建时间判断是否需要轮换。

    开发/测试环境根据 KEY_ROTATION_DAYS 自动轮换。
    生产环境由外部密钥管理系统控制。
    """
    if os.environ.get('FLASK_ENV') == 'production':
        return False

    if not os.path.exists(KEY_FILE):
        return False

    try:
        modified_time = os.path.getmtime(KEY_FILE)
    except OSError:
        return False

    key_age = time.time() - modified_time

    if key_age >= KEY_ROTATION_SECONDS:
        rotate_key()
        return True

    return False


def _init_db() -> None:
    """初始化数据库表"""
    conn = sqlite3.connect(DB_PATH)
    try:
        conn.execute('''
            CREATE TABLE IF NOT EXISTS app_config (
                key TEXT PRIMARY KEY,
                value TEXT
            )
        ''')
        conn.commit()
    finally:
        conn.close()


def db_get_config(key: str) -> Optional[str]:
    """从数据库读取并解密配置值"""
    conn = sqlite3.connect(DB_PATH)
    try:
        row = conn.execute('SELECT value FROM app_config WHERE key = ?', (key,)).fetchone()
    finally:
        conn.close()

    if not row or not row[0]:
        return None

    raw = row[0]

    # AES-GCM 解密
    data = base64.b64decode(raw)
    if len(data) <= NONCE_LENGTH:
        return None

    return _get_cipher().decrypt(data).decode('utf-8')


def db_set_config(key: str, value: str) -> None:
    """加密并存储配置值到数据库（始终使用最新密钥）"""
    encrypted = _get_cipher().encrypt(value.encode('utf-8'))
    encoded = base64.b64encode(encrypted).decode('utf-8')

    conn = sqlite3.connect(DB_PATH)
    try:
        conn.execute('INSERT OR REPLACE INTO app_config (key, value) VALUES (?, ?)', (key, encoded))
        conn.commit()
    finally:
        conn.close()


def rotate_all_config_data() -> None:
    """将数据库中旧密文重新使用当前主密钥加密。

    密钥轮换后建议执行该方法，使历史数据逐步迁移到最新密钥。
    """
    conn = sqlite3.connect(DB_PATH)
    try:
        rows = conn.execute('SELECT key, value FROM app_config').fetchall()

        cipher = _get_cipher()

        for key, raw_value in rows:
            try:
                data = base64.b64decode(raw_value)
                if len(data) <= NONCE_LENGTH:
                    continue
                plaintext = cipher.decrypt(data)
            except (ValueError, RuntimeError) as exc:
                # 记录无法解密的记录，跳过继续处理其他数据
                logger.warning("Unable to re-encrypt config '%s': %s", key, exc)
                continue

            # 用当前主密钥重新加密
            new_encrypted = cipher.encrypt(plaintext)
            new_encoded = base64.b64encode(new_encrypted).decode('utf-8')

            conn.execute('UPDATE app_config SET value = ? WHERE key = ?', (new_encoded, key))

        conn.commit()
    finally:
        conn.close()


# ==========================
# 模块初始化
# ==========================

_init_db()
_get_cipher()
rotate_key_if_needed()
