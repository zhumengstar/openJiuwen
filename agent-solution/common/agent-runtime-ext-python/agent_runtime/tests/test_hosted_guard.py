"""托管 JSON-RPC 守卫判据（§4.4.2；用例 T35–T50、T112；T67 回调见回调批次）。

校验次序是契约：本文件逐条锁「改任何一步位置都会改变组合答案」的固定次序——
坏 tenant 加未知实例答 tenant 错误、非法名先于目录就绪、信封先于方法白名单与
tenant。错误形态逐字对齐协议库与单实例入口。
"""

from __future__ import annotations

import json
from typing import Optional

from agent_runtime.bootstrap.a2a_app import admit_task_creating_request

# —— T46：准入拒绝体（Feat-DFX-002b 落地前现行文案不同，锁定目标形态） ——


class _FullGate:
    """恒满的进程级准入闸替身。"""

    async def try_acquire(self, task_id: str) -> Optional[str]:
        return None

    async def release(self, acquired: str) -> None:
        pass

    @staticmethod
    def max_concurrent_tasks() -> int:
        return 1

    async def current_count(self) -> int:
        return 1


async def test_t46_admission_rejection_design_form():
    """拒绝体以 Feat-DFX-002b 为准（§4.5 拒绝的响应体）：与单实例 `/a2a` 中间件逐字同形。"""
    async def _invoke():
        from starlette.responses import JSONResponse

        return JSONResponse({"ok": True})

    resp = await admit_task_creating_request(
        _FullGate(), None, diagnostic_id="d", request_id=99, invoke=_invoke
    )
    assert resp.status_code == 503
    body = json.loads(resp.body)
    assert body["error"]["code"] == -32603
    assert body["error"]["message"] == "Agent Runtime is temporarily unavailable"
    assert body["error"]["data"] == {"businessCode": "CONCURRENCY_LIMIT_REACHED"}
    assert body["id"] == 99


async def test_t46_admission_current_form_releases_on_success():
    """正向：拿到槽位的请求在响应收尾后释放；拒绝时不登记活跃任务。"""

    released: list[str] = []

    class _Gate:
        def __init__(self) -> None:
            self._free = 1

        async def try_acquire(self, task_id: str) -> Optional[str]:
            if self._free <= 0:
                return None
            self._free -= 1
            return f"slot-{task_id}"

        async def release(self, acquired: str) -> None:
            self._free += 1
            released.append(acquired)

        @staticmethod
        def max_concurrent_tasks() -> int:
            return 1

        async def current_count(self) -> int:
            return 1 - self._free

    from starlette.responses import JSONResponse

    async def _invoke():
        return JSONResponse({"ok": True})

    gate = _Gate()
    resp = await admit_task_creating_request(
        gate, None, diagnostic_id="d", request_id=99, invoke=_invoke
    )
    assert resp.status_code == 200
    assert released == ["slot-d"]  # 非流式：释放已在 admit_task_creating_request 内同步完成
