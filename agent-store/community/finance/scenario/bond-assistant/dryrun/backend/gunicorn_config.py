"""Gunicorn 配置文件"""

from backend.config.settings import GUNICORN_CONFIG

# 直接解包配置字典
bind = GUNICORN_CONFIG["bind"]
workers = GUNICORN_CONFIG["workers"]
worker_class = GUNICORN_CONFIG["worker_class"]
threads = GUNICORN_CONFIG["threads"]
worker_connections = GUNICORN_CONFIG["worker_connections"]
timeout = GUNICORN_CONFIG["timeout"]
keepalive = GUNICORN_CONFIG["keepalive"]
max_requests = GUNICORN_CONFIG["max_requests"]
max_requests_jitter = GUNICORN_CONFIG["max_requests_jitter"]
accesslog = GUNICORN_CONFIG["accesslog"]
errorlog = GUNICORN_CONFIG["errorlog"]
loglevel = GUNICORN_CONFIG["loglevel"]
proc_name = GUNICORN_CONFIG["proc_name"]
preload_app = GUNICORN_CONFIG["preload_app"]
daemon = GUNICORN_CONFIG["daemon"]
