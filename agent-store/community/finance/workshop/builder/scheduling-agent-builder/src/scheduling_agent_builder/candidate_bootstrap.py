"""Trusted bootstrap for one isolated JiuwenSwarm evaluation candidate."""

from __future__ import annotations

import argparse
import json
import os
import signal
import site
import sys
from pathlib import Path
from typing import Any

import yaml
from dotenv import dotenv_values
from finance_builder_base.runtime import io_path


def _read_config(path: Path) -> dict[str, Any]:
    value = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError("candidate runtime config must be an object")
    return value


def _load_solution_environment(install: Path) -> None:
    explicit_names = set(os.environ)
    for name, value in dotenv_values(install / ".env.example").items():
        if value:
            os.environ.setdefault(name, value)
    aliases = {
        "MODEL_NAME": "MAAS_MODEL",
        "MODEL_BASE_URL": "MAAS_BASE_URL",
        "MODEL_API_KEY": "MAAS_API_KEY",
        "API_BASE": "MODEL_BASE_URL",
        "API_KEY": "MODEL_API_KEY",
    }
    for target, source in aliases.items():
        if target in explicit_names:
            continue
        source_value = os.environ.get(source)
        if source_value:
            os.environ[target] = source_value


def _prepare_jiuwenswarm(run_dir: Path, install: Path, port: int) -> None:
    internal_ports = {
        "AGENT_SERVER_PORT": port + 1,
        "WEB_PORT": port + 2,
        "GATEWAY_PORT": port + 3,
    }
    os.environ.update({name: str(value) for name, value in internal_ports.items()})
    runtime_home = str(io_path((run_dir / "home").resolve(strict=False)))
    runtime_data = str(io_path((run_dir / "workspace").resolve(strict=False)))
    os.environ.update(
        {
            # DATA_DIR points directly at the workspace and avoids the extra
            # ``.jiuwenswarm`` component.  Extended-length paths keep long Web
            # evaluation ids valid on Windows while remaining run-isolated.
            "JIUWENSWARM_HOME": runtime_home,
            "JIUWENSWARM_DATA_DIR": runtime_data,
            "A2A_SERVER_ENABLED": "true",
            "A2A_SERVER_HOST": "127.0.0.1",
            "A2A_SERVER_PORT": str(port),
            "A2A_SERVER_PATH": "/a2a",
            "AGENT_SERVER_HOST": "127.0.0.1",
            "WEB_HOST": "127.0.0.1",
        }
    )
    source = str(io_path((install / "src").resolve(strict=True)))
    site.addsitedir(source)
    os.environ["PYTHONPATH"] = os.pathsep.join(
        [source, *([os.environ["PYTHONPATH"]] if os.environ.get("PYTHONPATH") else [])]
    )

    # Import only after the isolated home and process environment are fixed.
    from jiuwenswarm.common.utils import get_config_file, get_env_file, prepare_workspace

    prepare_workspace(overwrite=False)
    # JiuwenSwarm calls ``prepare_workspace`` again during app import and loads
    # this file with ``override=True``.  Keep an empty sentinel so the second
    # call cannot recreate documentation placeholders over trusted process
    # values.  Candidate secrets remain only in the process environment.
    get_env_file().write_text("", encoding="utf-8")
    config_path = get_config_file()
    config = yaml.safe_load(config_path.read_text(encoding="utf-8")) or {}
    config.setdefault("extensions", {})["extension_dirs"] = str(
        io_path((install / "src" / "scheduling_agent_solution" / "swarm_extension").resolve(strict=True))
    )
    config["agent_profile"] = {
        "enabled": True,
        "provider_id": "scheduling",
        "profile": "direct",
    }
    config_path.write_text(
        yaml.safe_dump(config, allow_unicode=True, sort_keys=False),
        encoding="utf-8",
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="Start one trusted Scheduling candidate")
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    config_path = args.config.resolve(strict=True)
    value = _read_config(config_path)
    run_dir = config_path.parent.parent
    install = (config_path.parent / str(value["extension_root"])).resolve(strict=True)
    if install.parent != run_dir or not install.is_dir():
        raise ValueError("candidate extension root is outside the run directory")
    _load_solution_environment(install)
    _prepare_jiuwenswarm(run_dir, install, args.port)
    if os.name == "nt" and hasattr(signal, "SIGBREAK"):
        signal.signal(signal.SIGBREAK, signal.default_int_handler)

    from jiuwenswarm.app import main as run_jiuwenswarm

    sys.argv = ["jiuwenswarm-app"]
    run_jiuwenswarm()


if __name__ == "__main__":
    main()
