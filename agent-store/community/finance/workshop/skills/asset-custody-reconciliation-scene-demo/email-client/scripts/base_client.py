# -*- coding: utf-8 -*-
"""
邮件客户端基础类
定义通用的邮件客户端接口和工具函数
"""

import os
import re
import json
import logging
import zipfile
import shutil
import base64
import email as email_lib
from datetime import datetime, timedelta, timezone
from typing import Optional, List, Dict, Any

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


class BaseEmailClient:
    """邮件客户端基类"""
    
    def __init__(self, account: str = None, pwd: str = None):
        self.account = account
        self.password = pwd
        self.logged_in = False
    
    def login(self) -> bool:
        """登录邮件服务器"""
        raise NotImplementedError("子类必须实现login方法")
    
    def logout(self):
        """登出邮件服务器"""
        raise NotImplementedError("子类必须实现logout方法")
    
    def search_emails(self, **kwargs) -> List[Dict]:
        """搜索邮件"""
        raise NotImplementedError("子类必须实现search_emails方法")
    
    def get_email_content(self, email_id: str) -> Optional[Dict]:
        """获取邮件内容"""
        raise NotImplementedError("子类必须实现get_email_content方法")
    
    def download_attachment(self, email_id: str, filename: str, save_path: str) -> bool:
        """下载单个附件"""
        raise NotImplementedError("子类必须实现download_attachment方法")
    
    def download_all_attachments(self, email_id: str, output_dir: str) -> List[str]:
        """下载邮件的所有附件"""
        raise NotImplementedError("子类必须实现download_all_attachments方法")
    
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
    
    @staticmethod
    def _sanitize_filename(filename: str) -> str:
        """清理文件名中的非法字符"""
        illegal_chars = '<>:"|?*'
        for char in illegal_chars:
            filename = filename.replace(char, '_')
        
        # 移除控制字符
        filename = re.sub(r'[\x00-\x1f]', '', filename)
        
        # 确保文件名不为空
        if not filename or filename.strip() == '':
            filename = f"attachment_{abs(hash(filename)) % 100000}"
        
        return filename
    
    @staticmethod
    def _fix_encoding(name: str) -> str:
        """修复ZIP文件名编码问题"""
        if not isinstance(name, str):
            name = str(name)
        
        garbled_chars = '╞╜░▓└φ▓╞╚╖╚╧╡Ñ╛╗╓╡╨═╕÷▌▍█▌'
        has_garbled = any(c in name for c in garbled_chars)
        
        if has_garbled:
            try:
                bytes_data = name.encode('iso-8859-1')
                decoded = bytes_data.decode('gbk', errors='ignore')
                if any('\u4e00' <= c <= '\u9fff' for c in decoded):
                    return decoded
            except Exception as e:
                logger.warning("修复ZIP文件名编码失败: %s", e)
            return f"unnamed_{abs(hash(name)) % 100000}.pdf"
        
        return name
    
    def _unzip_attachments(self, attachments_dir: str) -> List[str]:
        """解压目录中的ZIP文件"""
        extracted_files = []
        
        if not os.path.exists(attachments_dir):
            return extracted_files
        
        zip_files = [f for f in os.listdir(attachments_dir) if f.lower().endswith('.zip')]
        
        for zip_name in zip_files:
            zip_path = os.path.join(attachments_dir, zip_name)
            
            try:
                extract_dir = os.path.join(attachments_dir, zip_name[:-4])
                
                if os.path.exists(extract_dir):
                    shutil.rmtree(extract_dir)
                os.makedirs(extract_dir)
                
                with zipfile.ZipFile(zip_path, 'r') as zip_ref:
                    for member in zip_ref.namelist():
                        safe_name = self._fix_encoding(member)
                        safe_name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', '_', safe_name)
                        
                        target_path = os.path.join(extract_dir, safe_name)
                        
                        with zip_ref.open(member) as src:
                            with open(target_path, 'wb') as dst:
                                shutil.copyfileobj(src, dst)
                
                os.remove(zip_path)
                extracted_files.append(zip_name)
                logger.info(f"已解压: {zip_name}")
                
            except zipfile.BadZipFile:
                logger.error(f"无效的ZIP文件: {zip_name}")
            except Exception as e:
                logger.error(f"解压失败: {e}")
        
        return extracted_files
    
    def search_and_download_attachments(
        self,
        keyword: str,
        output_dir: str,
        unzip: bool = True,
        incremental: bool = True,
        **kwargs
    ) -> Dict[str, Any]:
        """
        搜索邮件并下载附件（通用实现，支持增量下载）

        Args:
            keyword: 关键字
            output_dir: 输出目录
            unzip: 是否自动解压ZIP文件
            incremental: 是否启用增量下载（默认True，只下载新增邮件）
            **kwargs: start_date (str), end_date (str) 等可选搜索条件

        Returns:
            Dict: 搜索和下载结果
        """
        start_date = kwargs.get('start_date')
        end_date = kwargs.get('end_date')
        if not self.logged_in:
            return {
                'success': False,
                'error': '未登录',
                'emails_found': 0,
                'attachments_downloaded': 0,
                'files': [],
                'new': 0,
                'skipped': 0
            }

        try:
            # 搜索邮件
            emails = self.search_emails(
                keyword=keyword,
                limit=1000,
                start_date=start_date,
                end_date=end_date,
                has_attachment=True
            )

            if not emails:
                logger.info(f"未找到包含关键字 '{keyword}' 的邮件")
                return {
                    'success': True,
                    'error': None,
                    'emails_found': 0,
                    'attachments_downloaded': 0,
                    'files': [],
                    'new': 0,
                    'skipped': 0
                }

            logger.info(f"找到 {len(emails)} 封包含关键字 '{keyword}' 的邮件")

            # 创建输出目录
            keyword_dir = os.path.join(output_dir, keyword)
            os.makedirs(keyword_dir, exist_ok=True)

            # 增量下载：读取历史记录
            processed_file = os.path.join(keyword_dir, 'processed_emails.json')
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

            downloaded_files = []
            attachment_count = 0
            new_downloaded = 0
            skipped_count = 0

            # 下载每封邮件的附件
            for email_info in emails:
                email_id = email_info['id']
                subject = email_info.get('subject', 'unknown')

                # 增量检查：跳过已处理的邮件
                if incremental and email_id in processed_emails:
                    logger.debug("跳过已处理邮件: %s - %s", email_id, subject)
                    skipped_count += 1
                    continue

                # 为每封邮件创建单独目录
                email_dir = os.path.join(keyword_dir, str(email_id))
                os.makedirs(email_dir, exist_ok=True)

                # 下载附件
                files = self.download_all_attachments(email_id, email_dir)

                # 自动解压ZIP文件
                if unzip and files:
                    for file_path in files:
                        if file_path.lower().endswith('.zip'):
                            self._unzip_attachments(os.path.dirname(file_path))

                if files:
                    downloaded_files.extend(files)
                    attachment_count += len(files)
                    new_downloaded += 1
                    processed_emails.add(email_id)
                    logger.info(f"下载成功: [{subject}] - {len(files)} 个附件")
                else:
                    # 无附件也算处理成功
                    new_downloaded += 1
                    processed_emails.add(email_id)
                    logger.debug("邮件无附件: %s - %s", email_id, subject)

            # 保存已处理记录
            if incremental:
                try:
                    with open(processed_file, 'w', encoding='utf-8') as f:
                        json.dump({
                            'keyword': keyword,
                            'processed_ids': list(processed_emails),
                            'update_time': datetime.now(timezone.utc).strftime('%Y-%m-%d %H:%M:%S')
                        }, f, ensure_ascii=False, indent=2)
                except Exception as e:
                    logger.warning(f"保存历史记录失败: {e}")

            logger.info(f"下载完成: 新增 {new_downloaded}, 跳过 {skipped_count}, 共 {attachment_count} 个附件")

            return {
                'success': True,
                'error': None,
                'emails_found': len(emails),
                'attachments_downloaded': attachment_count,
                'files': downloaded_files,
                'new': new_downloaded,
                'skipped': skipped_count
            }

        except Exception as e:
            logger.error(f"搜索和下载附件异常: {e}")
            return {
                'success': False,
                'error': str(e),
                'emails_found': 0,
                'attachments_downloaded': 0,
                'files': [],
                'new': 0,
                'skipped': 0
            }
