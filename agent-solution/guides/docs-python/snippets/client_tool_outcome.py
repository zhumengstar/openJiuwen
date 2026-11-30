def tool_outcome(call_id: str, *, value=None, error=None) -> dict:
    """构造客户端工具回传；`call_id` 属于外层关联字段。"""
    return {
        "call_id": call_id,
        "status": "success" if error is None else "failed",
        "value": value if error is None else error,
    }
