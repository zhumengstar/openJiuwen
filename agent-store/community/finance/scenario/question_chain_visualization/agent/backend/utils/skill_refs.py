"""解析场景 skills/*.ref.yaml，定位 workshop 真源目录。

仓库规范：`scenario/*/skills/` 只放引用声明，Skill 实现真源统一在
`community/finance/workshop/skills/`。
"""
import logging
from pathlib import Path

import yaml

logger = logging.getLogger(__name__)

_MAX_UPWARD = 6  # 向上查找仓库根的层数上限


def _find_repo_root(start: Path) -> Path | None:
    """从 start 向上查找包含 community/finance/workshop 的目录。"""
    for parent in [start, *start.parents][:_MAX_UPWARD]:
        if (parent / 'community' / 'finance' / 'workshop').is_dir():
            return parent
    return None


def resolve_ref_skills(refs_dir: Path) -> list[Path]:
    """读取 refs_dir 下所有 *.ref.yaml，返回其指向且含 SKILL.md 的目录列表。

    Args:
        refs_dir: 场景 skills 目录（仅存放 *.ref.yaml）

    Returns:
        按文件名排序的真源目录列表；无法解析的条目记录 warning 并跳过。
    """
    skill_dirs: list[Path] = []
    if not refs_dir.is_dir():
        logger.warning('[skill_refs] 引用目录不存在: %s', refs_dir)
        return skill_dirs

    repo_root = _find_repo_root(refs_dir)
    if repo_root is None:
        logger.warning('[skill_refs] 未找到仓库根（community/finance/workshop）: %s', refs_dir)
        return skill_dirs

    for ref_file in sorted(refs_dir.glob('*.ref.yaml')):
        try:
            data = yaml.safe_load(ref_file.read_text(encoding='utf-8')) or {}
        except Exception as exc:
            logger.warning('[skill_refs] 解析失败 %s: %s', ref_file.name, exc)
            continue

        rel_path = ((data.get('source') or {}).get('path') or '').strip()
        if not rel_path:
            logger.warning('[skill_refs] %s 缺少 source.path', ref_file.name)
            continue

        target = repo_root / rel_path
        if (target / 'SKILL.md').is_file():
            skill_dirs.append(target)
        else:
            logger.warning('[skill_refs] %s 指向的 SKILL.md 不存在: %s', ref_file.name, target)
    return skill_dirs
