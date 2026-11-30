import sys
from pathlib import Path

# Add scripts dir to sys.path so skill modules can be imported
# __file__ = testcase/ut/conftest.py -> parent.parent.parent = skill root dir
scripts_dir = Path(__file__).parent.parent.parent / "scripts"
if str(scripts_dir) not in sys.path:
    sys.path.append(str(scripts_dir))
