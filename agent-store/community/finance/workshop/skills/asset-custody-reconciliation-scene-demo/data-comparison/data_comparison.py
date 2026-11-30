# -*- coding: utf-8 -*-
"""
数据比对模块
比对托管系统数据和确认单数据
"""

import os
import json
import logging
from dataclasses import dataclass
from typing import List, Dict, Optional, Any, Tuple
from datetime import datetime, timezone
from difflib import SequenceMatcher

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

try:
    import pandas as pd
except ImportError:
    logger.warning("pandas未安装，将使用基础JSON解析")
    pd = None

try:
    import yaml
except ImportError:
    yaml = None

# 默认匹配配置文件路径
DEFAULT_MATCH_CONFIG_PATH = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "config", "match_config.yaml"
)


def load_match_config(config_path: Optional[str] = None) -> Dict[str, Any]:
    """
    加载匹配配置 YAML

    Args:
        config_path: YAML 路径，为 None 时使用默认路径

    Returns:
        Dict: 匹配配置
    """
    path = config_path or DEFAULT_MATCH_CONFIG_PATH
    if not os.path.exists(path):
        logger.warning("匹配配置文件不存在: %s，将使用内置默认配置", path)
        return _default_match_config()
    if yaml is None:
        logger.warning("pyyaml未安装，将使用内置默认配置")
        return _default_match_config()
    with open(path, "r", encoding="utf-8") as f:
        return yaml.safe_load(f) or {}


def _default_match_config() -> Dict[str, Any]:
    """内置默认匹配配置（当 YAML 不可用时回退）"""
    return {
        "match_keys": {
            "primary": {"instruction_field": "security_code", "ai_field": "product_code"},
            "fuzzy": {"instruction_field": "security_name", "ai_field": "product_name", "threshold": 0.6},
        },
        "field_mapping": {
            "subscribe": [
                {"instruction": "confirm_amount", "ai": "subscription_amount", "display": "确认金额", "tolerance": 0.01},
                {"instruction": "confirm_shares", "ai": "subscription_shares", "display": "确认份额", "tolerance": 0.01},
                {"instruction": "commission_fee", "ai": "subscription_fee", "display": "手续费", "tolerance": 0.01},
            ],
            "redeem": [
                {"instruction": "confirm_amount", "ai": "redemption_amount", "display": "确认金额", "tolerance": 0.01},
                {"instruction": "confirm_shares", "ai": "redemption_shares", "display": "确认份额", "tolerance": 0.01},
                {"instruction": "commission_fee", "ai": "redemption_fee", "display": "手续费", "tolerance": 0.01},
            ],
        },
        "business_type": {"redeem_keywords": ["redeem", "赎回"], "subscribe_keywords": ["subscribe", "申购"]},
        "ai_confirm": {"enabled": False},
    }


def _fuzzy_similarity(s1: str, s2: str) -> float:
    """计算两个字符串的相似度（0~1）"""
    if not s1 or not s2:
        return 0.0
    return SequenceMatcher(None, s1.strip(), s2.strip()).ratio()


def _load_ai_client(ai_confirm_cfg: Dict[str, Any]):
    """
    加载 AI 客户端（复用 pdf-parser 的配置）

    Returns:
        (client, model) 或 (None, None)
    """
    if not ai_confirm_cfg.get("enabled"):
        return None, None
    config_path = ai_confirm_cfg.get("config_path")
    env_path = ai_confirm_cfg.get("env_path")
    # 解析相对路径（相对于本脚本所在目录）
    base_dir = os.path.dirname(os.path.abspath(__file__))
    if config_path and not os.path.isabs(config_path):
        config_path = os.path.normpath(os.path.join(base_dir, config_path))
    if env_path and not os.path.isabs(env_path):
        env_path = os.path.normpath(os.path.join(base_dir, env_path))

    # 加载 .env
    api_key = ""
    if env_path and os.path.exists(env_path):
        try:
            from dotenv import dotenv_values
            env_vals = dotenv_values(env_path)
            api_key = env_vals.get("AI_API_KEY", "")
        except Exception:
            # 逐行解析
            with open(env_path, "r", encoding="utf-8") as f:
                for line in f:
                    line = line.strip()
                    if line.startswith("AI_API_KEY="):
                        api_key = line.split("=", 1)[1].strip()
                        break

    # 加载 YAML 模型配置
    base_url = ""
    model = ""
    if config_path and os.path.exists(config_path) and yaml:
        with open(config_path, "r", encoding="utf-8") as f:
            cfg = yaml.safe_load(f) or {}
        model_cfg = cfg.get("model", {})
        base_url = model_cfg.get("base_url", base_url)
        model = model_cfg.get("model", model)

    if not api_key:
        logger.warning("AI确认已启用但未找到 AI_API_KEY，跳过AI确认")
        return None, None

    try:
        from openai import OpenAI
        client = OpenAI(api_key=api_key, base_url=base_url)
        return client, model
    except ImportError:
        logger.warning("openai库未安装，跳过AI确认")
        return None, None


@dataclass
class AIMatchRequest:
    """AI确认匹配请求参数"""
    client: Any
    model: str
    ins_name: str
    ai_name: str
    ins_code: str
    ai_code: str


def _ai_confirm_match(req: AIMatchRequest) -> Tuple[bool, str]:
    """
    调用 AI 确认两条记录是否为同一产品

    Returns:
        (is_match, reason)
    """
    prompt = (
        "你是金融产品名称匹配助手。请判断以下两个产品是否为同一只基金/产品。\n"
        "只考虑产品名称的实际含义，忽略简称、全称、'基金'/'证券投资基金'等后缀差异。\n\n"
        f"指令记录: 名称=\"{req.ins_name}\"，代码=\"{req.ins_code}\"\n"
        f"确认单记录: 名称=\"{req.ai_name}\"，代码=\"{req.ai_code}\"\n\n"
        "请严格以 JSON 输出: {{\"is_match\": true/false, \"reason\": \"简短理由\"}}"
    )
    try:
        resp = req.client.chat.completions.create(
            model=req.model,
            messages=[{"role": "user", "content": prompt}],
            temperature=0.0,
            response_format={"type": "json_object"},
        )
        content = resp.choices[0].message.content
        result = json.loads(content)
        return bool(result.get("is_match")), result.get("reason", "")
    except Exception as e:
        logger.warning("AI确认调用失败: %s", e)
        return False, f"AI调用异常: {e}"


class DataComparator:
    """数据比对器"""

    
    def __init__(
        self,
        tolerance_amount: float = 0.01,
        tolerance_shares: float = 0.01,
        tolerance_fee: float = 0.01,
        tolerance_percent: float = 0.0
    ):
        self.tolerance_amount = tolerance_amount
        self.tolerance_shares = tolerance_shares
        self.tolerance_fee = tolerance_fee
        self.tolerance_percent = tolerance_percent
    
    @staticmethod
    def read_excel(file_path: str, sheet_name: int = 0) -> List[Dict]:
        """读取Excel文件"""
        if not pd:
            logger.error("pandas未安装，无法读取Excel")
            return []
        
        if not os.path.exists(file_path):
            logger.error(f"文件不存在: {file_path}")
            return []
        
        try:
            df = pd.read_excel(file_path, sheet_name=sheet_name)
            return df.to_dict('records')
        except Exception as e:
            logger.error(f"读取Excel失败: {e}")
            return []
    
    @staticmethod
    def read_json(file_path: str) -> List[Dict]:
        """读取JSON文件"""
        if not os.path.exists(file_path):
            logger.error(f"文件不存在: {file_path}")
            return []
        
        try:
            with open(file_path, 'r', encoding='utf-8') as f:
                data = json.load(f)
                if isinstance(data, list):
                    return data
                elif isinstance(data, dict):
                    return [data]
                return []
        except Exception as e:
            logger.error(f"读取JSON失败: {e}")
            return []
    
    @staticmethod
    def _normalize_key(record: Dict) -> str:
        """生成记录的唯一标识键"""
        parts = []
        
        # 基金名称
        for key in ['基金名称', '产品名称', 'security_name', 'product_name', 'name']:
            if record.get(key):
                parts.append(str(record[key]))
                break
        
        # 基金代码
        for key in ['基金代码', 'security_code', 'code']:
            if record.get(key):
                parts.append(str(record[key]))
                break
        
        return "_".join(parts) if parts else str(hash(str(record)))
    
    @staticmethod
    def _parse_number(value) -> Optional[float]:
        """解析数字"""
        if value is None:
            return None
        try:
            return float(str(value).replace(",", "").strip())
        except (ValueError, TypeError):
            return None
    
    def _compare_value(
        self,
        field: str,
        value1: Any,
        value2: Any,
        tolerance: float = 0.01
    ) -> Dict:
        """比较单个字段值"""
        v1 = self._parse_number(value1)
        v2 = self._parse_number(value2)
        
        if v1 is None and v2 is None:
            return {"matched": True, "diff": 0}
        
        if v1 is None or v2 is None:
            return {
                "matched": False,
                "value1": value1,
                "value2": value2,
                "diff": abs((v1 or 0) - (v2 or 0))
            }
        
        diff = abs(v1 - v2)
        
        # 检查百分比容差
        if self.tolerance_percent > 0 and v2 != 0:
            percent_diff = abs(diff / v2)
            if percent_diff <= self.tolerance_percent:
                return {"matched": True, "diff": diff, "percent": percent_diff}
        
        return {
            "matched": diff <= tolerance,
            "value1": v1,
            "value2": v2,
            "diff": diff
        }
    
    def compare(
        self,
        system_data: Any,
        confirmation_data: Any
    ) -> Dict:
        """
        比对两组数据
        
        Args:
            system_data: 系统数据（文件路径或列表）
            confirmation_data: 确认单数据（文件路径或列表）
            
        Returns:
            Dict: 比对结果
        """
        # 读取数据
        if isinstance(system_data, str):
            if system_data.endswith('.xlsx') or system_data.endswith('.xls'):
                system_records = self.read_excel(system_data)
            else:
                system_records = self.read_json(system_data)
        else:
            system_records = system_data
        
        if isinstance(confirmation_data, str):
            confirmation_records = self.read_json(confirmation_data)
        else:
            confirmation_records = confirmation_data
        
        # 构建系统数据索引
        system_index = {}
        for record in system_records:
            key = self._normalize_key(record)
            system_index[key] = record
        
        # 比对
        results = {
            "total": 0,
            "matched": 0,
            "different": 0,
            "not_found": 0,
            "details": []
        }
        
        for conf_record in confirmation_records:
            results["total"] += 1
            key = self._normalize_key(conf_record)
            
            detail = {
                "key": key,
                "matched": False,
                "differences": []
            }
            
            # 查找对应的系统记录
            sys_record = system_index.get(key)
            
            if not sys_record:
                results["not_found"] += 1
                detail["status"] = "not_found"
                results["details"].append(detail)
                continue
            
            # 比对各字段
            fields_to_compare = [
                ("confirm_shares", "确认份额", self.tolerance_shares),
                ("confirm_amount", "确认金额", self.tolerance_amount),
                ("commission_fee", "手续费", self.tolerance_fee),
            ]
            
            all_matched = True
            
            for conf_key, sys_key, tolerance in fields_to_compare:
                conf_value = conf_record.get("data", {}).get(conf_key) or conf_record.get(conf_key)
                sys_value = sys_record.get(sys_key) or sys_record.get(conf_key)
                
                if conf_value is not None or sys_value is not None:
                    compare_result = self._compare_value(
                        conf_key,
                        sys_value,
                        conf_value,
                        tolerance
                    )
                    
                    if not compare_result["matched"]:
                        all_matched = False
                        detail["differences"].append({
                            "field": conf_key,
                            "system": sys_value,
                            "confirmation": conf_value,
                            "diff": compare_result.get("diff"),
                            "matched": compare_result["matched"]
                        })
            
            if all_matched:
                results["matched"] += 1
                detail["matched"] = True
                detail["status"] = "matched"
            else:
                results["different"] += 1
                detail["status"] = "different"
            
            results["details"].append(detail)
        
        return results
    
    def compare_detailed(
        self,
        system_records: List[Dict],
        confirmation_records: List[Dict],
        match_keys: List[str] = None
    ) -> List[Dict]:
        """
        详细比对
        
        Args:
            system_records: 系统记录列表
            confirmation_records: 确认单记录列表
            match_keys: 用于匹配的字段列表
            
        Returns:
            List[Dict]: 详细比对结果
        """
        if not match_keys:
            match_keys = ["基金名称", "基金代码"]
        
        # 构建索引
        sys_index = {}
        for record in system_records:
            key_parts = [str(record.get(k, "")) for k in match_keys if record.get(k)]
            key = "_".join(key_parts)
            sys_index[key] = record
        
        results = []
        
        for conf_record in confirmation_records:
            key_parts = [str(conf_record.get(k, "")) for k in match_keys if conf_record.get(k)]
            key = "_".join(key_parts)
            
            result = {
                "key": key,
                "matched": False,
                "differences": [],
                "system_record": None,
                "confirmation_record": conf_record
            }
            
            sys_record = sys_index.get(key)
            
            if not sys_record:
                result["status"] = "not_found"
                results.append(result)
                continue
            
            result["system_record"] = sys_record
            
            # 比对字段
            fields = [
                ("confirm_shares", "确认份额"),
                ("confirm_amount", "确认金额"),
                ("commission_fee", "手续费"),
            ]
            
            all_matched = True
            
            for conf_key, display_name in fields:
                conf_value = conf_record.get("data", {}).get(conf_key)
                sys_value = sys_record.get(conf_key)
                
                if conf_value is not None or sys_value is not None:
                    compare_result = self._compare_value(
                        display_name,
                        sys_value,
                        conf_value,
                        self.tolerance_amount
                    )
                    
                    if not compare_result["matched"]:
                        all_matched = False
                        result["differences"].append({
                            "field": display_name,
                            "system": sys_value,
                            "confirmation": conf_value,
                            "diff": compare_result.get("diff")
                        })
            
            result["matched"] = all_matched
            result["status"] = "matched" if all_matched else "different"
            
            results.append(result)
        
        return results

    def compare_instructions_with_ai(
        self,
        instructions: Any,
        ai_extracted_data: Any,
        match_config_path: Optional[str] = None
    ) -> Dict:
        """
        逐个匹配指令信息与AI提取数据

        匹配流程（三阶段）：
        1. 精确匹配：按主匹配键（如产品代码）精确匹配
        2. 模糊匹配：主键未命中时，按辅助键（如产品名称）计算相似度，超过阈值作为候选
        3. AI确认：对模糊匹配候选调用AI确认是否为同一产品

        Args:
            instructions: 指令数据（文件路径或列表）
            ai_extracted_data: AI提取数据（文件路径或列表）
            match_config_path: 匹配配置 YAML 路径（None 时用默认路径）

        Returns:
            Dict: 匹配比对结果
        """
        # 加载匹配配置
        cfg = load_match_config(match_config_path)
        match_keys_cfg = cfg.get("match_keys", {})
        primary_cfg = match_keys_cfg.get("primary", {})
        fuzzy_cfg = match_keys_cfg.get("fuzzy", {})
        field_mapping_cfg = cfg.get("field_mapping", {})
        biz_cfg = cfg.get("business_type", {})
        ai_confirm_cfg = cfg.get("ai_confirm", {})

        primary_ins_field = primary_cfg.get("instruction_field", "security_code")
        primary_ai_field = primary_cfg.get("ai_field", "product_code")
        fuzzy_ins_field = fuzzy_cfg.get("instruction_field", "security_name")
        fuzzy_ai_field = fuzzy_cfg.get("ai_field", "product_name")
        fuzzy_threshold = fuzzy_cfg.get("threshold", 0.6)

        redeem_keywords = biz_cfg.get("redeem_keywords", ["redeem", "赎回"])

        # 初始化AI确认客户端
        ai_client, ai_model = _load_ai_client(ai_confirm_cfg)
        ai_enabled = ai_client is not None

        # 读取数据
        if isinstance(instructions, str):
            instruction_records = self.read_json(instructions)
        else:
            instruction_records = instructions or []

        if isinstance(ai_extracted_data, str):
            ai_records = self.read_json(ai_extracted_data)
        else:
            ai_records = ai_extracted_data or []

        # 构建AI数据索引：主键索引 + 名称列表（用于模糊匹配）
        ai_primary_index = {}
        ai_all = []  # [(ai_record, ai_data), ...]
        for ai in ai_records:
            data = ai.get("data", {}).get("data", {}) or {}
            ai_all.append((ai, data))
            code = str(data.get(primary_ai_field) or "").strip()
            if code:
                ai_primary_index.setdefault(code, []).append((ai, data))

        results = {
            "total": 0,
            "matched": 0,
            "different": 0,
            "not_found": 0,
            "details": []
        }

        for ins in instruction_records:
            results["total"] += 1
            ins_code = str(ins.get(primary_ins_field) or "").strip()
            ins_name = str(ins.get(fuzzy_ins_field) or "").strip()
            business_type = ins.get("business_type", "")

            detail = {
                "instruction_id": ins.get("id"),
                "instruction_no": ins.get("instruction_no"),
                "security_name": ins_name,
                "security_code": ins_code,
                "business_type": business_type,
                "matched": False,
                "differences": [],
                "match_method": None,   # exact / fuzzy / ai_confirmed
            }

            # ---- 阶段1: 精确匹配 ----
            matched_ai_list = ai_primary_index.get(ins_code, [])
            if matched_ai_list:
                detail["match_method"] = "exact"

            # ---- 阶段2: 模糊匹配（精确未命中时） ----
            if not matched_ai_list and ins_name and ai_all:
                # 计算所有AI记录的名称相似度，取最高分
                candidates = []
                for ai_record, ai_data in ai_all:
                    ai_name = str(ai_data.get(fuzzy_ai_field) or "").strip()
                    if not ai_name:
                        continue
                    score = _fuzzy_similarity(ins_name, ai_name)
                    if score >= fuzzy_threshold:
                        candidates.append((score, ai_record, ai_data, ai_name))

                if candidates:
                    # 按相似度降序
                    candidates.sort(key=lambda x: x[0], reverse=True)

                    if ai_enabled:
                        # ---- 阶段3: AI确认（逐个候选确认，直到命中） ----
                        for score, ai_record, ai_data, ai_name in candidates:
                            ai_code = str(ai_data.get(primary_ai_field) or "").strip()
                            match_req = AIMatchRequest(
                                client=ai_client, model=ai_model,
                                ins_name=ins_name, ai_name=ai_name,
                                ins_code=ins_code, ai_code=ai_code,
                            )
                            is_match, reason = _ai_confirm_match(match_req)
                            if is_match:
                                matched_ai_list = [(ai_record, ai_data)]
                                detail["match_method"] = "ai_confirmed"
                                detail["ai_confirm_reason"] = reason
                                detail["fuzzy_score"] = round(score, 3)
                                break
                            else:
                                logger.info("AI确认不匹配: %s vs %s (相似度%.2f) - %s",
                                            ins_name, ai_name, score, reason)
                    else:
                        # 未启用AI确认，直接取相似度最高的候选
                        best = candidates[0]
                        matched_ai_list = [(best[1], best[2])]
                        detail["match_method"] = "fuzzy"
                        detail["fuzzy_score"] = round(best[0], 3)

            # ---- 未找到匹配 ----
            if not matched_ai_list:
                results["not_found"] += 1
                detail["status"] = "not_found"
                results["details"].append(detail)
                continue

            # ---- 字段比对 ----
            ai_record, ai_data = matched_ai_list[0]
            detail["ai_file_name"] = ai_record.get("file_name")
            detail["ai_doc_type"] = ai_record.get("data", {}).get("doc_type")

            # 根据业务类型选择字段映射
            is_redeem = any(kw in business_type.lower() for kw in redeem_keywords)
            mapping_key = "redeem" if is_redeem else "subscribe"
            field_pairs = field_mapping_cfg.get(mapping_key, [])

            all_matched = True
            for pair in field_pairs:
                ins_key = pair.get("instruction")
                ai_key = pair.get("ai")
                display_name = pair.get("display", ins_key)
                tolerance = pair.get("tolerance", 0.01)

                ins_value = ins.get(ins_key)
                ai_value = ai_data.get(ai_key)

                if ins_value is not None or ai_value is not None:
                    compare_result = self._compare_value(
                        display_name, ins_value, ai_value, tolerance
                    )
                    if not compare_result["matched"]:
                        all_matched = False
                        detail["differences"].append({
                            "field": display_name,
                            "instruction": ins_value,
                            "ai_extracted": ai_value,
                            "diff": compare_result.get("diff"),
                        })

            if all_matched:
                results["matched"] += 1
                detail["matched"] = True
                detail["status"] = "matched"
            else:
                results["different"] += 1
                detail["status"] = "different"

            results["details"].append(detail)

        return results
    
    @staticmethod
    def generate_report(
        results: Dict = None,
        output_file: str = None
    ) -> str:
        """生成比对报告"""
        if results is None:
            return ""
        
        report_lines = []
        report_lines.append("=" * 70)
        report_lines.append("数据比对报告")
        report_lines.append("=" * 70)
        report_lines.append(f"生成时间: {datetime.now(timezone.utc).strftime('%Y-%m-%d %H:%M:%S')}")
        report_lines.append("")
        report_lines.append("比对结果汇总:")
        report_lines.append(f"  总记录数: {results.get('total', 0)}")
        report_lines.append(f"  完全匹配: {results.get('matched', 0)}")
        report_lines.append(f"  存在差异: {results.get('different', 0)}")
        report_lines.append(f"  未找到匹配: {results.get('not_found', 0)}")
        
        match_rate = 0
        if results.get('total', 0) > 0:
            match_rate = results.get('matched', 0) / results.get('total', 0) * 100
        report_lines.append(f"  匹配率: {match_rate:.2f}%")
        
        # 差异明细
        details = results.get('details', [])
        diff_details = [d for d in details if d.get('status') == 'different']
        
        if diff_details:
            report_lines.append("")
            report_lines.append("-" * 70)
            report_lines.append("差异明细:")
            report_lines.append("-" * 70)
            
            for i, detail in enumerate(diff_details, 1):
                # 优先使用指令信息作为标题
                title = detail.get('instruction_no') or detail.get('key', '未知')
                security_name = detail.get('security_name')
                if security_name:
                    title = f"{title} ({security_name})"
                report_lines.append(f"\n{i}. {title}")

                for diff in detail.get('differences', []):
                    field = diff.get('field', '')
                    # 兼容两种结果格式
                    sys_val = diff.get('system', diff.get('instruction'))
                    conf_val = diff.get('confirmation', diff.get('ai_extracted'))
                    diff_val = diff.get('diff', 0)
                    
                    report_lines.append(f"   字段: {field}")
                    report_lines.append(f"   指令值: {sys_val}")
                    report_lines.append(f"   确认单值: {conf_val}")
                    report_lines.append(f"   差异: {diff_val}")
        
        # 未找到匹配的记录
        not_found = [d for d in details if d.get('status') == 'not_found']
        
        if not_found:
            report_lines.append("")
            report_lines.append("-" * 70)
            report_lines.append("未找到匹配的记录:")
            report_lines.append("-" * 70)
            
            for i, detail in enumerate(not_found, 1):
                title = detail.get('instruction_no') or detail.get('key', '未知')
                security_name = detail.get('security_name')
                if security_name:
                    title = f"{title} ({security_name})"
                report_lines.append(f"{i}. {title}")
        
        report_lines.append("")
        report_lines.append("=" * 70)
        
        report_text = "\n".join(report_lines)
        
        if output_file:
            # 同时保存JSON和文本报告
            json_file = output_file if output_file.endswith('.json') else f"{output_file}.json"
            txt_file = output_file if output_file.endswith('.txt') else f"{output_file}.txt"
            
            with open(json_file, 'w', encoding='utf-8') as f:
                json.dump(results, f, ensure_ascii=False, indent=2)
            
            with open(txt_file, 'w', encoding='utf-8') as f:
                f.write(report_text)
            
            logger.info(f"报告已保存: {json_file}, {txt_file}")
        
        return report_text


def main():
    import argparse
    
    parser = argparse.ArgumentParser(description='数据比对')
    parser.add_argument('--system', help='系统数据文件路径')
    parser.add_argument('--confirmation', help='确认单数据文件路径')
    parser.add_argument('--instructions', help='指令数据文件路径（与 --ai-data 配合使用）')
    parser.add_argument('--ai-data', help='AI提取数据文件路径（与 --instructions 配合使用）')
    parser.add_argument('--output', '-o', help='输出报告文件路径')
    parser.add_argument('--tolerance', type=float, default=0.01, help='容差值')
    
    args = parser.parse_args()
    
    comparator = DataComparator(tolerance_amount=args.tolerance)

    if args.instructions and args.ai_data:
        # 指令与AI提取数据比对模式
        results = comparator.compare_instructions_with_ai(
            args.instructions, args.ai_data
        )
    elif args.system and args.confirmation:
        # 传统比对模式
        results = comparator.compare(args.system, args.confirmation)
    else:
        parser.error("请指定比对模式：\n"
                     "  模式1: --system <系统数据> --confirmation <确认单数据>\n"
                     "  模式2: --instructions <指令数据> --ai-data <AI提取数据>")
        return
    
    report = comparator.generate_report(results, args.output)
    logger.info(report)


if __name__ == "__main__":
    main()
