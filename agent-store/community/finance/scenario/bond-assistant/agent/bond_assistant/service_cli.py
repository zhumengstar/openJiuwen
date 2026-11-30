"""CLI：启动 bond-assistant HTTP 服务。"""

from __future__ import annotations

import argparse


def main() -> None:
    parser = argparse.ArgumentParser(description="bond-assistant Agent HTTP service")
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    args = parser.parse_args()

    from bond_assistant.config import get_settings

    settings = get_settings()
    host = args.host or settings.host
    port = args.port or settings.port

    import uvicorn

    uvicorn.run("bond_assistant.service:app", host=host, port=port, reload=False)


if __name__ == "__main__":
    main()
