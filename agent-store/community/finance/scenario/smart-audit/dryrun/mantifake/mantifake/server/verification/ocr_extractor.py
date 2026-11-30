import os
import base64
import json
import logging
from openai import OpenAI

logger = logging.getLogger(__name__)


class OCRExtractor:
    def __init__(self, api_key: str, base_url: str, model: str):
        self.api_key = api_key
        self.base_url = base_url
        self.model = model
        self.client = OpenAI(api_key=api_key, base_url=base_url) if api_key else None

    def extract_ticket_info(self, image_path: str) -> dict:
        """
        利用大模型 Vision 能力提取票据上的关键信息
        """
        if not self.client:
            logger.warning("大模型未配置，无法执行 OCR 提取")
            return {"error": "OCR/VLM 模型未配置"}

        try:
            with open(image_path, "rb") as image_file:
                base64_image = base64.b64encode(image_file.read()).decode('utf-8')
            
            prompt = """
            你是一个专业的票据识别助手。请识别这张图片（可能是发票、火车票或其他电子凭证）。
            请提取以下关键信息，并严格以 JSON 格式返回：
            {
                "type": "invoice|train_ticket|other",
                "ticket_number": "票号或发票号码（如无法识别返回空字符串）",
                "date": "日期（YYYY-MM-DD）",
                "amount": "金额"
            }
            不要返回任何 Markdown 标记，只要合法的 JSON 字符串。
            """
            
            response = self.client.chat.completions.create(
                model=self.model,
                messages=[
                    {
                        "role": "user",
                        "content": [
                            {"type": "text", "text": prompt},
                            {
                                "type": "image_url",
                                "image_url": {
                                    "url": f"data:image/jpeg;base64,{base64_image}"
                                }
                            }
                        ]
                    }
                ],
                max_tokens=300
            )
            
            content = response.choices[0].message.content.strip()
            if content.startswith("```json"):
                content = content.replace("```json", "").replace("```", "").strip()
                
            return json.loads(content)
        except Exception as e:
            logger.error(f"OCR 提取失败: {e}")
            return {"error": str(e)}
