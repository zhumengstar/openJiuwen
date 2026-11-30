"""提示词文件加载工具 —— 系统提示词统一放在 backend/prompts/*.md。"""
from pathlib import Path

_PROMPTS_DIR = Path(__file__).resolve().parents[1] / 'prompts'


def load_prompt(name: str) -> str:
    """读取 prompts/<name>.md，返回去除首尾空白的提示词文本。

    Args:
        name: 不含扩展名的文件名（如 'analyzer_system'）

    Returns:
        提示词文本

    Raises:
        FileNotFoundError: 提示词文件不存在
    """
    path = _PROMPTS_DIR / f'{name}.md'
    if not path.is_file():
        raise FileNotFoundError(f'提示词文件不存在: {path}')
    return path.read_text(encoding='utf-8').strip()
