# -*- coding: utf-8 -*-
"""
126邮箱客户端（POP3协议）
支持POP3协议搜索和下载邮件附件
注意：POP3协议不支持服务器端搜索，需下载后本地筛选
"""

import os
import re
import json
import logging
import shutil
import tempfile
import email as email_lib
from email.utils import parsedate_to_datetime
from email.header import decode_header
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Optional, List, Dict, Any

# POP3支持
try:
    import poplib
    HAS_POPLIB = True
except ImportError:
    HAS_POPLIB = False

logger = logging.getLogger(__name__)

# 126邮箱POP3服务器配置
MAIL_126_POP3_HOST = "pop.126.com"
MAIL_126_POP3_PORT = 995


@dataclass
class EmailSearchFilter:
    """邮件搜索条件（search_emails 的具名参数封装）"""

    keyword: Optional[str] = None
    folder: Optional[str] = None
    limit: int = 100
    start_date: Optional[str] = None
    end_date: Optional[str] = None
    has_attachment: Optional[bool] = None


class Mail126POP3Client:
    """126邮箱POP3客户端（备用方案）"""
    
    def __init__(self, account: str = None, pwd: str = None):
        """
        初始化126邮箱POP3客户端
        
        Args:
            account: 126邮箱账号（不带@126.com后缀）
            pwd: 邮箱密码或授权码
        """
        self.account = account
        self.password = pwd
        self.pop_host = MAIL_126_POP3_HOST
        self.pop_port = MAIL_126_POP3_PORT
        self.connection = None
        self.logged_in = False
    
    def login(self) -> bool:
        """
        登录126邮箱（使用POP3协议）
        
        Returns:
            bool: 登录是否成功
        """
        if not self.account or not self.password:
            logger.error("未提供账号或密码")
            return False
        
        if not HAS_POPLIB:
            logger.error("缺少poplib库，请安装Python标准库poplib")
            return False
        
        try:
            logger.info(f"正在连接126邮箱(POP3): {self.account}")
            
            # 连接POP3服务器
            self.connection = poplib.POP3_SSL(self.pop_host, self.pop_port)
            
            # 登录
            self.connection.user(self.account)
            self.connection.pass_(self.password)
            
            self.logged_in = True
            logger.info(f"126邮箱(POP3)登录成功: {self.account}")
            return True
            
        except poplib.error_proto as e:
            logger.error(f"POP3登录失败: {e}")
            return False
        except Exception as e:
            logger.error(f"连接126邮箱异常: {e}")
            return False
    
    def logout(self):
        """登出邮箱"""
        if self.connection:
            try:
                self.connection.quit()
                logger.info("已从126邮箱(POP3)登出")
            except Exception as e:
                logger.warning(f"126邮箱(POP3)登出异常(连接可能已断开): {e}")
        self.logged_in = False
        self.connection = None
    
    def list_emails(self) -> List[Dict]:
        """
        获取邮件列表
        
        Returns:
            List[Dict]: 邮件列表
        """
        if not self.logged_in:
            logger.error("未登录")
            return []
        
        try:
            status, messages, octets = self.connection.list()
            
            emails = []
            for i, msg_line in enumerate(messages):
                parts = msg_line.decode().split()
                if len(parts) >= 2:
                    email_num = parts[0]
                    size = parts[1]
                    
                    try:
                        headers = self.connection.top(email_num, 0)
                        header_text = b'\n'.join(headers[1]).decode('utf-8', errors='replace')
                        
                        # 合并折叠的邮件头（续行以空格/tab开头）
                        lines = header_text.split('\n')
                        merged_lines = []
                        for line in lines:
                            if line and (line[0] == ' ' or line[0] == '\t'):
                                if merged_lines:
                                    merged_lines[-1] += line
                            else:
                                merged_lines.append(line)
                        
                        subject = ''
                        from_addr = ''
                        date_str = ''
                        
                        for line in merged_lines:
                            if line.lower().startswith('subject:'):
                                subject = self._decode_header(line[8:].strip())
                            elif line.lower().startswith('from:'):
                                from_addr = self._decode_header(line[5:].strip())
                            elif line.lower().startswith('date:'):
                                date_str = line[5:].strip()
                        
                        emails.append({
                            'id': email_num,
                            'number': int(email_num),
                            'subject': subject,
                            'from': from_addr,
                            'date': date_str,
                            'size': int(size)
                        })
                    except Exception:
                        emails.append({
                            'id': email_num,
                            'number': int(email_num),
                            'subject': '未知',
                            'from': '未知',
                            'date': '',
                            'size': int(size)
                        })
            
            logger.info(f"获取到 {len(emails)} 封邮件")
            return emails
            
        except Exception as e:
            logger.error(f"获取邮件列表异常: {e}")
            return []
    
    @staticmethod
    def _decode_header(header_str: str) -> str:
        """解码邮件头部"""
        if not header_str:
            return ''
        
        try:
            decoded_parts = decode_header(header_str)
            result = []
            for part, encoding in decoded_parts:
                if isinstance(part, bytes):
                    try:
                        result.append(part.decode(encoding or 'utf-8', errors='replace'))
                    except (LookupError, UnicodeDecodeError):
                        result.append(part.decode('utf-8', errors='replace'))
                else:
                    result.append(part)
            return ''.join(result)
        except Exception:
            return header_str
    
    def search_emails(self, **kwargs) -> List[Dict]:
        """
        搜索邮件（POP3不支持服务器端搜索，返回所有邮件后本地筛选）

        参数为关键字形式，收敛到 EmailSearchFilter:
            keyword: 关键字（下载后本地筛选）
            folder: 文件夹（POP3不支持，忽略）
            limit: 返回的最大邮件数量
            start_date: 开始日期 (YYYY-MM-DD)
            end_date: 结束日期 (YYYY-MM-DD)
            has_attachment: 是否只返回有附件的邮件（下载后本地筛选）

        Returns:
            List[Dict]: 邮件列表
        """
        if not self.logged_in:
            logger.error("未登录")
            return []

        try:
            flt = EmailSearchFilter(**{
                k: v for k, v in kwargs.items() if k in EmailSearchFilter.__dataclass_fields__
            })
            all_emails = self.list_emails()

            # 解析日期范围
            start_dt = None
            end_dt = None
            if flt.start_date:
                start_dt = datetime.strptime(flt.start_date, '%Y-%m-%d')
            if flt.end_date:
                end_dt = datetime.strptime(flt.end_date, '%Y-%m-%d') + timedelta(days=1)
            
            matched_emails = []
            for email_info in all_emails:
                subject = email_info.get('subject', '').lower()
                from_addr = email_info.get('from', '').lower()
                date_str = email_info.get('date', '')
                
                # 关键字匹配
                if flt.keyword and flt.keyword.lower() not in subject and flt.keyword.lower() not in from_addr:
                    continue
                
                # 日期筛选
                if start_dt or end_dt:
                    try:
                        email_date = parsedate_to_datetime(date_str)
                        # 转换为无时区的datetime以便比较
                        if email_date.tzinfo is not None:
                            email_date = email_date.replace(tzinfo=None)
                        if start_dt and email_date < start_dt:
                            continue
                        if end_dt and email_date >= end_dt:
                            continue
                    except Exception as e:
                        logger.warning(f"日期解析失败: {date_str}, 错误: {e}")
                
                matched_emails.append(email_info)
            
            # 限制数量
            matched_emails = matched_emails[-flt.limit:] if len(matched_emails) > flt.limit else matched_emails
            
            logger.info(f"POP3搜索结果: {len(matched_emails)} 封邮件")
            return matched_emails
            
        except Exception as e:
            logger.error(f"搜索邮件异常: {e}")
            return []
    
    def get_email_content(self, email_id: str) -> Optional[Dict]:
        """
        获取邮件完整内容
        
        Args:
            email_id: 邮件ID（POP3中是邮件编号）
        
        Returns:
            Dict: 邮件内容和附件信息
        """
        if not self.logged_in:
            logger.error("未登录")
            return None
        
        try:
            email_num = int(email_id)
            status, lines, octets = self.connection.retr(email_num)
            
            raw_email = b'\n'.join(lines)
            msg = email_lib.message_from_bytes(raw_email)
            
            subject = self._decode_header(msg.get('subject', ''))
            from_addr = self._decode_header(msg.get('from', ''))
            to_addr = self._decode_header(msg.get('to', ''))
            date_str = msg.get('date', '')
            
            body = ''
            attachments = []
            
            if msg.is_multipart():
                for part in msg.walk():
                    content_type = part.get_content_type()
                    content_disposition = str(part.get('Content-Disposition', ''))
                    
                    if 'attachment' in content_disposition:
                        filename = part.get_filename()
                        if filename:
                            filename = self._decode_header(filename)
                            attachments.append({
                                'filename': filename,
                                'content_type': content_type,
                                'part': part
                            })
                    elif content_type == 'text/plain' and 'attachment' not in content_disposition:
                        try:
                            charset = part.get_content_charset() or 'utf-8'
                            body = part.get_payload(decode=True).decode(charset, errors='replace')
                        except (LookupError, UnicodeDecodeError):
                            body = part.get_payload(decode=True).decode('utf-8', errors='replace')
            else:
                try:
                    charset = msg.get_content_charset() or 'utf-8'
                    body = msg.get_payload(decode=True).decode(charset, errors='replace')
                except (LookupError, UnicodeDecodeError):
                    body = msg.get_payload(decode=True).decode('utf-8', errors='replace')
            
            return {
                'id': str(email_num),
                'number': email_num,
                'subject': subject,
                'from': from_addr,
                'to': to_addr,
                'date': date_str,
                'body': body,
                'attachments': attachments,
                'has_attachment': len(attachments) > 0
            }
            
        except Exception as e:
            logger.error(f"获取邮件内容异常: {e}")
            return None
    
    def download_attachment(
        self,
        email_id: str,
        filename: str,
        save_path: str
    ) -> bool:
        """
        下载邮件附件
        
        Args:
            email_id: 邮件ID（POP3中是邮件编号）
            filename: 附件文件名
            save_path: 保存路径
        
        Returns:
            bool: 下载是否成功
        """
        if not self.logged_in:
            logger.error("未登录")
            return False
        
        try:
            email_data = self.get_email_content(email_id)
            if not email_data:
                logger.error(f"获取邮件内容失败: {email_id}")
                return False
            
            for att in email_data.get('attachments', []):
                if att['filename'] == filename:
                    part = att['part']
                    content = part.get_payload(decode=True)
                    
                    if content is None:
                        logger.warning(f"附件是嵌套消息类型，跳过: {filename}")
                        return False
                    
                    os.makedirs(os.path.dirname(save_path), exist_ok=True)
                    with open(save_path, 'wb') as f:
                        f.write(content)
                    
                    logger.info(f"已下载附件: {save_path}")
                    return True
            
            logger.error(f"未找到附件: {filename}")
            return False
            
        except Exception as e:
            logger.error(f"下载附件异常: {e}")
            return False
    
    def download_all_attachments(
        self,
        email_id: str,
        output_dir: str
    ) -> List[str]:
        """
        下载邮件的所有附件
        
        Args:
            email_id: 邮件ID（POP3中是邮件编号）
            output_dir: 输出目录
        
        Returns:
            List[str]: 保存的文件路径列表
        """
        saved_files = []
        
        try:
            email_data = self.get_email_content(email_id)
            if not email_data:
                logger.error(f"获取邮件内容失败: {email_id}")
                return saved_files
            
            os.makedirs(output_dir, exist_ok=True)
            
            for att in email_data.get('attachments', []):
                filename = att['filename']
                safe_filename = self._sanitize_filename(filename)
                save_path = os.path.join(output_dir, safe_filename)
                
                if self.download_attachment(email_id, filename, save_path):
                    saved_files.append(save_path)
            
            return saved_files
            
        except Exception as e:
            logger.error(f"下载所有附件异常: {e}")
            return saved_files
    
    @staticmethod
    def _sanitize_filename(filename: str) -> str:
        """清理文件名中的非法字符"""
        illegal_chars = '<>:"|?*'
        for char in illegal_chars:
            filename = filename.replace(char, '_')
        
        filename = re.sub(r'[\x00-\x1f]', '', filename)
        
        if not filename or filename.strip() == '':
            filename = f"attachment_{abs(hash(filename)) % 100000}"
        
        return filename
    
    @staticmethod
    def _parse_date_to_str(date_str: str) -> str:
        """将邮件日期字符串转换为可读格式 (YYYY-MM-DD HH:MM:SS)"""
        if not date_str:
            return ''
        try:
            dt = parsedate_to_datetime(date_str)
            return dt.strftime('%Y-%m-%d %H:%M:%S')
        except Exception:
            return date_str
    
    def export_emails_to_json(self, date: str, output_dir: str = './output') -> bool:
        """导出指定日期的邮件列表到JSON"""
        # 在输出目录下创建日期子目录
        date_dir = os.path.join(output_dir, date)
        os.makedirs(date_dir, exist_ok=True)
        
        # 搜索邮件
        emails = self.search_emails(
            start_date=date,
            end_date=date,
            limit=10000
        )
        
        email_list = []
        for msg in emails:
            email_list.append({
                'id': msg.get('id', ''),
                'subject': self._decode_header(msg.get('subject', '')),
                'from': self._decode_header(msg.get('from', '')),
                'sentDate': self._parse_date_to_str(msg.get('date', '')),
                'size': msg.get('size', 0),
            })
        
        # 保存JSON到日期子目录
        json_file = os.path.join(date_dir, f'emails_{date}.json')
        with open(json_file, 'w', encoding='utf-8') as f:
            json.dump({
                'date': date,
                'total': len(email_list),
                'emails': email_list
            }, f, ensure_ascii=False, indent=2)
        
        logger.info(f"已导出 {len(email_list)} 封邮件到 {json_file}")
        return True
    
    def download_email_details(self, date_str: str, project_path: str) -> bool:
        """下载指定日期邮件的详情和附件"""
        # 在输出目录下使用日期子目录
        date_dir = os.path.join(project_path, date_str)
        attachments_dir = os.path.join(date_dir, 'attachments')
        os.makedirs(attachments_dir, exist_ok=True)
        
        # 读取邮件列表JSON
        email_json_file = os.path.join(date_dir, f'emails_{date_str}.json')
        
        if not os.path.exists(email_json_file):
            logger.error(f"邮件列表文件不存在: {email_json_file}")
            return False
        
        with open(email_json_file, 'r', encoding='utf-8') as f:
            emails_data = json.load(f)
        
        emails = emails_data.get('emails', [])
        
        for email in emails:
            email_id = email.get('id')
            if not email_id:
                continue
            
            # 先下载到临时目录，有文件再创建正式目录
            tmp_dir = tempfile.mkdtemp()
            try:
                files = self.download_all_attachments(email_id, tmp_dir)
                if files:
                    email_attachments_dir = os.path.join(attachments_dir, email_id)
                    os.makedirs(email_attachments_dir, exist_ok=True)
                    for f in files:
                        shutil.move(f, os.path.join(email_attachments_dir, os.path.basename(f)))
            finally:
                shutil.rmtree(tmp_dir, ignore_errors=True)
        
        logger.info(f"邮件详情下载完成，共 {len(emails)} 封邮件")
        return True


def main():
    import argparse
    
    parser = argparse.ArgumentParser(description='126邮箱客户端（POP3协议）')
    parser.add_argument('-a', '--account', required=True, help='126邮箱账号')
    parser.add_argument('-p', '--password', required=True, help='邮箱密码或授权码')
    parser.add_argument('--keyword', help='搜索关键字')
    parser.add_argument('--date', help='目标日期 (YYYY-MM-DD)')
    parser.add_argument('--start-date', help='开始日期 (YYYY-MM-DD)')
    parser.add_argument('--end-date', help='结束日期 (YYYY-MM-DD)')
    parser.add_argument('--output-dir', default='./output', help='输出目录')
    
    args = parser.parse_args()
    
    # 如果只指定了 --date，则 start_date 和 end_date 都设为该日期
    if args.date and not args.start_date:
        args.start_date = args.date
    if args.date and not args.end_date:
        args.end_date = args.date
    
    client = Mail126POP3Client(args.account, args.password)
    
    if client.login():
        try:
            date = args.date or args.start_date or datetime.now(timezone.utc).strftime('%Y-%m-%d')
            
            # 步骤1: 导出邮件列表到JSON
            logger.info("步骤1: 导出邮件列表...")
            client.export_emails_to_json(date, args.output_dir)

            # 步骤2: 下载附件到 attachments 子目录
            logger.info("步骤2: 下载附件...")
            client.download_email_details(date, args.output_dir)
            
            logger.info("完成! 输出目录: %s", args.output_dir)
        finally:
            client.logout()


if __name__ == "__main__":
    main()
