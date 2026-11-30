# coding: utf-8

"""FEAT-001-RESP-META 改前对外形态的冻结抓取——用例 5、21、23、33 的期望值来源。

来源树：agent-solution 提交 fc6830418fa78e485cbbdabd1c99308536b99c43（origin/common，2026-10-10）。
抓取命令（harness 根 venv；先于任何本特性代码改动执行）：

    cd <工作树>/common/agent-runtime-ext-python
    PYTHONPATH=. <harness>/.venv/bin/python3 <harness>/probes/resp-meta/frozen_capture.py

易变键（每次运行必变，掩码为 "<v>"，比对时不参与判等）：
['artifactId', 'contextId', 'createdTime', 'execution_time', 'id', 'latency', 'messageId', 'taskId', 'timestamp']

纪律：本文件是改前代码的读数，不是被测实现的自证。实现后任何一段与本文件
不符即判据转红。改动本文件必须换来源树并重新抓取，不得手工改值。
"""
from __future__ import annotations

import json

A2A_BASELINE = json.loads(r'''
{"frame_kinds": [["task", "TASK_STATE_SUBMITTED"], ["statusUpdate", "TASK_STATE_WORKING"], ["artifactUpdate", null], ["artifactUpdate", null], ["statusUpdate", "TASK_STATE_COMPLETED"]], "get_task": {"metadata": null, "state": "TASK_STATE_COMPLETED"}, "stream_frames": [{"id": "<v>", "jsonrpc": "2.0", "result": {"task": {"contextId": "<v>", "id": "<v>", "status": {"state": "TASK_STATE_SUBMITTED", "timestamp": "<v>"}}}}, {"id": "<v>", "jsonrpc": "2.0", "result": {"statusUpdate": {"contextId": "<v>", "status": {"state": "TASK_STATE_WORKING", "timestamp": "<v>"}, "taskId": "<v>"}}}, {"id": "<v>", "jsonrpc": "2.0", "result": {"artifactUpdate": {"artifact": {"artifactId": "<v>", "metadata": {"type": "chunk"}, "parts": [{"data": {"content": "你好，", "type": "chunk"}}]}, "contextId": "<v>", "taskId": "<v>"}}}, {"id": "<v>", "jsonrpc": "2.0", "result": {"artifactUpdate": {"artifact": {"artifactId": "<v>", "metadata": {"_agentcore_terminal": true, "type": "final_answer_chunk"}, "parts": [{"data": {"content": "探针答复", "type": "final_answer_chunk"}}]}, "contextId": "<v>", "taskId": "<v>"}}}, {"id": "<v>", "jsonrpc": "2.0", "result": {"statusUpdate": {"contextId": "<v>", "status": {"message": {"messageId": "<v>", "parts": [{"text": "探针答复"}], "role": "ROLE_AGENT"}, "state": "TASK_STATE_COMPLETED", "timestamp": "<v>"}, "taskId": "<v>"}}}], "sync_raw": {"id": "<v>", "jsonrpc": "2.0", "result": {"task": {"artifacts": [{"artifactId": "<v>", "metadata": {"type": "chunk"}, "parts": [{"data": {"content": "你好，", "type": "chunk"}}]}, {"artifactId": "<v>", "metadata": {"_agentcore_terminal": true, "type": "final_answer_chunk"}, "parts": [{"data": {"content": "探针答复", "type": "final_answer_chunk"}}]}], "contextId": "<v>", "id": "<v>", "status": {"message": {"messageId": "<v>", "parts": [{"text": "探针答复"}], "role": "ROLE_AGENT"}, "state": "TASK_STATE_COMPLETED", "timestamp": "<v>"}}}}}
''')


HANDLER_FRAMES = json.loads(r'''
[{"content": "片段", "data_keys": ["content", "event_type", "plugin"], "event_type": "llm_output", "is_final_answer": false, "type": "chunk"}, {"content": "最终答", "data_keys": ["content", "event_type", "plugin"], "event_type": "final_answer_chunk", "is_final_answer": true, "type": "chunk"}]
''')


REST_BASELINE = json.loads(r'''
{"sse_frames": [{"agent_id": "a", "conversation_id": "c2", "custom_rsp_data": {"content": "想一想", "createdTime": "<v>", "data": {}, "event": "thought", "latency": "<v>", "plugin": ""}, "error": "", "execution_time": "<v>", "output": "", "success": true}, {"agent_id": "a", "conversation_id": "c2", "custom_rsp_data": {"content": "余额 300", "createdTime": "<v>", "data": {}, "event": "final_answer_chunk", "latency": "<v>", "plugin": ""}, "error": "", "execution_time": "<v>", "output": "", "success": true}], "sync_body": {"answer": "余额 300", "success": true}, "sync_status": 200}
''')


WEBHOOK_BODIES = json.loads(r'''
{"completed_large_payload": {"jsonrpc": "2.0", "notificationId": "task-1:TASK_STATE_COMPLETED", "result": {"task": {"id": "<v>", "status": {"state": "TASK_STATE_COMPLETED"}}}}, "completed_with_metadata": {"jsonrpc": "2.0", "notificationId": "task-1:TASK_STATE_COMPLETED", "result": {"task": {"contextId": "<v>", "id": "<v>", "status": {"message": {"messageId": "<v>", "parts": [{"text": "完成答复"}], "role": "ROLE_AGENT"}, "state": "TASK_STATE_COMPLETED", "timestamp": "<v>"}}}}, "working_with_metadata": {"jsonrpc": "2.0", "notificationId": "task-1:TASK_STATE_WORKING", "result": {"task": {"contextId": "<v>", "id": "<v>", "status": {"message": {"parts": [{"text": "进行中"}], "role": "ROLE_AGENT"}, "state": "TASK_STATE_WORKING"}}}}}
''')
