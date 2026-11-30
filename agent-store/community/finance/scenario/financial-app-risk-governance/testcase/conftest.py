# -*- coding: utf-8 -*-
"""pytest 公共 fixture。

将 dryrun 目录加入 sys.path，创建测试用 Flask app 实例，
使用临时目录隔离自定义应用数据，避免污染真实数据文件。
"""

import sys
from pathlib import Path

import pytest

# 将 dryrun 目录加入 sys.path，使 app 包可导入
DRYRUN_DIR = Path(__file__).resolve().parent.parent / 'dryrun'
sys.path.append(str(DRYRUN_DIR))


@pytest.fixture
def tmp_data_dir(tmp_path):
    """创建临时数据目录，测试结束后自动清理。"""
    data_dir = tmp_path / 'data'
    data_dir.mkdir(exist_ok=True)
    # 写入空的自定义应用列表
    (data_dir / 'custom_apps.json').write_text('[]', encoding='utf-8')
    return data_dir


@pytest.fixture
def app(tmp_data_dir):
    """创建 Flask 测试 app，使用临时数据目录。

    每次测试前重置 state 模块的数据文件缓存，
    确保指向当前临时目录而非上一个测试的缓存路径。
    """
    from app import create_app
    import app.state as state_module
    setattr(state_module, '_DATA_FILE', None)  # 重置缓存，使下次调用时重新基于 USER_DATA_DIR 计算
    flask_app = create_app()
    flask_app.config['USER_DATA_DIR'] = str(tmp_data_dir)
    flask_app.config['TESTING'] = True
    return flask_app


@pytest.fixture
def client(app):
    """Flask 测试客户端。"""
    return app.test_client()


@pytest.fixture
def app_ctx(app):
    """Flask 应用上下文。"""
    with app.app_context():
        yield app
