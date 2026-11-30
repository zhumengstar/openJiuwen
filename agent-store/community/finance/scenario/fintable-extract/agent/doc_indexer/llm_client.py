import logging
import os
from datetime import datetime, timezone

_log = logging.getLogger(__name__)
import asyncio
import copy
import json
import time
from io import BytesIO
from pathlib import Path
from types import SimpleNamespace as config

import pymupdf
import PyPDF2
import yaml
from dotenv import load_dotenv

# 显式加载 pageindex 上级目录（agent / fintable - extract/）的 .env
_ENV_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_ENV_PATH = os.path.join(_ENV_DIR, ".env")
if os.path.exists(_ENV_PATH):
    load_dotenv(_ENV_PATH)
else:
    load_dotenv()

# 尝试导入tiktoken，如果失败则使用本地实现
try:
    import tiktoken

    TIKTOKEN_AVAILABLE = True
except ImportError:
    TIKTOKEN_AVAILABLE = False

# 大模型配置（从 .env 读取）
_API_TOKEN = os.getenv("model_api_key", "__YOUR_API_KEY__")
_VERIFY_SSL = os.getenv("LLM_VERIFY_SSL", "true").lower() in ("true", "1", "yes")
_LLM_MAX_RETRIES = int(os.getenv("LLM_MAX_RETRIES", "10"))
_LLM_TIMEOUT = int(os.getenv("LLM_TIMEOUT", "300"))
_LLM_MAX_COMPLETION_LENGTH = int(os.getenv("LLM_MAX_COMPLETION_LENGTH", "4000"))
# 确保 API URL 环境变量设置正确
if not os.getenv("model_api_base"):
    os.environ["model_api_base"] = "__YOUR_BASE_URL__"
    _log.info("未配置 model_api_base，使用默认值")


def _get_api_url():
    base = os.getenv("model_api_base", "__YOUR_BASE_URL__")
    # 如果 base 已经以 /chat/completions 结尾，不再重复拼接
    if base.endswith("/chat/completions"):
        return base
    return f"{base}/chat/completions"


def count_tokens(text, model=None):
    if not text:
        return 0
    try:
        if TIKTOKEN_AVAILABLE:
            enc = tiktoken.encoding_for_model(model)
            tokens = enc.encode(text)
            return len(tokens)
        else:
            # 本地实现：简单地按照字符数估算token数
            # 平均来说，1个token约等于4个字符
            return len(text) // 4
    except Exception:
        # 如果tiktoken初始化失败（如网络问题），使用本地估算
        # 简化错误处理，不输出日志
        return len(text) // 4


def call_model_checked(model, prompt, auth_token=_API_TOKEN, conversation_log=None):
    max_retries = _LLM_MAX_RETRIES
    # 调用大模型 API
    endpoint_url = _get_api_url()
    _log.debug(f"使用API URL: {endpoint_url}")

    for i in range(max_retries):
        try:
            # 构建请求头
            headers = {"Content-Type": "application/json", "Authorization": f"Bearer {auth_token}"}

            # 构建请求体（标准 Chat Completions 接口格式）
            payload = {
                "model": model,
                "messages": [{"role": "user", "content": prompt}],
                "temperature": 0,
                "max_tokens": _LLM_MAX_COMPLETION_LENGTH,  # 添加max_tokens限制，确保返回足够的内容
            }

            # 发送请求，添加SSL验证选项
            import requests

            response = requests.post(
                url=endpoint_url,
                headers=headers,
                json=payload,
                timeout=_LLM_TIMEOUT,
                verify=_VERIFY_SSL,
            )

            if response.status_code == 200:
                result = response.json()

                if "choices" in result and len(result["choices"]) > 0:
                    # 从choices中提取文本结果
                    message = result["choices"][0].get("message", {})
                    content = message.get("content", "")
                    if not content:
                        content = str(result)
                    return content, "stop"
                else:
                    _log.info(f"警告: 响应中没有choices字段，响应内容: {result}")
                    return "Error: Invalid response format", "error"
            else:
                _log.info(f"错误: API返回状态码 {response.status_code}")
                _log.info(f"响应内容: {response.text}")
                return f"Error: API returned status code {response.status_code}", "error"

        except Exception as e:
            # 减少不必要的日志输出
            if i == max_retries - 1:
                # 只在最后一次重试失败时记录错误
                logging.error(f"API调用失败: {e}")
            if i < max_retries - 1:
                time.sleep(1)  # Wait for 1秒 before retrying
            else:
                return "Error", "error"

    return "Error", "error"  # 兜底返回，确保所有路径都有返回值


def call_model_sync(model, prompt, auth_token=_API_TOKEN, conversation_log=None):
    max_retries = _LLM_MAX_RETRIES
    # 调用大模型 API
    endpoint_url = _get_api_url()
    _log.debug(f"使用API URL: {endpoint_url}")

    for i in range(max_retries):
        try:
            # 构建请求头
            headers = {"Content-Type": "application/json", "Authorization": f"Bearer {auth_token}"}

            # 构建请求体（标准 Chat Completions 接口格式）
            payload = {
                "model": model,
                "messages": [{"role": "user", "content": prompt}],
                "temperature": 0,
                "max_tokens": _LLM_MAX_COMPLETION_LENGTH,  # 添加max_tokens限制，确保返回足够的内容
            }

            # 发送请求，添加SSL验证选项
            import requests

            response = requests.post(
                url=endpoint_url,
                headers=headers,
                json=payload,
                timeout=_LLM_TIMEOUT,
                verify=_VERIFY_SSL,
            )

            if response.status_code == 200:
                result = response.json()
                if "choices" in result and len(result["choices"]) > 0:
                    # 从choices中提取文本结果
                    message = result["choices"][0].get("message", {})
                    content = message.get("content", "")
                    if not content:
                        content = str(result)
                    return content
                else:
                    return "Error: Invalid response format"
            else:
                return f"Error: API returned status code {response.status_code}"
        except Exception as e:
            # 减少不必要的日志输出
            if i == max_retries - 1:
                # 只在最后一次重试失败时记录错误
                logging.error(f"API调用失败: {e}")
            if i < max_retries - 1:
                time.sleep(1)  # Wait for 1秒 before retrying
            else:
                return "Error"

    return "Error"  # 兜底返回


async def call_model(model, prompt, auth_token=_API_TOKEN):
    max_retries = _LLM_MAX_RETRIES
    endpoint_url = _get_api_url()
    _log.debug(f"使用API URL: {endpoint_url}")

    for i in range(max_retries):
        try:
            # 优先使用同步 API（requests），aiohttp 作为 fallback
            try:
                # 在线程池中运行同步请求，避免阻塞事件循环
                loop = asyncio.get_running_loop()
                content = await loop.run_in_executor(None, call_model_sync, model, prompt, auth_token)
                return content
            except Exception:
                pass  # fallback to aiohttp

            # fallback: 尝试使用 aiohttp
            try:
                import aiohttp

                headers = {"Content-Type": "application/json", "Authorization": f"Bearer {auth_token}"}
                payload = {
                    "model": model,
                    "messages": [{"role": "user", "content": prompt}],
                    "temperature": 0,
                    "max_tokens": _LLM_MAX_COMPLETION_LENGTH,
                }
                connector = aiohttp.TCPConnector(ssl=False)
                async with aiohttp.ClientSession(connector=connector) as session:
                    async with session.post(
                        url=endpoint_url,
                        headers=headers,
                        json=payload,
                        timeout=aiohttp.ClientTimeout(total=_LLM_TIMEOUT),
                    ) as response:
                        if response.status == 200:
                            result = await response.json()
                            if "choices" in result and len(result["choices"]) > 0:
                                message = result["choices"][0].get("message", {})
                                content = message.get("content", "")
                                return content if content else str(result)
                            return "Error: Invalid response format"
                        return f"Error: API returned status code {response.status}"
            except ImportError:
                _log.info("aiohttp 模块不可用，使用同步 API 调用")
                content = call_model_sync(model, prompt, auth_token)
                return content
        except Exception as e:
            if i == max_retries - 1:
                logging.error(f"API调用失败: {e}")
            if i < max_retries - 1:
                await asyncio.sleep(1)
            else:
                return "Error"


def parse_json_block(response):
    start_idx = response.find("```json")
    if start_idx != -1:
        start_idx += 7
        response = response[start_idx:]

    end_idx = response.rfind("```")
    if end_idx != -1:
        response = response[:end_idx]

    json_content = response.strip()
    return json_content


def extract_json(content):
    try:
        # Check if content is empty or None
        if not content or content.strip() == "":
            return {}

        # First, try to extract JSON enclosed within ```json and ```
        start_idx = content.find("```json")
        if start_idx != -1:
            start_idx += 7  # Adjust index to start after the delimiter
            end_idx = content.rfind("```")
            json_content = content[start_idx:end_idx].strip()
        else:
            # If no delimiters, assume entire content could be JSON
            json_content = content.strip()

        # Check if json_content is empty after extraction
        if not json_content:
            return {}

        # Clean up common issues that might cause parsing errors
        json_content = json_content.replace("None", "null")  # Replace Python None with JSON null
        json_content = json_content.replace("\n", " ").replace("\r", " ")  # Remove newlines
        json_content = " ".join(json_content.split())  # Normalize whitespace

        # Attempt to parse and return the JSON object
        return json.loads(json_content)
    except json.JSONDecodeError:
        # 简化JSON解析错误处理，直接返回空字典
        return {}
    except Exception:
        # 简化其他异常处理，直接返回空字典
        return {}


def assign_node_ids(data, node_id=0):
    if isinstance(data, dict):
        data["node_id"] = str(node_id).zfill(4)
        node_id += 1
        for key in list(data.keys()):
            if "nodes" in key:
                node_id = assign_node_ids(data[key], node_id)
    elif isinstance(data, list):
        for index, _ in enumerate(data):
            node_id = assign_node_ids(data[index], node_id)
    return node_id


def collect_nodes(structure):
    if isinstance(structure, dict):
        structure_node = copy.deepcopy(structure)
        structure_node.pop("nodes", None)
        nodes = [structure_node]
        for key in list(structure.keys()):
            if "nodes" in key:
                nodes.extend(collect_nodes(structure[key]))
        return nodes
    elif isinstance(structure, list):
        nodes = []
        for item in structure:
            nodes.extend(collect_nodes(item))
        return nodes
    return []  # 非预期类型，返回空列表


def flatten_structure(structure):
    if isinstance(structure, dict):
        nodes = []
        nodes.append(structure)
        if "nodes" in structure:
            nodes.extend(flatten_structure(structure["nodes"]))
        return nodes
    elif isinstance(structure, list):
        nodes = []
        for item in structure:
            nodes.extend(flatten_structure(item))
        return nodes
    return []  # 非预期类型，返回空列表


def collect_leaf_nodes(structure):
    if isinstance(structure, dict):
        if not structure["nodes"]:
            structure_node = copy.deepcopy(structure)
            structure_node.pop("nodes", None)
            return [structure_node]
        else:
            leaf_nodes = []
            for key in list(structure.keys()):
                if "nodes" in key:
                    leaf_nodes.extend(collect_leaf_nodes(structure[key]))
            return leaf_nodes
    elif isinstance(structure, list):
        leaf_nodes = []
        for item in structure:
            leaf_nodes.extend(collect_leaf_nodes(item))
        return leaf_nodes
    return []  # 非预期类型，返回空列表


def is_leaf_node(data, node_id):
    # Helper function to find the node by its node_id

    def find_node(data, node_id):
        if isinstance(data, dict):
            if data.get("node_id") == node_id:
                return data
            for key in data.keys():
                if "nodes" in key:
                    result = find_node(data[key], node_id)
                    if result:
                        return result
        elif isinstance(data, list):
            for item in data:
                result = find_node(item, node_id)
                if result:
                    return result
        return None

    # Find the node with the given node_id
    node = find_node(data, node_id)

    # Check if the node is a leaf node
    if node and not node.get("nodes"):
        return True
    return False


def get_last_node(structure):
    return structure[-1]


def read_pdf_pages(pdf_path):
    pdf_reader = PyPDF2.PdfReader(pdf_path)
    # return text not list
    text = ""
    for page_num, page in enumerate(pdf_reader.pages):
        page = pdf_reader.pages[page_num]
        text += page.extract_text()
    return text


def get_pdf_title(pdf_path):
    pdf_reader = PyPDF2.PdfReader(pdf_path)
    meta = pdf_reader.metadata
    title = meta.title if meta and meta.title else "Untitled"
    return title


def get_text_of_pages(pdf_path, start_page, end_page, tag=True):
    pdf_reader = PyPDF2.PdfReader(pdf_path)
    text = ""
    for page_num in range(start_page - 1, end_page):
        page = pdf_reader.pages[page_num]
        page_text = page.extract_text()
        if tag:
            text += f"<start_index_{page_num + 1}>\n{page_text}\n<end_index_{page_num + 1}>\n"
        else:
            text += page_text
    return text


def get_first_start_page_from_text(text):
    start_page = -1
    start_page_match = re.search(r"<start_index_(\d+)>", text)
    if start_page_match:
        start_page = int(start_page_match.group(1))
    return start_page


def get_last_start_page_from_text(text):
    start_page = -1
    # Find all matches of start_index tags
    start_page_matches = re.finditer(r"<start_index_(\d+)>", text)
    # Convert iterator to list and get the last match if any exist
    matches_list = list(start_page_matches)
    if matches_list:
        start_page = int(matches_list[-1].group(1))
    return start_page


def clean_filename(filename, replacement="-"):
    # In Linux, only '/' and '\0' (null) are invalid in filenames.
    # Null can't be represented in strings, so we only handle '/'.
    return filename.replace("/", replacement)


def read_doc_title(pdf_path):
    # Extract PDF name
    if isinstance(pdf_path, str):
        pdf_name = os.path.basename(pdf_path)
    elif isinstance(pdf_path, BytesIO):
        pdf_reader = PyPDF2.PdfReader(pdf_path)
        meta = pdf_reader.metadata
        pdf_name = meta.title if meta and meta.title else "Untitled"
        pdf_name = clean_filename(pdf_name)
    return pdf_name


class LogCollector:
    def __init__(self, file_path):
        # Extract PDF name for logger name
        pdf_name = read_doc_title(file_path)

        current_time = datetime.now(tz=timezone.utc).strftime("%Y%m%d_%H%M%S")
        self.filename = f"{pdf_name}_{current_time}.json"
        # 默认仅内存缓存；仅当显式开启 ENABLE_LOG_FILE 时才落盘，避免自动写文件
        self._enable_file = os.getenv("ENABLE_LOG_FILE", "false").lower() in ("true", "1", "yes")
        if self._enable_file:
            os.makedirs("./logs", exist_ok=True)
        # Initialize empty list to store all messages
        self.log_data = []

    def log(self, level, message, **kwargs):
        if isinstance(message, dict):
            self.log_data.append(message)
        else:
            self.log_data.append({"message": message})
        # Add new message to the log data

        # 仅在显式开启落盘时写文件（debug-only）
        if self._enable_file:
            with open(self._filepath(), "w") as f:
                json.dump(self.log_data, f, indent=2)

    def info(self, message, **kwargs):
        self.log("INFO", message, **kwargs)

    def warning(self, message, **kwargs):
        self.log("WARNING", message, **kwargs)

    def error(self, message, **kwargs):
        self.log("ERROR", message, **kwargs)

    def debug(self, message, **kwargs):
        self.log("DEBUG", message, **kwargs)

    def exception(self, message, **kwargs):
        kwargs["exception"] = True
        self.log("ERROR", message, **kwargs)

    def _filepath(self):
        return os.path.join("logs", self.filename)


def nest_structure(data):

    def get_parent_structure(structure):
        """Helper function to get the parent structure code"""
        if not structure:
            return None
        parts = str(structure).split(".")
        return ".".join(parts[:-1]) if len(parts) > 1 else None

    # First pass: Create nodes and track parent - child relationships
    nodes = {}
    root_nodes = []

    for item in data:
        structure = item.get("structure")
        node = {
            "title": item.get("title"),
            "start_index": item.get("start_index"),
            "end_index": item.get("end_index"),
            "nodes": [],
        }

        nodes[structure] = node

        # Find parent
        parent_structure = get_parent_structure(structure)

        if parent_structure:
            # Add as child to parent if parent exists
            if parent_structure in nodes:
                nodes[parent_structure]["nodes"].append(node)
            else:
                root_nodes.append(node)
        else:
            # No parent, this is a root node
            root_nodes.append(node)

    # Helper function to clean empty children arrays

    def clean_node(node):
        if not node["nodes"]:
            del node["nodes"]
        else:
            for child in node["nodes"]:
                clean_node(child)
        return node

    # Clean and return the tree
    return [clean_node(node) for node in root_nodes]


def insert_preface(data):
    if not isinstance(data, list) or not data:
        return data

    if data[0]["physical_index"] is not None and data[0]["physical_index"] > 1:
        preface_node = {
            "structure": "0",
            "title": "Preface",
            "physical_index": 1,
        }
        data.insert(0, preface_node)
    return data


def tokenize_pages(pdf_path, model=None, pdf_parser="PyPDF2"):
    try:
        if TIKTOKEN_AVAILABLE:
            enc = tiktoken.encoding_for_model(model)

            def count_page_tokens(text):
                return len(enc.encode(text))
        else:

            def count_page_tokens(text):
                # 本地实现：简单地按照字符数估算token数
                return len(text) // 4
    except Exception:
        # 如果tiktoken初始化失败（如网络问题），使用本地估算
        # 简化错误处理，不输出日志

        def count_page_tokens(text):
            return len(text) // 4

    if pdf_parser == "PyPDF2":
        pdf_reader = PyPDF2.PdfReader(pdf_path)
        page_list = []
        for page_num, page in enumerate(pdf_reader.pages):
            page_text = page.extract_text()
            token_length = count_page_tokens(page_text)
            page_list.append((page_text, token_length))
        return page_list
    elif pdf_parser == "PyMuPDF":
        if isinstance(pdf_path, BytesIO):
            pdf_stream = pdf_path
            doc = pymupdf.open(stream=pdf_stream, filetype="pdf")
        elif isinstance(pdf_path, str) and os.path.isfile(pdf_path) and pdf_path.lower().endswith(".pdf"):
            doc = pymupdf.open(pdf_path)

        page_list = []
        for page in doc:
            page_text = page.get_text()
            token_length = count_page_tokens(page_text)
            page_list.append((page_text, token_length))
        doc.close()
        return page_list
    else:
        raise ValueError(f"Unsupported PDF parser: {pdf_parser}")


def get_text_of_pdf_pages(pdf_pages, start_page, end_page):
    text = ""
    for page_num in range(start_page - 1, end_page):
        text += pdf_pages[page_num][0]
    return text


def get_text_of_pdf_pages_with_labels(pdf_pages, start_page, end_page):
    text = ""
    for page_num in range(start_page - 1, end_page):
        text += f"<physical_index_{page_num + 1}>\n{pdf_pages[page_num][0]}\n<physical_index_{page_num + 1}>\n"
    return text


def get_number_of_pages(pdf_path):
    pdf_reader = PyPDF2.PdfReader(pdf_path)
    num = len(pdf_reader.pages)
    return num


def finalize_structure(structure, end_physical_index):
    # First convert page_number to start_index in flat list
    for i, item in enumerate(structure):
        item["start_index"] = item.get("physical_index")
        if i < len(structure) - 1:
            if structure[i + 1].get("appear_start") == "yes":
                item["end_index"] = structure[i + 1]["physical_index"] - 1
            else:
                item["end_index"] = structure[i + 1]["physical_index"]
        else:
            item["end_index"] = end_physical_index
    tree = nest_structure(structure)
    if len(tree) != 0:
        return tree
    else:
        # remove appear_start
        for node in structure:
            node.pop("appear_start", None)
            node.pop("physical_index", None)
        return structure


def clean_structure_post(data):
    if isinstance(data, dict):
        data.pop("page_number", None)
        data.pop("start_index", None)
        data.pop("end_index", None)
        if "nodes" in data:
            clean_structure_post(data["nodes"])
    elif isinstance(data, list):
        for section in data:
            clean_structure_post(section)
    return data


def drop_keys(data, keys=None):
    if keys is None:
        keys = []


def drop_keys(data, fields=None):
    if fields is None:
        fields = ["text"]
    if isinstance(data, dict):
        return {k: drop_keys(v, fields) for k, v in data.items() if k not in fields}
    elif isinstance(data, list):
        return [drop_keys(item, fields) for item in data]
    return data


def print_outline(tree, indent=0):
    for node in tree:
        _log.info("  " * indent + node["title"])
        if node.get("nodes"):
            print_outline(node["nodes"], indent + 1)


def dump_json(data, max_len=40, indent=2):

    def simplify_data(obj):
        if isinstance(obj, dict):
            return {k: simplify_data(v) for k, v in obj.items()}
        elif isinstance(obj, list):
            return [simplify_data(item) for item in obj]
        elif isinstance(obj, str) and len(obj) > max_len:
            return obj[:max_len] + "..."
        else:
            return obj

    simplified = simplify_data(data)
    _log.info(json.dumps(simplified, indent=indent, ensure_ascii=False))


def strip_node_content(data):
    if isinstance(data, dict):
        data.pop("text", None)
        if "nodes" in data:
            strip_node_content(data["nodes"])
    elif isinstance(data, list):
        for item in data:
            strip_node_content(item)
    return data


def verify_token_budget(structure, limit=110000):
    node_list = flatten_structure(structure)
    for node in node_list:
        num_tokens = count_tokens(node["text"], model="gpt-4o")
        if num_tokens > limit:
            _log.info(f"Node ID: {node['node_id']} has {num_tokens} tokens")
            _log.info("Start Index: ", node["start_index"])
            _log.info("End Index: ", node["end_index"])
            _log.info("Title: ", node["title"])
            _log.info("\n")


def normalize_page_numbers(data):
    if isinstance(data, list):
        for i, _ in enumerate(data):
            # Check if item is a dictionary and has 'physical_index' key
            if isinstance(data[i], dict) and "physical_index" in data[i]:
                if isinstance(data[i]["physical_index"], str):
                    if data[i]["physical_index"].startswith("<physical_index_"):
                        data[i]["physical_index"] = int(data[i]["physical_index"].split("_")[-1].rstrip(">").strip())
                    elif data[i]["physical_index"].startswith("physical_index_"):
                        data[i]["physical_index"] = int(data[i]["physical_index"].split("_")[-1].strip())
    elif isinstance(data, str):
        if data.startswith("<physical_index_"):
            data = int(data.split("_")[-1].rstrip(">").strip())
        elif data.startswith("physical_index_"):
            data = int(data.split("_")[-1].strip())
        # Check data is int
        if isinstance(data, int):
            return data
        else:
            return None
    return data


def convert_page_to_int(data):
    for item in data:
        if "page" in item and isinstance(item["page"], str):
            try:
                item["page"] = int(item["page"])
            except ValueError:
                # Keep original value if conversion fails
                pass
    return data


def attach_node_content(node, pdf_pages):
    if isinstance(node, dict):
        start_page = node.get("start_index")
        end_page = node.get("end_index")
        node["text"] = get_text_of_pdf_pages(pdf_pages, start_page, end_page)
        if "nodes" in node:
            attach_node_content(node["nodes"], pdf_pages)
    elif isinstance(node, list):
        for index, _ in enumerate(node):
            attach_node_content(node[index], pdf_pages)


def attach_node_content_labeled(node, pdf_pages):
    if isinstance(node, dict):
        start_page = node.get("start_index")
        end_page = node.get("end_index")
        node["text"] = get_text_of_pdf_pages_with_labels(pdf_pages, start_page, end_page)
        if "nodes" in node:
            attach_node_content_labeled(node["nodes"], pdf_pages)
    elif isinstance(node, list):
        for index, _ in enumerate(node):
            attach_node_content_labeled(node[index], pdf_pages)


async def summarize_single_node(node, model=None):
    prompt = f"""You are given a part of a document,
    your task is to generate a description of the partial document about what are main points covered in the\
        partial document.

    Partial Document Text: {node["text"]}

    Directly return the description, do not include any other text.
    必须用简体中文回答
    """
    response = await call_model(model, prompt)
    return response


async def generate_node_summaries(structure, model=None):
    nodes = flatten_structure(structure)
    tasks = [summarize_single_node(node, model=model) for node in nodes]
    summaries = await asyncio.gather(*tasks)

    for node, summary in zip(nodes, summaries):
        node["summary"] = summary
    return structure


def prepare_desc_input(structure):
    """
    Create a clean structure for document description generation,
    excluding unnecessary fields like 'text'.
    """
    if isinstance(structure, dict):
        clean_node = {}
        # Only include essential fields for description
        for key in ["title", "node_id", "summary", "prefix_summary"]:
            if key in structure:
                clean_node[key] = structure[key]

        # Recursively process child nodes
        if "nodes" in structure and structure["nodes"]:
            clean_node["nodes"] = prepare_desc_input(structure["nodes"])

        return clean_node
    elif isinstance(structure, list):
        return [prepare_desc_input(item) for item in structure]
    else:
        return structure


def describe_document(structure, model=None):
    prompt = f"""Your are an expert in generating descriptions for a document.
    You are given a structure of a document. Your task is to generate a one - sentence description for the\
        document, which makes it easy to distinguish the document from other documents.

    Document Structure: {structure}

    Directly return the description, do not include any other text.
    必须用简体中文回答
    """
    response = call_model_sync(model, prompt)
    return response


def reorder_dict(data, key_order):
    if not key_order:
        return data
    return {key: data[key] for key in key_order if key in data}


def reorder_fields(structure, order=None):
    if not order:
        return structure
    if isinstance(structure, dict):
        if "nodes" in structure:
            structure["nodes"] = reorder_fields(structure["nodes"], order)
        if not structure.get("nodes"):
            structure.pop("nodes", None)
        structure = reorder_dict(structure, order)
    elif isinstance(structure, list):
        structure = [reorder_fields(item, order) for item in structure]
    return structure


class Settings:
    def __init__(self, default_path: str = None):
        if default_path is None:
            default_path = Path(__file__).parent / "config.yaml"
        self._default_dict = self._load_yaml(default_path)

    @staticmethod
    def _load_yaml(path):
        with open(path, encoding="utf-8") as f:
            return yaml.safe_load(f) or {}

    def _validate_keys(self, user_dict):
        unknown_keys = set(user_dict) - set(self._default_dict)
        if unknown_keys:
            raise ValueError(f"Unknown config keys: {unknown_keys}")

    def load(self, user_opt=None) -> config:
        """
        Load the configuration, merging user options with default values.
        """
        if user_opt is None:
            user_dict = {}
        elif isinstance(user_opt, config):
            user_dict = vars(user_opt)
        elif isinstance(user_opt, dict):
            user_dict = user_opt
        else:
            raise TypeError("user_opt must be dict, config(SimpleNamespace) or None")

        self._validate_keys(user_dict)
        merged = {**self._default_dict, **user_dict}
        return config(**merged)
