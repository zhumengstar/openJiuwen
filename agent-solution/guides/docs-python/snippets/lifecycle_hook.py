import logging

logger = logging.getLogger(__name__)


async def init_runtime() -> None:
    """`create_a2a_app(..., init_hooks=(init_runtime,))` 的零参数钩子。"""
    logger.info("runtime initialized")
