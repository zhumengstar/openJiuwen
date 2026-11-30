# -*- coding: utf-8 -*-
"""
公司邮件客户端
支持Coremail邮件系统的API接口
用于搜索和下载邮件附件
"""

import os
import json
import re
import base64
import logging
from datetime import datetime, timedelta, timezone
from typing import Optional, List, Dict, Any

try:
    from urllib import urlencode, quote
    from urllib2 import urlopen, Request
except ImportError:
    from urllib.parse import urlencode, quote
    from urllib.request import urlopen, Request

logger = logging.getLogger(__name__)

# 邮件服务器地址:优先环境变量 COREMAIL_BASE_URL,默认为本地演示服务(可通过命令行 --base-url 覆盖)
COREMAIL_BASE_URL = os.environ.get("COREMAIL_BASE_URL", "http://localhost:18082")
REQUEST_TIMEOUT = 30


class CoremailEmailClient:
    """公司邮件客户端"""
    
    def __init__(self, account: str = None, pwd: str = None, base_url: str = None):
        """
        初始化公司邮件客户端
        
        Args:
            account: 邮箱账号
            pwd: 邮箱密码
            base_url: 邮件服务器地址;默认读取环境变量 COREMAIL_BASE_URL,
                      未配置时为占位符 __YOUR_BASE_URL__,需部署方显式注入
        """
        self.account = account
        self.password = pwd
        self.base_url = base_url or COREMAIL_BASE_URL
        self.sid = None
    
    @staticmethod
    def _http_get(url: str, headers: Dict = None) -> Optional[str]:
        """发送GET请求"""
        try:
            req = Request(url)
            if headers:
                for key, value in headers.items():
                    req.add_header(key, value)
            response = urlopen(req, timeout=REQUEST_TIMEOUT)
            return response.read().decode('utf-8', errors='replace')
        except Exception as e:
            logger.error(f"GET请求异常: {e}")
            return None
    
    @staticmethod
    def _http_post(url: str, params: Dict = None, data: Dict = None) -> Optional[str]:
        """发送POST请求"""
        try:
            if params:
                url = url + "?" + urlencode(params)
            req = Request(url, data=json.dumps(data).encode('utf-8'))
            req.add_header('Content-Type', 'text/x-json')
            response = urlopen(req, timeout=REQUEST_TIMEOUT)
            return response.read().decode('utf-8')
        except Exception as e:
            logger.error(f"POST请求异常: {e}")
            return None
    
    @staticmethod
    def _http_post_binary(url: str, params: Dict = None, data: Dict = None) -> Optional[bytes]:
        """发送POST请求并获取二进制响应"""
        try:
            if params:
                url = url + "?" + urlencode(params)
            req = Request(url, data=json.dumps(data).encode('utf-8'))
            req.add_header('Content-Type', 'text/x-json')
            response = urlopen(req, timeout=REQUEST_TIMEOUT)
            return response.read()
        except Exception as e:
            logger.error(f"POST请求异常: {e}")
            return None
    
    @staticmethod
    def _extract_xml_result(xml_text: str) -> Optional[str]:
        """从SOAP XML中提取<result>标签值"""
        match = re.search(r'<result>([^<]+)</result>', xml_text)
        return match.group(1) if match else None
    
    def login(self) -> bool:
        """登录邮件服务器"""
        if not self.account or not self.password:
            logger.error("未提供账号或密码")
            return False
        
        try:
            # 获取token
            token_url = "%s/apiws/services/API2/requestToken?app_id=%s&secret=%s" % (
                self.base_url,
                quote(self.account),
                quote(self.password)
            )
            logger.info(f"正在获取token: {self.account}")
            token_xml = self._http_get(token_url, headers={"Accept": "text/xml"})
            
            if not token_xml:
                logger.error("获取token失败: 网络请求失败")
                return False
            
            token = self._extract_xml_result(token_xml)
            if not token:
                logger.error("获取token失败: 响应中无result标签")
                return False
            
            logger.info(f"获取token成功")
            
            # 获取sid
            login_url = "%s/apiws/services/API2/userLogin?_token=%s&user_at_domain=%s" % (
                self.base_url,
                quote(token),
                quote(self.account)
            )
            logger.info("正在获取sid...")
            login_xml = self._http_get(login_url, headers={"Accept": "text/xml"})
            
            if not login_xml:
                logger.error("获取sid失败: 网络请求失败")
                return False
            
            self.sid = self._extract_xml_result(login_xml)
            if not self.sid:
                logger.error("获取sid失败: 响应中无result标签")
                return False
            
            logger.info(f"登录成功, sid={self.sid[:20]}...")
            return True
            
        except Exception as e:
            logger.error(f"登录异常: {e}")
            return False
    
    def relogin(self) -> bool:
        """重新登录"""
        self.sid = None
        return self.login()
    
    def list_emails(
        self,
        folder: int = 1,
        limit: int = 100,
        start: int = 0,
        date: str = None
    ) -> Dict[str, Any]:
        """列出邮件"""
        if not self.sid:
            return {"success": False, "messages": [], "total": 0, "error": "未登录"}
        
        url = "%s/coremail/s/json" % self.base_url
        params = {"sid": self.sid, "func": "mbox:listMessages"}
        
        data = {
            "mboxa": "",
            "fid": folder,
            "limit": limit,
            "start": start,
            "order": "date",
            "desc": True,
            "returnTotal": True
        }
        
        if date:
            data["filter"] = {"receivedDate": date.replace('-', '')}
        
        response_text = self._http_post(url, params, data)
        if not response_text:
            return {"success": False, "messages": [], "total": 0, "error": "请求失败"}
        
        if not response_text.strip().startswith('{'):
            return self._handle_session_expired(lambda: self.list_emails(folder, limit, start, date))
        
        try:
            result = json.loads(response_text)
            if result.get("code") == "S_OK":
                return {
                    "success": True,
                    "messages": result.get("var", []),
                    "total": result.get("total", 0)
                }
            return {"success": False, "messages": [], "total": 0, "error": result.get("code")}
        except Exception as e:
            return {"success": False, "messages": [], "total": 0, "error": str(e)}
    
    def _handle_session_expired(self, func):
        """处理会话过期"""
        if self.relogin():
            return func()
        return {"success": False, "messages": [], "total": 0, "error": "会话过期"}
    
    def search_emails(
        self,
        keyword: str = None,
        folder: int = 1,
        limit: int = 100,
        start: int = 0,
        search_type: str = 'all',
        **kwargs
    ) -> List[Dict]:
        """搜索邮件"""
        start_date = kwargs.get('start_date')
        end_date = kwargs.get('end_date')
        if not self.sid:
            logger.error("未登录")
            return []
        
        url = "%s/coremail/s/json" % self.base_url
        params = {"sid": self.sid, "func": "mbox:searchMessages"}
        
        conditions = []
        
        if search_type == 'all':
            pattern = keyword or ''
        elif search_type == 'subject':
            pattern = ""
            if keyword:
                conditions.append({"field": "subject", "operator": "contains", "operand": keyword})
        elif search_type == 'body':
            pattern = ""
            if keyword:
                conditions.append({"field": "body", "operator": "contains", "operand": keyword})
        
        if start_date or end_date:
            if start_date and end_date:
                end_dt = datetime.strptime(end_date, '%Y-%m-%d') + timedelta(days=1)
                date_range = "%s:%s" % (start_date, end_dt.strftime('%Y-%m-%d'))
            elif start_date:
                date_range = start_date
            else:
                end_dt = datetime.strptime(end_date, '%Y-%m-%d') + timedelta(days=1)
                date_range = end_dt.strftime('%Y-%m-%d')
            conditions.append({"field": "receivedDate", "operator": "in_range", "operand": date_range})
        
        data = {
            "pattern": pattern,
            "operator": "and",
            "start": start,
            "limit": limit,
            "windowSize": 20,
            "summaryWindowSize": 20,
            "mboxa": "",
            "conditions": conditions,
            "groupings": {
                "flags.attached": "",
                "flags.read": "",
                "flags.flagged": "",
                "fromAddress": {"top": -1},
                "fid": {"top": -1},
                "receivedDate": {"keys": {"1w": None, "1m": None, "2m": None}},
                "priority": ""
            }
        }
        
        response_text = self._http_post(url, params, data)
        if not response_text:
            return []
        
        if not response_text.strip().startswith('{'):
            if self.relogin():
                return self.search_emails(keyword, folder, limit, start, search_type,
                                         start_date=start_date, end_date=end_date)
            return []
        
        try:
            result = json.loads(response_text)
            if result.get("code") == "S_OK":
                return result.get("var", [])
            return []
        except Exception:
            return []
    
    def read_email(self, email_id: str) -> Optional[Dict]:
        """读取邮件正文"""
        if not self.sid:
            return None
        
        url = "%s/coremail/s/json" % self.base_url
        params = {"sid": self.sid, "func": "mbox:readMessage"}
        data = {
            "id": email_id,
            "mode": "both",
            "filterScripts": True,
            "filterImages": False,
            "filterLinks": False
        }
        
        response_text = self._http_post(url, params, data)
        if not response_text:
            return None
        
        if not response_text.strip().startswith('{'):
            if self.relogin():
                return self.read_email(email_id)
            return None
        
        try:
            result = json.loads(response_text)
            if result.get("code") == "S_OK":
                return result.get("var", {})
            return None
        except ValueError:
            return None
    
    def get_email_content(self, email_id: str) -> Optional[Dict]:
        """获取邮件完整内容"""
        return self.read_email(email_id)
    
    def download_attachment(self, email_id: str, part_id: str, save_path: str) -> bool:
        """下载单个附件"""
        if not self.sid:
            logger.error("未登录")
            return False
        
        url = "%s/coremail/s/json" % self.base_url
        params = {"sid": self.sid, "func": "mbox:getMessageData"}
        data = {
            "id": email_id,
            "part": part_id,
            "mode": "download"
        }
        
        response_bytes = self._http_post_binary(url, params, data)
        if not response_bytes:
            return False
        
        try:
            text = response_bytes.decode('utf-8', errors='replace')
            if text.strip().startswith('{'):
                result = json.loads(text)
                if result.get("code") == "FA_INVALID_SESSION" or result.get("code") == "FA_SECURITY":
                    if self.relogin():
                        return self.download_attachment(email_id, part_id, save_path)
                    return False
                if result.get("code") and result.get("code") != "S_OK":
                    logger.error(f"附件下载失败: {result.get('code')}")
                    return False
                # base64编码的内容
                content = base64.b64decode(result.get("var", ""))
            else:
                content = response_bytes
        except Exception:
            content = response_bytes
        
        # 保存文件
        os.makedirs(os.path.dirname(save_path), exist_ok=True)
        with open(save_path, 'wb') as f:
            f.write(content)
        
        logger.info(f"已下载: {save_path}")
        return True
    
    def download_all_attachments(self, email_id: str, output_dir: str) -> List[str]:
        """下载邮件的所有附件"""
        saved_files = []
        
        email_data = self.read_email(email_id)
        if not email_data:
            return saved_files
        
        # 提取附件列表
        attachments = email_data.get('attachments', [])
        for att in attachments:
            part_id = att.get('partId', '')
            filename = att.get('name', '')
            
            if part_id and filename:
                save_path = os.path.join(output_dir, filename)
                if self.download_attachment(email_id, part_id, save_path):
                    saved_files.append(save_path)
        
        return saved_files
    
    @staticmethod
    def _timestamp_to_str(ts) -> str:
        """将毫秒时间戳转换为可读日期格式 (YYYY-MM-DD HH:MM:SS)"""
        if not ts or ts == 0:
            return ''
        try:
            if isinstance(ts, (int, float)):
                # 毫秒时间戳转秒
                if ts > 1e12:
                    ts = ts / 1000
                return datetime.fromtimestamp(ts).strftime('%Y-%m-%d %H:%M:%S')
            return str(ts)
        except Exception:
            return str(ts)
    
    def export_emails_to_json(self, date: str, output_dir: str = './output') -> bool:
        """导出指定日期的邮件列表到JSON"""
        date_str = date.replace('-', '')
        
        # 在输出目录下创建日期子目录
        date_dir = os.path.join(output_dir, date)
        os.makedirs(date_dir, exist_ok=True)
        
        # 获取邮件列表
        result = self.list_emails(date=date_str, limit=10000)
        
        if not result.get('success'):
            logger.error(f"获取邮件列表失败: {result.get('error')}")
            return False
        
        messages = result.get('messages', [])
        
        emails = []
        for msg in messages:
            if isinstance(msg, dict):
                emails.append({
                    'id': msg.get('id', ''),
                    'subject': msg.get('subject', ''),
                    'from': msg.get('from', ''),
                    'to': msg.get('to', ''),
                    'sender': msg.get('sender', ''),
                    'sentDate': self._timestamp_to_str(msg.get('sentDate', 0)),
                    'receivedDate': self._timestamp_to_str(msg.get('receivedDate', 0)),
                    'size': msg.get('size', 0),
                    'priority': msg.get('priority', ''),
                    'hasAttachment': msg.get('flags', {}).get('attached', False),
                })
        
        # 保存JSON到日期子目录
        json_file = os.path.join(date_dir, f'emails_{date}.json')
        with open(json_file, 'w', encoding='utf-8') as f:
            json.dump({
                'date': date,
                'total': len(emails),
                'emails': emails
            }, f, ensure_ascii=False, indent=2)
        
        logger.info(f"已导出 {len(emails)} 封邮件到 {json_file}")
        return True
    
    def download_email_details(self, date_str: str, project_path: str, incremental: bool = True) -> Dict[str, Any]:
        """
        下载指定日期邮件的详情和附件（支持增量下载）

        Args:
            date_str: 日期字符串 (YYYY-MM-DD)
            project_path: 项目路径
            incremental: 是否启用增量下载（默认True，只下载新增邮件的附件）

        Returns:
            Dict: 下载结果统计
        """
        # 在输出目录下使用日期子目录
        date_dir = os.path.join(project_path, date_str)
        attachments_dir = os.path.join(date_dir, 'attachments')
        os.makedirs(attachments_dir, exist_ok=True)

        # 读取邮件列表JSON（与 export_emails_to_json 保存路径一致）
        email_json_file = os.path.join(date_dir, f'emails_{date_str}.json')

        if not os.path.exists(email_json_file):
            logger.error(f"邮件列表文件不存在: {email_json_file}")
            return {'success': False, 'error': '邮件列表文件不存在', 'new': 0, 'skipped': 0, 'failed': 0}

        with open(email_json_file, 'r', encoding='utf-8') as f:
            emails_data = json.load(f)

        emails = emails_data.get('emails', [])

        # 统计结果
        result = {
            'success': True,
            'total': len(emails),
            'new': 0,
            'skipped': 0,
            'failed': 0,
            'skipped_ids': [],
            'failed_ids': []
        }

        # 增量下载：读取历史记录
        processed_file = os.path.join(date_dir, 'processed_emails.json')
        processed_emails = set()

        if incremental and os.path.exists(processed_file):
            try:
                with open(processed_file, 'r', encoding='utf-8') as f:
                    processed_data = json.load(f)
                    processed_emails = set(processed_data.get('processed_ids', []))
                    logger.info(f"发现历史记录: {len(processed_emails)} 封邮件已处理")
            except Exception as e:
                logger.warning(f"读取历史记录失败: {e}")

        new_count = len([e for e in emails if e.get('id') not in processed_emails])
        logger.info(f"开始下载附件: 共 {len(emails)} 封邮件，新增 {new_count} 封")

        for email in emails:
            email_id = email.get('id')
            if not email_id:
                continue

            # 增量检查：跳过已处理的邮件
            if incremental and email_id in processed_emails:
                logger.debug("跳过已处理邮件: %s", email_id)
                result['skipped'] += 1
                result['skipped_ids'].append(email_id)
                continue

            # 下载附件
            email_attachments_dir = os.path.join(attachments_dir, email_id)
            os.makedirs(email_attachments_dir, exist_ok=True)

            try:
                files = self.download_all_attachments(email_id, email_attachments_dir)
                if files:
                    logger.info(f"下载成功: {email_id} - {len(files)} 个附件")
                    result['new'] += 1
                    processed_emails.add(email_id)
                else:
                    # 无附件也算处理成功（记录到已处理）
                    logger.debug("邮件无附件: %s", email_id)
                    result['new'] += 1
                    processed_emails.add(email_id)
            except Exception as e:
                logger.error(f"下载失败: {email_id} - {e}")
                result['failed'] += 1
                result['failed_ids'].append(email_id)

        # 保存已处理记录
        try:
            with open(processed_file, 'w', encoding='utf-8') as f:
                json.dump({
                    'date': date_str,
                    'processed_ids': list(processed_emails),
                    'update_time': datetime.now(timezone.utc).strftime('%Y-%m-%d %H:%M:%S')
                }, f, ensure_ascii=False, indent=2)
        except Exception as e:
            logger.warning(f"保存历史记录失败: {e}")

        logger.info(f"邮件附件下载完成: 新增 {result['new']}, 跳过 {result['skipped']}, 失败 {result['failed']}")
        return result
    
    def logout(self):
        """登出"""
        self.sid = None
        logger.info("已登出")


def main():
    import argparse
    
    parser = argparse.ArgumentParser(description='公司邮件客户端')
    parser.add_argument('-a', '--account', required=True, help='邮箱账号')
    parser.add_argument('-p', '--password', required=True, help='邮箱密码')
    parser.add_argument('--base-url', default=None, help='邮件服务器地址（默认为公司，可指向本地Mock）')
    parser.add_argument('--keyword', help='搜索关键字')
    parser.add_argument('--date', help='目标日期 (YYYY-MM-DD)')
    parser.add_argument('--start-date', help='开始日期 (YYYY-MM-DD)')
    parser.add_argument('--end-date', help='结束日期 (YYYY-MM-DD)')
    parser.add_argument('--output-dir', default='./output', help='输出目录')
    
    args = parser.parse_args()
    
    client = CoremailEmailClient(args.account, args.password, base_url=args.base_url)
    
    if client.login():
        try:
            client.export_emails_to_json(args.date, args.output_dir)
            client.download_email_details(args.date, args.output_dir)
        finally:
            client.logout()


if __name__ == "__main__":
    main()
