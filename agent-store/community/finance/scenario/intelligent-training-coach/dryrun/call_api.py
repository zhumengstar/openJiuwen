"""智能培训教练 — 云平台工作流对话 API 客户端。"""
# 标准库
import importlib.util
import json
import logging
import os
import re
import sys
import time
import threading
import warnings
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional

# 第三方库
import requests
from urllib3.exceptions import InsecureRequestWarning

logger = logging.getLogger(__name__)

# SSL 证书校验：生产环境应设置 VERIFY_SSL=true
VERIFY_SSL = os.environ.get('VERIFY_SSL', 'false').lower() == 'true'



@dataclass
class ConversationClientInitParams:
    api_url: str = ""
    domain_name: str = None
    username: str = None
    password: str = None
    project_name: str = "cn-north-4"
    skip_init: bool = False
    iam_auth_url: str = ""


class TokenAcquisitionError(RuntimeError):
    """IAM Token 获取失败（认证配置无效或上游不可用）。"""


# 设置标准输出编码为UTF-8
if hasattr(sys.stdout, 'reconfigure'):
    sys.stdout.reconfigure(encoding='utf-8')

# 导入加密配置数据库（同目录模块；失败时走 importlib，不改 sys.path）
try:
    from db_helper import db_get_config
except ImportError:
    _db_path = Path(__file__).resolve().parent / "db_helper.py"
    if _db_path.is_file():
        _spec = importlib.util.spec_from_file_location("db_helper", _db_path)
        if _spec is None or _spec.loader is None:
            db_get_config = None
        else:
            _mod = importlib.util.module_from_spec(_spec)
            _spec.loader.exec_module(_mod)
            db_get_config = _mod.db_get_config
    else:
        db_get_config = None


@dataclass
class MessageParams:
    """对话请求参数封装（G.FNM.03: 参数过多时用dataclass封装）"""
    query: str
    customer: str = "客户甲"
    file: Optional[str] = None
    keypoints: Optional[Any] = None
    stage: Optional[str] = None
    diag_history: Optional[Any] = None
    stage_feedback: Optional[Any] = None
    product_name: Optional[str] = None
    cancel_exam: Optional[Any] = None
    knowledge_id: Optional[str] = None
    stage_keypoint: Optional[Any] = None
    stage_history: Optional[Any] = None
    stage_name: Optional[str] = None


class ConversationClient:
    """云平台工作流对话客户端，用于发送对话请求"""

    def __init__(self, *args, **kwargs):
        if len(args) == 1 and isinstance(args[0], ConversationClientInitParams) and not kwargs:
            p = args[0]
        else:
            _fields = ("api_url", "domain_name", "username", "password", "project_name", "skip_init", "iam_auth_url")
            merged = {_fields[i]: args[i] for i in range(len(args))}
            merged.update(kwargs)
            p = ConversationClientInitParams(
                **{
                    k: v
                    for k, v in merged.items()
                    if k in ConversationClientInitParams.__dataclass_fields__
                }
            )
        api_url = p.api_url
        domain_name = p.domain_name
        username = p.username
        password = p.password
        project_name = p.project_name
        iam_auth_url = p.iam_auth_url
        skip_init = p.skip_init
        # proxy=None,  # 代理配置已移至环境变量
        """
        初始化客户端

        :param api_url: 工作流API的完整URL
        :param domain_name: IAM域名称（从环境变量读取）
        :param username: IAM用户名（从环境变量读取）
        :param password: IAM密码（从环境变量读取）
        :param project_name: 项目区域（默认：cn-north-4）
        """
        # # 基础配置
        # self.proxy = proxy.strip() if proxy else None
        # # 构建代理字典
        # self.proxies = None
        # if self.proxy:
        #     self.proxies = {
        #         'http': self.proxy,
        #         'https': self.proxy
        #     }
        #     print(f"使用代理: {self.proxy}")

        self.api_url = api_url
        self.iam_auth_url = iam_auth_url
        self.iam_config = {
            "domain_name": domain_name or (db_get_config('IAM_DOMAIN_NAME') if db_get_config else '') or '',
            "username": username or (db_get_config('IAM_USERNAME') if db_get_config else '') or '',
            "password": password or (db_get_config('IAM_PASSWORD') if db_get_config else '') or '',
            "project_name": project_name or (db_get_config('IAM_PROJECT_NAME') if db_get_config else '') or 'cn-north-4'
        }

        # 初始化状态
        self.token = None  # 缓存的Token
        self.headers = None  # 请求头
        self._token_time = None  # Token获取时间，用于TTL预刷新
        self.headers_provider = None  # 外部headers提供函数（如default_client.get_headers）
        self._refresh_lock = threading.Lock()  # Token刷新锁，防止并发刷新

        # 屏蔽HTTPS警告
        warnings.simplefilter('ignore', InsecureRequestWarning)

        # 初始化连接（获取Token并设置请求头）
        if not skip_init:
            self._initialize_connection()

    @classmethod
    def create_with_headers(cls, api_url, headers):
        """使用已有headers创建client，跳过Token获取（避免重复获取Token导致header过大）"""
        client = cls.__new__(cls)
        client.api_url = api_url
        client.iam_auth_url = ""
        client.iam_config = None
        client.token = None
        client.headers = headers
        client._token_time = None
        client.headers_provider = None
        client._refresh_lock = threading.Lock()
        warnings.simplefilter('ignore', InsecureRequestWarning)
        return client

    def _initialize_connection(self):
        """初始化连接：获取Token并设置请求头"""
        # 获取IAM Token
        token = self.get_token()
        if not token:
            raise TokenAcquisitionError("Token获取失败，请检查认证配置")

        # 设置请求头
        self.headers = {
            "Content-Type": "application/json",
            "X-Auth-Token": token
        }
        self._token_time = time.time()

    # Token 有效期 24h，提前 1h 刷新留缓冲窗口
    _TOKEN_REFRESH_SECONDS = 23 * 3600

    def get_headers(self):
        """获取有效headers，Token过期则自动刷新（TTL 23h预刷新）"""
        if self.headers_provider is not None:
            return self.headers_provider()
        # 仅当之前初始化过（_token_time不为None）且token过期时才刷新，
        # 避免非鉴权场景（skip_init=True且手动设置headers）误触发token获取
        if self._token_time is not None and (time.time() - self._token_time > self._TOKEN_REFRESH_SECONDS):
            with self._refresh_lock:
                # double-check：持锁后再次确认，避免多个线程重复刷新
                if time.time() - self._token_time > self._TOKEN_REFRESH_SECONDS:
                    try:
                        self._initialize_connection()
                    except TokenAcquisitionError:
                        logger.error("Token刷新失败，继续使用旧Token（剩余缓冲期内仍有效）")
                        return self.headers
        return self.headers

    def get_token(self):
        """获取IAM认证Token"""
        # 认证URL从配置文件读取，未配置则按region构造默认华为云端点
        if self.iam_auth_url:
            auth_url = self.iam_auth_url
        else:
            auth_url = "https://iam.<REGION>.example-cloud.com/v3/auth/tokens"
        payload = {
            "auth": {
                "identity": {
                    "methods": ["password"],
                    "password": {
                        "user": {
                            "domain": {"name": self.iam_config["domain_name"]},
                            "name": self.iam_config["username"],
                            "password": self.iam_config["password"]
                        }
                    }
                },
                "scope": {
                    "project": {
                        "name": self.iam_config["project_name"],
                        "domain": {"name": self.iam_config["domain_name"]}
                    }
                }
            }
        }

        try:
            resp = requests.post(
                auth_url,
                json=payload,
                headers={'Content-Type': 'application/json'},
                verify=VERIFY_SSL,
                timeout=30,
                proxies={"http": None, "https": None}
                # proxies=self.proxies
            )
            resp.raise_for_status()
            token = resp.headers.get("X-Subject-Token")
            return token if token and len(token) > 100 else None
        except Exception as e:
            logger.error(f"❌ Token获取失败：{str(e)}")
            return None

    def send_message_with_payload(self, payload):
        """
        发送对话请求（通用方法）

        :param payload: 请求参数字典，格式为 {"inputs": {...}}
        :return: 响应内容（字典格式）或None（失败时）

        示例：
        payload = {
            "inputs": {
                "query": "你好",
                "customer": "客户甲",
                "file": "obs_url",
                "Keypoint": "keypoints_string",
                "stage": "寒暄"
            }
        }
        response = client.send_message_with_payload(payload)
        """

        try:
            logger.info(f"\n🚀 开始发送POST请求...")
            logger.info(f"📍 API URL: {self.api_url}")

            response = requests.post(
                url=self.api_url,
                headers=self.get_headers(),
                json=payload,
                verify=VERIFY_SSL,
                timeout=60,
                proxies={"http": None, "https": None}
            )

            logger.info(f"✅ POST请求完成")
            logger.info(f"📊 响应状态码: {response.status_code}")

            logger.info(f"📝 响应内容长度: {len(response.content)}")

            try:
                response_text = response.content.decode('utf-8')
                logger.info(f"📝 响应文本长度: {len(response_text)}")
                logger.info(f"📝 响应文本前500字符: {response_text[:500]}")
            except Exception as e:
                logger.warning(f"⚠️ 响应内容解码失败: {str(e)}")
                response_text = response.content.decode('utf-8', errors='ignore')
                logger.info(f"📝 响应文本长度（忽略错误）: {len(response_text)}")
                logger.info(f"📝 响应文本前500字符（忽略错误）: {response_text[:500]}")

            logger.info(f"\n📤 发送的请求体（简化）：")
            if 'inputs' in payload:
                inputs = payload['inputs']
                logger.info(f"- query: {inputs.get('query', 'N/A')}")
                logger.info(f"- customer: {inputs.get('customer', 'N/A')}")
                if 'Keypoint' in inputs:
                    logger.info(f"- Keypoint长度: {len(inputs['Keypoint'])}")
                if 'diag_history' in inputs:
                    logger.info(f"- diag_history长度: {len(inputs['diag_history'])}")
                if 'stage_keypoint' in inputs:
                    logger.info(f"- stage_keypoint长度: {len(inputs['stage_keypoint'])}")
                if 'stage_history' in inputs:
                    logger.info(f"- stage_history长度: {len(inputs['stage_history'])}")
                if 'stage' in inputs:
                    logger.info(f"- stage: {inputs['stage']}")
                if 'stage_name' in inputs:
                    logger.info(f"- stage_name: {inputs['stage_name']}")

            logger.info(f"🔍 准备解析响应...")

            if response.status_code == 200:
                logger.info(f"✅ 响应状态码为200，开始解析...")

                response_lines = response_text.strip().split('\n')
                logger.info(f"📊 响应行数: {len(response_lines)}")

                parsed_responses = []
                for i, line in enumerate(response_lines):
                    if line.startswith('data:'):
                        try:
                            json_part = line[5:]
                            parsed_line = json.loads(json_part)
                            parsed_responses.append(parsed_line)
                            logger.info(f"✅ 成功解析第{i+1}行")
                        except json.JSONDecodeError as e:
                            logger.warning(f"⚠️ 无法解析第{i+1}行: {str(e)}")

                logger.info(f"📊 解析到 {len(parsed_responses)} 条响应")

                for i, resp in enumerate(parsed_responses):
                    if 'data' in resp and 'outputs' in resp['data']:
                        outputs = resp['data']['outputs']
                        logger.info(f"✅ 找到outputs在第{i+1}条响应中")

                        if 'responseContent' in outputs:
                            response_content = outputs['responseContent']
                            logger.info(f"📝 responseContent长度: {len(response_content)}")
                            # 添加类型检查，确保response_content是字符串
                            if isinstance(response_content, str):
                                logger.info(f"📝 responseContent内容: {response_content[:200]}")
                            else:
                                logger.warning(f"⚠️ responseContent类型异常: {type(response_content)}")
                                logger.info(f"📝 responseContent完整内容: {response_content}")

                            # 尝试解析 responseContent
                            # 可能包含多个 JSON 对象，如：{...} {...}
                            try:
                                # 先尝试直接解析单个 JSON
                                parsed_content = json.loads(response_content.strip())
                                logger.info(f"✅ responseContent解析成功（单个JSON）")
                                return parsed_content
                            except json.JSONDecodeError as e:
                                logger.warning(f"⚠️ responseContent不是单个JSON，尝试解析多个JSON对象")

                                # 尝试提取所有 JSON 对象
                                json_objects = []

                                # 使用正则表达式找到所有 {...} 模式
                                # 匹配完整的 JSON 对象（处理嵌套括号）
                                i = 0
                                content_length = len(response_content)

                                while i < content_length:
                                    if response_content[i] == '{':
                                        # 找到 JSON 对象开始
                                        bracket_count = 0
                                        start_pos = i

                                        # 计算括号匹配
                                        for j in range(i, content_length):
                                            if response_content[j] == '{':
                                                bracket_count += 1
                                            elif response_content[j] == '}':
                                                bracket_count -= 1
                                                if bracket_count == 0:
                                                    # 找到完整的 JSON 对象
                                                    json_str = response_content[start_pos:j + 1]
                                                    try:
                                                        json_obj = json.loads(json_str)
                                                        json_objects.append(json_obj)
                                                        logger.info(f"✅ 成功解析第{len(json_objects)}个JSON对象")
                                                        # 更新 i 的位置，跳过已处理的 JSON 部分
                                                        i = j + 1
                                                        break
                                                    except json.JSONDecodeError as parse_err:
                                                        logger.warning(f"⚠️ JSON对象解析失败: {parse_err}")
                                                        i += 1
                                                        break
                                        else:
                                            i += 1
                                            continue
                                    else:
                                        i += 1

                                logger.info(f"📊 解析到 {len(json_objects)} 个JSON对象")

                                # 合并所有 JSON 对象的字段
                                if json_objects:
                                    merged_result = {}
                                    for obj in json_objects:
                                        for key, value in obj.items():
                                            merged_result[key] = value

                                    logger.info(f"✅ 合并后的结果: {merged_result}")
                                    return merged_result
                                else:
                                    # 如果没有找到任何 JSON 对象，返回原始内容
                                    logger.warning(f"⚠️ 未找到任何JSON对象，返回原始内容")
                                    return {"reply": response_content.strip()}

                logger.warning(f"⚠️ 未找到有效的outputs数据")
                return None
            else:
                logger.error(f"❌ 响应状态码不为200: {response.status_code}")
                logger.info(f"📝 响应内容: {response_text}")
                return None

        except requests.exceptions.Timeout:
            logger.error(f"❌ 请求超时")
            return None
        except requests.exceptions.ConnectionError as e:
            logger.error(f"❌ 连接错误: {str(e)}")
            return None
        except Exception as e:
            logger.error(f"❌ 发送请求时发生错误: {str(e)}")
            logger.info(f"Exception detail: {e}")
            return None

    def send_message(self, params: "MessageParams"):
        """
        发送对话请求

        :param params: MessageParams封装的请求参数
        :return: 响应内容（字典格式）或None（失败时）
        """

        payload = self.build_payload(params)

        return self.send_message_with_payload(payload)

    @staticmethod
    def build_payload(params: "MessageParams"):
        """
        构造请求参数字典

        :param params: MessageParams封装的请求参数
        :return: 请求参数字典

        示例：
        params = MessageParams(query="你好", customer="客户甲",
                               file="obs_url", stage="寒暄")
        payload = ConversationClient.build_payload(params)
        """

        payload_dict = {
            "inputs": {
                "query": params.query,
                "customer": params.customer
            }
        }

        if params.file is not None:
            payload_dict["inputs"]["file"] = params.file

        if params.keypoints is not None:
            payload_dict["inputs"]["Keypoint"] = params.keypoints

        if params.stage is not None:
            payload_dict["inputs"]["stage"] = params.stage

        if params.diag_history is not None:
            payload_dict["inputs"]["diag_history"] = params.diag_history

        if params.stage_feedback is not None:
            payload_dict["inputs"]["stage_feedback"] = params.stage_feedback

        if params.cancel_exam is not None:
            payload_dict["inputs"]["cancel_exam"] = params.cancel_exam

        if params.product_name is not None:
            payload_dict["inputs"]["product_name"] = params.product_name

        if params.knowledge_id is not None:
            payload_dict["inputs"]["knowledge_id"] = params.knowledge_id

        if params.stage_keypoint is not None:
            payload_dict["inputs"]["stage_keypoint"] = params.stage_keypoint

        if params.stage_history is not None:
            payload_dict["inputs"]["stage_history"] = params.stage_history

        if params.stage_name is not None:
            payload_dict["inputs"]["stage_name"] = params.stage_name

        return payload_dict
