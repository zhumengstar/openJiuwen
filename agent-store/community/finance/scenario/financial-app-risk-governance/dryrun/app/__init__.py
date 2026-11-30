# -*- coding: utf-8 -*-
"""金融AI应用风险治理平台 — Flask 应用工厂。

负责：
  1. 创建 Flask 应用实例
  2. 加载 YAML 配置（dimensions / control_matrix / known_cases / app）
  3. 注册路由蓝图
  4. 把全局配置注入 Jinja 上下文
"""

import os
from pathlib import Path
import yaml
from flask import Flask


BASE_DIR = Path(__file__).resolve().parent.parent
CONFIG_DIR = BASE_DIR / 'config'


def _load_yaml(name):
    """读取 config 目录下的 YAML 文件，返回解析后的字典。"""
    path = CONFIG_DIR / name
    with open(path, 'r', encoding='utf-8') as f:
        return yaml.safe_load(f)


def load_config():
    """加载全部 YAML 配置，返回聚合后的字典。"""
    return {
        'app_cfg': _load_yaml('app.yaml'),
        'dimensions': _load_yaml('dimensions.yaml'),
        'control_matrix': _load_yaml('control_matrix.yaml'),
        'known_cases': _load_yaml('known_cases.yaml'),
    }


def create_app():
    """Flask 应用工厂。"""
    app = Flask(
        __name__,
        template_folder=str(BASE_DIR / 'templates'),
        static_folder=str(BASE_DIR / 'static'),
    )

    # 加载 YAML 配置到 app.config
    cfg = load_config()
    app.config['APP_CFG'] = cfg['app_cfg']
    app.config['DIMENSIONS'] = cfg['dimensions']
    app.config['CONTROL_MATRIX'] = cfg['control_matrix']
    app.config['KNOWN_CASES'] = cfg['known_cases']

    # 注入运行时路径
    app.config['USER_DATA_DIR'] = str(BASE_DIR / 'data')

    # 注册路由
    from app.routes import bp
    app.register_blueprint(bp)

    # Jinja 全局上下文：模板直接访问配置
    @app.context_processor
    def inject_globals():
        dims = cfg['dimensions']
        return {
            'APP_NAME': cfg['app_cfg']['app']['name'],
            'APP_SUBTITLE': cfg['app_cfg']['app']['subtitle'],
            'APP_VERSION': cfg['app_cfg']['app']['version'],
            'DIMENSIONS': dims['dimensions'],
            'LEVELS': dims['levels'],
            'RISK_META': dims['risk_meta'],
            'DIM_DEFS': dims['dimension_defs'],
            'DIM_HINTS': dims['dimension_hints'],
            'STAT_DESC': dims['stat_descriptions'],
            'CONTROL_MATRIX': cfg['control_matrix'],
        }

    return app
