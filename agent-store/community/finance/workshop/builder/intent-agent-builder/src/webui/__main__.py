"""WebUI 进程入口：``python -m webui --config <yaml>``。

按部署配置装配后端并绑定监听地址（uvicorn）；前端静态资源由后端同进程服务。
"""

from __future__ import annotations

import argparse


def main() -> None:
    parser = argparse.ArgumentParser(description="Run the WebUI process")
    parser.add_argument("--config", required=True, help="统一部署配置 YAML 路径")
    args = parser.parse_args()

    import uvicorn

    from webui.backend.app import create_webui_app
    from webui.backend.config import load_deployment_config

    config = load_deployment_config(args.config)
    app = create_webui_app(config)
    uvicorn.run(
        app,
        host=config.listen.host,
        port=config.listen.port,
        log_level="info",
    )


if __name__ == "__main__":
    main()
