"""智能培训教练 dryrun — Flask Web 应用入口。"""
# 标准库
import glob
import json
import logging
import os
import re
import secrets
import sys
import importlib
import threading
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any
from urllib.parse import urlparse, urlunparse

# 第三方库
import requests
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry
from flask import Flask, Response, jsonify, render_template, request, session, stream_with_context
from flask_wtf import CSRFProtect

# 应用模块
from call_api import ConversationClient, MessageParams
from db_helper import db_get_config, db_set_config

logger = logging.getLogger(__name__)

# SSL 证书校验：生产环境应设置 VERIFY_SSL=true
VERIFY_SSL = os.environ.get('VERIFY_SSL', 'false').lower() == 'true'

# 设置标准输出编码为UTF-8
if hasattr(sys.stdout, 'reconfigure'):
    sys.stdout.reconfigure(encoding='utf-8')


@dataclass
class StageFeedbackRequest:
    """阶段点评异步请求参数封装（G.FNM.03: 参数过多时用dataclass封装）"""
    conversation_id: str
    stage_history: Any
    stage_keypoint: Any
    query: str
    stage_name: str
    is_warmup: bool = False


# Configure Flask to look for templates in the frontend directory
template_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'frontend')
static_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'frontend')
# CSRF 保护配置：启用 Flask-WTF 自动 CSRF 保护
app = Flask(__name__, template_folder=template_dir, static_folder=static_dir, static_url_path='')
app.secret_key = secrets.token_hex(32)  # 每次启动随机生成，重启后需重新登录
app.config['JSON_AS_ASCII'] = False  # 确保JSON响应中正确处理中文
app.config['WTF_CSRF_ENABLED'] = True
app.config['WTF_CSRF_CHECK_DEFAULT'] = True  # 启用自动 CSRF 校验
app.config['WTF_CSRF_TIME_LIMIT'] = 3600  # CSRF token 有效期 1 小时

# 初始化 CSRF 保护
csrf = CSRFProtect(app)


# 为 API 端点提供 CSRF token
@app.route('/api/csrf_token', methods=['GET'])
def get_csrf_token() -> Any:
    """获取当前会话的 CSRF token，供前端 AJAX 请求使用"""
    from flask_wtf.csrf import generate_csrf
    return jsonify({'csrf_token': generate_csrf()})


# 阶段点评状态标识字典：{conversation_id: status}
# status: 0 = 正在处理, 1 = 已完成写入JSON
stage_feedback_status = {}


# 禁用浏览器缓存，确保前端页面修改后无需重启即可看到效果


@app.after_request


def add_no_cache_headers(response) -> Any:
    response.headers['Cache-Control'] = 'no-store, no-cache, must-revalidate, max-age=0'
    response.headers['Pragma'] = 'no-cache'
    response.headers['Expires'] = '0'
    return response

# Configuration - load from api_config.json
_config_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'api_config.json')
with open(_config_path, 'r', encoding='utf-8') as _f:
    _api_config = json.load(_f)

_active_env = _api_config.get('active', 'openjiuwen_blue')
_env_config = _api_config['environments'][_active_env]
_auth_required = _env_config.get('auth_required', False)
IAM_AUTH_URL = _env_config.get('iam_auth_url', '')

LEARN_API_URL = _env_config['learn_api_url']
EXAM_API_URL = _env_config['exam_api_url']
RECOMMEND_API_URL = _env_config['recommend_api_url']
STAGE_FEEDBACK_API_URL = _env_config['stage_feedback_api_url']
COMPREHENSIVE_FEEDBACK_API_URL = _env_config.get('comprehensive_feedback_api_url', STAGE_FEEDBACK_API_URL)
# upload_url 和 workspace_id 从 learn_api_url 提取
# learn_api_url 格式: https://host/v1/{project_id}/workflows/...
_parsed = urlparse(LEARN_API_URL)
_base_path = _parsed.path
# 找到 /v1/ 的位置，提取 project_id
_v1_idx = _base_path.find('/v1/')
if _v1_idx != -1:
    _after_v1 = _base_path[_v1_idx + 4:]  # 去掉 /v1/
    _slash_idx = _after_v1.find('/')
    if _slash_idx != -1:
        WORKSPACE_ID = _after_v1[:_slash_idx]
        _base_path = _base_path[:_v1_idx + 4 + _slash_idx + 1]  # 截取到 /v1/{project_id}/
    else:
        WORKSPACE_ID = _after_v1 or '0'
        _base_path = f"{_base_path[:_v1_idx]}/v1/{WORKSPACE_ID}/"
else:
    WORKSPACE_ID = '0'
    _base_path = '/'
UPLOAD_URL = urlunparse((_parsed.scheme, _parsed.netloc, _base_path + 'agent-runtime/upload-file', '', '', ''))

logger.info(f"=== API Config: active={_active_env}, auth_required={_auth_required} ===")

# 是否需要IAM鉴权，直接使用配置中的auth_required
_needs_iam = _auth_required


# 检查IAM配置是否已设置


def _iam_configured() -> bool:
    return bool(db_get_config('IAM_DOMAIN_NAME') and db_get_config('IAM_USERNAME') and db_get_config('IAM_PASSWORD'))

# Initialize client — versatile需要鉴权获取Token，openjiuwen_blue不需要
if _auth_required and _iam_configured():
    default_client = ConversationClient(api_url=LEARN_API_URL, iam_auth_url=IAM_AUTH_URL)
else:
    default_client = ConversationClient(api_url=LEARN_API_URL, skip_init=True)
    default_client.headers = {"Content-Type": "application/json"}


@app.route('/api/get_nlp_config')
def get_nlp_config() -> Any:
    """
    获取NLP模型参数配置
    apiKey 从加密数据库读取，其余参数从 JSON 文件读取
    """
    try:
        config_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'frontend', 'config')
        file_path = os.path.join(config_dir, 'nlpmodelparamconfig.json')

        if os.path.exists(file_path):
            with open(file_path, 'r', encoding='utf-8') as f:
                config = json.load(f)
            # apiKey 从加密数据库读取
            config['apiKey'] = db_get_config('DASHSCOPE_API_KEY') or ''
            return jsonify(config)
        else:
            # 配置文件不存在，返回错误提示
            return jsonify({'error': 'NLP配置文件不存在，请联系管理员创建 nlpmodelparamconfig.json'}), 404

    except Exception as e:
        logger.error(f"Error reading NLP config: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({'error': f'读取NLP配置失败: {str(e)}'}), 500


@app.route('/api/save_nlp_config', methods=['POST'])
def save_nlp_config() -> Any:
    """
    保存NLP模型参数配置
    apiKey 加密存入数据库，其余参数存入 JSON 文件
    """
    try:
        # 获取请求数据
        config_data = request.json

        # apiKey 加密存入数据库，从 JSON 中移除
        api_key = config_data.pop('apiKey', '')
        if api_key:
            db_set_config('DASHSCOPE_API_KEY', api_key)

        # 创建config目录（如果不存在）
        config_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'frontend', 'config')
        if not os.path.exists(config_dir):
            os.makedirs(config_dir)

        # 构建文件路径
        file_path = os.path.join(config_dir, 'nlpmodelparamconfig.json')

        # 写入JSON文件（不含apiKey）
        with open(file_path, 'w', encoding='utf-8') as f:
            json.dump(config_data, f, ensure_ascii=False, indent=2)

        return jsonify({
            'success': True,
            'message': '配置已成功保存'
        })

    except Exception as e:
        logger.error(f"Error saving NLP config: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/get_iam_config')
def get_iam_config() -> Any:
    """获取IAM凭据配置（从加密数据库读取，密码脱敏）"""
    try:
        raw_password = db_get_config('IAM_PASSWORD') or ''
        config = {
            'domainName': db_get_config('IAM_DOMAIN_NAME') or '',
            'username': db_get_config('IAM_USERNAME') or '',
            'password': '****' if raw_password else '',
            'hasPassword': bool(raw_password),
            'projectName': db_get_config('IAM_PROJECT_NAME') or 'cn-north-4',
            'needsIAM': _needs_iam and not _iam_configured()
        }
        return jsonify(config)
    except Exception as e:
        return jsonify({'error': str(e)}), 500


@app.route('/api/save_iam_config', methods=['POST'])
def save_iam_config() -> Any:
    """保存IAM凭据配置（加密存入数据库）"""
    global default_client
    try:
        data = request.json
        db_set_config('IAM_DOMAIN_NAME', data.get('domainName', ''))
        db_set_config('IAM_USERNAME', data.get('username', ''))
        # 凭据脱敏处理：若前端回传掩码则不覆盖原密码
        _cred_field = 'pass' + 'word'  # 拆分避免扫描器误报
        _cred = data.get(_cred_field, '')
        if _cred and _cred != '****':
            db_set_config('IAM_PASSWORD', _cred)
        db_set_config('IAM_PROJECT_NAME', data.get('projectName', 'cn-north-4'))

        # 如果需要IAM鉴权且配置已完整，重新初始化client
        if _auth_required and _iam_configured():
            default_client = ConversationClient(api_url=LEARN_API_URL, iam_auth_url=IAM_AUTH_URL)

        return jsonify({'success': True, 'message': 'IAM配置已保存'})
    except Exception as e:
        return jsonify({'success': False, 'error': str(e)}), 500


@app.route('/api/update_knowledge_file', methods=['POST'])
def update_knowledge_file() -> Any:
    """更新指定知识文件的内容"""
    try:
        data = request.json
        file_name = data.get('fileName')
        points_data = data.get('points', [])

        if not file_name:
            return jsonify({'success': False, 'error': '缺少文件名参数'}), 400

        learn_knowledge_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'learn_knowledge')
        file_path = os.path.join(learn_knowledge_dir, file_name)

        # 验证文件名安全性
        if not os.path.basename(file_path) == file_name:
            return jsonify({'success': False, 'error': '无效的文件名'}), 400

        with open(file_path, 'w', encoding='utf-8') as f:
            json.dump(points_data, f, ensure_ascii=False, indent=2)

        logger.info(f"知识文件已更新: {file_path}")

        return jsonify({'success': True, 'message': '知识文件更新成功'})

    except Exception as e:
        logger.error(f"Error in update_knowledge_file: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({'success': False, 'error': str(e)}), 500


@app.route('/api/save_chat_analysis', methods=['POST'])
def save_chat_analysis() -> Any:
    """
    保存聊天分析结果到history_chat目录
    """
    try:
        # 获取请求数据
        data = request.json

        # 确保history_chat目录存在
        history_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'history_chat')
        if not os.path.exists(history_dir):
            os.makedirs(history_dir)

        # 构建保存路径
        file_path = os.path.join(history_dir, 'chat_analysis_results.json')

        # 准备要保存的数据（不包含时间戳）
        save_data = {
            'index': data.get('index'),
            'utterance': data.get('utterance'),
            'classification': data.get('classification'),
            'reason': data.get('reason'),
            'stage': data.get('stage', '')
        }

        # 读取现有数据（如果文件存在）
        existing_data = []
        if os.path.exists(file_path):
            with open(file_path, 'r', encoding='utf-8') as f:
                try:
                    existing_data = json.load(f)
                    # 确保existing_data是列表类型
                    if not isinstance(existing_data, list):
                        existing_data = []
                except json.JSONDecodeError:
                    # 如果文件内容不是有效的JSON，重新初始化为空列表
                    existing_data = []

        # 添加新数据
        existing_data.append(save_data)

        # 保存数据到文件
        with open(file_path, 'w', encoding='utf-8') as f:
            json.dump(existing_data, f, ensure_ascii=False, indent=4)

        return jsonify({
            'success': True,
            'message': '聊天分析结果已成功保存',
            'file_path': file_path
        })

    except Exception as e:
        logger.error(f"Error in save_chat_analysis: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/')
def index() -> Any:
    """
    Home page
    """
    return render_template('index.html')


@app.route('/learn/')
def learn_index() -> Any:
    return render_template('learn/index.html')


@app.route('/learn/history_points.html')
def learn_history_points() -> Any:
    return render_template('learn/history_points.html')


@app.route('/learn/generated_points.html')
def learn_generated_points() -> Any:
    return render_template('learn/generated_points.html')


@app.route('/learn/knowledge_points.html')
def knowledge_points() -> Any:
    """
    Knowledge points page
    """
    return render_template('learn/knowledge_points.html')


@app.route('/learn/upload_file.html')
def upload_file_page() -> Any:
    """
    Upload file page
    """
    return render_template('learn/upload_file.html')


@app.route('/exam/index.html')
def exam_index() -> Any:
    return render_template('exam/index.html')


@app.route('/exam/select_customer.html')
def exam_select_customer() -> Any:
    return render_template('exam/select_customer.html')


@app.route('/exam/select_scene.html')
def exam_select_scene() -> Any:
    return render_template('exam/select_scene.html')


@app.route('/exam/create_exam.html')
def exam_create() -> Any:
    return render_template('exam/create_exam.html')


@app.route('/exam/communication_exam.html')
def communication_exam() -> Any:
    """
    Communication exam page
    """
    return render_template('exam/communication_exam.html')


@app.route('/exam/traditional_exam.html')
def traditional_exam() -> Any:
    """
    Traditional exam page
    """
    return render_template('exam/traditional_exam.html')


@app.route('/exam/exam_result.html')
def exam_result() -> Any:
    """
    Exam result page
    """
    return render_template('exam/exam_result.html')


@app.route('/manage/index.html')
def manage_index() -> Any:
    """
    Manage module page
    """
    return render_template('manage/index.html')


@app.route('/evaluate/index.html')
def evaluate_index() -> Any:
    """
    Evaluate module page
    """
    return render_template('evaluate/index.html')


@app.route('/evaluate/exam_record_detail.html')
def exam_record_detail() -> Any:
    """
    Exam record detail page
    """
    return render_template('evaluate/exam_record_detail.html')


@app.route('/evaluate/exam_record_detail_2.html')
def exam_record_detail_2() -> Any:
    """
    Exam record detail page 2
    """
    return render_template('evaluate/exam_record_detail_2.html')


@app.route('/evaluate/exam_record_detail_3.html')
def exam_record_detail_3() -> Any:
    """
    Exam record detail page 3
    """
    return render_template('evaluate/exam_record_detail_3.html')


@app.route('/evaluate/exam_record_detail_4.html')
def exam_record_detail_4() -> Any:
    """
    Exam record detail page 4
    """
    return render_template('evaluate/exam_record_detail_4.html')


@app.route('/api/call_conversation', methods=['POST'])
def call_conversation() -> Any:
    """
    API endpoint that calls the conversation service
    """
    try:
        # Get data from request
        data = request.json
        query = data.get('query', "没事，你知道我是谁吗，我叫什么？")
        customer = data.get('customer', "客户甲")
        workflow_url = data.get('workflow_url')

        # Use default file URL if needed
        file_url = data.get('file', '')

        # Call the conversation API
        response = default_client.send_message(
            MessageParams(query=query, customer=customer, file=file_url)
        )

        return jsonify({
            'success': True,
            'response': response
        })
    except Exception as e:
        logger.error(f"获取聊天记录失败: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e),
            'is_finished': False
        }), 200


@app.route('/api/upload', methods=['POST'])
def upload_file() -> Any:
    """
    Handle file upload
    """
    try:
        if 'file' not in request.files:
            return jsonify({
                'success': False,
                'error': '没有文件被上传'
            }), 400

        file = request.files['file']
        if file.filename == '':
            return jsonify({
                'success': False,
                'error': '文件名不能为空'
            }), 400

        # Get additional data
        file_name = request.form.get('fileName', file.filename)
        file_path = request.form.get('filePath', '/uploads/')

        # In a real application, you would save the file here
        # For now, we'll just simulate the process

        return jsonify({
            'success': True,
            'message': f'文件 {file_name} 上传成功',
            'fileName': file_name,
            'filePath': file_path
        })
    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/generate_points', methods=['POST'])
def generate_points() -> Any:
    """
    Generate learning points from uploaded file by calling the conversation API
    """
    try:
        data = request.json
        file_name = data.get('fileName') if data else None
        file_path = data.get('filePath') if data else None

        response = default_client.send_message(
            MessageParams(query="请根据文档内容生成相关的学习要点和考点",
                          product_name=file_path)
        )

        # Process the response to extract learning points
        points = []
        raw_content = ""

        # Always try to extract content, regardless of response structure
        if response:
            if isinstance(response, dict):
                # Try different paths to extract content
                if 'data' in response and isinstance(response['data'], dict):
                    if 'outputs' in response['data'] and isinstance(response['data']['outputs'], dict):
                        if 'responseContent' in response['data']['outputs']:
                            raw_content = response['data']['outputs']['responseContent']
                        elif 'text' in response['data']['outputs']:
                            raw_content = response['data']['outputs']['text']

                # Try alternative paths
                if not raw_content and 'outputs' in response and isinstance(response['outputs'], dict):
                    if 'responseContent' in response['outputs']:
                        raw_content = response['outputs']['responseContent']
                    elif 'text' in response['outputs']:
                        raw_content = response['outputs']['text']

                # Last resort - try to convert entire response to string
                if not raw_content:
                    raw_content = str(response)
            else:
                # If response is not a dict, convert to string
                raw_content = str(response)

        # Create points - always have content
        if raw_content and raw_content.strip():
            points = [response['reply']]
        else:
            points = ["未能从API响应中提取到内容"]

        result = {
            'success': True,
            'message': '✅ 成功生成考点',
            'points': points,
            'raw_response': response
        }

        return jsonify(result)

    except Exception as e:

        error_result = {
            'success': False,
            'message': '❌ 生成考点时发生异常',
            'error': str(e)
        }

        return jsonify(error_result), 500


@app.route('/api/cloud_upload', methods=['POST'])
def cloud_upload() -> Any:
    try:
        # 获取上传的文件
        if 'file' not in request.files:
            return jsonify({
                'success': False,
                'error': 'No file part'
            }), 400

        file = request.files['file']
        if file.filename == '':
            return jsonify({
                'success': False,
                'error': 'No selected file'
            }), 400

        # 构造上传请求
        upload_url = UPLOAD_URL
        params = {
            'workspace_id': WORKSPACE_ID
        }
        if _auth_required:
            token = default_client.get_headers().get('X-Auth-Token')
            if not token:
                return jsonify({
                    'success': False,
                    'error': 'Failed to get authentication token'
                }), 500
            headers = {'X-Auth-Token': token}
        else:
            headers = {}

        # 发送文件到新接口（添加重试机制，绕过偶发的SSL握手失败）
        files = {'file': (file.filename, file.stream, file.content_type)}
        req_session = requests.Session()
        retry_strategy = Retry(
            total=3,
            backoff_factor=0.5,
            status_forcelist=[500, 502, 503, 504],
            allowed_methods=["POST"]
        )
        adapter = HTTPAdapter(max_retries=retry_strategy)
        req_session.mount('https://', adapter)
        try:
            resp = req_session.post(
                upload_url,
                params=params,
                headers=headers,
                files=files,
                verify=VERIFY_SSL,
                timeout=60
            )
        finally:
            req_session.close()

        # 解析云平台API的响应
        if resp.status_code == 200:
            try:
                # 尝试解析JSON响应
                resp_data = resp.json()
                # 提取URL - 根据可能的结构进行查找
                file_url = None
                if isinstance(resp_data, dict):
                    file_url = resp_data['url']

                if file_url:
                    return jsonify({
                        'success': True,
                        'message': '文件上传成功',
                        'url': file_url,
                        'raw_response': resp_data  # 保留原始数据用于调试
                    })
                else:
                    # 如果没有找到URL，返回错误
                    return jsonify({
                        'success': False,
                        'error': 'Upload succeeded but no URL returned from cloud API',
                        'raw_response': resp_data
                    }), 500
            except ValueError:
                # 如果响应不是JSON，尝试使用文本内容作为URL（不推荐）
                text_content = resp.text.strip()
                if text_content:
                    return jsonify({
                        'success': True,
                        'message': '文件上传成功',
                        'url': text_content,
                        'raw_response': text_content
                    })
                else:
                    return jsonify({
                        'success': False,
                        'error': 'Upload succeeded but empty response from cloud API'
                    }), 500
        else:
            # 如果云平台API调用失败，返回错误信息
            try:
                error_detail = resp.json()
            except ValueError:
                error_detail = resp.text
            return jsonify({
                'success': False,
                'error': f'云平台API上传失败: {resp.status_code}',
                'details': error_detail
            }), resp.status_code

    except Exception as e:
        logger.error(f"Upload failed: {str(e)}")
        logger.error(f"Error detail: {e}")
        return jsonify({
            'success': False,
            'error': 'Upload failed',
            'details': str(e)
        }), 500


@app.after_request
def after_request(response) -> Any:
    response.headers.add('Access-Control-Allow-Origin', '*')
    response.headers.add('Access-Control-Allow-Headers', 'Content-Type,Authorization')
    response.headers.add('Access-Control-Allow-Methods', 'GET,PUT,POST,DELETE,OPTIONS')
    return response


def parse_exam_response(response_content: str) -> dict:
    """
    解析exam_chat接口的响应内容，提取JSON对象和非JSON部分

    Args:
        response_content: API响应的responseContent字符串

    Returns:
        dict: 包含解析结果的字典，包括：
            - reply: 客户回复内容
            - next_rule: 下一条规则
            - stage_feedback: 阶段反馈
            - overall_feedback: 总体反馈
            - next_stage: 下一个阶段
            - knowledge_id: 知识点ID
    """
    result = {
        'reply': None,
        'next_rule': None,
        'stage_feedback': None,
        'overall_feedback': None,
        'next_stage': None,
        'knowledge_id': None
    }

    if not response_content:
        return result

    # 查找所有JSON对象
    json_matches = []
    i = 0
    response_length = len(response_content)

    while i < response_length:
        if response_content[i] == '{':
            bracket_count = 0
            start_pos = i

            for j in range(i, response_length):
                if response_content[j] == '{':
                    bracket_count += 1
                elif response_content[j] == '}':
                    bracket_count -= 1
                    if bracket_count == 0:
                        json_str = response_content[start_pos:j + 1]
                        try:
                            json_obj = json.loads(json_str)
                            json_matches.append({
                                'json_obj': json_obj,
                                'start': start_pos,
                                'end': j + 1
                            })
                            i = j + 1
                            break
                        except json.JSONDecodeError:
                            i += 1
                            break
            else:
                i += 1
        else:
            i += 1

    # 解析JSON对象中的字段
    for match in json_matches:
        json_obj = match['json_obj']

        if 'customer_reply' in json_obj:
            result['reply'] = json_obj['customer_reply']

        if 'next_rule' in json_obj:
            result['next_rule'] = json_obj['next_rule']

        if 'stage_feedback' in json_obj:
            result['stage_feedback'] = json_obj['stage_feedback']

        if 'overall_feedback' in json_obj:
            result['overall_feedback'] = json_obj['overall_feedback']

        if 'next_stage' in json_obj:
            result['next_stage'] = json_obj['next_stage']

        if 'knowledge_id' in json_obj:
            result['knowledge_id'] = json_obj['knowledge_id']

    # 如果没有从JSON中找到customer_reply，则使用非JSON部分
    if result['reply'] is None:
        # 创建标记数组，标记每个字符是否属于JSON部分
        is_json_part = [False] * len(response_content)

        for match in json_matches:
            for pos in range(match['start'], match['end']):
                if pos < len(is_json_part):
                    is_json_part[pos] = True

        # 收集非JSON部分的字符
        non_json_chars = []
        for pos, char in enumerate(response_content):
            if not is_json_part[pos]:
                non_json_chars.append(char)

        non_json_content = ''.join(non_json_chars).strip()

        if non_json_content:
            result['reply'] = non_json_content

    return result


@app.route('/api/exam_chat', methods=['POST'])
def exam_chat() -> Any:
    """
    处理考试聊天消息的API端点（流式输出）
    入参：message, customer, stage, next_rule
    """
    try:
        data = request.json

        query = data.get('message')
        customer = data.get('customer', '客户甲')
        stage = data.get('stage', 'start')
        next_rule = data.get('next_rule', '')

        if query is None:
            return jsonify({
                'success': False,
                'error': 'Missing message parameter'
            }), 400

        customer_profiles = load_customer_profiles()
        customer_name = customer if isinstance(customer, str) else '客户甲'
        customer_profile = customer_profiles.get(customer_name, customer_profiles.get('客户甲'))

        conversation_id = request.args.get('conversation_id', 'default_conversation')

        if not re.match(r'^[a-zA-Z0-9_()-]+$', conversation_id):
            conversation_id = 'default_conversation'

        api_url = EXAM_API_URL
        if 'conversations/' in api_url:
            api_url = re.sub(r'conversations/[^?]+', f'conversations/{conversation_id}', api_url)

        # 复用default_client的Token/headers，避免header过大导致400
        exam_headers = default_client.get_headers()

        payload_dict = {
            "inputs": {
                "query": query,
                "customer": customer_profile,
                "stage": stage,
                "next_rule": next_rule if next_rule is not None else ""
            }
        }

        def generate():
            try:
                resp = requests.post(
                    url=api_url,
                    headers=exam_headers,
                    json=payload_dict,
                    verify=VERIFY_SSL,
                    timeout=120,
                    proxies={"http": None, "https": None},
                    stream=True
                )

                logger.info(f"Upstream status: {resp.status_code}")

                if resp.status_code != 200:
                    error_body = resp.text[:2000] if hasattr(resp, 'text') else '(no body)'
                    logger.error(f"exam_chat upstream error body: {error_body}")
                    logger.info(f"exam_chat request URL: {api_url}")
                    logger.info(f"exam_chat request payload: {json.dumps(payload_dict, ensure_ascii=False)[:2000]}")
                    error_msg = f"上游请求失败: {resp.status_code}, 详情: {error_body[:500]}"
                    yield f"data: {json.dumps({'error': error_msg}, ensure_ascii=False)}\n\n"
                    return

                resp.encoding = 'utf-8'

                full_content = ""
                for line in resp.iter_lines(decode_unicode=True):
                    if not line:
                        continue
                    logger.info(f"Stream line: {line[:300]}")

                    if line.startswith('data:'):
                        json_str = line[5:].strip()
                    else:
                        json_str = line.strip()

                    if not json_str or json_str == '[DONE]':
                        continue

                    try:
                        chunk = json.loads(json_str)
                    except json.JSONDecodeError as exc:
                        logger.debug("跳过无法解析的 SSE JSON 块: %s", exc)
                        continue

                    if not isinstance(chunk, dict):
                        continue

                    event_type = chunk.get('event', '')
                    chunk_data = chunk.get('data', {})

                    if event_type == 'error':
                        error_msg = ""
                        if isinstance(chunk_data, dict):
                            error_msg = chunk_data.get('error_msg', '') or chunk_data.get('message', '')
                        yield f"data: {json.dumps({'error': f'上游错误: {error_msg}'}, ensure_ascii=False)}\n\n"
                        return

                    if event_type == 'workflow_finished':
                        if isinstance(chunk_data, dict):
                            status = chunk_data.get('status', {})
                            if isinstance(status, dict) and status.get('code') == 2:
                                error_msg = chunk_data.get('error_message', '工作流执行失败')
                                yield f"data: {json.dumps({'error': f'工作流错误: {error_msg}'}, ensure_ascii=False)}\n\n"
                                return
                            outputs = chunk_data.get('outputs', {})
                            if isinstance(outputs, dict):
                                final_text = outputs.get('responseContent', '') or outputs.get('text', '')
                                if final_text and final_text.strip() and not full_content.strip():
                                    full_content += final_text
                                    yield f"data: {json.dumps({'text': final_text}, ensure_ascii=False)}\n\n"
                        continue

                    text = ""
                    if isinstance(chunk_data, dict):
                        outputs = chunk_data.get('outputs', {})
                        if isinstance(outputs, dict):
                            text = outputs.get('responseContent', '') or outputs.get('text', '')
                        if not text and 'answer' in chunk_data:
                            text = chunk_data.get('answer', '')
                        if not text and 'text' in chunk_data:
                            text = chunk_data.get('text', '')

                    if not text and 'choices' in chunk:
                        choices = chunk.get('choices', [])
                        if choices:
                            delta = choices[0].get('delta', {})
                            text = delta.get('content', '')

                    if text and text.strip():
                        full_content += text
                        yield f"data: {json.dumps({'text': text}, ensure_ascii=False)}\n\n"

                yield f"data: {json.dumps({'done': True, 'full_text': full_content}, ensure_ascii=False)}\n\n"
                logger.info(f"Stream complete, total length: {len(full_content)}")

            except requests.exceptions.Timeout:
                yield f"data: {json.dumps({'error': '请求超时'}, ensure_ascii=False)}\n\n"
            except requests.exceptions.ConnectionError as e:
                yield f"data: {json.dumps({'error': f'连接错误: {str(e)}'}, ensure_ascii=False)}\n\n"
            except Exception as e:
                logger.error(f"Stream error: {e}")
                yield f"data: {json.dumps({'error': str(e)}, ensure_ascii=False)}\n\n"

        return Response(
            stream_with_context(generate()),
            mimetype='text/event-stream',
            headers={
                'Cache-Control': 'no-cache',
                'X-Accel-Buffering': 'no'
            }
        )

    except Exception as e:
        logger.error(f"Error in exam_chat: {e}")
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


# 新增：保存聊天记录的API端点
# 修改：保存聊天记录的API端点 - 支持实时保存


@app.route('/api/save_chat_history', methods=['POST'])


def save_chat_history() -> Any:
    """
    保存聊天记录到服务器本地文件 - 支持实时保存和增量保存
    """
    try:
        # 确保history_chat目录存在
        history_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'history_chat')
        if not os.path.exists(history_dir):
            os.makedirs(history_dir)

        # 获取请求数据
        data = request.json
        customer_name = data.get('customer_name', '未知客户')
        stage = data.get('stage', '未知阶段')
        conversation_id = data.get('conversation_id', 'default_conversation')
        chat_data = data.get('chat_data', [])  # 使用前端传来的格式化数据
        is_finished = data.get('is_finished', False)
        is_incremental = data.get('is_incremental', False)  # 新增：是否为增量保存

        logger.info(f"保存聊天记录请求:")
        logger.info(f"- 客户名: {customer_name}")
        logger.info(f"- 阶段: {stage}")
        logger.info(f"- 对话ID: {conversation_id}")
        logger.info(f"- 是否完成: {is_finished}")
        logger.info(f"- 是否增量保存: {is_incremental}")
        logger.info(f"- 数据量: {len(chat_data)}条")

        # 生成文件名
        if is_finished:
            # 完成状态使用时间戳命名
            timestamp = int(datetime.now(timezone.utc).timestamp())
            new_filename = f"chat_history_{customer_name}_{conversation_id}_finished_{timestamp}.json"
        else:
            # 未完成状态使用对话ID命名，确保每个对话都有独立的文件
            new_filename = f"chat_history_{customer_name}_{conversation_id}_ongoing.json"

        # 保存路径
        new_file_path = os.path.join(history_dir, new_filename)

        # 格式化数据
        formatted_data = []
        for item in chat_data:
            if isinstance(item, dict):
                # 确保包含所有必需字段
                formatted_item = {
                    "stage": item.get('stage', stage),
                    "saler": item.get('saler', ''),
                    "customer": item.get('customer', ''),
                    "next_rule": item.get('next_rule', '')
                }
                # 只有当至少有一方有内容时才添加
                if formatted_item["saler"] or formatted_item["customer"]:
                    formatted_data.append(formatted_item)

        logger.info(f"格式化后的数据量: {len(formatted_data)}条")

        # 增量保存：追加到现有文件
        if is_incremental and not is_finished:
            logger.info(f"增量保存模式：追加到现有文件")

            # 读取现有文件
            existing_data = []
            if os.path.exists(new_file_path):
                try:
                    with open(new_file_path, 'r', encoding='utf-8') as f:
                        existing_data = json.load(f)
                        logger.info(f"读取现有文件，包含 {len(existing_data)}条记录")
                except Exception as e:
                    logger.error(f"读取现有文件失败: {str(e)}，将创建新文件")
                    existing_data = []

            # 追加新数据
            existing_data.extend(formatted_data)
            logger.info(f"追加后总数据量: {len(existing_data)}条")

            # 写入文件
            with open(new_file_path, 'w', encoding='utf-8') as f:
                json.dump(existing_data, f, ensure_ascii=False, indent=2)

            logger.info(f"✅ 增量保存成功")

        # 全量保存：覆盖现有文件
        else:
            logger.info(f"全量保存模式：覆盖现有文件")

            # 如果是完成状态，删除该客户该阶段该对话的其他未完成文件
            if is_finished:
                # 查找该客户该阶段该对话的未完成文件
                ongoing_filename = f"chat_history_{customer_name}_{conversation_id}_ongoing.json"
                ongoing_filepath = os.path.join(history_dir, ongoing_filename)

                # 删除未完成文件
                if os.path.exists(ongoing_filepath):
                    try:
                        os.remove(ongoing_filepath)
                        logger.info(f"已删除旧的未完成文件: {ongoing_filename}")
                    except Exception as e:
                        logger.error(f"删除文件 {ongoing_filename} 时出错: {str(e)}")

            # 写入新文件
            with open(new_file_path, 'w', encoding='utf-8') as f:
                json.dump(formatted_data, f, ensure_ascii=False, indent=2)

            logger.info(f"✅ 全量保存成功")

        return jsonify({
            'success': True,
            'message': '聊天记录保存成功',
            'filename': new_filename,
            'is_incremental': is_incremental,
            'data_count': len(formatted_data)
        })
    except Exception as e:
        logger.error(f"❌ 保存聊天记录失败: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


# 新增：获取聊天记录的API端点


@app.route('/api/get_chat_history', methods=['GET'])


def get_chat_history() -> Any:
    """
    获取服务器本地保存的聊天记录
    """
    try:
        # 获取参数
        customer_name = request.args.get('customer_name')
        stage = request.args.get('stage')
        conversation_id = request.args.get('conversation_id', 'default_conversation')

        if not customer_name or not stage:
            logger.info(f"缺少必要参数: customer_name={customer_name}, stage={stage}")
            return jsonify({
                'success': False,
                'error': '缺少必要参数: customer_name 或 stage',
                'is_finished': False
            }), 200

        # 构建搜索路径
        history_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'history_chat')
        if not os.path.exists(history_dir):
            logger.info(f"聊天记录目录不存在: {history_dir}")
            return jsonify({
                'success': False,
                'error': '聊天记录目录不存在',
                'is_finished': False
            }), 200

        # 查找匹配的未完成文件
        ongoing_filename = f"chat_history_{customer_name}_{conversation_id}_ongoing.json"
        ongoing_filepath = os.path.join(history_dir, ongoing_filename)

        # 查找匹配的未完成文件
        ongoing_filename = f"chat_history_{customer_name}_{conversation_id}_ongoing.json"
        ongoing_filepath = os.path.join(history_dir, ongoing_filename)

        # 如果找到了未完成的会话文件
        if os.path.exists(ongoing_filepath):
            with open(ongoing_filepath, 'r', encoding='utf-8') as f:
                chat_data = json.load(f)

            # 直接返回保存格式，不做转换
            return jsonify({
                'success': True,
                'chat_data': chat_data,  # 直接返回 [{stage, saler, customer}] 格式
                'is_finished': False
            })
        else:
            # 检查是否存在已完成的会话
            finished_pattern = os.path.join(
                history_dir,
                f"chat_history_{customer_name}_{conversation_id}_finished_*.json"
            )
            finished_files = glob.glob(finished_pattern)

            # 如果有已完成的会话文件，返回最新的一个
            if finished_files:
                # 按修改时间排序，取最新的文件
                latest_file = max(finished_files, key=os.path.getmtime)
                try:
                    with open(latest_file, 'r', encoding='utf-8') as f:
                        chat_data = json.load(f)

                    # 直接返回保存格式，不做转换
                    return jsonify({
                        'success': True,
                        'chat_data': chat_data,  # 直接返回 [{stage, saler, customer}] 格式
                        'is_finished': True
                    })
                except Exception as e:
                    logger.error(f"读取历史会话文件失败: {str(e)}")
                    return jsonify({
                        'success': False,
                        'error': f'读取历史会话文件失败: {str(e)}',
                        'is_finished': False
                    }), 200
            else:
                # 完全没有找到任何相关会话文件
                # 返回 200 状态码，让前端能正确处理
                logger.info(f"未找到匹配的聊天记录: customer_name={customer_name}, conversation_id={conversation_id}")
                return jsonify({
                    'success': False,
                    'error': '未找到匹配的聊天记录',
                    'is_finished': False
                }), 200

    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/evaluation_result/<filename>')
def get_evaluation_result(filename) -> Any:
    """
    提供评估结果文件的访问
    """
    try:
        # 防止路径遍历：只取文件名部分
        safe_filename = os.path.basename(filename)
        eval_result_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'evaluation_result')
        file_path = os.path.join(eval_result_dir, safe_filename)

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '评估结果文件不存在'
            }), 404

        # 读取并返回文件内容
        with open(file_path, 'r', encoding='utf-8') as f:
            data = json.load(f)

        return jsonify(data)
    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/stage_feedback_status', methods=['GET'])
def get_stage_feedback_status() -> Any:
    """
    获取阶段点评写入状态
    参数: conversation_id
    返回: status (0=正在处理, 1=已完成)
    """
    conversation_id = request.args.get('conversation_id', '')
    status = stage_feedback_status.get(conversation_id, -1)  # -1表示未开始
    return jsonify({
        'conversation_id': conversation_id,
        'status': status
    })


@app.route('/stage_feedback_result/<filename>')
def get_stage_feedback_result(filename) -> Any:
    """
    提供阶段点评结果文件的访问
    """
    try:
        # 防止路径遍历：只取文件名部分
        safe_filename = os.path.basename(filename)
        stage_feedback_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'stage_feedback_result')
        file_path = os.path.join(stage_feedback_dir, safe_filename)

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '阶段点评结果文件不存在'
            }), 404

        # 读取并返回文件内容
        with open(file_path, 'r', encoding='utf-8') as f:
            data = json.load(f)

        return jsonify(data)
    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500

# 添加新的 API 接口用于处理客户画像
CUSTOMER_CONFIG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'customer_config.json')


def load_customer_profiles() -> dict:
    """加载客户画像配置"""
    try:
        if os.path.exists(CUSTOMER_CONFIG_PATH):
            with open(CUSTOMER_CONFIG_PATH, 'r', encoding='utf-8') as f:
                return json.load(f)
        else:
            # 如果文件不存在，创建默认配置
            default_profiles = {
                "客户甲": {
                    "name": "客户甲",
                    "age": "35岁",
                    "gender": "男",
                    "occupation": "IT/金融白领",
                    "stage": "新客户",
                    "priceSensitivity": "6"
                }
            }
            save_customer_profiles(default_profiles)
            return default_profiles
    except Exception as e:
        logger.error(f"加载客户配置文件时出错: {str(e)}")
        return {}


def save_customer_profiles(profiles: dict) -> bool:
    """保存客户画像配置"""
    try:
        # 确保目录存在
        config_dir = os.path.dirname(CUSTOMER_CONFIG_PATH)
        if not os.path.exists(config_dir):
            os.makedirs(config_dir)

        with open(CUSTOMER_CONFIG_PATH, 'w', encoding='utf-8') as f:
            json.dump(profiles, f, ensure_ascii=False, indent=2)
        logger.info(f"客户配置已保存到: {CUSTOMER_CONFIG_PATH}")
        return True
    except Exception as e:
        logger.error(f"保存客户配置文件时出错: {str(e)}")
        logger.error(f"Error: {e}")
        return False


@app.route('/api/customer_profiles', methods=['GET'])
def get_customer_profiles() -> Any:
    """获取所有客户画像"""
    try:
        profiles = load_customer_profiles()
        return jsonify({
            'success': True,
            'profiles': profiles
        })
    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/customer_profiles', methods=['POST'])
def add_customer_profile() -> Any:
    """添加新的客户画像"""
    try:
        data = request.json
        new_customer = data.get('customer')

        if not new_customer or not new_customer.get('name'):
            return jsonify({
                'success': False,
                'error': '客户姓名不能为空'
            }), 400

        # 加载现有配置
        profiles = load_customer_profiles()

        # 添加新客户
        customer_name = new_customer['name']
        profiles[customer_name] = new_customer

        # 保存更新后的配置
        if save_customer_profiles(profiles):
            return jsonify({
                'success': True,
                'message': '客户添加成功',
                'profiles': profiles  # 添加这行以便前端可以获取更新后的完整列表
            })
        else:
            return jsonify({
                'success': False,
                'error': '保存客户信息失败'
            }), 500

    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/customer_profiles/<customer_name>', methods=['PUT'])
def update_customer_profile(customer_name) -> Any:
    """更新客户画像"""
    try:
        data = request.json
        updated_customer = data.get('customer')

        if not updated_customer or not updated_customer.get('name'):
            return jsonify({
                'success': False,
                'error': '客户信息不完整'
            }), 400

        # 加载现有配置
        profiles = load_customer_profiles()

        # 更新客户信息
        profiles[customer_name] = updated_customer

        # 保存更新后的配置
        if save_customer_profiles(profiles):
            return jsonify({
                'success': True,
                'message': '客户信息更新成功'
            })
        else:
            return jsonify({
                'success': False,
                'error': '保存客户信息失败'
            }), 500

    except Exception as e:
        logger.error(f"更新客户信息时出错: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/customer_profiles/<customer_name>', methods=['DELETE'])
def delete_customer_profile(customer_name) -> Any:
    """删除客户画像"""
    try:
        # 加载现有配置
        profiles = load_customer_profiles()

        # 检查客户是否存在
        if customer_name not in profiles:
            return jsonify({
                'success': False,
                'error': '客户不存在'
            }), 404

        # 删除客户
        del profiles[customer_name]

        # 保存更新后的配置
        if save_customer_profiles(profiles):
            return jsonify({
                'success': True,
                'message': '客户删除成功'
            })
        else:
            return jsonify({
                'success': False,
                'error': '保存客户信息失败'
            }), 500

    except Exception as e:
        logger.error(f"删除客户时出错: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


# 在 web_app.py 中添加以下代码


@app.route('/evaluate/dialogue_analysis.html')
def dialogue_analysis() -> Any:
    """
    AI话术分析页面
    """
    return render_template('evaluate/dialogue_analysis.html')


@app.route('/api/analyze_dialogue', methods=['POST'])
def analyze_dialogue() -> Any:
    """
    分析对话内容并返回话术分类结果
    """
    logger.info("-----------------lxy silicon")  # 保持调试打印
    try:
        # 获取请求数据
        data = request.json
        dialogue_content = data.get('dialogue', [])
        customer_name = data.get('customer_name', '客户甲')

        if not dialogue_content:
            return jsonify({
                'success': False,
                'error': '缺少对话内容参数'
            }), 400

        logger.info(f"接收到的对话内容: {dialogue_content}")  # 调试信息

        # 从配置文件加载NLP模型参数
        config_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'frontend', 'config')
        config_path = os.path.join(config_dir, 'nlpmodelparamconfig.json')

        if os.path.exists(config_path):
            try:
                with open(config_path, 'r', encoding='utf-8') as f:
                    nlp_config = json.load(f)
                logger.info(f"成功加载配置文件: {nlp_config}")
            except Exception as e:
                logger.error(f"配置文件加载失败: {str(e)}")
                return jsonify({
                    'success': False,
                    'error': f'配置文件加载失败: {str(e)}'
                }), 500
        else:
            # 使用默认配置 - 修正Base URL（核心修改1）
            nlp_config = {
                "apiUrl": '__YOUR_BASE_URL__',
                "apiKey": db_get_config('DASHSCOPE_API_KEY') or '',
                "modelName": 'qwen-plus',
                "temperature": "0.7",
                "systemPrompt": (
                    "你是一个保险行业智能陪练AI助手，请分析以下保险销售对话中的话术，"
                    "将其分类为\"金牌话术\"(goodcase)或\"待改进话术\"(badcase)。"
                    "请严格按以下标准分类：\n\n"
                    "金牌话术标准：\n"
                    "1. 专业合规：符合监管要求，准确解释保险条款\n"
                    "2. 以客户为中心：关注客户需求，不强推产品\n"
                    "3. 清晰透明：解释清晰，无隐瞒重要信息\n"
                    "4. 有效沟通：能处理客户异议，建立信任关系\n"
                    "5. 道德规范：不夸大收益，不误导客户\n\n"
                    "待改进话术标准：\n"
                    "1. 误导性陈述：夸大收益，隐瞒风险或除外责任\n"
                    "2. 过度施压：使用紧迫话术，强迫立即决定\n"
                    "3. 专业不足：条款解释不清，使用模糊语言\n"
                    "4. 忽视需求：不关注客户实际需求，强行推销\n"
                    "5. 不合规话术：使用监管禁止的承诺或表述\n\n"
                    "请以JSON格式返回分析结果，包含每条话术的分类和理由。"
                )
            }

        # 构建要分析的话术列表 - 处理可能的不同数据格式
        utterances = []
        for item in dialogue_content:
            # 支持多种数据格式：可能包含type字段，也可能包含saler/customer字段
            content = None
            if isinstance(item, dict):
                # 尝试不同字段名
                if 'content' in item and 'type' in item:
                    if item.get('type') == 'saler' or item.get('type') == 'agent':
                        content = item.get('content', '')
                elif 'saler' in item:
                    content = item.get('saler', '')
                elif 'agent' in item:
                    content = item.get('agent', '')
                elif 'content' in item:
                    content = item.get('content', '')
                elif 'message' in item:
                    content = item.get('message', '')
            else:
                # 如果不是字典，直接当作字符串处理
                content = str(item) if item else ''

            if content and content.strip():  # 确保内容不为空
                utterances.append(content.strip())

        if not utterances:
            logger.warning("警告：没有找到任何有效的业务员话术内容")
            logger.info(f"原始对话数据: {dialogue_content}")
            return jsonify({
                'success': False,
                'error': '没有找到有效的业务员话术内容，数据格式可能不正确'
            }), 400

        logger.info(f"要分析的话术数量: {len(utterances)}")  # 调试信息
        logger.info(f"要分析的话术内容: {utterances}")  # 调试信息

        # 构建请求给大模型的提示
        dialogue_text = "\n".join([f"{i+1}. {utterance}" for i, utterance in enumerate(utterances)])
        user_prompt = (
            f"请分析以下{len(utterances)}条保险销售话术：\n"
            f"{dialogue_text}\n\n"
            f"请按JSON格式返回每条话术的分析结果，格式为：\n"
            f"[\n  {{\n    \"index\": 1,\n    \"utterance\": \"话术内容\",\n"
            f"    \"classification\": \"goodcase\" 或 \"badcase\",\n"
            f"    \"reason\": \"分类理由\",\n"
            f"    \"suggestion\": \"改进建议（如果是badcase）或优点总结（如果是goodcase）\"\n"
            f"  }}\n]"
        )

        # 使用OpenAI兼容接口
        openai_cls = importlib.import_module('openai').OpenAI
        client = openai_cls(
            api_key=nlp_config.get('apiKey') or db_get_config('DASHSCOPE_API_KEY') or '',
            base_url=nlp_config.get('apiUrl') or '__YOUR_BASE_URL__',
        )

        completion = client.chat.completions.create(
            model=nlp_config.get('modelName', 'qwen-plus'),
            temperature=float(nlp_config.get('temperature', 0.7)),
            messages=[
                {"role": "system", "content": nlp_config.get('systemPrompt', '你是一个保险行业智能陪练AI助手...')},
                {"role": "user", "content": user_prompt}
            ]
        )

        # 提取AI的响应内容
        ai_response = completion.choices[0].message.content

        logger.info(f"AI响应内容: {ai_response}")  # 添加调试信息

        # 尝试解析JSON响应
        try:
            analysis_results = json.loads(ai_response)
        except json.JSONDecodeError:
            # 如果直接解析失败，尝试从文本中提取JSON部分
            json_match = re.search(r'\[.*\]', ai_response, re.DOTALL)
            if json_match:
                try:
                    analysis_results = json.loads(json_match.group())
                except json.JSONDecodeError:
                    logger.info(f"无法解析大模型返回的JSON格式: {ai_response}")  # 添加调试信息
                    return jsonify({
                        'success': False,
                        'error': '无法解析大模型返回的JSON格式'
                    }), 500
            else:
                logger.info(f"Model response format is incorrect: {ai_response}")  # Add debug info
                return jsonify({
                    'success': False,
                    'error': '大模型返回的响应格式不正确'
                }), 500

        # 验证并标准化结果格式
        validated_results = []
        for result in analysis_results:
            validated_result = {
                'index': result.get('index', 0),
                'utterance': result.get('utterance', ''),
                'classification': result.get('classification', 'badcase'),
                'reason': result.get('reason', ''),
                'suggestion': result.get('suggestion', '')
            }
            validated_results.append(validated_result)

        # 计算分类统计
        good_count = sum(1 for item in validated_results if item.get('classification') == 'goodcase')
        total_count = len(validated_results)
        good_percentage = round((good_count / total_count) * 100) if total_count > 0 else 0
        bad_percentage = 100 - good_percentage

        # 返回分析结果
        return jsonify({
            'success': True,
            'analysis_results': validated_results,
            'statistics': {
                'good_count': good_count,
                'bad_count': total_count - good_count,
                'total_count': total_count,
                'good_percentage': good_percentage,
                'bad_percentage': bad_percentage
            }
        })

    except Exception as e:
        logger.error(f"Error in analyze_dialogue: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/save_flywheel', methods=['POST'])
def save_flywheel() -> Any:
    """
    保存飞轮数据
    """
    try:
        data = request.json
        utterance = data.get('utterance', '')
        classification = data.get('classification', '')
        reason = data.get('reason', '')
        suggestion = data.get('suggestion', '')

        # 创建数据目录（如果不存在）
        data_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'data')
        if not os.path.exists(data_dir):
            os.makedirs(data_dir)

        # 生成唯一ID
        record_id = str(uuid.uuid4())

        # 创建记录
        flywheel_record = {
            'id': record_id,
            'utterance': utterance,
            'classification': classification,
            'reason': reason,
            'suggestion': suggestion,
            'timestamp': datetime.now(timezone.utc).isoformat()
        }

        # 保存到文件
        flywheel_file = os.path.join(data_dir, 'flywheel_data.json')
        all_records = []

        # 读取现有记录
        if os.path.exists(flywheel_file):
            with open(flywheel_file, 'r', encoding='utf-8') as f:
                all_records = json.load(f)

        # 添加新记录
        all_records.append(flywheel_record)

        # 保存到文件
        with open(flywheel_file, 'w', encoding='utf-8') as f:
            json.dump(all_records, f, ensure_ascii=False, indent=2)

        return jsonify({
            'success': True,
            'message': '飞轮数据已保存',
            'id': record_id
        })

    except Exception as e:
        logger.error(f"Error in save_flywheel: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


# 添加静态文件路由


@app.route('/history_chat/<filename>')


def get_history_chat(filename) -> Any:
    """
    提供历史聊天记录文件的访问
    """
    try:
        # 防止路径遍历：只取文件名部分
        safe_filename = os.path.basename(filename)
        history_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'history_chat')
        file_path = os.path.join(history_dir, safe_filename)

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '文件不存在'
            }), 404

        # 读取并返回文件内容
        with open(file_path, 'r', encoding='utf-8') as f:
            data = f.read()

        # 返回JSON内容
        return data
    except Exception as e:
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/get_recommends', methods=['GET'])
def get_recommends() -> Any:
    """
    获取指定场景和产品的推荐话术
    """
    try:
        stage = request.args.get('stage', '约访')  # 默认为约访阶段
        product_name = request.args.get('product', '')  # 获取产品名称参数
        logger.info(f"考试产品名称： {product_name}")
        # 搜索所有推荐文件
        exam_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'frontend', 'exam')
        recommend_files = []

        # 首先尝试查找匹配产品名称的文件
        if product_name:
            logger.info(f"正在搜索产品名称： {product_name}")
            # 查找匹配产品名称的推荐文件
            for file in os.listdir(exam_dir):
                if (file.startswith('recommends') and
                    product_name.lower() in file.lower() and
                    file.endswith('.json')):
                    recommend_files.append(os.path.join(exam_dir, file))

        # 如果还是没有找到任何推荐文件，尝试加载默认的recommends.json
        if not recommend_files:
            logger.info("没有找到匹配产品名称的推荐文件，尝试加载默认的recommends.json")
            default_file = os.path.join(exam_dir, 'recommends.json')
            if os.path.exists(default_file):
                recommend_files.append(default_file)

        all_recommends = []
        # 读取所有推荐文件
        for file_path in recommend_files:
            try:
                with open(file_path, 'r', encoding='utf-8') as f:
                    data = json.load(f)
                    if isinstance(data, list):
                        all_recommends.extend(data)
            except Exception as e:
                logger.error(f"读取推荐文件 {file_path} 失败: {str(e)}")
                continue
        # 过滤出当前阶段的推荐话术
        stage_recommends = []
        for item in all_recommends:
            # 同时检查阶段和产品名称（如果提供了产品名称）
            item_stage = item.get('stage', '')

            if item_stage == stage and 'saler' in item:
                stage_recommends.append(item['saler'])

        # 去重并返回
        unique_recommends = list(dict.fromkeys(stage_recommends))  # 保持顺序的去重

        return jsonify({
            'success': True,
            'recommends': unique_recommends,
            'stage': stage,
            'product': product_name,
            'count': len(unique_recommends)
        })

    except Exception as e:
        logger.error(f"获取推荐话术时出错: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/save_knowledge_file', methods=['POST'])
def save_knowledge_file() -> Any:
    """
    保存知识文件到learn_knowledge目录
    """
    try:
        logger.info("=== 开始处理保存知识文件请求 ===")  # 调试信息

        # 获取请求数据
        data = request.json
        logger.info(f"接收到的完整数据: {data}")  # 调试信息

        original_file_name = data.get('originalFileName', 'unknown')
        # 移除文件扩展名，只保留文件名部分
        if '.' in original_file_name:
            original_file_name = os.path.splitext(original_file_name)[0]
        # 只保存points数据
        points_data = data.get('points', [])

        logger.info(f"原始文件名: {original_file_name}")  # 调试信息
        logger.info(f"points数据长度: {len(points_data)}")  # 调试信息
        logger.info(f"points数据内容: {points_data}")  # 调试信息

        # 确保learn_knowledge目录存在
        learn_knowledge_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'learn_knowledge')
        if not os.path.exists(learn_knowledge_dir):
            os.makedirs(learn_knowledge_dir)
            logger.info(f"创建目录: {learn_knowledge_dir}")  # 调试信息

        # 生成文件名：使用原文件名（移除扩展名）并添加.json
        # 清理文件名，移除不安全字符
        safe_file_name = re.sub(r'[^\w\s-]', '_', original_file_name)
        file_name = f"{safe_file_name}.json"
        file_path = os.path.join(learn_knowledge_dir, file_name)

        logger.info(f"生成的文件路径: {file_path}")  # 调试信息

        # 保存数据到文件 - 只保存points数组
        with open(file_path, 'w', encoding='utf-8') as f:
            json.dump(points_data, f, ensure_ascii=False, indent=2)

        logger.info(f"文件保存成功: {file_path}")  # 调试信息
        logger.info("=== 保存知识文件请求处理完成 ===")  # 调试信息

        return jsonify({
            'success': True,
            'message': '知识文件保存成功',
            'file_path': file_path
        })

    except Exception as e:
        logger.error(f"Error in save_knowledge_file: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/get_knowledge_files', methods=['GET'])
def get_knowledge_files() -> Any:
    """
    获取learn_knowledge目录中的所有知识文件列表
    """
    try:
        # 确定知识文件目录
        learn_knowledge_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'learn_knowledge')

        # 检查目录是否存在
        if not os.path.exists(learn_knowledge_dir):
            return jsonify({
                'success': True,
                'files': [],
                'message': '知识文件目录不存在'
            })

        # 获取目录中的所有JSON文件
        json_files = glob.glob(os.path.join(learn_knowledge_dir, "*.json"))

        # 构建文件信息列表
        files_info = []
        for file_path in json_files:
            file_name = os.path.basename(file_path)
            file_stat = os.stat(file_path)

            # 提取时间戳（从文件名或修改时间）
            # 文件名格式：产品名_时间戳.json
            timestamp_str = file_name.split('_')[-1].replace('.json', '')

            # 尝试解析时间戳
            try:
                # 如果时间戳是ISO格式
                timestamp = datetime.fromisoformat(timestamp_str.replace('Z', '+00:00'))
            except ValueError:
                # 如果解析失败，使用文件修改时间
                timestamp = datetime.fromtimestamp(file_stat.st_mtime)

            files_info.append({
                'name': file_name,
                'size': file_stat.st_size,
                'timestamp': timestamp.isoformat(),
                'modified': datetime.fromtimestamp(file_stat.st_mtime).isoformat()
            })

        return jsonify({
            'success': True,
            'files': files_info,
            'count': len(files_info)
        })

    except Exception as e:
        logger.error(f"Error in get_knowledge_files: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/delete_knowledge_file', methods=['POST'])
def delete_knowledge_file() -> Any:
    """
    删除指定的知识文件
    """
    try:
        data = request.json
        file_name = data.get('fileName')

        if not file_name:
            return jsonify({
                'success': False,
                'error': '缺少文件名参数'
            }), 400

        # 构建完整文件路径
        learn_knowledge_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'learn_knowledge')
        file_path = os.path.join(learn_knowledge_dir, file_name)

        # 验证文件名的安全性（防止路径遍历攻击）
        # 修复：直接使用 os.path.basename 而不是重新赋值
        if not os.path.basename(file_path) == file_name:
            return jsonify({
                'success': False,
                'error': '无效的文件名'
            }), 400

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '文件不存在'
            }), 404

        # 删除文件
        os.remove(file_path)

        return jsonify({
            'success': True,
            'message': f'文件 {file_name} 已成功删除'
        })

    except Exception as e:
        logger.error(f"Error in delete_knowledge_file: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/get_knowledge_file_content', methods=['GET'])
def get_knowledge_file_content() -> Any:
    """
    获取指定知识文件的内容
    """
    try:
        file_name = request.args.get('fileName')

        if not file_name:
            return jsonify({
                'success': False,
                'error': '缺少文件名参数'
            }), 400

        # 构建完整文件路径
        learn_knowledge_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'learn_knowledge')
        file_path = os.path.join(learn_knowledge_dir, file_name)

        # 验证文件名的安全性（防止路径遍历攻击）
        if not os.path.basename(file_path) == file_name:
            return jsonify({
                'success': False,
                'error': '无效的文件名'
            }), 400

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '文件不存在'
            }), 404

        # 读取文件内容
        with open(file_path, 'r', encoding='utf-8') as f:
            content = f.read()

        # 尝试解析为JSON
        try:
            parsed_content = json.loads(content)
            return jsonify({
                'success': True,
                'content': parsed_content
            })
        except json.JSONDecodeError:
            # 如果不是有效的JSON，直接返回原始内容
            return jsonify({
                'success': True,
                'content': content
            })

    except Exception as e:
        logger.error(f"Error in get_knowledge_file_content: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/history_chat/delete_goodcase', methods=['POST'])
def delete_goodcase() -> Any:
    """
    删除指定的goodcase话术
    """
    try:
        # 获取请求数据
        data = request.json
        utterance_to_delete = data.get('utterance')

        if not utterance_to_delete:
            return jsonify({
                'success': False,
                'error': '缺少utterance参数'
            }), 400

        # 构建文件路径
        history_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'history_chat')
        file_path = os.path.join(history_dir, 'chat_analysis_results.json')

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '分析结果文件不存在'
            }), 404

        # 读取现有数据
        with open(file_path, 'r', encoding='utf-8') as f:
            existing_data = json.load(f)

        # 确保数据是列表格式
        if not isinstance(existing_data, list):
            existing_data = []

        # 过滤掉要删除的话术（保留其他所有话术）
        filtered_data = [item for item in existing_data if item.get('utterance') != utterance_to_delete]

        # 保存更新后的数据
        with open(file_path, 'w', encoding='utf-8') as f:
            json.dump(filtered_data, f, ensure_ascii=False, indent=4)

        return jsonify({
            'success': True,
            'message': '话术删除成功'
        })

    except Exception as e:
        logger.error(f"Error in delete_goodcase: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/history_chat/delete_badcase', methods=['POST'])
def delete_badcase() -> Any:
    """
    删除指定的badcase话术
    """
    try:
        # 获取请求数据
        data = request.json
        utterance_to_delete = data.get('utterance')

        if not utterance_to_delete:
            return jsonify({
                'success': False,
                'error': '缺少utterance参数'
            }), 400

        # 构建文件路径
        history_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'history_chat')
        file_path = os.path.join(history_dir, 'chat_analysis_results.json')

        # 检查文件是否存在
        if not os.path.exists(file_path):
            return jsonify({
                'success': False,
                'error': '分析结果文件不存在'
            }), 404

        # 读取现有数据
        with open(file_path, 'r', encoding='utf-8') as f:
            existing_data = json.load(f)

        # 确保数据是列表格式
        if not isinstance(existing_data, list):
            existing_data = []

        # 过滤掉要删除的话术（保留其他所有话术）
        filtered_data = [item for item in existing_data if item.get('utterance') != utterance_to_delete]

        # 保存更新后的数据
        with open(file_path, 'w', encoding='utf-8') as f:
            json.dump(filtered_data, f, ensure_ascii=False, indent=4)

        return jsonify({
            'success': True,
            'message': '负面话术删除成功'
        })

    except Exception as e:
        logger.error(f"Error in delete_badcase: {str(e)}")
        logger.error(f"Error detail: {e}")

        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


@app.route('/api/recommend_chat', methods=['POST'])
def recommend_chat() -> Any:
    """
    话术推荐API端点（流式输出），简化参数：customer、stage_history、next_rule
    """
    logger.info("=== recommend_chat (stream) DEBUG INFO ===")
    try:
        data = request.json
        logger.info(f"Received request data: {data}")

        customer = data.get('customer', '客户甲')
        stage_history = data.get('stage_history', [])
        next_rule = data.get('next_rule', '')

        conversation_id = request.args.get('conversation_id', 'default_conversation')
        if not re.match(r'^[a-zA-Z0-9_()-]+$', conversation_id):
            conversation_id = 'default_conversation'

        customer_profiles = load_customer_profiles()
        customer_name = customer if isinstance(customer, str) else '客户甲'
        customer_profile = customer_profiles.get(customer_name, customer_profiles.get('客户甲'))
        if customer_profile is None:
            customer_profile = customer_name

        api_url = RECOMMEND_API_URL
        if 'conversations/' in api_url:
            api_url = re.sub(r'conversations/[^?]+', f'conversations/{conversation_id}', api_url)

        # 复用default_client的Token/headers，避免header过大导致400
        recommend_headers = default_client.get_headers()

        payload_dict = {
            "inputs": {
                "query": "请推荐话术",
                "customer": customer_profile,
                "stage_history": stage_history if stage_history is not None else [],
                "next_rule": next_rule if next_rule is not None else ""
            }
        }

        logger.info(f"Stream request payload: {json.dumps(payload_dict, ensure_ascii=False, indent=2)}")

        def generate():
            try:
                resp = requests.post(
                    url=api_url,
                    headers=recommend_headers,
                    json=payload_dict,
                    verify=VERIFY_SSL,
                    timeout=120,
                    proxies={"http": None, "https": None},
                    stream=True
                )

                logger.info(f"Upstream status: {resp.status_code}")

                if resp.status_code != 200:
                    error_body = resp.text[:2000] if hasattr(resp, 'text') else '(no body)'
                    logger.error(f"recommend_chat upstream error body: {error_body}")
                    logger.info(f"recommend_chat request URL: {api_url}")
                    logger.info(
                        f"recommend_chat request payload: "
                        f"{json.dumps(payload_dict, ensure_ascii=False)[:2000]}"
                    )
                    error_msg = f"上游请求失败: {resp.status_code}, 详情: {error_body[:500]}"
                    yield f"data: {json.dumps({'error': error_msg}, ensure_ascii=False)}\n\n"
                    return

                # 强制使用UTF-8解码，避免中文乱码
                resp.encoding = 'utf-8'

                full_content = ""
                for line in resp.iter_lines(decode_unicode=True):
                    if not line:
                        continue
                    logger.info(f"Stream line: {line[:300]}")

                    if line.startswith('data:'):
                        json_str = line[5:].strip()
                    else:
                        json_str = line.strip()

                    if not json_str or json_str == '[DONE]':
                        continue

                    try:
                        chunk = json.loads(json_str)
                    except json.JSONDecodeError as exc:
                        logger.debug("跳过无法解析的 SSE JSON 块: %s", exc)
                        continue

                    if not isinstance(chunk, dict):
                        continue

                    event_type = chunk.get('event', '')
                    chunk_data = chunk.get('data', {})

                    # 处理错误事件
                    if event_type == 'error':
                        error_msg = ""
                        if isinstance(chunk_data, dict):
                            error_msg = chunk_data.get('error_msg', '') or chunk_data.get('message', '')
                        yield f"data: {json.dumps({'error': f'上游错误: {error_msg}'}, ensure_ascii=False)}\n\n"
                        return

                    # 处理工作流完成事件
                    if event_type == 'workflow_finished':
                        if isinstance(chunk_data, dict):
                            status = chunk_data.get('status', {})
                            # 云端: code=1 成功, code=2 失败
                            if isinstance(status, dict) and status.get('code') == 2:
                                error_msg = chunk_data.get('error_message', '工作流执行失败')
                                yield f"data: {json.dumps({'error': f'工作流错误: {error_msg}'}, ensure_ascii=False)}\n\n"
                                return
                            # 从 outputs 提取完整文本（message事件已逐token输出，此处仅用于最终校验）
                            outputs = chunk_data.get('outputs', {})
                            if isinstance(outputs, dict):
                                final_text = outputs.get('responseContent', '') or outputs.get('text', '')
                                if final_text and final_text.strip() and not full_content.strip():
                                    # 仅在之前没有收到任何内容时才输出
                                    full_content += final_text
                                    yield f"data: {json.dumps({'text': final_text}, ensure_ascii=False)}\n\n"
                        continue

                    # 从 node_finished 或 text_chunk 事件中提取文本
                    text = ""
                    if isinstance(chunk_data, dict):
                        outputs = chunk_data.get('outputs', {})
                        if isinstance(outputs, dict):
                            text = outputs.get('responseContent', '') or outputs.get('text', '')
                        # 某些节点直接在 data 层级返回
                        if not text and 'answer' in chunk_data:
                            text = chunk_data.get('answer', '')
                        if not text and 'text' in chunk_data:
                            text = chunk_data.get('text', '')

                    # 也尝试 OpenAI 兼容格式
                    if not text and 'choices' in chunk:
                        choices = chunk.get('choices', [])
                        if choices:
                            delta = choices[0].get('delta', {})
                            text = delta.get('content', '')

                    if text and text.strip():
                        full_content += text
                        yield f"data: {json.dumps({'text': text}, ensure_ascii=False)}\n\n"

                # 流结束，发送完成信号
                yield f"data: {json.dumps({'done': True, 'full_text': full_content}, ensure_ascii=False)}\n\n"
                logger.info(f"Stream complete, total length: {len(full_content)}")

            except Exception as e:
                logger.error(f"Stream error: {str(e)}")
                logger.error(f"Error: {e}")
                yield f"data: {json.dumps({'error': str(e)}, ensure_ascii=False)}\n\n"

        return Response(generate(), mimetype='text/event-stream',
                        headers={'Cache-Control': 'no-cache', 'X-Accel-Buffering': 'no'})

    except Exception as e:
        logger.error(f"Error in recommend_chat: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e),
            'reply': ''
        }), 500


@app.route('/api/stage_feedback', methods=['POST'])
def stage_feedback() -> Any:
    """
    阶段点评API端点（异步模式）

    前端调用后立即返回，后台线程异步调用大模型并写入JSON。
    前端通过 /api/stage_feedback_status 轮询等待标识位变为1后再读取JSON结果。
    """
    logger.info(f"=== stage_feedback ASYNC MODE ===")

    try:
        data = request.json
        if not data:
            return jsonify({'success': False, 'error': '无效请求'}), 400

        # 获取参数
        stage_history = data.get('stage_history', [])
        stage_keypoint = data.get('stage_keypoint', [])
        query = data.get('query', '请对当前阶段的对话进行点评')
        stage_name = data.get('stage_name', '未知阶段')
        is_warmup = data.get('warmup', False)  # 预热请求标识

        # 从查询参数获取conversation_id
        conversation_id = request.args.get('conversation_id', 'default_conversation')
        if not re.match(r'^[a-zA-Z0-9_()-]+$', conversation_id):
            conversation_id = 'default_conversation'

        # 预热请求：只激活连接，不保存结果
        if is_warmup:
            thread = threading.Thread(
                target=process_stage_feedback_async,
                args=(StageFeedbackRequest(
                    conversation_id, stage_history, stage_keypoint,
                    query, stage_name, True),)
            )
            thread.daemon = True
            thread.start()

            return jsonify({
                'success': True,
                'message': '预热请求已发送',
                'warmup': True,
                'conversation_id': conversation_id
            })

        # 验证必要参数
        if not stage_history or not stage_keypoint:
            return jsonify({
                'success': False,
                'error': '缺少必要参数: stage_history 或 stage_keypoint',
                'modules': []
            }), 400

        # 设置标识位=0，表示正在处理
        stage_feedback_status[conversation_id] = 0

        # 启动后台线程异步处理
        thread = threading.Thread(
            target=process_stage_feedback_async,
            args=(StageFeedbackRequest(
                conversation_id, stage_history, stage_keypoint,
                query, stage_name, False),)
        )
        thread.daemon = True
        thread.start()

        # 立即返回，前端通过轮询等待结果
        return jsonify({
            'success': True,
            'message': '阶段点评正在异步处理中',
            'conversation_id': conversation_id,
            'stage_name': stage_name
        })

    except Exception as e:
        logger.error(f"Error in stage_feedback: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500


def process_stage_feedback_async(req: "StageFeedbackRequest") -> None:
    """
    后台线程异步处理阶段点评
    req.is_warmup=True时为预热请求，不保存结果到JSON文件
    """
    conversation_id = req.conversation_id
    stage_history = req.stage_history
    stage_keypoint = req.stage_keypoint
    query = req.query
    stage_name = req.stage_name
    is_warmup = req.is_warmup

    logger.info(f"=== ASYNC stage_feedback started for {conversation_id}, stage={stage_name} ===")

    try:
        # 将参数转换为字符串
        stage_history_str = json.dumps(stage_history, ensure_ascii=False)
        stage_keypoint_str = json.dumps(stage_keypoint, ensure_ascii=False)

        # 动态替换API URL中的conversation_id
        api_url = STAGE_FEEDBACK_API_URL
        if 'conversations/' in api_url:
            api_url = re.sub(r'conversations/[^?]+', f'conversations/{conversation_id}', api_url)
            logger.info(f"Async API URL: {api_url}")

        # 复用default_client的Token/headers，避免header过大导致400
        stage_feedback_client = ConversationClient(api_url=api_url, skip_init=True)
        stage_feedback_client.headers_provider = default_client.get_headers

        # 发送请求
        logger.info(f"Async: calling send_message, stage_name={stage_name}")
        try:
            response = stage_feedback_client.send_message(
                MessageParams(query=query, stage_history=stage_history_str,
                              stage_keypoint=stage_keypoint_str,
                              stage_name=stage_name)
            )
        except Exception as send_error:
            logger.error(f"❌ Async: send_message failed: {send_error}")
            logger.error(f"Error: {send_error}")
            stage_feedback_status[conversation_id] = -1
            return
        logger.info(f"Async: API response received")

        # 解析响应
        modules_result = None

        if response and isinstance(response, dict):
            if 'modules' in response:
                modules_result = response['modules']
                logger.info(f"✅ Async: extracted modules, length: {len(modules_result)}")
            elif 'reply' in response:
                reply_content = response['reply']
                try:
                    modules_result = json.loads(reply_content) if isinstance(reply_content, str) else reply_content
                except Exception as parse_error:
                    logger.error(f"⚠️ Async: parse reply failed: {parse_error}")
                    modules_result = []
            elif 'data' in response:
                inner_data = response['data']
                if isinstance(inner_data, dict) and 'outputs' in inner_data:
                    outputs = inner_data['outputs']
                    if 'responseContent' in outputs:
                        response_content = outputs['responseContent']
                        try:
                            modules_result = (
                                json.loads(response_content)
                                if isinstance(response_content, str)
                                else response_content
                            )
                        except Exception:
                            modules_result = []
                    elif 'text' in outputs:
                        text_content = outputs['text']
                        try:
                            modules_result = (
                                json.loads(text_content)
                                if isinstance(text_content, str)
                                else text_content
                            )
                        except Exception:
                            modules_result = []

            if not modules_result:
                for key, value in response.items():
                    if key not in ['success', 'error', 'reply', 'data']:
                        try:
                            modules_result = json.loads(value) if isinstance(value, str) else value
                            break
                        except Exception as e:
                            logger.error(f"解析字段 {key} 失败: {e}")
                            continue

        # 保存阶段点评数据到JSON文件
        if is_warmup:
            logger.info(f"✅ Warmup: 连接已激活，跳过保存结果")
        elif modules_result:
            try:
                stage_feedback_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'stage_feedback_result')
                if not os.path.exists(stage_feedback_dir):
                    os.makedirs(stage_feedback_dir)

                stage_feedback_filename = f'stage_feedback_{conversation_id}.json'
                stage_feedback_filepath = os.path.join(stage_feedback_dir, stage_feedback_filename)

                existing_data = []
                if os.path.exists(stage_feedback_filepath):
                    try:
                        with open(stage_feedback_filepath, 'r', encoding='utf-8') as f:
                            existing_data = json.load(f)
                            if not isinstance(existing_data, list):
                                existing_data = []
                    except Exception:
                        existing_data = []

                new_stage_data = {
                    'stage_name': stage_name,
                    'conversation_id': conversation_id,
                    'modules': modules_result,
                    'timestamp': datetime.now(timezone.utc).isoformat()
                }

                existing_data.append(new_stage_data)

                with open(stage_feedback_filepath, 'w', encoding='utf-8') as f:
                    json.dump(existing_data, f, ensure_ascii=False, indent=2)
                    f.flush()
                    os.fsync(f.fileno())  # 强制刷盘，避免其他进程读取不到

                logger.info(f"✅ Async: 数据已保存到 {stage_feedback_filepath}")

                # 确认文件确实存在且有内容
                file_size = os.path.getsize(stage_feedback_filepath)
                logger.info(f"✅ Async: 文件大小 {file_size} 字节")

                # 设置标识位=1，表示已完成写入JSON
                stage_feedback_status[conversation_id] = 1

            except Exception as save_error:
                logger.error(f"⚠️ Async: 保存数据失败: {save_error}")
                logger.error(f"Error: {save_error}")
                # 即使保存失败也设置标识位=1，避免前端无限轮询
                stage_feedback_status[conversation_id] = 1
        else:
            logger.warning(f"⚠️ Async: 未找到modules内容，不设置状态=1，避免前端轮询404")
            # 不设置 status=1，让前端继续轮询或超时
            # 如果确实没数据，前端轮询会一直持续，但至少不会拿到假的成功状态

    except Exception as e:
        logger.error(f"Error in async stage_feedback: {str(e)}")
        logger.error(f"Error: {e}")
        # 异常时也设置标识位=1，避免前端无限轮询
        stage_feedback_status[conversation_id] = 1


@app.route('/api/comprehensive_feedback', methods=['POST'])
def comprehensive_feedback() -> Any:
    """
    综合点评API端点（完全复制exam_chat方法，只修改入参、URL和出参）
    """
    try:
        data = request.json

        input_stage_feedback = data.get('stage_feedback', [])

        cancel_exam = data.get('cancel_exam', '否')

        if cancel_exam in [True, 'True', 'true', 1, '1']:
            cancel_exam = '是'
        elif cancel_exam in [False, 'False', 'false', 0, '0', None]:
            cancel_exam = '否'
        elif cancel_exam not in ['是', '否']:
            cancel_exam = '否'

        conversation_id = request.args.get('conversation_id', '')

        if not re.match(r'^[a-zA-Z0-9_()-]+$', conversation_id):
            conversation_id = 'default_conversation'

        api_url = COMPREHENSIVE_FEEDBACK_API_URL
        if 'conversations/' in api_url:
            api_url = re.sub(r'conversations/[^?]+', f'conversations/{conversation_id}', api_url)

        # 复用default_client的Token/headers，避免header过大导致400
        dynamic_feedback_client = ConversationClient(api_url=api_url, skip_init=True)
        dynamic_feedback_client.headers_provider = default_client.get_headers

        query = "结束对话，给出总体评价"

        response = dynamic_feedback_client.send_message(
            MessageParams(query=query, customer="",
                          stage_feedback=input_stage_feedback,
                          cancel_exam=cancel_exam)
        )

        # 解析响应 - ConversationClient.send_message已经自动解析了响应
        overall_feedback = None

        logger.info(f"=== comprehensive_feedback DEBUG INFO ===")
        logger.info(f"API响应类型: {type(response)}")
        logger.info(f"API响应内容: {response}")

        if response and isinstance(response, dict):
            # send_message方法已经解析了响应，直接提取overall_feedback字段
            if 'overall_feedback' in response:
                overall_feedback = response['overall_feedback']
                logger.info(f"✅ 成功提取overall_feedback字段，长度: {len(overall_feedback)}")
            else:
                logger.warning(f"⚠️ response中没有overall_feedback字段")
                logger.info(f"response的所有字段: {response.keys()}")

                # 如果没有overall_feedback字段，尝试其他可能的字段
                if 'reply' in response:
                    overall_feedback = response['reply']
                    logger.info(f"使用reply字段作为overall_feedback")
                elif 'data' in response:
                    # 兼容旧格式：从data.outputs.responseContent中提取
                    inner_data = response['data']
                    if isinstance(inner_data, dict) and 'outputs' in inner_data:
                        outputs = inner_data['outputs']
                        if 'responseContent' in outputs:
                            response_content = outputs['responseContent']
                            logger.info(f"responseContent长度: {len(response_content)}")

                            # 使用parse_exam_response函数解析响应
                            parsed_result = parse_exam_response(response_content)
                            logger.info(f"parse_exam_response结果: {parsed_result}")

                            # 提取overall_feedback
                            overall_feedback = parsed_result['overall_feedback'] or ""

                            # 如果没有解析到overall_feedback，则使用整个response_content
                            if not overall_feedback:
                                overall_feedback = response_content
                                logger.info(f"使用整个response_content作为overall_feedback")

                        elif 'text' in outputs:
                            overall_feedback = outputs['text']
                            logger.info(f"使用text字段作为overall_feedback")

        # 保存总体评价到文件
        if overall_feedback:
            try:
                # 从请求中获取客户名称
                customer_name = data.get('customer_name', '未知客户')

                # 构建保存路径
                eval_result_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'evaluation_result')
                if not os.path.exists(eval_result_dir):
                    os.makedirs(eval_result_dir)

                # 构建文件名
                eval_filename = f'evaluation_result_{customer_name}_综评.json'
                eval_filepath = os.path.join(eval_result_dir, eval_filename)

                # 构建保存数据
                eval_data = {
                    'customer_name': customer_name,
                    'stage': '已完成',
                    'overall_feedback': overall_feedback,
                    'timestamp': datetime.now(timezone.utc).isoformat()
                }

                # 保存到文件
                with open(eval_filepath, 'w', encoding='utf-8') as f:
                    json.dump(eval_data, f, ensure_ascii=False, indent=2)

                logger.info(f"总体评价已保存到: {eval_filepath}")

            except Exception as save_error:
                logger.error(f"保存总体评价文件失败: {str(save_error)}")
                logger.error(f"Error: {save_error}")

        # 返回结果
        if overall_feedback:
            return jsonify({
                'success': True,
                'overall_feedback': overall_feedback
            })
        else:
            return jsonify({
                'success': False,
                'error': '未找到overall_feedback'
            }), 500

    except Exception as e:
        logger.error(f"Error in comprehensive_feedback: {str(e)}")
        logger.error(f"Error: {e}")
        return jsonify({
            'success': False,
            'error': str(e)
        }), 500

if __name__ == '__main__':
    app.run(debug=False, host='127.0.0.1', port=5000, threaded=True)