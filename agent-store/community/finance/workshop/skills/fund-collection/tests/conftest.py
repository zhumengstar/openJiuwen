"""Pytest path setup for fund-collection."""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
E2E = Path(__file__).resolve().parent / "e2e"
for path_entry in (ROOT, SCRIPTS, E2E):
    path_str = str(path_entry)
    if path_str not in sys.path:
        sys.path.append(path_str)
