#!/usr/bin/env python3


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.
# 修改记录：2026-10-19 钟河东 修复 CodeCheck 日志、异常与命名规范问题。

"""
Lightweight OpenAI-compatible embedding server using BGE-M3.
Loads model from data/models/bge-m3/ and serves /v1/embeddings endpoint.
Started automatically by start.py alongside the backend.
"""

import argparse
import json
import logging
import os
import sys
import time
from http.server import HTTPServer, BaseHTTPRequestHandler
from socketserver import ThreadingMixIn

_log = logging.getLogger(__name__)
_log.setLevel(logging.INFO)
if not _log.handlers:
    _log_handler = logging.StreamHandler()
    _log_handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_log_handler)
_log.propagate = False

# #225: BLAS memory corruption on CPU when OMP_NUM_THREADS not set.
# Setting to 1 prevents BLAS from spawning threads that corrupt memory.
if "OMP_NUM_THREADS" not in os.environ:
    os.environ["OMP_NUM_THREADS"] = "1"
if "MKL_NUM_THREADS" not in os.environ:
    os.environ["MKL_NUM_THREADS"] = "1"

# Suppress tokenizer warnings
os.environ["TOKENIZER_PARALLELISM"] = "false"

MODEL = None
MODEL_PATH = None
MODEL_DIMENSION = 1024


def _pick_device() -> str:
    """Detect best available device: Ascend NPU → NVIDIA CUDA → CPU."""
    try:
        import torch_npu  # noqa: F401
        import torch
        if torch.npu.is_available():
            return "npu"
    except ImportError as error:
        _log.debug('torch_npu is unavailable: %s', error)
    except Exception as error:
        _log.debug('NPU detection failed: %s', error)
    try:
        import torch
        if torch.cuda.is_available():
            return "cuda"
    except ImportError as error:
        _log.debug('torch is unavailable: %s', error)
    except Exception as error:
        _log.debug('CUDA detection failed: %s', error)
    return "cpu"


class EmbeddingHandler(BaseHTTPRequestHandler):
    """OpenAI-compatible /v1/embeddings handler."""

    def log_message(self, message_format, *args):
        _log.debug(message_format, *args)

    def _send_json(self, code, data):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            # Client disconnected before we could send response.
            _log.debug('Client disconnected before response was sent')

    def handle_get(self):
        if self.path == "/health":
            self._send_json(200, {"status": "ok", "model": "bge-m3", "dimension": MODEL_DIMENSION})
        elif self.path == "/v1/models":
            self._send_json(200, {
                "object": "list",
                "data": [{"id": "bge-m3", "object": "model", "owned_by": "local"}]
            })
        else:
            self._send_json(404, {"error": "Not found"})

    do_GET = handle_get

    def handle_post(self):
        if self.path != "/v1/embeddings":
            self._send_json(404, {"error": "Not found"})
            return

        content_length = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(content_length).decode("utf-8")

        try:
            req = json.loads(body)
        except json.JSONDecodeError:
            self._send_json(400, {"error": "Invalid JSON"})
            return

        input_texts = req.get("input", "")
        if isinstance(input_texts, str):
            input_texts = [input_texts]

        if not input_texts:
            self._send_json(400, {"error": "Empty input"})
            return

        try:
            embeddings = MODEL.encode(
                input_texts,
                normalize_embeddings=True,
                show_progress_bar=False,
            )
        except Exception as e:
            self._send_json(500, {"error": f"Encoding failed: {e}"})
            return

        data = []
        for i, emb in enumerate(embeddings):
            data.append({
                "object": "embedding",
                "index": i,
                "embedding": emb.tolist(),
            })

        usage = {
            "prompt_tokens": sum(len(t.split()) for t in input_texts),
            "total_tokens": sum(len(t.split()) for t in input_texts),
        }

        self._send_json(200, {
            "object": "list",
            "data": data,
            "model": req.get("model", "bge-m3"),
            "usage": usage,
        })

    do_POST = handle_post


def main():
    parser = argparse.ArgumentParser(description="BGE-M3 Embedding Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=11435)
    parser.add_argument("--model-path", default=None)
    args = parser.parse_args()

    global MODEL, MODEL_PATH

    # Resolve model path
    if args.model_path:
        MODEL_PATH = args.model_path
    else:
        # Default: look relative to this script
        script_dir = os.path.dirname(os.path.abspath(__file__))
        MODEL_PATH = os.path.join(script_dir, "data", "models", "bge-m3")

    if not os.path.isdir(MODEL_PATH):
        _log.error("[EmbeddingServer] Model not found at %s", MODEL_PATH)
        sys.exit(1)

    _log.info("[EmbeddingServer] Loading BGE-M3 from %s...", MODEL_PATH)
    start = time.time()

    # Env-driven device selection (mirrors whisper-service abstraction).
    # EMBEDDING_DEVICE=cpu|cuda|mps ; EMBEDDING_DEVICE_ID=0..7 (cuda only).
    device = os.environ.get("EMBEDDING_DEVICE", "cuda")
    if device == "cuda":
        device_id = os.environ.get("EMBEDDING_DEVICE_ID", "0")
        device = f"cuda:{device_id}"
    _log.info("[EmbeddingServer] Using device=%s", device)

    from sentence_transformers import SentenceTransformer
    MODEL = SentenceTransformer(MODEL_PATH, device=device)

    elapsed = time.time() - start
    _log.info(
        "[EmbeddingServer] BGE-M3 loaded in %.1fs (device=%s, dim=%s)",
        elapsed,
        device,
        MODEL_DIMENSION,
    )

    # ThreadingHTTPServer for concurrent embedding requests (#228 performance)
    class ThreadingHTTPServer(ThreadingMixIn, HTTPServer):
        daemon_threads = True

    server = ThreadingHTTPServer((args.host, args.port), EmbeddingHandler)
    _log.info("[EmbeddingServer] Listening on http://%s:%s", args.host, args.port)
    _log.info("[EmbeddingServer] Endpoints: /v1/embeddings, /v1/models, /health")

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        _log.info("\n[EmbeddingServer] Shutting down...")
        server.server_close()


if __name__ == "__main__":
    main()
