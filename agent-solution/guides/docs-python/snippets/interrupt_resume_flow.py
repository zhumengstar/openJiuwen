from agent_runtime.domain.context import ServeRequest


def build_resume_request(
    original: ServeRequest, recovery_point_id: str, answer: str
) -> ServeRequest:
    """续接仍走 ServeRequest / stream_query，不新增 Handler API。"""
    return original.for_resume(
        user_supplement=answer,
        recovery_point_id=recovery_point_id,
    )
