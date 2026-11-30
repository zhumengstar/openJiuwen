"""量化因子挖掘独立模块：提示词、大模型、因子执行、回测、任务存储。"""

try:
    from factor_mining.runner import (
        delete_factor_task,
        get_factor_task,
        list_factor_tasks,
        run_factor_mining_pipeline,
        validate_factor_code,
    )
except ImportError:
    try:
        from backend.factor_mining.runner import (
            delete_factor_task,
            get_factor_task,
            list_factor_tasks,
            run_factor_mining_pipeline,
            validate_factor_code,
        )
    except ImportError:
        from systems.factor_mining.runner import (
            delete_factor_task,
            get_factor_task,
            list_factor_tasks,
            run_factor_mining_pipeline,
            validate_factor_code,
        )

__all__ = [
    "run_factor_mining_pipeline",
    "list_factor_tasks",
    "get_factor_task",
    "delete_factor_task",
    "validate_factor_code",
    "register_routes",
]


def register_routes(app, socketio=None):
    from .routes_http import register_routes as _reg

    return _reg(app, socketio)
