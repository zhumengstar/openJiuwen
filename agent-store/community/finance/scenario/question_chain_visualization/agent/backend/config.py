"""应用配置 —— 支持热更新，全局配置对象"""
import os
import re
import tempfile
import threading
from dotenv import load_dotenv

load_dotenv(override=True)

# ==================== 默认值定义 ====================
# 格式：环境变量名 → (默认值, 类型转换函数)
DEFAULTS = {
    'LLM_MODEL': ('', str),  # 必须由 .env 指定，避免硬编码不存在的模型名
    'KEYWORD_LLM_MODEL': ('', str),  # 空时回退到 LLM_MODEL，用户可按需单独指定
    'REPORT_LLM_MODEL': ('', str),  # 空时回退到 LLM_MODEL，用户可按需单独指定
    'OPENAI_API_KEY': ('', str),
    'OPENAI_BASE_URL': ('', str),
    'LLM_PROVIDER': ('__YOUR_LLM_PROVIDER__', str),  # 模型网关协议标识，由 .env 注入
    'LLM_TEMPERATURE': ('0.3', float),
    'MAX_DEPTH': ('3', int),
    'MAX_SUB_QUESTIONS': ('4', int),
    'SEARCH_RESULTS_PER_QUERY': ('8', int),
    'MAX_ITERATIONS': ('10', int),
    'MAX_SEARCH_COUNT': ('50', int),
    'MAX_GAP_NODES': ('4', int),
    'TAVILY_API_KEY': ('', str),
    'TAVILY_USAGE_URL': ('', str),  # 可选：额度查询接口完整地址，留空则不查询
    'MAX_CONCURRENT_SEARCHES': ('6', int),
    'MAX_CONCURRENT_ANALYSES': ('6', int),
    'HOST': ('0.0.0.0', str),
    'PORT': ('8000', int),
}

# .env 环境变量名 → 全局配置键名映射（部分不一致，如 OPENAI_API_KEY → LLM_API_KEY）
ENV_KEY_MAP = {
    'LLM_MODEL': 'LLM_MODEL',
    'KEYWORD_LLM_MODEL': 'KEYWORD_LLM_MODEL',
    'REPORT_LLM_MODEL': 'REPORT_LLM_MODEL',
    'OPENAI_API_KEY': 'LLM_API_KEY',
    'OPENAI_BASE_URL': 'LLM_BASE_URL',
    'LLM_PROVIDER': 'LLM_PROVIDER',
    'LLM_TEMPERATURE': 'LLM_TEMPERATURE',
    'MAX_DEPTH': 'MAX_DEPTH',
    'MAX_SUB_QUESTIONS': 'MAX_SUB_QUESTIONS',
    'SEARCH_RESULTS_PER_QUERY': 'SEARCH_RESULTS_PER_QUERY',
    'MAX_ITERATIONS': 'MAX_ITERATIONS',
    'MAX_SEARCH_COUNT': 'MAX_SEARCH_COUNT',
    'MAX_GAP_NODES': 'MAX_GAP_NODES',
    'TAVILY_API_KEY': 'TAVILY_API_KEY',
    'TAVILY_USAGE_URL': 'TAVILY_USAGE_URL',
    'MAX_CONCURRENT_SEARCHES': 'MAX_CONCURRENT_SEARCHES',
    'MAX_CONCURRENT_ANALYSES': 'MAX_CONCURRENT_ANALYSES',
    'HOST': 'HOST',
    'PORT': 'PORT',
}

# 反向映射：配置键名 → 环境变量名
CONFIG_TO_ENV = {v: k for k, v in ENV_KEY_MAP.items()}

# 配置分类定义（有序）：用于 .env 文件按类别组织
# 格式：(分类注释标题, [env_key 列表])
CONFIG_CATEGORIES = [
    ('LLM 模型配置', ['LLM_MODEL', 'KEYWORD_LLM_MODEL', 'REPORT_LLM_MODEL', 'LLM_TEMPERATURE']),
    ('LLM 连接与密钥', ['OPENAI_API_KEY', 'OPENAI_BASE_URL', 'LLM_PROVIDER']),
    ('研究策略参数', ['MAX_DEPTH', 'MAX_SUB_QUESTIONS', 'MAX_ITERATIONS', 'MAX_GAP_NODES', 'MAX_SEARCH_COUNT']),
    ('搜索策略参数', ['SEARCH_RESULTS_PER_QUERY', 'MAX_CONCURRENT_SEARCHES', 'MAX_CONCURRENT_ANALYSES']),
    ('搜索 API 密钥', ['TAVILY_API_KEY', 'TAVILY_USAGE_URL']),
    ('服务运行配置', ['HOST', 'PORT']),
]

# 不应暴露给前端的敏感字段（掩蔽显示）
SENSITIVE_KEYS = {'LLM_API_KEY', 'TAVILY_API_KEY'}

# ==================== 全局配置对象 ====================
config = {}
_CONFIG_LOCK = threading.RLock()


def _init_config():
    """从 .env 和环境变量初始化全局配置"""
    for dotenv_key, config_key in ENV_KEY_MAP.items():
        env_val = os.getenv(dotenv_key)
        default_val, type_func = DEFAULTS[dotenv_key]
        if env_val is not None:
            config[config_key] = type_func(env_val)
        else:
            config[config_key] = type_func(default_val)


# 初始化时加载一次
_init_config()


def reload_config():
    """重新从 .env 加载配置（热生效），失败时恢复原状态"""
    with _CONFIG_LOCK:
        config_snapshot = config.copy()
        environ_snapshot = os.environ.copy()
        try:
            load_dotenv(override=True)
            _init_config()
        except Exception:
            config.clear()
            config.update(config_snapshot)
            os.environ.clear()
            os.environ.update(environ_snapshot)
            raise


def get_config():
    """获取当前配置（敏感字段掩蔽，不暴露真实值）"""
    result = {}
    for key, value in config.items():
        if key in SENSITIVE_KEYS:
            if isinstance(value, str) and len(value) > 0:
                result[key] = f'{value[:4]}***已配置'
            else:
                result[key] = '未配置'
        else:
            result[key] = value
    return result


def update_config(new_values: dict) -> dict:
    """更新配置值并写入 .env 文件（热生效，无需重启服务）

    Args:
        new_values: 要更新的配置项（配置键名 → 新值），如 {'MAX_DEPTH': 4}

    Returns:
        已更新的配置项及其新值

    Raises:
        ValueError: 当尝试更新敏感配置项（如 API 密钥）时抛出
    """
    with _CONFIG_LOCK:
        # 防御性检查：禁止通过 API 更新敏感凭证，密钥仅通过 .env / 环境变量管理
        for key in new_values:
            if key in SENSITIVE_KEYS:
                raise ValueError(
                    f'不允许通过 API 更新敏感配置项: {key}，请通过 .env 或环境变量配置'
                )

        config_snapshot = config.copy()
        environ_snapshot = os.environ.copy()
        try:
            # 先完成全部类型转换，任一值无效时不得修改运行状态
            updated = {}
            for key, raw_value in new_values.items():
                env_key = CONFIG_TO_ENV.get(key)
                if env_key and env_key in DEFAULTS:
                    _, type_func = DEFAULTS[env_key]
                    value = type_func(raw_value)
                else:
                    value = raw_value
                updated[key] = value

            # 转换全部成功后再更新全局配置和 os.environ
            for key, value in updated.items():
                config[key] = value
                env_key = CONFIG_TO_ENV.get(key)
                if env_key:
                    os.environ[env_key] = str(new_values[key])

            _write_to_dotenv(updated)
        except Exception:
            config.clear()
            config.update(config_snapshot)
            os.environ.clear()
            os.environ.update(environ_snapshot)
            raise

        return updated


def _write_to_dotenv(updated: dict):
    """将更新的配置项写入 .env 文件（按分类组织）

    全量重建策略：每次写入时按 CONFIG_CATEGORIES 分组组织所有配置项，
    确保同类配置聚集在一起，避免多次更新后配置混杂。
    """
    dotenv_path = os.path.join(os.path.dirname(__file__), '.env')

    # 收集所有已知配置项的当前值（从 os.environ 读取，已被 update_config 更新）
    all_values = {}
    for env_key in DEFAULTS:
        val = os.environ.get(env_key)
        if val is not None:
            all_values[env_key] = val

    # 读取现有 .env 中的未知键（不在 DEFAULTS 中的自定义键）
    existing_lines = []
    if os.path.exists(dotenv_path):
        with open(dotenv_path, 'r', encoding='utf-8') as f:
            existing_lines = f.readlines()

    known_env_keys = set(DEFAULTS.keys())
    unknown_lines = []
    for line in existing_lines:
        stripped = line.strip()
        if not stripped or stripped.startswith('#'):
            continue
        match = re.match(r'^(\w+)\s*=\s*(.*)$', stripped)
        if match and match.group(1) not in known_env_keys:
            unknown_lines.append(line)

    # 按分类重建文件内容
    new_lines = []
    for title, env_keys in CONFIG_CATEGORIES:
        new_lines.append(f'# === {title} ===\n')
        for env_key in env_keys:
            if env_key in all_values:
                new_lines.append(f'{env_key}={all_values[env_key]}\n')
        new_lines.append('\n')

    # 追加未知键（保留用户自定义配置）
    if unknown_lines:
        new_lines.append('# === 其他配置 ===\n')
        new_lines.extend(unknown_lines)
        new_lines.append('\n')

    temp_path = None
    try:
        # 临时文件与目标文件同目录，确保 os.replace 为原子替换
        with tempfile.NamedTemporaryFile(
                mode='w', encoding='utf-8', dir=os.path.dirname(dotenv_path),
                prefix='.env.', suffix='.tmp', delete=False) as f:
            temp_path = f.name
            f.writelines(new_lines)
            f.flush()
            os.fsync(f.fileno())
        os.replace(temp_path, dotenv_path)
        temp_path = None
    finally:
        if temp_path is not None and os.path.exists(temp_path):
            try:
                os.remove(temp_path)
            except OSError:
                # 保留原始异常，避免清理失败掩盖写入错误
                pass
