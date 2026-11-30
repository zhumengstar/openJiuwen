import time
import logging

logger = logging.getLogger(__name__)


class OfficialAPIGateway:
    """
    企业级查验中台网关 (当前使用 Mock 逻辑方便离线演示与测试)
    未来可无缝替换此处的 _call_real_api 为真实服务。
    """
    
    def __init__(self):
        pass

    @staticmethod
    def verify(ticket_info: dict) -> dict:
        """
        向官方接口发起核验请求
        """
        if "error" in ticket_info:
            return {"status": "skipped", "message": "跳过查验：无法获取票据信息", "details": ticket_info}

        ticket_number = ticket_info.get("ticket_number", "")
        doc_type = ticket_info.get("type", "unknown")
        
        if not ticket_number:
            return {"status": "skipped", "message": "跳过查验：未识别到有效票号", "details": ticket_info}

        # 模拟网络延迟
        logger.info(f"正在向查验中台发起核验请求: [{doc_type}] {ticket_number}")
        time.sleep(1.5)
        
        # 智能 Mock 逻辑：
        # 如果票号包含 'FAKE' 或者以 'X' 或 '9' 结尾，模拟为查无此票 (假票)
        # 否则模拟为真实票据
        ticket_number_upper = ticket_number.upper()
        
        if "FAKE" in ticket_number_upper or ticket_number_upper.endswith("X") or ticket_number_upper.endswith("9"):
            return {
                "status": "failed",
                "message": "查无此票 (与底层中台数据不一致)",
                "official_data": None,
                "details": ticket_info
            }
        else:
            return {
                "status": "verified",
                "message": "票据真实有效 (底层中台校验通过)",
                "official_data": {
                    "ticket_number": ticket_number,
                    "date": ticket_info.get("date"),
                    "amount": ticket_info.get("amount")
                },
                "details": ticket_info
            }
