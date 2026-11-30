import sys
from pathlib import Path

# Add scripts dir to sys.path so skill modules can be imported
# __file__ = testcase/ut/conftest.py -> parent.parent.parent = skill root dir
scripts_dir = Path(__file__).parent.parent.parent / "scripts"
if str(scripts_dir) not in sys.path:
    sys.path.append(str(scripts_dir))
# Add credential-extractor scripts dir (dependency)
# lives inside extractor-general-factor-extract/scripts/
credential_extractor_scripts = (
    Path(__file__).parent.parent.parent.parent / "extractor-general-factor-extract" / "scripts"
)
if str(credential_extractor_scripts) not in sys.path:
    sys.path.append(str(credential_extractor_scripts))
