# Live-model Knowledge Service

This test-only entry point uses the installed `openjiuwen` SDK with:

- `text-embedding-v4` through `DASHSCOPE_BASE_URL/embeddings`
- `qwen3-rerank` through the workspace `compatible-api/v1/reranks` endpoint

Required environment variables:

```text
DASHSCOPE_BASE_URL
DASHSCOPE_API_KEY
```

Start from the `intent-agent` directory:

```powershell
$env:PYTHONPATH = "src;tests"
python -m e2e_support.knowledge_service.live_models --port 8765
```

The HTTP contract remains:

- `GET /health`
- `POST /retrieve`
- `POST /rerank`

No key value is written to the repository, response body, or generated
IntentAgent configuration.
