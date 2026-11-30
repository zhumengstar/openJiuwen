# -*- coding: utf-8 -*-
"""启动入口：python run.py

读取 config/app.yaml 的 host/port/debug 配置，启动 Flask 服务。
"""

import logging

from app import create_app

logging.basicConfig(level=logging.INFO, format='%(message)s')
logger = logging.getLogger(__name__)

app = create_app()


if __name__ == '__main__':
    cfg = app.config['APP_CFG']
    host = cfg.get('host')
    port = cfg.get('port')
    debug = cfg.get('debug', False)

    logger.info('=' * 60)
    logger.info('  %s' % cfg['app']['name'])
    logger.info('  版本: %s' % cfg['app']['version'])
    logger.info('  访问地址: http://%s:%s' % (host, port))
    logger.info('  静态资源: /static/  模板: /templates/')
    logger.info('  配置目录: /config/  (YAML 驱动)')
    logger.info('=' * 60)

    app.run(host=host, port=port, debug=debug)
