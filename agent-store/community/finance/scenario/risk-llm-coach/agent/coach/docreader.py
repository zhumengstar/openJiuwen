"""
引擎业务逻辑文档读取模块 (Engine Doc Reader)
============================================

按需返回底层引擎目录 ``doc/`` 下的业务逻辑说明文档（Markdown），供前端
「业务逻辑」面板展示：

    - business_intro.md  —— 业务介绍（业务逻辑说明）
    - algorithm_spec.md  —— 算法规格（公式 ↔ 代码映射）

全部内容来自同仓兄弟工程的 doc 目录，仅做只读引用。
"""

import logging
import os

from .registry import EngineSpec, load_registry

logger = logging.getLogger(__name__)

_DOC_FILES = {
    "intro": "business_intro.md",
    "algorithm": "algorithm_spec.md",
}
_MAX_CHARS = 24000


def load_doc(engine_id: str, kind: str = "intro", registry=None) -> str | None:
    """读取引擎业务逻辑文档，返回 Markdown 文本（超长截断）。

    参数:
        engine_id: 引擎 id。
        kind: intro=业务介绍 / algorithm=算法规格。
    """
    registry = registry or load_registry()
    spec: EngineSpec = registry.get(engine_id)
    filename = _DOC_FILES.get(kind)
    if spec is None or filename is None:
        return None
    path = os.path.join(spec.doc_dir, filename)
    if not os.path.exists(path):
        # 部分工程 doc 目录可能为空，尝试替代位置
        alt = {"intro": ["business_intro.md", "README.md"], "algorithm": ["algorithm_spec.md", "README.md"]}.get(
            kind, []
        )
        for name in alt:
            cand = os.path.join(spec.doc_dir, name)
            if os.path.exists(cand):
                path = cand
                break
        else:
            return None
    try:
        with open(path, encoding="utf-8") as f:
            text = f.read()
    except OSError as exc:
        logger.warning("读取引擎文档失败 %s: %s", path, exc)
        return None
    return text[:_MAX_CHARS]


def available_docs(engine_id: str, registry=None) -> list:
    """返回该引擎可用文档的 kind 列表。"""
    registry = registry or load_registry()
    out = []
    for kind in _DOC_FILES:
        if load_doc(engine_id, kind, registry):
            out.append(kind)
    return out
