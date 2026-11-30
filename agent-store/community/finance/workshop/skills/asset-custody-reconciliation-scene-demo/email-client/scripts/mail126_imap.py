# -*- coding: utf-8 -*-
"""
126邮箱客户端（IMAP协议）
支持IMAP协议搜索和下载邮件附件
"""

import os
import re
import json
import logging
import shutil
import tempfile
import email as email_lib
from email.utils import parsedate_to_datetime
from datetime import datetime, timedelta, timezone
from typing import Optional, List, Dict, Any

# IMAP支持
try:
    import imaplib
    HAS_IMAPLIB = True
    # 注册ID命令（RFC 2971），126邮箱必须发送此命令
    imaplib.Commands['ID'] = ('NONAUTH', 'AUTH', 'SELECTED')
except ImportError:
    HAS_IMAPLIB = False

logger = logging.getLogger(__name__)

# 126邮箱IMAP服务器配置
MAIL_126_IMAP_HOST = "imap.126.com"
MAIL_126_IMAP_PORT = 993


class Mail126Client:
    """126邮箱客户端（IMAP协议）"""
    
    def __init__(self, account: str = None, pwd: str = None):
        """
        初始化126邮箱客户端
        
        Args:
            account: 126邮箱账号（不带@126.com后缀）
            pwd: 邮箱密码或授权码
        """
        self.account = account
        self.password = pwd
        self.imap_host = MAIL_126_IMAP_HOST
        self.imap_port = MAIL_126_IMAP_PORT
        self.connection = None
        self.logged_in = False
    
    def login(self) -> bool:
        """
        登录126邮箱
        
        Returns:
            bool: 登录是否成功
        """
        if not self.account or not self.password:
            logger.error("未提供账号或密码")
            return False
        
        if not HAS_IMAPLIB:
            logger.error("缺少imaplib库，请安装Python标准库imaplib")
            return False
        
        try:
            logger.info(f"正在连接126邮箱: {self.account}")
            
            # 连接IMAP服务器
            self.connection = imaplib.IMAP4_SSL(self.imap_host, self.imap_port)
            
            # 登录
            self.connection.login(self.account, self.password)
            
            # 126邮箱要求登录后发送ID命令，否则会报 "Unsafe Login"
            # 这是网易邮箱的安全策略，参考 RFC 2971
            try:
                # pylint: disable=protected-access
                args = (
                    'name', 'IMAPClient',
                    'version', '1.0.0',
                    'vendor', 'EmailClient',
                )
                typ, dat = self.connection._simple_command(
                    'ID',
                    '("' + '" "'.join(args) + '")'
                )
                logger.info(f"IMAP ID命令响应: {typ} {dat}")
            except Exception as e:
                logger.warning(f"发送IMAP ID命令失败（可能不影响使用）: {e}")
            
            self.logged_in = True
            logger.info(f"126邮箱登录成功: {self.account}")
            return True
            
        except imaplib.IMAP4.error as e:
            logger.error(f"IMAP登录失败: {e}")
            return False
        except Exception as e:
            logger.error(f"连接126邮箱异常: {e}")
            return False
    
    def logout(self):
        """登出邮箱"""
        if self.connection:
            try:
                self.connection.logout()
                logger.info("已从126邮箱登出")
            except Exception as e:
                logger.warning("登出126邮箱异常: %s", e)
        self.logged_in = False
        self.connection = None
    
    def list_folders(self) -> List[Dict[str, str]]:
        """
        列出所有文件夹
        
        Returns:
            List[Dict]: 文件夹列表
        """
        if not self.logged_in:
            logger.error("未登录")
            return []
        
        try:
            status, folders = self.connection.list()
            
            if status != 'OK' or not folders:
                logger.warning(f"获取文件夹列表失败: {status}")
                return []
            
            logger.info(f"文件夹列表状态: {status}")
            logger.info(f"文件夹数量: {len(folders) if folders else 0}")
            
            folder_list = []
            if folders:
                for folder in folders:
                    if isinstance(folder, bytes):
                        folder_str = folder.decode('utf-8', errors='replace')
                    else:
                        folder_str = str(folder)
                    
                    logger.info(f"原始文件夹: {folder_str}")
                    
                    parts = folder_str.strip().split('"')
                    if len(parts) >= 2:
                        folder_name = parts[-2] if parts[-1].strip() == '' else parts[-1].strip()
                    else:
                        parts = folder_str.strip().split()
                        folder_name = parts[-1].strip('"') if parts else folder_str
                    
                    folder_name = folder_name.strip()
                    if folder_name:
                        folder_list.append({'name': folder_name, 'raw': folder_str})
                        logger.info(f"解析后文件夹名: {folder_name}")
            
            return folder_list
            
        except Exception as e:
            logger.error(f"获取文件夹列表失败: {e}")
            import traceback
            traceback.print_exc()
            return []
    
    def search_emails(
        self,
        keyword: str = None,
        folder: str = "INBOX",
        limit: int = 100,
        has_attachment: bool = None,
        unread_only: bool = False,
        **kwargs
    ) -> List[Dict]:
        """
        搜索邮件
        
        Args:
            keyword: 关键字（搜索主题）
            folder: 文件夹名称，默认为收件箱
            limit: 返回的最大邮件数量
            has_attachment: 是否只返回有附件的邮件
            unread_only: 是否只返回未读邮件
        
        Returns:
            List[Dict]: 邮件列表
        """
        start_date = kwargs.get('start_date')
        end_date = kwargs.get('end_date')
        if not self.logged_in:
            logger.error("未登录")
            return []
        
        try:
            folder_names = [folder, 'INBOX']
            folder_selected = None
            select_error = None
            
            for f in folder_names:
                try:
                    logger.info(f"尝试选择文件夹: {repr(f)}")
                    status, msg = self.connection.select(f)
                    logger.info(f"选择结果: status={status}, msg={msg}")
                    if status == 'OK':
                        folder_selected = f
                        logger.info(f"已成功选择文件夹: {f}")
                        break
                    else:
                        select_error = msg
                except Exception as e:
                    logger.warning(f"选择文件夹 {f} 异常: {e}")
                    select_error = str(e)
                    continue
            
            if not folder_selected:
                logger.warning(f"标准文件夹选择失败 ({select_error})，尝试获取文件夹列表...")
                folders = self.list_folders()
                if folders:
                    for folder_info in folders:
                        folder_name = folder_info['name']
                        try:
                            status, msg = self.connection.select(folder_name)
                            logger.info(f"选择结果: status={status}, msg={msg}")
                            if status == 'OK':
                                folder_selected = folder_name
                                logger.info(f"已成功选择文件夹: {folder_name}")
                                break
                            else:
                                select_error = msg
                                logger.warning(f"选择文件夹 {folder_name} 失败: {msg}")
                        except Exception as e:
                            logger.warning(f"选择文件夹 {folder_name} 异常: {e}")
                            select_error = str(e)
                            continue
                    
                    if not folder_selected:
                        logger.error(f"无法选择任何文件夹，最后错误: {select_error}")
                        return []
                else:
                    logger.error(f"获取文件夹列表失败")
                    return []
            
            # 构建搜索条件
            search_criteria = []
            
            if keyword:
                search_criteria.append(f'SUBJECT "{keyword}"')
            
            if start_date:
                start_formatted = datetime.strptime(start_date, '%Y-%m-%d').strftime('%d-%b-%Y')
                search_criteria.append(f'SINCE {start_formatted}')
            
            if end_date:
                end_dt = datetime.strptime(end_date, '%Y-%m-%d') + timedelta(days=1)
                search_criteria.append(f'BEFORE {end_dt.strftime("%d-%b-%Y")}')
            
            if has_attachment:
                search_criteria.append('HASATTACHMENT')
            
            if unread_only:
                search_criteria.append('UNSEEN')
            
            if search_criteria:
                search_query = '(' + ' '.join(search_criteria) + ')'
            else:
                search_query = 'ALL'
            
            logger.info(f"搜索邮件: {search_query}")
            
            # 126邮箱不支持 CHARSET UTF-8 搜索，改为日期搜索 + 本地过滤
            # 先构建不含 SUBJECT 和 HASATTACHMENT 的搜索条件
            search_criteria_basic = []
            if start_date:
                start_formatted = datetime.strptime(start_date, '%Y-%m-%d').strftime('%d-%b-%Y')
                search_criteria_basic.append(f'SINCE {start_formatted}')
            if end_date:
                end_dt = datetime.strptime(end_date, '%Y-%m-%d') + timedelta(days=1)
                search_criteria_basic.append(f'BEFORE {end_dt.strftime("%d-%b-%Y")}')
            if unread_only:
                search_criteria_basic.append('UNSEEN')
            
            if search_criteria_basic:
                search_query_basic = '(' + ' '.join(search_criteria_basic) + ')'
            else:
                search_query_basic = 'ALL'
            
            status, email_ids = self.connection.search(None, search_query_basic)
            
            if status != 'OK':
                logger.error(f"搜索失败: {status}")
                return []
            
            ids = email_ids[0].split() if email_ids and email_ids[0] else []
            logger.info(f"找到 {len(ids)} 封邮件（未过滤）")
            logger.info(f"邮件ID列表: {ids[:10]}...")  # 只显示前10个
            
            ids = ids[-limit:] if len(ids) > limit else ids
            
            emails = []
            for email_id in ids:
                logger.info(f"获取邮件头: {email_id}")
                email_info = self._get_email_header(email_id)
                if email_info:
                    logger.info(f"邮件信息: {email_info.get('subject', 'N/A')[:30]}")
                    # 本地过滤关键字
                    if keyword:
                        subject = email_info.get('subject', '')
                        if keyword not in subject:
                            logger.info(f"关键字不匹配，跳过")
                            continue
                    # 本地过滤附件
                    if has_attachment and not email_info.get('has_attachment', False):
                        logger.info(f"无附件，跳过")
                        continue
                    emails.append(email_info)
                else:
                    logger.warning(f"获取邮件头失败: {email_id}")
            
            return emails
            
        except Exception as e:
            logger.error(f"搜索邮件异常: {e}")
            import traceback
            traceback.print_exc()
            return []
    
    def _get_email_header(self, email_id) -> Optional[Dict]:
        """获取邮件头部信息"""
        try:
            # 使用 BODY.PEEK[HEADER] 获取原始邮件头部字节
            status, msg_data = self.connection.fetch(email_id, '(BODY.PEEK[HEADER])')
            
            if status != 'OK':
                logger.error(f"FETCH 失败: {status}")
                return None
            
            raw_header = None
            for response_part in msg_data:
                if isinstance(response_part, tuple):
                    # response_part 格式: (b'1 (BODY[HEADER] {size})', header_bytes)
                    raw_header = response_part[1]
                    break
            
            if not raw_header:
                logger.error(f"未获取到邮件头部数据")
                return None
            
            msg = email_lib.message_from_bytes(raw_header)
            
            subject = msg.get('subject', '')
            subject = self._decode_header(subject)
            
            from_addr = msg.get('from', '')
            from_addr = self._decode_header(from_addr)
            
            date_str = msg.get('date', '')
            
            msg_id = msg.get('message-id', str(email_id))
            
            # 获取完整邮件以检查附件（使用 BODY.PEEK 避免改变已读状态）
            has_attachment = False
            status2, msg_data2 = self.connection.fetch(email_id, '(BODY.PEEK[])')
            if status2 == 'OK':
                for response_part in msg_data2:
                    if isinstance(response_part, tuple):
                        full_msg = email_lib.message_from_bytes(response_part[1])
                        if full_msg.is_multipart():
                            for part in full_msg.walk():
                                content_disposition = part.get('Content-Disposition', '')
                                if content_disposition and 'attachment' in content_disposition:
                                    has_attachment = True
                                    break
                        break
            
            return {
                'id': email_id.decode() if isinstance(email_id, bytes) else str(email_id),
                'message_id': msg_id,
                'subject': subject,
                'from': from_addr,
                'date': date_str,
                'has_attachment': has_attachment
            }
            
        except Exception as e:
            logger.error(f"获取邮件头部失败: {e}")
            import traceback
            traceback.print_exc()
            return None
    
    @staticmethod
    def _decode_header(header_str: str) -> str:
        """解码邮件头部"""
        if not header_str:
            return ''
        
        try:
            decoded_parts = email_lib.header.decode_header(header_str)
            result = []
            for part, encoding in decoded_parts:
                if isinstance(part, bytes):
                    try:
                        result.append(part.decode(encoding or 'utf-8', errors='replace'))
                    except Exception:
                        result.append(part.decode('utf-8', errors='replace'))
                else:
                    result.append(part)
            return ''.join(result)
        except Exception:
            return header_str
    
    def get_email_content(self, email_id: str) -> Optional[Dict]:
        """
        获取邮件完整内容
        
        Args:
            email_id: 邮件ID
        
        Returns:
            Dict: 邮件内容和附件信息
        """
        if not self.logged_in:
            logger.error("未登录")
            return None
        
        try:
            status, msg_data = self.connection.fetch(email_id, '(RFC822)')
            
            if status != 'OK':
                logger.error(f"获取邮件失败: {status}")
                return None
            
            raw_email = msg_data[0][1]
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
                        except Exception as e:
                            logger.warning("解析text/plain邮件体失败: %s", e)
                    elif content_type == 'text/html' and not body and 'attachment' not in content_disposition:
                        try:
                            charset = part.get_content_charset() or 'utf-8'
                            body = part.get_payload(decode=True).decode(charset, errors='replace')
                        except Exception as e:
                            logger.warning("解析text/html邮件体失败: %s", e)
            else:
                try:
                    charset = msg.get_content_charset() or 'utf-8'
                    body = msg.get_payload(decode=True).decode(charset, errors='replace')
                except Exception as e:
                    logger.warning("解析邮件体失败: %s", e)
            
            return {
                'id': email_id,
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
            email_id: 邮件ID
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
            email_id: 邮件ID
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
                'subject': msg.get('subject', ''),
                'from': msg.get('from', ''),
                'to': msg.get('to', ''),
                'sentDate': self._parse_date_to_str(msg.get('date', '')),
                'size': msg.get('size', 0),
                'hasAttachment': msg.get('has_attachment', False),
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

        # 读取邮件列表JSON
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

            # 跳过无附件的邮件
            if not email.get('hasAttachment', False):
                logger.debug("跳过无附件邮件: %s", email_id)
                result['new'] += 1
                processed_emails.add(email_id)
                continue

            # 先下载到临时目录，有文件再移到正式目录
            tmp_dir = tempfile.mkdtemp()
            try:
                files = self.download_all_attachments(email_id, tmp_dir)
                if files:
                    email_attachments_dir = os.path.join(attachments_dir, email_id)
                    os.makedirs(email_attachments_dir, exist_ok=True)
                    for f in files:
                        shutil.move(f, os.path.join(email_attachments_dir, os.path.basename(f)))
                    logger.info(f"下载成功: {email_id} - {len(files)} 个附件")
                    result['new'] += 1
                    processed_emails.add(email_id)
                else:
                    # 无附件也算处理成功（记录到已处理）
                    result['new'] += 1
                    processed_emails.add(email_id)
            except Exception as e:
                logger.error(f"下载失败: {email_id} - {e}")
                result['failed'] += 1
                result['failed_ids'].append(email_id)
            finally:
                shutil.rmtree(tmp_dir, ignore_errors=True)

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


def main():
    import argparse
    
    parser = argparse.ArgumentParser(description='126邮箱客户端（IMAP协议）')
    parser.add_argument('-a', '--account', required=True, help='126邮箱账号')
    parser.add_argument('-p', '--password', required=True, help='邮箱密码或授权码')
    parser.add_argument('--keyword', help='搜索关键字')
    parser.add_argument('--date', help='目标日期 (YYYY-MM-DD)')
    parser.add_argument('--start-date', help='开始日期 (YYYY-MM-DD)')
    parser.add_argument('--end-date', help='结束日期 (YYYY-MM-DD)')
    parser.add_argument('--output-dir', default='./output', help='输出目录')
    parser.add_argument('--folder', default='INBOX', help='邮件文件夹')
    
    args = parser.parse_args()
    
    # 如果只指定了 --date，则 start_date 和 end_date 都设为该日期
    if args.date and not args.start_date:
        args.start_date = args.date
    if args.date and not args.end_date:
        args.end_date = args.date
    
    client = Mail126Client(args.account, args.password)
    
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