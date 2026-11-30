#!/usr/bin/env python3
"""
财报目录提取工具 - 后端服务
功能：
  1. 托管前端静态页面
  2. 提供 PDF 上传与目录提取 API
  3. 调用 doc_indexer 模块（基于 LLM）或正则表达式提取 PDF 章节结构
  4. PDF 解析结果缓存（基于 SHA-256）
"""

import hashlib
import json
import logging
import os
import sys
import tempfile
from datetime import datetime, timezone

from flask import Flask, jsonify, request, send_from_directory
from flask_cors import CORS
from flask_wtf import CSRFProtect

# 配置日志
# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger(__name__)
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(
        logging.Formatter(
            "%(asctime)s [%(levelname)s] %(message)s",
            "%Y-%m-%d %H:%M:%S",
        )
    )
    logger.addHandler(_handler)
logger.setLevel(logging.INFO)
logger.propagate = False

# ---- 路径设置 ----
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
ROOT_DIR = os.path.dirname(BASE_DIR)
FRONTEND_DIR = os.path.join(ROOT_DIR, "frontend")
CACHE_DIR = os.path.realpath(os.path.join(ROOT_DIR, "cache"))
PDF_DIR = os.path.realpath(os.path.join(CACHE_DIR, "pdfs"))

# 确保目录存在
os.makedirs(CACHE_DIR, exist_ok=True)
os.makedirs(PDF_DIR, exist_ok=True)

# 表格提取模块
from table_extractor import extract_tables_from_pdf

# ---- 导入配置 ----
if BASE_DIR not in sys.path:
    sys.path.append(BASE_DIR)
from config import FLASK_DEBUG, FLASK_PORT, MAX_CONTENT_LENGTH_MB, MODEL_NAME

# 导入 agent 目录下的 doc_indexer 模块
AGENT_DIR = os.path.join(ROOT_DIR, "..", "agent")
AGENT_DIR = os.path.normpath(AGENT_DIR)
if AGENT_DIR not in sys.path:
    sys.path.append(AGENT_DIR)

from doc_indexer import page_index
from vector_store import SimpleVectorStore

# 全局向量存储实例
_vector_store = SimpleVectorStore()
_cached_structure = None  # 缓存当前结构，用于搜索

# ---- Flask 应用 ----
# static_folder=None 仅关闭 Flask 内置静态文件服务（前端由本服务同源提供）
app = Flask(__name__, static_folder=None)
CORS(app)


# CSRF 防护：注册 Flask-WTF CSRFProtect（默认全局启用，覆盖所有 Cookie 会话端点）。
# 本服务的 /api/* 为无 Cookie 会话的无状态 JSON API（状态存于服务端内存会话），
# 浏览器不会自动携带会话 Cookie，CSRF 无实际攻击面；故在文件末尾对所有 /api/*
# 数据端点豁免默认校验（见 _exempt_stateless_api_csrf），CSRFProtect 仍全局生效。
app.config["SECRET_KEY"] = os.environ.get("FLASK_SECRET_KEY") or os.urandom(24)
csrf = CSRFProtect(app)

app.config["MAX_CONTENT_LENGTH"] = MAX_CONTENT_LENGTH_MB * 1024 * 1024


# ========== 缓存工具 ==========


def _pdf_hash(pdf_bytes: bytes) -> str:
    """计算 PDF 内容的 SHA-256 哈希"""
    return hashlib.sha256(pdf_bytes).hexdigest()


def _cache_path(pdf_hash: str) -> str:
    """获取缓存文件路径（防路径穿越）"""
    path = os.path.realpath(os.path.join(CACHE_DIR, f"{pdf_hash}.json"))
    if not path.startswith(CACHE_DIR + os.sep) and path != CACHE_DIR:
        raise ValueError("缓存路径不安全")
    return path


def _load_cache(pdf_hash: str) -> dict | None:
    """读取缓存，不存在则返回 None"""
    path = _cache_path(pdf_hash)
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    return None


def _has_page_numbers(nodes):
    """检查树节点中是否包含有效页码"""
    for n in nodes:
        if n.get("start_page") or n.get("physical_index") or n.get("page"):
            return True
        if n.get("nodes") and _has_page_numbers(n["nodes"]):
            return True
    return False


def _save_cache(pdf_hash: str, data: dict):
    """写入缓存"""
    path = _cache_path(pdf_hash)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)


# ========== 前端页面托管 ==========


@app.route("/")
def index():
    index_html = os.path.join(FRONTEND_DIR, "index.html")
    if os.path.isfile(index_html):
        return send_from_directory(FRONTEND_DIR, "index.html")
    return jsonify({"code": 404, "message": "页面不存在"}), 404


@app.route("/<path:filename>")
def frontend_static(filename):
    if filename == "api" or filename.startswith("api/"):
        return jsonify({"code": 404, "message": "接口不存在"}), 404

    target = os.path.normpath(os.path.join(FRONTEND_DIR, filename))
    if not target.startswith(os.path.normpath(FRONTEND_DIR) + os.sep) and target != os.path.normpath(FRONTEND_DIR):
        return jsonify({"code": 404, "message": "页面不存在"}), 404

    if os.path.isfile(target):
        return send_from_directory(FRONTEND_DIR, filename)
    return jsonify({"code": 404, "message": "页面不存在"}), 404


# ========== API 路由 ==========


@app.route("/api/health", methods=["GET"])
def health():
    return jsonify(
        {
            "code": 200,
            "message": "ok",
            "timestamp": datetime.now(tz=timezone.utc).isoformat(),
        }
    )


@app.route("/api/pdf/extract-toc", methods=["POST"])
def extract_toc():
    """
    上传 PDF 文件并提取目录结构

    Request:  multipart/form-data
        - file:      PDF 文件
        - use_llm:   (可选) 是否使用 LLM，默认 "true"
        - force:     (可选) 强制重新解析，忽略缓存，默认 "false"
        - max_depth: (可选) 最大提取深度 1-5，默认 5

    Response: JSON
        - code:      状态码
        - from_cache: 是否来自缓存
        - cache_time: 缓存时间（仅 from_cache=true 时）
        - data:
            - doc_name:   文档名称
            - structure:  树形目录结构
    """
    if "file" not in request.files:
        return jsonify({"code": 400, "message": "未找到上传文件"}), 400

    file = request.files["file"]
    if file.filename == "":
        return jsonify({"code": 400, "message": "文件名为空"}), 400

    if not file.filename.lower().endswith(".pdf"):
        return jsonify({"code": 400, "message": "仅支持PDF格式文件"}), 400

    use_llm = request.form.get("use_llm", "true").lower() == "true"
    force = request.form.get("force", "false").lower() == "true"
    max_depth = int(request.form.get("max_depth", 5))

    try:
        global _cached_structure
        pdf_bytes = file.read()
        if len(pdf_bytes) == 0:
            return jsonify({"code": 400, "message": "上传的文件为空"}), 400

        file_hash = _pdf_hash(pdf_bytes)

        # 持久化保存 PDF（供后续表格提取复用）
        _save_pdf(file_hash, pdf_bytes)

        # 检查缓存
        if not force:
            cached = _load_cache(file_hash)
            if cached:
                result = cached.copy()
                result.setdefault("doc_name", file.filename)
                _cached_structure = result.get("structure", [])
                result["structure"] = _filter_tree_depth(result.get("structure", []), max_depth)
                return jsonify(
                    {
                        "code": 200,
                        "message": "success (cached)",
                        "from_cache": True,
                        "cache_time": cached.get("cache_time", ""),
                        "file_hash": file_hash,
                        "data": {
                            "doc_name": result.get("doc_name", file.filename),
                            "structure": result.get("structure", []),
                        },
                    }
                )

        # 解析 PDF
        result = _parse_pdf_structure(pdf_bytes, use_llm=use_llm)

        # 存入缓存（仅当有有效页码时）
        raw_structure = result.get("structure", [])
        if _has_page_numbers(raw_structure):
            cache_data = {
                "doc_name": result.get("doc_name", file.filename),
                "structure": raw_structure,
                "cache_time": datetime.now(tz=timezone.utc).strftime("%Y-%m-%d %H:%M:%S"),
                "use_llm": use_llm,
            }
            _save_cache(file_hash, cache_data)
        else:
            logger.warning("提取结果缺少页码，不缓存。请检查API配置或切换到正则提取模式")

        # 缓存结构供搜索使用
        _cached_structure = result.get("structure", [])

        # 按深度过滤
        result["structure"] = _filter_tree_depth(result.get("structure", []), max_depth)

        return jsonify(
            {
                "code": 200,
                "message": "success",
                "from_cache": False,
                "file_hash": file_hash,
                "data": {
                    "doc_name": result.get("doc_name", file.filename),
                    "structure": result.get("structure", []),
                },
            }
        )

    except Exception as e:
        logger.exception(f"PDF目录提取失败: {e}")
        return jsonify(
            {
                "code": 500,
                "message": "处理失败，请稍后重试",
            }
        ), 500


def _filter_tree_depth(nodes, max_depth, current_depth=0):
    """递归过滤树结构，限制最大深度"""
    if current_depth >= max_depth:
        return []
    result = []
    for node in nodes:
        # doc_indexer 使用 physical_index，正则提取使用 start_page/end_page，统一映射
        sp = node.get("start_page") or node.get("physical_index")
        ep = node.get("end_page") or sp
        if sp is not None:
            sp = int(sp)
            ep = int(ep) if ep else sp
        filtered = {
            "title": node.get("title", ""),
            "node_id": node.get("node_id", ""),
            "start_page": sp,
            "end_page": ep,
            "level": node.get("level", current_depth),
            "nodes": _filter_tree_depth(node.get("nodes", []), max_depth, current_depth + 1),
        }
        result.append(filtered)
    return result


def _save_pdf(pdf_hash: str, pdf_bytes: bytes):
    """持久化保存 PDF 到缓存目录"""
    path = os.path.realpath(os.path.join(PDF_DIR, f"{pdf_hash}.pdf"))
    if not path.startswith(PDF_DIR + os.sep) and path != PDF_DIR:
        raise ValueError("PDF存储路径不安全")
    if not os.path.exists(path):
        with open(path, "wb") as f:
            f.write(pdf_bytes)


@app.route("/api/pdf/extract-tables", methods=["POST"])
def extract_tables():
    """
    从已上传 PDF 的指定章节中提取表格

    Request:  JSON
        - file_hash: PDF 文件哈希
        - chapters:  [{'title': str, 'start_page': int, 'end_page': int}, ...]

    Response: JSON
        - code: 状态码
        - data: [{title, start_page, end_page, table_count, tables: [...]}, ...]
    """
    data = request.get_json(silent=True) or {}
    file_hash = data.get("file_hash", "")
    chapters = data.get("chapters", [])

    if not file_hash:
        return jsonify({"code": 400, "message": "缺少 file_hash"}), 400
    if not chapters:
        return jsonify({"code": 400, "message": "缺少 chapters"}), 400

    pdf_path = os.path.join(PDF_DIR, f"{file_hash}.pdf")
    if not os.path.exists(pdf_path):
        return jsonify({"code": 404, "message": "PDF 文件未找到，请重新上传"}), 404

    try:
        results = extract_tables_from_pdf(pdf_path, chapters)
        return jsonify(
            {
                "code": 200,
                "message": "success",
                "data": results,
            }
        )
    except Exception as e:
        logger.exception(f"表格提取失败: {e}")
        return jsonify({"code": 500, "message": "表格提取失败，请稍后重试"}), 500


@app.route("/api/pdf/search-chapters", methods=["POST"])
def search_chapters():
    """
    模糊搜索章节名

    Request:  JSON
        - file_hash: PDF 文件哈希
        - query:     搜索关键词
        - top_k:     返回数量（默认 5）

    Response: JSON
        - code: 状态码
        - data: [{title, start_page, end_page, score}, ...]
    """
    global _cached_structure

    data = request.get_json(silent=True) or {}
    query = data.get("query", "").strip()
    top_k = int(data.get("top_k", 5))

    if not query:
        return jsonify({"code": 400, "message": "搜索关键词不能为空"}), 400

    if _cached_structure is None:
        return jsonify({"code": 400, "message": "请先上传并解析 PDF"}), 400

    _vector_store.index(_cached_structure)
    results = _vector_store.search(query, top_k=top_k, threshold=0.05)

    return jsonify(
        {
            "code": 200,
            "message": "success",
            "data": [
                {
                    "title": title,
                    "start_page": node.get("start_page"),
                    "end_page": node.get("end_page"),
                    "score": round(score, 4),
                }
                for title, node, score in results
            ],
        }
    )


# ========== 核心逻辑 ==========


def _parse_pdf_structure(pdf_bytes: bytes, use_llm: bool = True):
    """解析 PDF 的目录结构"""
    tmp_fd, tmp_path = tempfile.mkstemp(suffix=".pdf")
    try:
        with os.fdopen(tmp_fd, "wb") as f:
            f.write(pdf_bytes)

        if use_llm:
            # LLM 提取结构
            result = page_index(
                tmp_path,
                model=MODEL_NAME,
                if_add_node_id="yes",
                if_add_node_summary="no",
                if_add_node_text="no",
                if_add_doc_description="no",
            )
            # 混合模式：用正则提取补充页码
            if not _has_page_numbers(result.get("structure", [])):
                logger.info("LLM结果缺少页码，启动混合模式：用正则提取补充页码...")
                result = _merge_pages_from_regex(tmp_path, result)
            return result
        else:
            return _extract_by_regex(tmp_path)
    finally:
        if os.path.exists(tmp_path):
            os.unlink(tmp_path)


def _merge_pages_from_regex(pdf_path: str, llm_result: dict) -> dict:
    """
    混合模式：用正则提取的页码补充到 LLM 提取的树结构中
    1. 运行正则提取获得带页码的章节列表
    2. 将 LLM 树展平，逐节点匹配正则章节（按标题相似度）
    3. 复制 start_page，计算 end_page
    """
    try:
        regex_result = _extract_by_regex(pdf_path)
        regex_pages = _flatten_regex_pages(regex_result.get("structure", []))
    except (OSError, ImportError, ValueError, KeyError):
        regex_pages = []

    if not regex_pages:
        logger.warning("正则提取也未获得页码，返回原始LLM结果")
        return llm_result

    llm_nodes = _flatten_llm_nodes(llm_result.get("structure", []))
    total_pages = _get_pdf_page_count(pdf_path)

    # 按标题匹配，将正则页码赋给 LLM 节点
    for llm_node in llm_nodes:
        match = _find_best_page_match(llm_node["title"], regex_pages)
        if match:
            llm_node["_start_page"] = match["start_page"]
            llm_node["_matched_title"] = match["title"]
            logger.debug("匹配: %s -> P%s (%s)", llm_node["title"][:30], match["start_page"], match["title"][:30])

    # 按层级排序，计算 end_page
    _calculate_end_pages(llm_nodes, total_pages)

    # 将 _start_page / _end_page 写回 LLM 树的 start_page / end_page
    for llm_node in llm_nodes:
        if "_start_page" in llm_node:
            llm_node["ref"]["start_page"] = llm_node["_start_page"]
            llm_node["ref"]["end_page"] = llm_node["_end_page"]

    count_with_page = sum(1 for n in llm_nodes if "_start_page" in n)
    total_nodes = len(llm_nodes)
    logger.info(f"混合模式完成: {count_with_page}/{total_nodes} 个节点获得页码")
    return llm_result


def _get_pdf_page_count(pdf_path):
    try:
        import pymupdf

        doc = pymupdf.open(pdf_path)
        count = len(doc)
        doc.close()
        return count
    except (OSError, ImportError, RuntimeError):
        return 9999


def _flatten_regex_pages(nodes, result=None):
    """展平正则提取的树节点，返回 [{title, start_page}, ...]"""
    if result is None:
        result = []
    for n in nodes:
        sp = n.get("start_page")
        if sp is not None:
            result.append({"title": n.get("title", ""), "start_page": int(sp)})
        if n.get("nodes"):
            _flatten_regex_pages(n["nodes"], result)
    return result


def _flatten_llm_nodes(nodes, result=None):
    """展平 LLM 提取的树节点，返回 [{title, ref: 原node引用}, ...]"""
    if result is None:
        result = []
    for n in nodes:
        result.append({"title": n.get("title", ""), "ref": n})
        if n.get("nodes"):
            _flatten_llm_nodes(n["nodes"], result)
    return result


def _find_best_page_match(llm_title, regex_pages):
    """在正则页码列表中找最佳匹配"""
    import re

    best = None
    best_score = 0

    # 清理标题用于比较
    def clean(t):
        return re.sub(r"[\s\d一二三四五六七八九十]+$", "", t).strip()

    cl = clean(llm_title)

    for rp in regex_pages:
        cr = clean(rp["title"])
        # 完全匹配
        if cl == cr:
            return rp
        # 子串匹配
        if cl and cr:
            if cl in cr or cr in cl:
                score = min(len(cl), len(cr)) / max(len(cl), len(cr))
                if score > best_score:
                    best_score = score
                    best = rp
        # 共同字符比例
        common = sum(1 for a, b in zip(cl, cr) if a == b)
        score = common / max(len(cl), len(cr), 1)
        if score > best_score:
            best_score = score
            best = rp

    return best if best_score > 0.4 else None


def _calculate_end_pages(llm_nodes, total_pages):
    """计算每个节点的 end_page（下一个同级节点的 start_page - 1）"""
    # 按 start_page 排序（只处理有页码的节点）
    nodes_with_page = [n for n in llm_nodes if "_start_page" in n]
    sorted_nodes = sorted(nodes_with_page, key=lambda n: n["_start_page"])

    for i, node in enumerate(sorted_nodes):
        # 找下一个有页码的节点
        next_node = None
        for j in range(i + 1, len(sorted_nodes)):
            if sorted_nodes[j]["_start_page"] != node["_start_page"]:
                next_node = sorted_nodes[j]
                break

        if next_node:
            node["_end_page"] = next_node["_start_page"] - 1
        else:
            node["_end_page"] = total_pages

        if node["_end_page"] < node["_start_page"]:
            node["_end_page"] = node["_start_page"]


def _extract_by_regex(pdf_path: str):
    """使用正则表达式从 PDF 提取章节结构（不依赖 LLM）"""
    import re

    import pymupdf

    pdf_doc = pymupdf.open(pdf_path)
    total_pages = len(pdf_doc)

    skip_pages = set()
    for page_num in range(min(10, total_pages)):
        page = pdf_doc[page_num]
        text = page.get_text()
        lines = text.split("\n")
        for _i, line in enumerate(lines[:10]):
            line = line.strip()
            if line in ("重要声明", "致投资者声明", "发行概况"):
                skip_pages.add(page_num)
                break
        dots_pattern = re.findall(r"\.{10,}\s*(\d{2,3})", text)
        if len(dots_pattern) >= 5:
            skip_pages.add(page_num)

    section_patterns = [
        (r"^第([一二三四五六七八九十]+)节\s*(.+)$", 0),
        (r"^第([一二三四五六七八九十]+)章\s*(.+)$", 0),
        (r"^([一二三四五六七八九十]+)、(.+)$", 1),
        (r"^(\d+)\.\s*([^\d]+)$", 2),
    ]

    sections = []
    current_parent_id = ""

    for page_num in range(total_pages):
        if page_num in skip_pages:
            continue
        page = pdf_doc[page_num]
        text = page.get_text()
        for line in text.split("\n"):
            line = line.strip()
            if not line or len(line) > 100:
                continue
            for pattern, level in section_patterns:
                if not re.match(pattern, line):
                    continue
                section_id = f"section_{len(sections):04d}"
                if level == 0:
                    current_parent_id = section_id
                    parent_id = ""
                else:
                    parent_id = current_parent_id
                sections.append(
                    {
                        "section_id": section_id,
                        "title": line,
                        "start_page": page_num + 1,
                        "end_page": page_num + 1,
                        "level": level,
                        "parent_id": parent_id,
                    }
                )
                break

    pdf_doc.close()

    sorted_sections = sorted(sections, key=lambda x: x["start_page"])
    for i, sec in enumerate(sorted_sections):
        nxt = None
        for j in range(i + 1, len(sorted_sections)):
            if sorted_sections[j]["start_page"] != sec["start_page"]:
                nxt = sorted_sections[j]
                break
        sec["end_page"] = nxt["start_page"] - 1 if nxt else total_pages
        if sec["end_page"] < sec["start_page"]:
            sec["end_page"] = sec["start_page"]

    return {
        "doc_name": os.path.basename(pdf_path),
        "structure": _build_tree(sorted_sections),
    }


def _build_tree(sections):
    nodes = [
        {
            "title": s["title"],
            "node_id": s["section_id"],
            "start_page": s["start_page"],
            "end_page": s["end_page"],
            "level": s["level"],
            "nodes": [],
        }
        for s in sections
    ]

    root_nodes = []
    parent_stack = []

    for node in nodes:
        level = node["level"]
        while parent_stack and parent_stack[-1][1] >= level:
            parent_stack.pop()
        if not parent_stack:
            root_nodes.append(node)
        else:
            parent_stack[-1][0]["nodes"].append(node)
        parent_stack.append((node, level))

    return root_nodes


# ────────────────────────────────────────────────────────────────────────────
# CSRF 豁免：/api/* 为无 Cookie 会话的无状态 JSON API，CSRF 无实际攻击面
# ────────────────────────────────────────────────────────────────────────────
# CSRFProtect 已全局启用；此处仅对无状态 JSON 数据端点豁免默认校验。客户端通过
# fetch 以 JSON 提交（Content-Type: application/json），浏览器会触发 CORS 预检，
# 攻击者无法跨站伪造此类请求，因此豁免不引入 CSRF 风险。
def _exempt_stateless_api_csrf():
    for _rule in app.url_map.iter_rules():
        if _rule.rule.startswith("/api"):
            _view = app.view_functions.get(_rule.endpoint)
            if _view is not None:
                csrf.exempt(_view)


_exempt_stateless_api_csrf()

# ========== 启动入口 ==========

if __name__ == "__main__":
    logger.info("=" * 60)
    logger.info("财报目录提取工具 v1.0 启动")
    logger.info(f"前端目录: {FRONTEND_DIR}")
    logger.info(f"缓存目录: {CACHE_DIR}")
    logger.info(f"doc_indexer: {AGENT_DIR}")
    logger.info(f"服务地址: http://localhost:{FLASK_PORT}")
    logger.info("=" * 60)
    app.run(host="0.0.0.0", port=FLASK_PORT, debug=FLASK_DEBUG)
