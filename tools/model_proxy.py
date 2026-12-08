#!/usr/bin/env python3
"""AI proxy for the satellite SMS butler (SPEC §3). Python standard library only.

Listens on 127.0.0.1:8787. The Gateway AVD reaches it at http://10.0.2.2:8787;
the replay recorder (:core:recordReplay) at http://127.0.0.1:8787.

  GET  /health     -> {"status":"ok","provider":...,"modelId":...,"promptVersion":...}
  POST /v1/decide  ModelRequest JSON (SPEC §5.1)
                   -> {"output":{"class","reason","confidence","sentence"},"modelId","promptVersion","elapsedMs"}
                   400 bad request · 502 model output breaks the contract
                   503 upstream unavailable · 504 upstream timeout (4 s, no automatic retry)

Configuration comes from environment variables, or KEY=VALUE lines in the repository's
.env file (git-ignored; never put it in the APK, Git or the submitted zip):
  LLM_PROVIDER  gemini (default) or mock (fixed answer, no network; for tests)
  LLM_API_KEY   API key (GEMINI_API_KEY is also accepted)
  LLM_MODEL     default gemini-3.5-flash-lite
  LLM_THINKING  default minimal
Logs never contain the key or message text.

  python3 tools/model_proxy.py           # run the proxy
  python3 tools/model_proxy.py --check   # one synthetic request, prints the decision
"""

import argparse
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PROMPT_VERSION = "v1"
UPSTREAM_TIMEOUT_SECONDS = 4.0
MAX_BODY_BYTES = 16_000
CLASSES = ("URGENT", "DIGEST", "DROP")
REASONS = ("ACTION", "INFO", "CHAT", "AD", "MEDIA", "DUPLICATE")
CHANNELS = ("CHAT", "EMAIL", "SMS", "ALERT")
GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"

SYSTEM_PROMPT = """你是「衛星簡訊管家」的訊息分類器。使用者在山上，手機只能收衛星簡訊：每則約 70 個中文字、傳一則要約 30 秒。山下的管家每天 09:00 和 18:00 各送一則摘要，只有必須在下一輪摘要之前讓他知道的事，才值得立刻用一則急件送上去。

每次輸入一則訊息（已切成編號的句子）。請輸出一個 JSON 物件：
- class：URGENT＝下一輪摘要前就必須知道或處理（今天／今晚的期限、會影響他的臨時變更、要求盡快回覆、安全問題）；DIGEST＝有用但可以等摘要；DROP＝不需要送上山。
- reason：ACTION＝要他做事或回覆；INFO＝有用的資訊；CHAT＝閒聊；AD＝廣告或推銷；MEDIA＝只有圖片、貼圖等附件、沒有實質內容；DUPLICATE＝重複已知的內容。
- confidence：0 到 1，你對 class 判斷的把握。
- sentence：最能保留重點、適合放進摘要的那一句的 index（從 0 起算，必須是輸入裡出現的 index）。

watchedContact 為 true 表示使用者特別關注這個聯絡人。relativeTimeSec 是訊息在這段行程中的相對時間（秒）。
只能根據輸入內容判斷，不要補充不存在的資訊。拿不準時選 DIGEST，不要選 DROP。"""

OUTPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "class": {"type": "string", "enum": list(CLASSES)},
        "reason": {"type": "string", "enum": list(REASONS)},
        "confidence": {"type": "number", "minimum": 0, "maximum": 1},
        "sentence": {"type": "integer", "minimum": 0},
    },
    "required": ["class", "reason", "confidence", "sentence"],
}


class BadRequest(Exception):
    status = 400


class BadOutput(Exception):
    status = 502


class Unavailable(Exception):
    status = 503


class UpstreamTimeout(Exception):
    status = 504


def log(message):
    print(time.strftime("%H:%M:%S"), message, file=sys.stderr, flush=True)


# --- contract -------------------------------------------------------------------------------

def validate_request(request):
    if not isinstance(request, dict):
        raise BadRequest("body must be a JSON object")
    sentences = request.get("sentences")
    if (not isinstance(sentences, list) or not 1 <= len(sentences) <= 30
            or not all(isinstance(s, str) and 0 < len(s) <= 1000 for s in sentences)):
        raise BadRequest("sentences must be 1-30 non-empty strings")
    if request.get("channel") not in CHANNELS:
        raise BadRequest("unknown channel")
    if not isinstance(request.get("atSec"), int) or isinstance(request.get("atSec"), bool):
        raise BadRequest("atSec must be an integer")
    for field in ("watched", "hasAttachment"):
        if not isinstance(request.get(field), bool):
            raise BadRequest(f"{field} must be a boolean")
    return request


def validate_output(output, sentence_count):
    if not isinstance(output, dict) or set(output) != {"class", "reason", "confidence", "sentence"}:
        raise BadOutput("wrong fields")
    confidence, sentence = output["confidence"], output["sentence"]
    if output["class"] not in CLASSES or output["reason"] not in REASONS:
        raise BadOutput("unknown class or reason")
    if isinstance(confidence, bool) or not isinstance(confidence, (int, float)) or not 0 <= confidence <= 1:
        raise BadOutput("confidence out of range")
    if isinstance(sentence, bool) or not isinstance(sentence, int) or not 0 <= sentence < sentence_count:
        raise BadOutput("sentence index out of range")
    return {"class": output["class"], "reason": output["reason"], "confidence": float(confidence),
            "sentence": sentence}


def user_prompt(request):
    message = {
        "channel": request["channel"],
        "relativeTimeSec": request["atSec"],
        "watchedContact": request["watched"],
        "hasAttachment": request["hasAttachment"],
        "sentences": [{"index": i, "text": s} for i, s in enumerate(request["sentences"])],
    }
    return "訊息：\n" + json.dumps(message, ensure_ascii=False)


# --- providers ------------------------------------------------------------------------------

def gemini_provider(api_key, model, thinking):
    def decide(request):
        body = {
            "systemInstruction": {"parts": [{"text": SYSTEM_PROMPT}]},
            "contents": [{"role": "user", "parts": [{"text": user_prompt(request)}]}],
            "generationConfig": {
                "responseMimeType": "application/json",
                "responseJsonSchema": OUTPUT_SCHEMA,
                "thinkingConfig": {"thinkingLevel": thinking},
            },
        }
        http_request = urllib.request.Request(
            GEMINI_URL.format(model=model), data=json.dumps(body).encode("utf-8"), method="POST",
            headers={"Content-Type": "application/json", "x-goog-api-key": api_key})
        try:
            with urllib.request.urlopen(http_request, timeout=UPSTREAM_TIMEOUT_SECONDS) as response:
                data = json.load(response)
        except urllib.error.HTTPError as error:
            raise Unavailable(f"upstream HTTP {error.code}: {upstream_message(error)}") from None
        except (TimeoutError, socket.timeout):
            raise UpstreamTimeout("upstream timeout") from None
        except urllib.error.URLError as error:
            if isinstance(error.reason, (TimeoutError, socket.timeout)):
                raise UpstreamTimeout("upstream timeout") from None
            raise Unavailable(f"upstream unreachable ({type(error.reason).__name__})") from None
        try:
            parts = data["candidates"][0]["content"]["parts"]
            text = "".join(part.get("text", "") for part in parts if not part.get("thought"))
            return json.loads(text)
        except (KeyError, IndexError, TypeError, ValueError):
            finish = (data.get("candidates") or [{}])[0].get("finishReason", "none")
            raise BadOutput(f"no JSON in model reply (finishReason {finish})") from None
    return decide


def upstream_message(error):
    # Google error bodies carry a short status message; never echo request content.
    try:
        return json.load(error)["error"]["status"]
    except Exception:
        return "no detail"


def mock_provider(request):
    return {"class": "DIGEST", "reason": "INFO", "confidence": 0.9, "sentence": 0}


# --- configuration --------------------------------------------------------------------------

def load_settings(env_file=Path(__file__).resolve().parent.parent / ".env"):
    settings = {}
    if env_file.exists():
        for line in env_file.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                settings[key.strip()] = value.strip().strip("'\"")
    settings.update({k: v for k, v in os.environ.items() if k.startswith(("LLM_", "GEMINI_"))})
    return settings


def build_provider(settings):
    provider = settings.get("LLM_PROVIDER", "gemini")
    if provider == "mock":
        return mock_provider, "mock"
    if provider != "gemini":
        raise SystemExit(f"Unsupported LLM_PROVIDER: {provider}")
    key = settings.get("LLM_API_KEY") or settings.get("GEMINI_API_KEY")
    if not key:
        raise SystemExit("No API key: put LLM_API_KEY=... in the repository's .env (see README).")
    model = settings.get("LLM_MODEL", "gemini-3.5-flash-lite")
    return gemini_provider(key, model, settings.get("LLM_THINKING", "minimal")), model


# --- HTTP server ----------------------------------------------------------------------------

def make_server(provider, model_id, host="127.0.0.1", port=8787):
    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, payload):
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if self.path != "/health":
                return self.reply(404, {"error": "not found"})
            self.reply(200, {"status": "ok", "provider": "mock" if model_id == "mock" else "gemini",
                             "modelId": model_id, "promptVersion": PROMPT_VERSION})

        def do_POST(self):
            started = time.monotonic()
            if self.path != "/v1/decide":
                return self.reply(404, {"error": "not found"})
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= MAX_BODY_BYTES:
                    raise BadRequest("missing or oversized body")
                try:
                    request = validate_request(json.loads(self.rfile.read(length)))
                except ValueError:
                    raise BadRequest("body is not JSON") from None
                output = validate_output(provider(request), len(request["sentences"]))
            except (BadRequest, BadOutput, Unavailable, UpstreamTimeout) as error:
                elapsed = round((time.monotonic() - started) * 1000)
                log(f"decide {error.status} {elapsed}ms {error}")
                return self.reply(error.status, {"error": str(error), "elapsedMs": elapsed})
            elapsed = round((time.monotonic() - started) * 1000)
            log(f"decide 200 {elapsed}ms {output['class']} {output['reason']}")
            self.reply(200, {"output": output, "modelId": model_id, "promptVersion": PROMPT_VERSION,
                             "elapsedMs": elapsed})

        def log_message(self, format, *args):
            pass  # the default access log is replaced by the content-free lines above

    return ThreadingHTTPServer((host, port), Handler)


CHECK_REQUEST = {"sentences": ["診所：今天17:00前請確認明早9:30門診。"], "channel": "SMS", "atSec": 600,
                 "watched": True, "hasAttachment": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--check", action="store_true", help="send one synthetic request and exit")
    args = parser.parse_args()
    provider, model_id = build_provider(load_settings())
    if args.check:
        started = time.monotonic()
        try:
            output = validate_output(provider(validate_request(dict(CHECK_REQUEST))), 1)
        except (BadOutput, Unavailable, UpstreamTimeout) as error:
            raise SystemExit(f"FAILED ({error.status}): {error}")
        print(f"OK {model_id} {round((time.monotonic() - started) * 1000)}ms {json.dumps(output)}")
        return
    server = make_server(provider, model_id, port=args.port)
    log(f"model proxy on http://127.0.0.1:{args.port} ({model_id}, prompt {PROMPT_VERSION}); Ctrl+C to stop")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
