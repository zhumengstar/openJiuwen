"""CLI：启动 quant-factor-mining HTTP 服务。"""

from __future__ import annotations

import argparse


def main() -> None:
    parser = argparse.ArgumentParser(description="quant-factor-mining Agent HTTP service")
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    args = parser.parse_args()

    from quant_factor_mining.config import get_settings

    settings = get_settings()
    host = args.host or settings.host
    port = args.port or settings.port

    import uvicorn

    uvicorn.run("quant_factor_mining.service:app", host=host, port=port, reload=False)


if __name__ == "__main__":
    main()
