import json
import base64
import os
import logging
import time
import traceback
from typing import Optional
from openai import OpenAI, APIError, APIConnectionError, APITimeoutError

logger = logging.getLogger(__name__)

DEFAULT_PROMPT_TEMPLATE = """你是一个专业的数字取证裁判兼【版面逻辑分析师 (LayoutLM)】。系统使用了多种算法对一张上传的图片进行了检测。
当前用户选择的检测场景是：【{scenario}】

系统分为了两个检测维度：
1. **AI 生成嫌疑度 (AIGC)**: {ai_score_pct:.1f}% （基于底层像素生成痕迹检测）
2. **传统篡改嫌疑度 (Tampering)**: {tamper_score_pct:.1f}% （基于边缘、噪声等像素级篡改/拼接痕迹检测）
3. **后端结构化篡改判定**: {tamper_verdict_json}
4. **适用范围规则 (Scope Rules)**: {vlm_scope_rules}

【版面逻辑与微观像素推理任务】
这里是 OCR 提取的全图文本版面结构数据 (包含文本、宽高、坐标、前景颜色 fg_color、背景颜色 bg_color、局部异常度 z_score)：
{ocr_layout_json}
请你仔细检查这些极其详细的"法医学"微观数据：
1. 逻辑异常：关键字段（如发车时间、金额、姓名）的字号（h）是否异常突兀？（例如，时间数字的高度是不是其他小标签的 2 倍以上？）
2. 颜色色差：关键篡改嫌疑文本的颜色（fg_color）与其他周围标准文字的颜色是否不一致？（如纯黑 #111111 变成了偏红 #3a2b2c 等）。
3. 局部噪声异常：Z-Score 表示该区域的局部像素噪声异常度，Z > 2.5 意味着存在"P图没 P 干净"的拼接痕迹。
4. 空间异常：是否在不该出现大字的地方出现了大字？同一行的文字是否存在物理重叠或挤占？
5. **【最重要】AIGC 水印 / AI 生成痕迹检测**：请你**直接仔细审视提供的原图**，检查图片的角落、边缘、底部是否包含任何 AI 生成工具的水印或标识文字（如各类 AIGC 平台的水印、"AI 生成"标识等）。同时注意图片是否存在 AI 生成的典型视觉伪影（如不合理的文字渲染、模糊边缘、重复纹理等）。

如果有上述异常（特别是字号畸变、颜色不一致且 Z-Score 偏高），请在最终意见中明确指出这构成了强烈的、不可辩驳的伪造物理证据。
如果你在图片中发现了 AI 水印/标识（第 5 点），请**无视其他模型的安全评分**，强制判定为 AIGC 高风险 (`risk_level: "high"`)，并在解释中明确指出你看到了什么水印、在图片的什么位置。

各个检测器的具体报告如下：
{detector_results_json}

请你综合分析这些结果，给出一个客观、易懂的最终裁判意见。
注意：
- 如果 AI 生成度低，但篡改度高，说明这是一张真实拍摄但经过 PS 篡改的图片（如发票改金额、客票改名字）。
- 如果 AI 生成度高，说明这极有可能是一张纯 AI 伪造的图片。
- 解释中请明确指出是哪种伪造手段，以及哪些关键模型发现了异常。结合【版面逻辑推理】给出更令人信服的判定！
- 如果某个检测器被 bypass（权重为0），请说明在这个场景下它被屏蔽的合理性（例如防假阳性）。
- 后端结构化篡改判定是最终篡改结论来源；你只能解释它，不要自行推翻或重新判定篡改状态。

请以 JSON 格式返回，包含以下字段：
- risk_level: "low", "medium", "high"
- explanation: 裁判解释（用中文写，条理清晰）
"""


class LLMJudge:
    def __init__(self, settings):
        self.settings = settings
        self.api_key = settings.get('llm_api_key')
        self.base_url = settings.get('llm_base_url', '__YOUR_BASE_URL__')
        self.model = settings.get('llm_model', '__YOUR_MODEL_ID__')
        self.timeout = settings.get('llm_timeout', 600)
        self.max_retries = settings.get('llm_max_retries', 2)
        self.temperature = settings.get('llm_temperature', 0.0)  # temperature=0 消除非确定性
        # 禁用 SDK 自带重试，由本类显式控制重试次数与超时
        self.client = OpenAI(api_key=self.api_key, base_url=self.base_url, max_retries=0) if self.api_key else None
        # 从配置读取用户自定义提示词，不存在则用默认值
        self.prompt_template = settings.get('llm_prompt') or DEFAULT_PROMPT_TEMPLATE
        logger.info(f"[LLMJudge] 初始化完成: model={self.model}, base_url={self.base_url}, "
                    f"timeout={self.timeout}s, max_retries={self.max_retries}, temperature={self.temperature}")

    @staticmethod
    def _encode_image(image_path: str) -> Optional[str]:
        """将图片编码为 base64 data URI"""
        if not image_path or not os.path.isfile(image_path):
            logger.warning(f"[LLMJudge] 图片编码失败: 文件不存在或路径为空 ({image_path})")
            return None
        try:
            ext = os.path.splitext(image_path)[1].lower()
            mime_types = {'jpg': 'image/jpeg', 'jpeg': 'image/jpeg', 'png': 'image/png', 'webp': 'image/webp'}
            mime = mime_types.get(ext.lstrip('.'), 'image/jpeg')
            with open(image_path, 'rb') as f:
                b64 = base64.b64encode(f.read()).decode('utf-8')
            logger.info(f"[LLMJudge] 图片编码成功: {image_path}, mime={mime}, base64长度={len(b64)}")
            return f"data:{mime};base64,{b64}"
        except Exception as e:
            logger.error(f"[LLMJudge] 图片编码异常: {e}")
            return None

    def evaluate(self, results: list, ai_score: float, tamper_score: float, scenario: str,
                 tamper_verdict: dict = None, ocr_layout: list = None, image_path: str = None,
                 scope_rules: str = "") -> dict:
        """
        根据检测器结果和场景，调用大模型生成裁判意见。
        支持多模态：如果提供了 image_path，会将图片一并发给 VL 模型。
        scope_rules: 检测范围规则文本（已按场景过滤），将插入到提示词 {vlm_scope_rules} 占位符。
        """
        logger.info(f"[LLMJudge.evaluate] 开始调用大模型: scenario={scenario}, ai_score={ai_score:.2%}, "
                    f"tamper_score={tamper_score:.2%}, image_path={image_path}, "
                    f"scope_rules_len={len(scope_rules or '')}")

        if not self.client:
            logger.warning("[LLMJudge.evaluate] LLM 裁判未配置，跳过调用")
            return {"risk_level": "unknown", "explanation": "LLM 裁判未配置"}

        try:
            start_time = time.time()

            # 简化输入结果，去除冗余信息
            simplified_results = []
            for r in results:
                simplified_results.append({
                    "detector": r.get("detector"),
                    "dimension": r.get("dimension", "ai_generated"),
                    "status": r.get("status"),
                    "prob": f"{r.get('prob_fake', 0)*100:.1f}%",
                    "weight": r.get("weight", 0),
                    "verdict": r.get("verdict"),
                    "detail": r.get("detail", "")
                })
            logger.debug("[LLMJudge.evaluate] 简化后的检测结果数量: %d", len(simplified_results))

            # 用模板渲染提示词（含 {vlm_scope_rules} 占位符）
            from datetime import datetime, timezone
            prompt = self.prompt_template.format(
                scenario=scenario,
                ai_score_pct=ai_score * 100,
                tamper_score_pct=tamper_score * 100,
                tamper_verdict_json=json.dumps(tamper_verdict or {}, ensure_ascii=False),
                ocr_layout_json=json.dumps(ocr_layout or [], ensure_ascii=False),
                detector_results_json=json.dumps(simplified_results, ensure_ascii=False, indent=2),
                vlm_scope_rules=scope_rules or "（未配置）",
                current_date=datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d"),
            )
            logger.info(f"[LLMJudge.evaluate] 提示词生成完成, 长度={len(prompt)} 字符")

            # 构建消息：支持多模态
            content_parts = []

            # 尝试编码待测图片
            image_data_uri = self._encode_image(image_path)
            if image_data_uri:
                content_parts.append({
                    "type": "image_url",
                    "image_url": {"url": image_data_uri}
                })
                logger.info(f"[LLMJudge.evaluate] 图片已添加到请求中")
            else:
                logger.info(f"[LLMJudge.evaluate] 未提供图片或图片编码失败，将只发送文本")

            content_parts.append({
                "type": "text",
                "text": prompt
            })

            # 构建请求消息
            messages = [
                {"role": "system", "content": "你是一个严格、专业的数字取证裁判兼版面分析系统。用户会提供一张待鉴定的图片和各检测器的数据报告，请你仔细审视图片并综合所有证据给出判定。"},
                {"role": "user", "content": content_parts}
            ]
            logger.info(f"[LLMJudge.evaluate] 准备调用大模型API: model={self.model}, "
                        f"timeout={self.timeout}s, base_url={self.base_url}")

            # 调用大模型（严格超时 + 显式重试，重试耗尽抛 RuntimeError 终止调用）
            content = self._invoke_llm(messages)
            logger.info(f"[LLMJudge.evaluate] 大模型调用完成, 内容长度={len(content) if content else 0}")

            # Clean up markdown JSON block if present
            if content.startswith("```json"):
                content = content[7:]
            elif content.startswith("```"):
                content = content[3:]
            if content.endswith("```"):
                content = content[:-3]
            content = content.strip()

            try:
                result = json.loads(content)
                total_duration = time.time() - start_time
                risk_level = result.get('risk_level', 'unknown')
                explanation = result.get('explanation', '')
                logger.info(f"[LLMJudge.evaluate] JSON解析成功: risk_level={risk_level}, "
                            f"explanation长度={len(explanation)}, 总耗时={total_duration:.2f}s")
                logger.debug("[LLMJudge.evaluate] 解析结果: %s", json.dumps(result, ensure_ascii=False)[:500])
                return result
            except json.JSONDecodeError as e:
                logger.error(f"[LLMJudge.evaluate] JSON解析失败: {e}")
                logger.error(f"[LLMJudge.evaluate] 原始内容前300字符: {content[:300]}")
                return {"risk_level": "unknown", "explanation": f"大模型返回格式解析失败。原始内容片段: {content[:100]}... [错误: {e}]"}

        except RuntimeError as exc:
            # 大模型调用重试耗尽（或响应格式异常），直接终止调用，向上抛出由调用方处理
            logger.error("[LLMJudge.evaluate] 大模型调用失败，向上抛出: %s", exc)
            raise

    def _invoke_llm(self, messages):
        """调用大模型并返回响应文本内容。

        严格遵守 timeout：每次调用超过超时时长即视为失败并立即重试，
        最多重试 max_retries 次；重试耗尽则抛出 RuntimeError 终止调用。
        可重试错误：超时、连接错误、5xx、429；4xx 客户端错误立即终止。
        """
        last_error = None
        total_attempts = self.max_retries + 1  # 初试 + 重试次数
        for attempt in range(total_attempts):
            try:
                response = self.client.chat.completions.create(
                    model=self.model,
                    messages=messages,
                    response_format={"type": "json_object"},
                    timeout=self.timeout,
                    temperature=self.temperature,
                    max_tokens=4096
                )
                return self._extract_content(response)
            except APITimeoutError as e:
                last_error = e
                logger.warning(f"[LLMJudge] 调用超时 (尝试 {attempt+1}/{total_attempts}, timeout={self.timeout}s)")
            except APIConnectionError as e:
                last_error = e
                logger.warning(f"[LLMJudge] 连接失败 (尝试 {attempt+1}/{total_attempts}): {e}")
            except APIError as e:
                last_error = e
                status_code = getattr(e, 'status_code', None)
                # 4xx 客户端错误（非429）不可重试，立即终止
                if status_code and 400 <= status_code < 500 and status_code != 429:
                    logger.error(f"[LLMJudge] HTTP {status_code} 客户端错误，不重试: {e}")
                    raise RuntimeError(f"大模型调用失败 (HTTP {status_code}): {e}") from e
                logger.warning(f"[LLMJudge] API错误 (尝试 {attempt+1}/{total_attempts}, HTTP {status_code}): {e}")
            except RuntimeError:
                # _extract_content 的响应格式异常，直接终止不重试
                raise
            except Exception as e:
                last_error = e
                logger.error(f"[LLMJudge] 未知异常，不重试: {type(e).__name__}: {e}")
                raise RuntimeError(f"大模型调用失败: {type(e).__name__}: {e}") from e

            # 还有重试机会则立即重试（不等待）
            if attempt < self.max_retries:
                continue
        # 重试耗尽，终止调用
        raise RuntimeError(
            f"大模型调用失败（已重试 {self.max_retries} 次后仍失败）: {type(last_error).__name__}: {last_error}"
        )

    @staticmethod
    def _extract_content(response):
        """从大模型响应中提取文本内容，对异常响应格式抛 RuntimeError。"""
        if response is None:
            raise RuntimeError("大模型返回空响应")
        if not hasattr(response, 'choices') or response.choices is None:
            raise RuntimeError("大模型返回格式异常：缺少choices")
        if len(response.choices) == 0:
            raise RuntimeError("大模型返回格式异常：choices为空")
        first_choice = response.choices[0]
        if not hasattr(first_choice, 'message') or first_choice.message is None:
            raise RuntimeError("大模型返回格式异常：缺少message")
        message_obj = first_choice.message
        if not hasattr(message_obj, 'content'):
            raise RuntimeError("大模型返回格式异常：message缺少content")
        content = message_obj.content
        if content is None:
            # Qwen3.5 等模型可能把内容放在 reasoning 字段
            reasoning = getattr(message_obj, 'reasoning', None)
            if reasoning:
                logger.info(f"[LLMJudge] content为None, 从reasoning字段获取内容, 长度={len(reasoning)}")
                content = reasoning
            else:
                if hasattr(message_obj, 'refusal') and message_obj.refusal:
                    raise RuntimeError(f"大模型拒绝回答: {message_obj.refusal}")
                raise RuntimeError("大模型返回空内容(content为None)")
        return content

    @staticmethod
    def render_scope_rules(raw: str, scenario: str) -> str:
        """按场景从多行 vlm_scope_rules 文本中提取匹配行。
        每行格式: 票根类型：字段1，字段2
        匹配规则: 行首"票根类型"与 scenario 双向子串匹配（大小写不敏感）。
        例: scenario='足球票_最佳实践' 与 head='足球票' 双向匹配命中。
        scenario 为空或无匹配行时返回空串。
        """
        if not raw or not scenario:
            return ""
        lines = raw.splitlines()
        matched = []
        scen_lower = scenario.lower().strip()
        for line in lines:
            line = line.strip()
            if not line or '：' not in line and ':' not in line:
                continue
            # 取分隔符前的部分作为票根类型
            for sep in ('：', ':'):
                if sep in line:
                    head = line.split(sep, 1)[0].strip().lower()
                    if head and (head in scen_lower or scen_lower in head):
                        matched.append(line)
                    break
        return "\n".join(matched)
