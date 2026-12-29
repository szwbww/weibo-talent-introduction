from __future__ import annotations

import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any, Dict, Optional


LOOPBACK_HOSTS = {"127.0.0.1", "localhost", "::1"}


@dataclass
class LlmResponse:
    ok: bool
    content: str
    elapsed_ms: int
    tokens_per_sec: float = 0.0
    error: str = ""


class LocalLlmClient:
    """
    100% offline loopback LLM client talking to local llama.cpp (llama-server) or local Ollama.
    Hard-rejects any non-loopback endpoint to guarantee zero external network traffic.
    """

    def __init__(
        self,
        base_url: Optional[str] = None,
        model: Optional[str] = None,
        timeout_sec: int = 90,
        office_cpu_sim: bool = False,
    ) -> None:
        self.base_url = (base_url or os.environ.get("RCZX_LOCAL_LLM_URL") or "http://127.0.0.1:8089").rstrip("/")
        self.model = model or os.environ.get("RCZX_LOCAL_LLM_MODEL") or "qwen2.5-7b-instruct"
        self.timeout_sec = timeout_sec
        self.office_cpu_sim = office_cpu_sim
        self._assert_loopback()

    def _assert_loopback(self) -> None:
        parsed = urllib.parse.urlparse(self.base_url)
        host = (parsed.hostname or "").lower()
        if host not in LOOPBACK_HOSTS:
            raise ValueError(f"离线安全限制：仅允许连接本机回环地址 (127.0.0.1/localhost)，拒绝 {self.base_url}")

    def is_available(self) -> bool:
        for path in ("/health", "/v1/models", "/api/tags"):
            try:
                req = urllib.request.Request(self.base_url + path, method="GET")
                with urllib.request.urlopen(req, timeout=1.2) as resp:
                    if 200 <= resp.status < 300:
                        return True
            except Exception:
                continue
        return False

    def complete_json(self, system_prompt: str, user_prompt: str, max_tokens: int = 900) -> Optional[Dict[str, Any]]:
        res = self.complete_text(
            system_prompt=system_prompt + "\n请严格只输出合法的 JSON 对象，不要输出任何额外解释文字。",
            user_prompt=user_prompt,
            max_tokens=max_tokens,
            json_mode=True,
        )
        if not res.ok or not res.content:
            return None
        txt = res.content.strip()
        if txt.startswith("```"):
            txt = txt.strip("`")
            if txt.lower().startswith("json"):
                txt = txt[4:].strip()
        start = txt.find("{")
        end = txt.rfind("}")
        if start != -1 and end != -1 and end > start:
            try:
                return json.loads(txt[start : end + 1])
            except Exception:
                return None
        return None

    def complete_text(
        self,
        system_prompt: str,
        user_prompt: str,
        max_tokens: int = 900,
        json_mode: bool = False,
    ) -> LlmResponse:
        t0 = time.monotonic()
        payload: Dict[str, Any] = {
            "model": self.model,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt},
            ],
            "temperature": 0.15,
            "max_tokens": max_tokens,
            "stream": False,
        }
        if json_mode:
            payload["response_format"] = {"type": "json_object"}
        if self.office_cpu_sim:
            # Hint for llama.cpp / Ollama options to cap threads to 6 CPU cores
            payload["options"] = {"num_gpu": 0, "num_thread": 6}

        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            self.base_url + "/v1/chat/completions",
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_sec) as resp:
                raw = json.loads(resp.read().decode("utf-8"))
            elapsed_ms = int((time.monotonic() - t0) * 1000)
            content = (
                raw.get("choices", [{}])[0]
                .get("message", {})
                .get("content", "")
            )
            comp_tokens = raw.get("usage", {}).get("completion_tokens") or max(1, len(content) // 2)
            tps = round(comp_tokens / max(0.05, elapsed_ms / 1000.0), 1)
            return LlmResponse(ok=True, content=content, elapsed_ms=elapsed_ms, tokens_per_sec=tps)
        except (urllib.error.URLError, TimeoutError, Exception) as exc:
            elapsed_ms = int((time.monotonic() - t0) * 1000)
            return LlmResponse(ok=False, content="", elapsed_ms=elapsed_ms, error=str(exc))
