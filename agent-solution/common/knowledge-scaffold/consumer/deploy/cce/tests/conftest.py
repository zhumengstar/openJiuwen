"""Load deployment modules from explicit files without changing sys.path."""
import importlib.util
from pathlib import Path
import sys


ROOT = Path(__file__).resolve().parents[1]


def load_module(name, path):
    existing = sys.modules.get(name)
    if existing is not None:
        if Path(existing.__file__).resolve() != path.resolve():
            raise ImportError(f"conflicting deployment test module: {name}")
        return
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)


for module_name in ("validation", "cluster", "snapshots", "quiesce", "cce_cli",
                    "diagnostics", "uninstall", "manual_maintenance", "recovery"):
    load_module(module_name, ROOT / "lib" / f"{module_name}.py")
load_module("cce_internal_access", ROOT.parents[1] / "backend/tests/internal_access.py")
