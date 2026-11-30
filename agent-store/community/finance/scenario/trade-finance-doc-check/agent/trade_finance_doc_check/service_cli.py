import argparse

import uvicorn

from trade_finance_doc_check.config import get_settings


def main() -> None:
    s = get_settings()
    p = argparse.ArgumentParser()
    p.add_argument("--host", default=s.host)
    p.add_argument("--port", type=int, default=s.port)
    args = p.parse_args()
    uvicorn.run("trade_finance_doc_check.service:app", host=args.host, port=args.port, reload=False)


if __name__ == "__main__":
    main()
