# -*- coding: utf-8 -*-
"""
PDF解析器基础类
提供PDF文本提取、表格提取和ZIP解压功能
"""

import os
import re
import json
import hashlib
import logging
import zipfile
import tempfile
import shutil
from typing import Dict, List, Optional, Any

try:
    import pdfplumber
    HAS_PDFPLUMBER = True
except ImportError:
    HAS_PDFPLUMBER = False

logger = logging.getLogger(__name__)


class BasePDFParser:
    """PDF解析器基类"""

    # 支持解压的文件扩展名
    ARCHIVE_EXTENSIONS = {'.zip'}

    def __init__(self):
        """初始化解析器"""
        self.logger = logging.getLogger(self.__class__.__name__)

    # ==================== ZIP 解压相关 ====================

    def is_archive(self, file_path: str) -> bool:
        """判断文件是否为压缩包"""
        ext = os.path.splitext(file_path)[1].lower()
        return ext in self.ARCHIVE_EXTENSIONS

    def list_zip_contents(self, zip_path: str, extensions: Optional[List[str]] = None) -> List[str]:
        """
        列出 ZIP 文件内的文件列表

        Args:
            zip_path: ZIP 文件路径
            extensions: 过滤扩展名列表，如 ['.pdf']，为 None 则返回全部

        Returns:
            List[str]: ZIP 内文件名列表（仅 basename）
        """
        results = []
        try:
            with zipfile.ZipFile(zip_path, 'r') as zf:
                for name in zf.namelist():
                    if name.endswith('/'):
                        continue
                    basename = os.path.basename(name)
                    if not basename:
                        continue
                    if extensions:
                        ext = os.path.splitext(basename)[1].lower()
                        if ext not in [e.lower() for e in extensions]:
                            continue
                    results.append(basename)
        except Exception as e:
            self.logger.warning(f"读取 ZIP 失败: {zip_path}, 错误: {e}")
        return results

    def extract_zip(self, zip_path: str, output_dir: str, extensions: Optional[List[str]] = None) -> List[str]:
        """
        解压 ZIP 文件到指定目录

        Args:
            zip_path: ZIP 文件路径
            output_dir: 输出目录
            extensions: 过滤扩展名列表，为 None 则解压全部

        Returns:
            List[str]: 解压后的文件路径列表
        """
        extracted = []
        try:
            os.makedirs(output_dir, exist_ok=True)
            with zipfile.ZipFile(zip_path, 'r') as zf:
                for info in zf.infolist():
                    if info.is_dir():
                        continue
                    basename = os.path.basename(info.filename)
                    if not basename:
                        continue
                    if extensions:
                        ext = os.path.splitext(basename)[1].lower()
                        if ext not in [e.lower() for e in extensions]:
                            continue

                    # 安全解压：防止路径穿越
                    target_path = os.path.join(output_dir, basename)
                    target_path = os.path.normpath(target_path)
                    if not target_path.startswith(os.path.normpath(output_dir)):
                        self.logger.warning(f"跳过不安全路径: {info.filename}")
                        continue

                    with zf.open(info) as src, open(target_path, 'wb') as dst:
                        dst.write(src.read())
                    extracted.append(target_path)

        except Exception as e:
            self.logger.error(f"解压 ZIP 失败: {zip_path}, 错误: {e}")

        return extracted

    def scan_attachments_dir(self, attachments_dir: str, extensions: Optional[List[str]] = None) -> Dict[str, str]:
        """
        扫描附件目录，收集所有文件（含 ZIP 内部文件）

        返回文件 basename 到实际路径的映射。对于 ZIP 内的文件，
        会解压到临时目录并返回临时路径。

        Args:
            attachments_dir: 附件目录路径
            extensions: 过滤扩展名列表

        Returns:
            Dict[str, str]: {basename: file_path} 映射
        """
        file_map = {}

        if not os.path.isdir(attachments_dir):
            return file_map

        # 1. 扫描目录中的所有普通文件
        for root, dirs, files in os.walk(attachments_dir):
            for fname in files:
                fpath = os.path.join(root, fname)
                if extensions:
                    ext = os.path.splitext(fname)[1].lower()
                    if ext not in [e.lower() for e in extensions]:
                        continue
                file_map[fname] = fpath

        # 2. 扫描 ZIP 文件（递归查找）
        zip_files = []
        for root, dirs, files in os.walk(attachments_dir):
            for fname in files:
                fpath = os.path.join(root, fname)
                if self.is_archive(fpath):
                    zip_files.append(fpath)
        
        if zip_files:
            temp_dir = tempfile.mkdtemp(prefix="zip_extract_")
            try:
                for zip_path in zip_files:
                    extracted = self.extract_zip(zip_path, temp_dir, extensions)
                    for fpath in extracted:
                        fname = os.path.basename(fpath)
                        if fname not in file_map:
                            file_map[fname] = fpath
            except Exception as e:
                self.logger.error(f"处理 ZIP 文件失败: {e}")
                shutil.rmtree(temp_dir, ignore_errors=True)

        return file_map

    def extract_all_archives(self, attachments_dir: str, output_dir: Optional[str] = None) -> List[str]:
        """
        解压附件目录中的所有压缩包

        Args:
            attachments_dir: 附件目录路径
            output_dir: 解压输出目录，默认在 attachments_dir 下创建 extracted 子目录

        Returns:
            List[str]: 解压后的文件路径列表
        """
        if output_dir is None:
            output_dir = os.path.join(attachments_dir, 'extracted')

        all_extracted = []

        zip_files = [
            os.path.join(attachments_dir, f)
            for f in os.listdir(attachments_dir)
            if self.is_archive(f)
        ]

        for zip_path in zip_files:
            zip_name = os.path.basename(zip_path)
            logger.info(f"解压: {zip_name}")
            files = self.extract_zip(zip_path, output_dir)
            all_extracted.extend(files)
            logger.info(f"  解压出 {len(files)} 个文件")

        return all_extracted

    # ==================== PDF 解析相关 ====================

    def extract_raw_data(self, pdf_path: str) -> Dict[str, Any]:
        """
        提取PDF原始数据（文本和表格）

        Args:
            pdf_path: PDF文件路径

        Returns:
            Dict: 包含文本和表格的原始数据
        """
        if not HAS_PDFPLUMBER:
            return {"error": "pdfplumber未安装，请运行: pip install pdfplumber"}

        if not os.path.exists(pdf_path):
            return {"error": f"文件不存在: {pdf_path}"}

        result = {
            "file_name": os.path.basename(pdf_path),
            "pages": [],
            "text": "",
            "tables": []
        }

        try:
            with pdfplumber.open(pdf_path) as pdf:
                for page_num, page in enumerate(pdf.pages, 1):
                    page_text = page.extract_text() or ""
                    page_tables = page.extract_tables() or []

                    result["pages"].append({
                        "page_num": page_num,
                        "text": page_text,
                        "tables": page_tables
                    })

                    result["text"] += page_text + "\n"
                    if page_tables:
                        result["tables"].extend(page_tables)

            return result

        except Exception as e:
            self.logger.error(f"提取PDF数据失败: {e}")
            return {"error": str(e)}

    @staticmethod
    def extract_field(text: str, patterns: List[tuple]) -> Dict[str, str]:
        """
        使用正则表达式模式提取字段

        Args:
            text: 文本内容
            patterns: [(正则模式, 字段名), ...]

        Returns:
            Dict: 提取的字段值
        """
        result = {}

        for pattern, field in patterns:
            match = re.search(pattern, text)
            if match:
                value = match.group(1).replace(",", "").strip()
                result[field] = value

        return result

    @staticmethod
    def clean_number(value: str) -> str:
        """
        清理数字字符串，移除逗号和空格

        Args:
            value: 原始值

        Returns:
            str: 清理后的值
        """
        if not value:
            return ""
        return str(value).replace(",", "").strip()

    @staticmethod
    def parse_date(text: str, patterns: List[tuple]) -> Optional[str]:
        """
        提取日期

        Args:
            text: 文本内容
            patterns: 日期正则模式列表

        Returns:
            str: 提取的日期或None
        """
        for pattern, _ in patterns:
            match = re.search(pattern, text)
            if match:
                return match.group(1).strip()
        return None

    @staticmethod
    def extract_table_records(tables: List, columns: List[str]) -> List[Dict]:
        """
        从表格中提取记录

        Args:
            tables: 表格列表
            columns: 列名列表

        Returns:
            List[Dict]: 提取的记录列表
        """
        records = []

        for table in tables:
            for row in table:
                if not row or len(row) < len(columns):
                    continue

                record = {}
                for i, col in enumerate(columns[:len(row)]):
                    if row[i]:
                        value = str(row[i]).replace('\n', '').strip()
                        if value:
                            record[col] = value

                if record:
                    records.append(record)

        return records

    @staticmethod
    def has_keyword(text: str, keyword: str) -> bool:
        """检查文本是否包含关键字"""
        return keyword in text

    @staticmethod
    def has_all_keywords(text: str, keywords: List[str]) -> bool:
        """检查文本是否包含所有关键字"""
        return all(kw in text for kw in keywords)

    @staticmethod
    def has_any_keyword(text: str, keywords: List[str]) -> bool:
        """检查文本是否包含任意关键字"""
        return any(kw in text for kw in keywords)

    # ==================== 批量解析 ====================

    def parse_all_pdfs_to_json(self, input_dir: str, output_dir: str) -> str:
        """
        递归解析目录下所有PDF文件（含ZIP内的PDF），输出到单个JSON文件

        自动扫描子目录、多层级目录下的 PDF 文件，以及 ZIP 压缩包内的 PDF。
        每个PDF的解析数据为一个单元，id 为相对目录路径与文件名的组合（以'_'分割）。

        Args:
            input_dir: 输入目录（递归扫描子目录、ZIP包）
            output_dir: 输出目录（保存 PDF原始数据.json）

        Returns:
            str: 输出的JSON文件路径，失败返回空字符串
        """
        if not os.path.isdir(input_dir):
            self.logger.error(f"输入目录不存在: {input_dir}")
            return ""

        os.makedirs(output_dir, exist_ok=True)

        all_results = []
        temp_dir = tempfile.mkdtemp(prefix="pdf_parse_")

        try:
            # 1. 收集所有PDF文件: [(relative_path, actual_path, source)]
            pdf_files = []

            # 1a. 递归扫描直接PDF文件
            for root, dirs, files in os.walk(input_dir):
                for fname in files:
                    if fname.lower().endswith('.pdf'):
                        fpath = os.path.join(root, fname)
                        rel_path = os.path.relpath(fpath, input_dir)
                        pdf_files.append((rel_path, fpath, 'direct'))

            # 1b. 递归扫描ZIP文件并解压其中的PDF
            for root, dirs, files in os.walk(input_dir):
                for fname in files:
                    fpath = os.path.join(root, fname)
                    if self.is_archive(fpath):
                        rel_zip_path = os.path.relpath(fpath, input_dir)
                        extracted = self.extract_zip(fpath, temp_dir, ['.pdf'])
                        for epath in extracted:
                            internal_name = os.path.basename(epath)
                            # 相对路径 = ZIP所在目录 + ZIP文件名（去扩展名）+ 内部文件名
                            zip_name_noext = os.path.splitext(os.path.basename(rel_zip_path))[0]
                            rel_path = os.path.join(os.path.dirname(rel_zip_path), zip_name_noext, internal_name)
                            pdf_files.append((rel_path, epath, f'zip:{rel_zip_path}'))

            self.logger.info(f"找到 {len(pdf_files)} 个PDF文件（含ZIP内）")

            # 2. 逐个解析PDF
            for i, (rel_path, actual_path, source) in enumerate(pdf_files, 1):
                # 生成id: 目录和文件名的 sha256 哈希值
                id_str = hashlib.sha256(rel_path.encode('utf-8')).hexdigest()

                raw_data = self.extract_raw_data(actual_path)

                unit = {
                    "id": id_str,
                    "file_name": os.path.basename(rel_path),
                    "relative_path": rel_path,
                    "source": source,
                    "pages": raw_data.get("pages", []),
                    "text": raw_data.get("text", ""),
                    "tables": raw_data.get("tables", []),
                }

                if "error" in raw_data:
                    unit["error"] = raw_data["error"]

                all_results.append(unit)
                status = 'OK' if 'error' not in raw_data else 'ERROR'
                self.logger.info("[%d/%d] %s - %s", i, len(pdf_files), id_str, status)

            # 3. 保存到JSON文件
            output_file = os.path.join(output_dir, 'PDF原始数据.json')
            with open(output_file, 'w', encoding='utf-8') as f:
                json.dump(all_results, f, ensure_ascii=False, indent=2)

            self.logger.info(f"已保存 {len(all_results)} 个文件的原始数据到 {output_file}")
            self.logger.info(f"\n完成！共 {len(all_results)} 个文件，输出: {output_file}")
            return output_file

        finally:
            shutil.rmtree(temp_dir, ignore_errors=True)


if __name__ == '__main__':
    import argparse
    import sys

    arg_parser = argparse.ArgumentParser(description='递归解析目录下所有PDF（含ZIP内），输出 PDF原始数据.json')
    arg_parser.add_argument('input_dir', help='输入目录（递归扫描PDF和ZIP）')
    arg_parser.add_argument('-o', '--output-dir', default=None, help='输出目录（默认为输入目录）')

    args = arg_parser.parse_args()
    output_dir = args.output_dir or args.input_dir

    logging.basicConfig(level=logging.INFO, format='%(message)s')

    parser = BasePDFParser()
    result = parser.parse_all_pdfs_to_json(args.input_dir, output_dir)
    if result:
        logger.info(f"\n输出文件: {result}")
    else:
        logger.error("\n解析失败")
        sys.exit(1)
