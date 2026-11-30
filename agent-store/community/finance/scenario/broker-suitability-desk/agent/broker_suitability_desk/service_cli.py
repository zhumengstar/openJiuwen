import argparse

import uvicorn

from broker_suitability_desk.config import get_settings


def main() -> None:
    s = get_settings()
    p = argparse.ArgumentParser()
    p.add_argument("--host", default=s.host)
    p.add_argument("--port", type=int, default=s.port)
    args = p.parse_args()
    uvicorn.run("broker_suitability_desk.service:app", host=args.host, port=args.port, reload=False)


if __name__ == "__main__":
    main()
