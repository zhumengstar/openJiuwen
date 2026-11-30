import sys
from pathlib import Path

scripts_dir = Path(__file__).parent.parent.parent / "scripts"
if str(scripts_dir) not in sys.path:
    sys.path.append(str(scripts_dir))
credential_scripts = scripts_dir / "credential_extractor"
if str(credential_scripts) not in sys.path:
    sys.path.append(str(credential_scripts))
