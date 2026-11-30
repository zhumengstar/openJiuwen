# Local Knowledge Service

This test-only service uses the installed `openjiuwen` retrieval contracts and
`SimpleKnowledgeBase`. It is intentionally located outside `src/`.

Start it from the `intent-agent` directory:

```powershell
$env:PYTHONPATH = "src;tests"
python -m e2e_support.knowledge_service.server --port 8765
```

Configure the vector Router with:

```yaml
knowledge_service:
  headers:
    Content-Type: application/json
  retrieval:
    endpoint: http://127.0.0.1:8765/retrieve
    timeout: 5
    routes:
      - name: semantic
        top_k: 10
      - name: keyword
        top_k: 10
    max_candidates: 20
  reranker:
    enabled: true
    endpoint: http://127.0.0.1:8765/rerank
    timeout: 5
    input_limit: 20
    output_limit: 10
```

Set `KNOWLEDGE_TOKEN` before starting the service to require the same value in
the `Authorization` request header. `GET /health` does not require a token.

The current in-memory retriever and reranker are deterministic and model-free,
so they are suitable for local contract and end-to-end tests. The `semantic`
route currently uses the same lexical test retriever as the other routes.
Replace that retriever/reranker adapter when the model API is available.
