from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    dashscope_api_key: str = ''
    maas_api_base: str = '__YOUR_BASE_URL__'
    maas_model: str = '__YOUR_MODEL__'
    report_model: str = '__YOUR_MODEL__'  # 报告生成专用模型（推荐链路用 maas_model）
    maas_mode: str = 'real'  # real | mock
    maas_thinking: str = ''  # 思考模式：''=平台默认 / disabled=关闭 / enabled=开启 / auto=自动（DeepSeek-V4-Flash 强制开启）
    maas_deadline_seconds: int = 30  # 全局 deadline（架构文档 5s，硅基流动实测 P95~20s）
    maas_read_timeout: int = 20     # 单次读超时（架构文档 3s for DashScope）
    embedding_model: str = '__YOUR_MODEL__'
    embedding_api_base: str = '__YOUR_BASE_URL__'
    embedding_api_key: str = ''
    mysql_host: str = '__YOUR_DB_HOST__'
    mysql_port: int = 3306
    mysql_user: str = '__YOUR_DB_USER__'
    mysql_password: str = '__YOUR_DB_PASSWORD__'
    mysql_database: str = '__YOUR_DB_NAME__'
    redis_host: str = 'localhost'
    redis_port: int = 6379
    cache_enabled: bool = True  # 推荐结果缓存开关（调试时关闭可绕过缓存）
    sid_init_mode: str = 'auto'  # product_sid 启动初始化：auto=空表才生成 / off=不生成
    seed_init_mode: str = 'auto'  # 模拟数据启动初始化：auto=库为空才导入 / off=不导入

    class Config:
        env_file = '.env'
        env_file_encoding = 'utf-8'

settings = Settings()