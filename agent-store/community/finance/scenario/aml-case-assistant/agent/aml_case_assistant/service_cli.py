import argparse

import uvicorn

from aml_case_assistant.config import get_settings


def main() -> None:
    s = get_settings()
    p = argparse.ArgumentParser()
    p.add_argument("--host", default=s.host)
    p.add_argument("--port", type=int, default=s.port)
    args = p.parse_args()
    uvicorn.run("aml_case_assistant.service:app", host=args.host, port=args.port, reload=False)


if __name__ == "__main__":
    main()
